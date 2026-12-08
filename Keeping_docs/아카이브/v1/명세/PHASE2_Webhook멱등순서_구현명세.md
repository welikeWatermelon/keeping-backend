---
title: Phase 2 — Store/Menu 캐시 Webhook 멱등·순서 보장 구현 명세 (코딩 에이전트용)
tags: [아카이브, 명세]
created: 2026-12-06
updated: 2026-12-06
---

# Phase 2 — Store/Menu 캐시 Webhook 멱등·순서 보장 구현 명세 (코딩 에이전트용)

> 대상: monolith(발행) + qr-service(수신). 결제 코어 미접촉 → 위험 격리.

## 0. 목적

monolith→qr 캐시 동기화 Webhook이 **버전/순서/멱등성 가드가 전혀 없어서**, 비동기 재시도(@Async+@Retryable)로 메시지가 **재정렬**되면 (1) 오래된 update가 최신 위에 덮어써져 **stale 캐시**, (2) update가 delete 뒤에 도착해 **삭제된 매장이 부활** → 닫힌 매장이 결제에 노출될 수 있다. **단조 버전 비교**로 막는다.

## 1. 현재 상태

- **발행(monolith):** `domain/internal/webhook/QrServiceWebhookPublisher.java` — `publishStoreUpdate/Delete`, `publishMenuUpdate/Delete`. 전부 `@Async("webhookExecutor")` + `@Retryable(maxAttempts=4, backoff 1s→2s→4s)`. update는 `StoreResponse`/`MenuResponse` body, **delete는 빈 body**로 같은 URL POST.
- **수신(qr):** `acl/webhook/CacheWebhookController.java` — `/internal/cache/stores/{id}` POST: **body 있으면 save, 없으면 evict**. 버전 비교 없음.
- **캐시(qr):** `acl/cache/StoreCacheRepository.java`, `MenuCacheRepository.java` (Redis).

## 2. 목표 설계 — 단조 버전(version) 비교

모든 webhook 메시지에 **단조 증가 version**을 실어 보내고, qr 캐시는 **키별 마지막 적용 version**을 들고 있다가 **"들어온 version ≤ 적용된 version이면 무시"** 한다. 삭제도 version을 실어, 삭제 후 도착한 stale update를 거부한다(부활 방지 = tombstone).

- **version 소스:** Store/Menu 엔티티의 `updatedAt`(epoch millis)을 version으로 사용. 삭제 시점은 `now()`(삭제가 더 나중이므로 version이 더 큼 → delete가 이전 update보다 우선).
  - (참고) 더 견고하게는 전용 monotonic version 컬럼/시퀀스. 단, monolith는 단일 인스턴스라 updatedAt 기반으로 충분. 멀티 인스턴스 확장 시 시퀀스로 교체 권장(주석).

## 3. 구현 항목

### 3-1. 발행(monolith)

- `StoreResponse`/`MenuResponse` DTO에 **`long version` 필드 추가** — `from(store)`에서 `store.getUpdatedAt()`의 epoch millis로 채움(타임존 일관: UTC 또는 시스템 기준 통일).
- `publishStoreDelete(Long storeId)` / `publishMenuDelete`: **delete에도 version 전달.** 빈 body 대신 (a) 작은 body `{ "version": <now epochMillis> }` 또는 (b) 쿼리파라미터/헤더 `X-Cache-Version`. → 권장: **헤더 `X-Cache-Version`** 로 update/delete 공통 전달(컨트롤러 분기 단순).
  - update도 동일 헤더로 version을 함께 보내면 수신부가 일관되게 읽음(또는 body.version 사용).

### 3-2. 수신(qr) — `CacheWebhookController`

- update/delete 모두 **version을 읽어** 캐시 repo의 **버전 인지 메서드**로 위임:
  - `storeCacheRepository.saveIfNewer(storeId, store, version)`
  - `storeCacheRepository.evictIfNewer(storeId, version)`
  - menu 동일.

### 3-3. 캐시(qr) — `StoreCacheRepository`/`MenuCacheRepository`

- **키별 마지막 version 저장** (Redis에 `cache:store:{id}:ver` 같은 보조 키, 또는 캐시 값 객체에 version 포함).
- `saveIfNewer(id, payload, version)`: 저장된 version이 없거나 `version > stored` 일 때만 save + version 갱신. 아니면 무시(로그).
- `evictIfNewer(id, version)`: `version > stored` 일 때만 evict **+ tombstone version 기록**(키 자체는 지우되 version 마커는 남겨, 이후 stale update가 거부되게). tombstone에 TTL(예: 수 시간) 부여해 무한 적체 방지.
- **원자성 주의:** version 비교+갱신이 동시 webhook에 대해 원자적이어야 함(재정렬 방어가 목적이므로). Redis Lua 스크립트 또는 `WATCH/MULTI`(낙관적) 또는 키별 락 사용. 최소한 single-thread 수신이 아니면 race 가능 → Lua 권장.

### 3-4. (선택) 멱등성 이벤트 ID

완전 중복 전달(같은 메시지 2번)은 version 비교로 대부분 흡수(같은 version이면 `≤`라 무시)되므로 별도 event-id 없이도 OK. 더 엄격히 하려면 `X-Event-Id` 헤더 + 단기 dedup 세트.

## 4. 주의사항

1. **delete가 version을 못 실으면 부활 방지가 깨진다** — delete에 version 필수.
2. **tombstone 없이 evict만 하면**, 삭제 후 도착한 stale update가 version 비교 기준(저장된 version)이 사라져 통과 → 부활. evict 시 version 마커 유지 필수.
3. **시계 일관성** — version=updatedAt 기반이면 monolith 단일 인스턴스 전제. 멀티면 시퀀스로.
4. 기존 `CACHE_WARMING`(부팅 프리로드)와 충돌 없도록 — 프리로드도 version을 함께 적재(없으면 0/현재값).

## 5. 검증

- **단위/통합:** 오래된 version의 update를 최신 적용 후 보내면 **무시**되는지; delete(version T2) 후 stale update(version T1<T2) 보내면 **부활 안 함** 확인.
- 동시 전달(재정렬 모사: 늦은 메시지를 일부러 나중에) → 최신 상태 유지.
- 컴파일 + 기존 캐시 동기화 회귀.

## 6. 인수 기준

- [ ] 모든 webhook(update/delete)에 단조 version 포함
- [ ] qr 캐시가 `version ≤ stored`면 무시(재정렬·중복 방어)
- [ ] delete 후 stale update가 매장/메뉴를 부활시키지 못함(tombstone)
- [ ] version 비교+갱신 원자성 확보
- [ ] 컴파일 + 회귀 통과

## 7. 이력서 문장 (완료 후)

> 매장·메뉴 캐시 동기화 Webhook에 **단조 버전 비교**(+삭제 tombstone)를 도입해, 비동기 재시도 환경의 **메시지 재정렬·중복을 차단**하고 "삭제된 매장이 stale 캐시로 부활해 결제에 노출"되던 위험을 제거. 캐시-원본 최종 일관성 보장.
