---
title: 스터디 노트 — 스케일업 / 인프라 추가 / 팬아웃
tags: [아카이브, 학습]
created: 2026-12-06
updated: 2026-12-06
---

# 스터디 노트 — 스케일업 / 인프라 추가 / 팬아웃

> "지금은 안 한다. 근데 한다면 어떻게?"를 위한 학습용 정리. Keeping 맥락에 매핑.

## 1. 언제·어떻게 스케일하나

- **수직(scale-up):** 인스턴스 사양↑ (t3.small→medium). 가장 간단, 물리 한계 있음. 단일 장애점 그대로.
- **수평(scale-out):** 인스턴스 N대 + 로드밸런서. 트래픽 분산 + **가용성**(한 대 죽어도 서비스). 진짜 확장.
- **신호:** P95 지연 상승, CPU 지속 70%+, "한 대 죽으면 전체 다운"을 없애고 싶을 때.
- 보통 **수직 먼저(쉬움) → 한계 오면 수평.**

## 2. 수평 확장하면 깨지는 것 = "한 JVM에 들고 있던 상태(stateful)"

멀티 인스턴스로 가면 인메모리 상태가 전부 문제됨:

| 단일 인스턴스 가정 | 멀티에서 깨짐 | 해법 |
|---|---|---|
| in-memory SSE emitter | A에 연결된 유저가 B의 이벤트 못 받음 | **Redis pub/sub fan-out** |
| in-JVM 스케줄러 락(AtomicBoolean) | 두 인스턴스가 같은 잡 중복 실행 | **분산락(ShedLock)** |
| in-memory 캐시/세션 | 인스턴스마다 다른 값 | **공유 저장소(Redis)** |
| 로컬 파일/상태 | 인스턴스별 분기 | 외부 스토리지(S3 등) |

→ **원칙: 인스턴스를 무상태(stateless)로 만들고, 상태는 외부(Redis/DB/S3)로 뺀다.** 그래야 아무 인스턴스나 아무 요청을 처리 가능.

## 3. 인프라 컴포넌트 — 역할 & 언제 정당한가

| 컴포넌트 | 역할 | 정당화 신호 | 과한 경우 |
|---|---|---|---|
| **LB (ALB/nginx)** | 트래픽 분산 + 헬스체크 | 인스턴스 2대+ | 단일 인스턴스 |
| **공유 Redis (pub/sub·락·캐시)** | 인스턴스 간 상태 공유·fan-out | 멀티 인스턴스 | 단일 인스턴스 |
| **메시지 브로커 (Kafka/RabbitMQ/Redis Stream)** | 비동기 이벤트·버퍼링·다수 소비자 fan-out·디커플링 | 소비자 多, 고처리량, 서비스 분리 | 소비자 1~2, 저트래픽 |
| **읽기 복제(read replica)** | 읽기 분산 | 읽기≫쓰기, DB 병목 | DB 여유 |
| **CDN** | 정적 자산 캐싱 | 글로벌·대용량 정적 | 내부/소규모 |

## 4. 팬아웃(fan-out) — "하나의 이벤트를 여러 곳으로". 두 종류로 나눠 이해

### A. 연결 fan-out (한 이벤트 → 여러 실시간 연결, 여러 인스턴스)

- **문제:** SSE/WebSocket이 인스턴스마다 자기 연결만 들고 있음. B에서 난 알림을 A 연결 유저에게 어떻게?
- **해법:** 이벤트를 **Redis pub/sub 채널에 publish** → 모든 인스턴스가 구독 → 각자 **자기 로컬 연결로 push**. (브로커로도 가능)
- = **Keeping SSE 문제(S2)의 정석 해법.** Tomcat/Netty 무관, 이벤트 분배만 외부화.

### B. 이벤트 fan-out (한 이벤트 → 여러 서비스/소비자가 각자 처리)

- **문제:** "결제 완료" 하나를 알림·정산·통계 서비스가 각각 받아야 함.
- **해법:** **브로커 토픽 + 컨슈머 그룹.** 한 메시지를 N개 소비자가 독립 수신. 소비자 추가가 발행자 변경 없이 가능(디커플링).
- **Outbox와 결합:** 발행측은 DB tx로 Outbox 기록 → 릴레이가 브로커로 → 여러 소비자 fan-out.

## 5. 전달 보장(delivery semantics) — Outbox가 때론 과한 이유의 핵심

| 시맨틱 | 의미 | 예 |
|---|---|---|
| **at-most-once** | 유실 가능, 중복 없음 | fire-and-forget |
| **at-least-once** | 유실 없음, 중복 가능 | Outbox, 브로커 ack → **소비측 멱등 필요** |
| **exactly-once-effect** | at-least-once + 멱등 = 결과적 1회 | Outbox + 버전/멱등키 dedup |

**선택 기준 = 데이터 중요도 × 재조정(reconciliation) 가능 여부:**
- 잃으면 복구 불가 + 치명적(주문·결제 상태) → **at-least-once(Outbox/broker)** 정당
- 잃어도 다른 경로로 복구됨(캐시 + 전량 리로드/대사) → **at-most-once로 충분** ← Keeping 캐시 동기화가 여기

## 6. Keeping에 "만약" 적용한다면 (구체 매핑)

- **2 인스턴스 + nginx LB** (로컬에서 포트 2개로 데모 가능 → 실배포 없이 증명)
- **SSE:** Redis pub/sub fan-out (S2 해법)
- **스케줄러:** ShedLock 분산락
- **이벤트:** 소비자 늘면 Outbox→Kafka 토픽 fan-out. 지금(소비자=qr 1개, 캐시)은 webhook+재시도로 충분
- **DB:** 읽기 병목 오면 read replica

## 7. 의사결정 한 줄

> 인프라/패턴은 **"지금 아픈가?"** 로 정한다. 안 아픈데 넣으면 오버엔지니어링, 아픈데 안 넣으면 기술부채. **신호(지연·CPU·가용성·소비자 수)를 보고** 그때 넣되, **넣었을 때의 운영비용까지** 계산한다.

## 8. 학습 키워드 (검색용)

horizontal scaling, stateless service, sticky session vs token, Redis pub/sub, ShedLock, Kafka topic & consumer group, message broker (Kafka vs RabbitMQ vs Redis Streams), Transactional Outbox, idempotent consumer, delivery semantics(at-most/least/exactly-once), eventual consistency, reconciliation, CAP theorem, read replica, connection draining/graceful shutdown.
