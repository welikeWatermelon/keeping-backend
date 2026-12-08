---
title: Phase 3 — Transactional Outbox (캡스톤) 구현 명세 (코딩 에이전트용)
tags: [아카이브, 명세]
created: 2026-12-06
updated: 2026-12-06
---

# Phase 3 — Transactional Outbox (캡스톤) 구현 명세 (코딩 에이전트용)

> 대상: monolith(발행측). Phase 1(ShedLock)·Phase 2(버전 dedup)와 결합되는 캡스톤.
> Phase 2가 선행돼 있으면 best(소비측 멱등 = 버전 비교). 없으면 event-id 멱등으로 대체.

## 0. 목적

현재 Store/Menu 변경 → qr 캐시 전파가 **dual-write**다: `TxUtils.afterCommit(() -> webhookPublisher.publishStoreUpdate(...))` — **DB 커밋과 webhook 전송이 원자적이지 않다.** 커밋 후 전송 전에 앱이 죽거나 webhook이 영구 실패하면(@Recover는 로그만), 변경은 DB에 있는데 qr엔 영영 전파 안 됨 → 캐시 divergence(부팅 시 CACHE_WARMING 전까지). **Transactional Outbox**로 "변경과 이벤트 기록을 한 트랜잭션에" 묶어 **at-least-once 전파, 유실 0**을 보장한다.

## 1. 현재 상태

- 트리거: `StoreService`(L72/106/128), `MenuService`(L103/144/166/183) — 비즈니스 tx 커밋 후 `TxUtils.afterCommit(...)`로 `QrServiceWebhookPublisher` 호출.
- 발행: `@Async("webhookExecutor")` + `@Retryable(4회)` + `@Recover`(로그만). → **fire-and-forget, 유실 가능.**
- 소비(qr): `CacheWebhookController` `/internal/cache/{stores|menus}/{id}`. (Phase 2 적용 시 버전 dedup 보유)

## 2. 목표 설계

**(a) 기록**: Store/Menu 변경 트랜잭션 **안에서** `outbox_event` 행을 INSERT(같은 DB tx → 원자적). afterCommit 직접 발행 제거.
**(b) 릴레이**: monolith `@Scheduled` 릴레이가 PENDING outbox를 읽어 qr로 POST → 성공 시 SENT, 실패 시 attempts++/backoff. **다중 인스턴스 안전: ShedLock(Phase 1) 또는 `SELECT ... FOR UPDATE SKIP LOCKED`.**
**(c) 멱등 소비**: qr는 Phase 2 **버전 비교**로 중복/재정렬 흡수(at-least-once → exactly-once-effect). (Phase 2 미적용이면 event-id dedup)

## 3. 구현 항목 (monolith)

### 3-1. Outbox 엔티티/테이블 — 신규 `outbox_event`

필드: `id`(PK), `aggregate_type`(STORE/MENU), `aggregate_id`(Long), `event_type`(UPSERT/DELETE), `payload`(JSON, 변경 시점의 StoreResponse/MenuResponse + version 직렬화), `version`(long), `status`(PENDING/SENT/FAILED), `attempts`(int), `next_attempt_at`(timestamp), `created_at`. 인덱스: `(status, next_attempt_at)`.
> prod `ddl-auto=validate` → 배포 전 DDL 마이그레이션 필요(플래그).

### 3-2. 변경 트랜잭션에서 Outbox 기록 — `StoreService`/`MenuService`

- 기존 `TxUtils.afterCommit(() -> webhookPublisher.publish...)` **제거**.
- 대신 **같은 @Transactional 메서드 안에서** `outboxRepository.save(OutboxEvent.upsert(store, version))` 또는 `OutboxEvent.delete(storeId, nowVersion)` INSERT.
  - payload엔 발행 시점 스냅샷(StoreResponse.from(store)+version)을 JSON으로. delete는 version만.
- → 비즈니스 변경과 outbox가 **원자적으로 커밋**되거나 **함께 롤백**.

### 3-3. 릴레이 — 신규 `OutboxRelay` (@Scheduled)

- `@Scheduled(fixedDelay = ...)` + **`@SchedulerLock`(Phase 1 ShedLock)** 로 단일 인스턴스만 릴레이.
- PENDING 중 `next_attempt_at <= now` 인 것을 `created_at` 오름차순으로 배치 조회(가능하면 `FOR UPDATE SKIP LOCKED`).
- 각 이벤트: 기존 발행 로직 재사용해 qr `/internal/cache/...`로 POST(헤더 X-Internal-Auth + Phase2의 X-Cache-Version).
  - 성공 → status=SENT(또는 삭제).
  - 실패 → attempts++, `next_attempt_at = now + backoff(attempts)`, 한도 초과 시 FAILED + 알림.
- 트랜잭션: 이벤트별 짧은 tx(외부 호출은 tx 밖). 보낸 뒤 상태 갱신만 tx.

### 3-4. 정리 잡 (선택)

SENT 행을 주기적으로 prune(또는 보관기간 후 삭제).

## 4. 소비측(qr)

- **변경 없음**(Phase 2 적용 시). 릴레이 재시도로 같은 이벤트가 2번 와도 **버전 비교로 무시** → 이중 적용 0.
- Phase 2 미적용이면: qr 수신부에 `event-id` 단기 dedup 추가.

## 5. 주의사항

1. **payload 스냅샷** — 릴레이가 live 엔티티를 다시 읽지 말고, **기록 시점 payload**를 그대로 전송(그 사이 엔티티가 또 바뀌어도 각 이벤트는 자기 시점 상태를 전달, 순서는 version이 정리).
2. **릴레이 단일화 필수** — ShedLock/SKIP LOCKED 없으면 다중 인스턴스가 같은 이벤트 중복 전송(소비측 멱등이 막아주지만 낭비+경합).
3. **외부 호출은 tx 밖** — 릴레이가 POST를 tx 안에서 하면 커넥션 점유.
4. **at-least-once** — 전송 후 SENT 마킹 전에 죽으면 재전송됨(정상). 소비측 멱등이 전제.
5. **순서** — 엄격 순서 불필요(소비측 version dedup이 stale 무시). created_at 순 처리로 충분.

## 6. 검증

- **유실 0:** Store 변경 tx 커밋 직후 릴레이 전 "강제 종료" 모사 → 재기동 시 릴레이가 outbox에서 전파 완료 확인(eventual consistency).
- **at-least-once 중복:** 같은 이벤트 2회 전송 → qr 캐시 1회 적용(버전 dedup).
- **다중 인스턴스:** 릴레이 2인스턴스 → 한 인스턴스만 전송(ShedLock).
- 컴파일 + 기존 Store/Menu 변경→캐시 반영 회귀.

## 7. 인수 기준

- [ ] Store/Menu 변경과 outbox 기록이 **동일 트랜잭션**(원자적)
- [ ] afterCommit fire-and-forget 제거, 릴레이가 at-least-once 전송
- [ ] 릴레이 단일 인스턴스 보장(ShedLock/SKIP LOCKED)
- [ ] 소비측 멱등(버전 dedup)으로 중복 흡수 → exactly-once-effect
- [ ] "커밋됐는데 전파 유실" 경로 제거(재기동 후 전파 완료)
- [ ] 컴파일 + 회귀 통과

## 8. 이력서 문장 (완료 후)

> 서로 다른 DB를 쓰는 두 서비스의 캐시 동기화가 **dual-write(커밋 후 fire-and-forget webhook)** 라 유실 위험이 있던 것을, **Transactional Outbox**로 재설계 — 변경과 이벤트 기록을 단일 트랜잭션에 묶고 릴레이가 at-least-once 전파, 소비측 버전 dedup으로 exactly-once-effect를 달성해 **이벤트 유실 0**을 보장. 릴레이는 ShedLock 분산락으로 단일 인스턴스화.
