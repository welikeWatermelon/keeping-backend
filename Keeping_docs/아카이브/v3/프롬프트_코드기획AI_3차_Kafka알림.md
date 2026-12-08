---
title: v3 3차 — 결제 알림을 Kafka 로 옮긴다 (Transactional Outbox)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# v3 3차 — 결제 알림을 Kafka 로 옮긴다 (Transactional Outbox)

인프라가 **Kafka 전용 EC2 를 구축해 브로커까지 띄웠고**, 구성1↔구성2 재측정(§9)도 끝냈다.
다음은 **알림 경로를 HTTP 동기 호출에서 Kafka 이벤트로 바꾸는 것**이다.

**먼저 읽어라**
- `docs/측정결과_부하격리/result.md` **§7 · §8 · §9**
- `deploy/kafka/docker-compose.yml` + `deploy/kafka/kafkaTroubleShooting.md`

너는 이걸 코드AI 프롬프트로 쪼개고 `docs/v3/오케스트레이션3.md` 를 작성해라.

---

## ★ 절대 제약 — 지난번과 동일

| 금지 | |
|---|---|
| **빌드 실행** | `gradlew`, `docker build`, `docker compose` |
| **테스트 실행** | 단위·통합·컨트랙트 **돌리지 마라** (테스트 코드 작성은 OK) |
| **서버 접근** | EC2, k6, Prometheus, DB, **Kafka CLI** |
| **측정** | 성능 검증 시도 금지 |

**검증은 인프라가 재측정(F7)으로 한다.** 각 프롬프트에 이 제약을 매번 다시 명시해라.

**커밋 규칙 (결함 11 재발 방지)**
호출부와 피호출부를 **같은 커밋에** 넣어라. 지난번 `ApproveTransactionHelper` 가
커밋 안 돼서 EC2 에서만 컴파일이 깨졌다. **"로컬에서 컴파일된다"는 "커밋됐다"가 아니다.**

---

## 0. 지금 알림이 어떻게 도는가 (현재 코드)

`qr-service` → `PaymentNotificationListener`
(`@TransactionalEventListener(AFTER_COMMIT)` + `@Async("notificationExecutor")`)

```
onPaymentApproved(event)
  ├─ storeClient.getStore(storeId)          → HTTP  monolith  (매장명·점주ID 조회)
  ├─ notificationClient.sendToOwner(...)    → HTTP  monolith  /internal/notifications/send
  └─ notificationClient.sendToCustomer(...) → HTTP  monolith  /internal/notifications/send
```

`onPaymentRequested` 도 같은 모양으로 **HTTP 2회**.

### ★ 여기서 놓치고 있는 것

**결제 1건마다 qr-service 가 monolith 를 HTTP 로 3번 더 때린다.**
이미 커밋 이후이고 `@Async` 라 결제 응답 시간에는 안 잡히지만,
**monolith 의 톰캣 스레드와 Hikari 커넥션은 실제로 소모된다.**

§9 에서 확인했듯 **병목은 monolith 쪽 MySQL 처리 능력**이다.
알림 때문에 monolith 를 3번 더 때리는 것은 병목을 직접 밀어붙이는 짓이다.
F1(알림 비동기화 단독)이 **오히려 −10%** 였던 이유도 여기에 있다고 본다 —
동기 대기만 없앴을 뿐, monolith 부하는 그대로였고 스레드만 더 썼다.

**컨슈머를 monolith 안에 두면 이 HTTP 3회가 통째로 사라진다.**
`getStore` 도 `notification` 도 monolith 내부의 로컬 호출이 된다.
**이것이 이번 작업의 성능 측면 핵심 가설이다.**

---

## 1. 요청 A — Transactional Outbox (payment 측)

### 왜 Outbox 인가

지금 구조의 유실 시나리오:

```
approve() 커밋 성공  →  @Async 리스너 실행  →  HTTP 실패  →  catch { log.warn }  →  끝
                                                              ^^^^^^^^^^^^^^^^^
                                        결제는 됐는데 알림은 사라진다. 재시도 경로가 없다.
```

Kafka 로 바꿔도 **produce 를 커밋 후에 하면 같은 문제가 남는다.**
프로세스가 그 사이에 죽으면 이벤트가 통째로 없어진다.
"결제는 됐는데 알림이 안 갔다"를 **구조적으로** 막으려면
**이벤트를 결제와 같은 트랜잭션에 기록**해야 한다.

### 설계

**1) 아웃박스 테이블** — `payment_service` DB (qr-service 소유)

| 컬럼 | 타입 | 설명 |
|---|---|---|
| `id` | BIGINT PK AUTO_INCREMENT | |
| `event_id` | CHAR(36) **UNIQUE** | UUID. **컨슈머 멱등성 키** |
| `aggregate_type` | VARCHAR(50) | `PAYMENT_INTENT` |
| `aggregate_id` | BIGINT | `intentId` |
| `event_type` | VARCHAR(50) | `PAYMENT_REQUESTED` / `PAYMENT_APPROVED` |
| `partition_key` | VARCHAR(64) | Kafka 메시지 키. **`customerId`** |
| `payload` | JSON / TEXT | 이벤트 본문 |
| `status` | VARCHAR(20) | `PENDING` / `SENT` / `FAILED` |
| `retry_count` | INT | |
| `created_at` / `sent_at` / `last_error` | | |

인덱스: `(status, id)` — 폴러가 이 순서로 읽는다.

**2) 기록 시점** — `approve()` / `initiate()` 의 **트랜잭션 안에서** insert.

⚠️ **F2(트랜잭션 경계 분리)를 깨지 마라.** §7 에서 확인했듯 TX 분리가
가장 결정적인 개선(3.24 → 3.86)이었다. 아웃박스 insert 는
**HTTP 호출이 없는 순수 로컬 DB 쓰기**이므로 TX 안에 있어도 커넥션을 오래 잡지 않는다.
**어느 트랜잭션(Phase A / Phase B)에 넣을지 명시하고 근거를 적어라.**

**3) 퍼블리셔** — 별도 `@Scheduled` 폴러

```
PENDING 을 id 오름차순으로 N건 조회 (기본 100, 설정값)
  → KafkaTemplate.send(topic, partitionKey, payload)
  → 성공 콜백에서 status=SENT, sent_at 기록
  → 실패면 retry_count++, last_error 기록, PENDING 유지
```

- 폴링 주기 기본 **500ms** (설정값). 알림은 초 단위 지연이 허용된다.
- **중복 발행은 허용한다** (at-least-once). 유실이 중복보다 나쁘다.
  중복은 컨슈머가 `event_id` 로 막는다.
- `retry_count` 가 상한(기본 10)을 넘으면 `FAILED` 로 내리고 **경고 로그 + 지표**.
  조용히 사라지면 안 된다.
- **정리 배치**: `SENT` 이고 `sent_at` 이 N일(기본 7) 지난 행 삭제.
  안 지우면 테이블이 무한히 커져 폴러 쿼리가 느려진다. **이것도 코드에 넣어라.**

**4) 다중 인스턴스 대비**
지금은 qr-service 1대라 문제없지만, 설계 문서에 **"인스턴스가 늘면 폴러가
같은 행을 중복 발행한다. `SELECT ... FOR UPDATE SKIP LOCKED` 또는 리더 선출이 필요하다"**
를 명시해라. **지금 구현하지는 마라** — 측정 변수를 늘리지 않는다.

---

## 2. 요청 B — 토픽 계약

### 토픽

```
keeping.payment.notification.v1
```

- 파티션 **3**, replication factor **1** (브로커 1대)
- **⚠️ 이름에 `_` 를 절대 섞지 마라.** Kafka 는 지표명에서 `.` 과 `_` 를 같은 문자로 취급해
  다른 토픽이 같은 지표로 뭉개진다. **`.` 만 쓴다.**
  (근거: `deploy/kafka/kafkaTroubleShooting.md` §8)
- **auto-create 가 꺼져 있다.** 인프라가 명시적으로 만든다.
  **네가 토픽 이름을 바꾸면 인프라에게 알려라. 안 그러면 컨슈머가 조용히 아무것도 못 받는다.**

### 메시지 키 = `customerId`

같은 고객의 알림이 **순서대로** 처리되도록 파티션을 고정한다.
"결제 완료" 가 "결제 요청" 보다 먼저 도착하면 안 된다.

### 페이로드 (JSON)

```json
{
  "eventId": "9f1c...",
  "eventType": "PAYMENT_APPROVED",
  "occurredAt": "2026-08-24T11:36:24.123+09:00",
  "intentId": 12345,
  "customerId": 678,
  "storeId": 90,
  "amount": 15000
}
```

**결정 사항 — 문구를 만들지 마라.**
지금은 리스너가 `"%s에서 %,d원 결제가 완료되었습니다"` 처럼 **문구를 완성해서** 보낸다.
Kafka 로 바꾸면 **컨슈머(monolith)가 문구를 만든다.**

이유 2가지:
1. **매장명 조회(`storeClient.getStore`)가 HTTP 호출이다.** monolith 안에서는 로컬이다.
   페이로드에 `storeId` 만 넣고 컨슈머가 조회하면 **HTTP 왕복 1회가 사라진다.**
2. 문구 변경이 payment 재배포를 요구하지 않게 된다.

→ **이벤트에는 사실(fact)만 담고, 표현(presentation)은 컨슈머가 만든다.**

### 스키마 진화

`v1` 을 이름에 박았다. **필드 추가는 허용, 삭제·의미변경은 `v2` 토픽으로.**
컨슈머는 **모르는 필드를 무시**하도록 역직렬화를 설정해라
(`FAIL_ON_UNKNOWN_PROPERTIES=false`).

---

## 3. 요청 C — 컨슈머 (monolith 측)

### 위치

**monolith 안에 둔다.** §0 에서 설명한 대로 이게 성능 가설의 핵심이다.

```
[현재]  qr-service ──HTTP×3──> monolith
[변경]  qr-service ──Kafka──> monolith (내부에서 로컬 호출)
```

### 동작

```
consume(record)
  ├─ event_id 로 중복 확인 → 이미 처리됐으면 skip (멱등)
  ├─ storeId 로 매장명·점주ID 조회        ← 로컬 호출
  ├─ eventType 에 따라 문구 생성
  ├─ 기존 알림 저장/발송 로직 호출        ← 로컬 호출
  └─ 처리 기록 저장 (event_id)
```

**기존 `/internal/notifications/send` 의 서비스 로직을 재사용해라.**
컨트롤러가 아니라 그 아래 서비스를 부른다. 로직을 복사하지 마라.

### 멱등성 — at-least-once 를 전제로 설계해라

퍼블리셔가 중복 발행할 수 있고, 컨슈머 리밸런스로도 재처리가 생긴다.
`processed_event` 테이블(`event_id` UNIQUE) 또는 알림 테이블에 `event_id` UNIQUE 로
**중복 삽입 시 무시**한다. **"보통은 한 번만 오겠지"로 두지 마라.**

### 컨슈머 그룹 / 오프셋

- `group.id`: `keeping-notification-consumer`
- **수동 커밋 (`AckMode.MANUAL_IMMEDIATE`)**, 처리 성공 후 ack.
  자동 커밋이면 처리 전에 오프셋이 넘어가 **유실**이 생긴다.
- `auto.offset.reset`: `earliest`

### 실패 처리

- 재시도 후에도 실패하면 **DLT**(`keeping.payment.notification.v1.dlt`) 로 보낸다.
  실패 메시지가 파티션을 막으면 그 고객의 이후 알림이 전부 멈춘다.
- DLT 로 간 건수를 **지표로** 노출해라.

---

## 4. 요청 D — 플래그와 지표 (인프라 요구사항)

### 플래그 — A/B 측정이 가능해야 한다

**기본값은 전부 기존 동작(HTTP)이어야 한다.** §9 결함 12 를 반복하지 마라.

qr-service:

```
PAYMENT_NOTIFICATION_TRANSPORT=http     # http | kafka   (기본 http)
PAYMENT_OUTBOX_ENABLED=false            # 기본 false
PAYMENT_OUTBOX_POLL_INTERVAL_MS=500
PAYMENT_OUTBOX_BATCH_SIZE=100
PAYMENT_OUTBOX_MAX_RETRY=10
PAYMENT_OUTBOX_RETENTION_DAYS=7
KAFKA_BOOTSTRAP_SERVERS=172.31.32.33:9092
```

monolith:

```
NOTIFICATION_KAFKA_CONSUMER_ENABLED=false   # 기본 false
KAFKA_BOOTSTRAP_SERVERS=172.31.32.33:9092
```

⚠️ **`application.yml` 의 코드 기본값과 compose 기본값을 반드시 일치시켜라.**
§9 결함 12: 코드 기본값이 `true` 로 바뀌었는데 compose 에 키가 없어서
"플래그 off" 러닝이 사실은 켜진 상태로 돌 뻔했다.

⚠️ **`KAFKA_BOOTSTRAP_SERVERS` 가 비어 있어도 앱이 기동돼야 한다.**
Kafka 가 없는 환경(로컬, 다른 브랜치)에서 부팅이 깨지면 안 된다.
컨슈머·프로듀서 빈은 **플래그가 켜졌을 때만** 생성해라 (`@ConditionalOnProperty`).

### 지표 — 없으면 측정이 안 된다

이 프로젝트의 반복된 교훈이다(result.md §3-9). **지표부터 만들어라.**

| 지표 | 타입 | 왜 필요한가 |
|---|---|---|
| `payment_outbox_pending` | Gauge | 폴러가 밀리는지. **가장 중요** |
| `payment_outbox_published_total{result}` | Counter | 발행 성공/실패 |
| `payment_outbox_failed_total` | Counter | `FAILED` 로 내려간 건수 |
| `notification_consumed_total{eventType,result}` | Counter | 컨슈머 처리량 |
| `notification_duplicate_skipped_total` | Counter | 멱등 방어가 실제로 동작하는지 |
| `notification_dlt_total` | Counter | DLT 유입 |
| `notification_lag_seconds` | Timer/Histogram | **`occurredAt` → 컨슈머 처리 시각.** 사용자가 체감하는 알림 지연 |

**⚠️ 라벨 카디널리티 주의.** `customerId`·`intentId`·`storeId` 를 라벨로 쓰지 마라.
Prometheus 가 터진다. (이미 §5 에 지적된 문제다.)

컨슈머 랙은 `kafka-exporter`(`kafka_consumergroup_lag`)가 이미 준다. 따로 만들지 마라.

---

## 5. 인프라가 이미 준비한 것

| | |
|---|---|
| 브로커 | `keeping-kafka` **172.31.32.33:9092** (KRaft 단일, `apache/kafka:3.9.0`) |
| 보안그룹 | 9092 ← main-sg / payment-sg, 9308 ← loadgen-sg, 8090 ← 관리자 IP |
| 도달 확인 | main·payment 양쪽에서 9092 접속 확인 완료 |
| 관측 | `kafka-exporter` → Prometheus target **up** |
| 토픽 | **auto-create 꺼짐.** 이름 확정하면 인프라가 만든다 |
| kafka-ui | `http://<kafka-public-ip>:8090` (토픽·메시지 눈으로 확인용) |

### ⚠️ 문서에 반드시 남길 제약

**`replication.factor = 1`** — 브로커가 1대라 복제본이 없다.
**브로커나 디스크가 죽으면 미소비 메시지는 복구 경로 없이 유실된다.**
포트폴리오 범위에서 수용한 제약이지 운영에서 괜찮다는 뜻이 아니다.

단, **Outbox 가 있으면 이 리스크가 줄어든다** — 아직 `SENT` 로 안 바뀐 행은 남아 있고,
`SENT` 로 바뀐 뒤 브로커가 죽는 구간만 위험하다. 이 점을 설계 문서에 적어라.

---

## 6. 측정 계획 (인프라가 수행) — 참고

| 라벨 | 조건 |
|---|---|
| F6 | 현재 최고 기록. **7.03 건/초** (배경 500), **33.57 건/초** (무부하 60VU) |
| **F7** | F6 + `TRANSPORT=kafka` + `OUTBOX_ENABLED=true` + 컨슈머 on |

**가설**: qr→monolith HTTP 3회가 사라지므로 monolith 부하가 줄고 처리량이 오른다.
**반증 가능성**: Outbox insert 가 결제 트랜잭션에 붙고, 폴러가 payment DB 를 계속 때린다.
§7 의 F1(비동기 알림 단독 −10%)처럼 **역효과가 날 수 있다.** 재보기 전에는 모른다.

**너는 성능을 주장하지 마라.** 설계 근거만 적고 판정은 측정에 맡겨라.

---

## 7. 산출물

1. `docs/v3/오케스트레이션3.md` — 코드AI 프롬프트 분할 계획
2. `docs/v3/prompts/50~ ` — 각 작업 프롬프트 (절대 제약 매번 명시)
3. `docs/v3/설계_알림_Kafka전환.md` — 설계 결정과 **수용한 리스크**
4. 인프라에게 넘길 것: **확정된 토픽 이름 · 파티션 수 · 최종 환경변수 목록**

### 스키마 변경 주의

아웃박스 테이블과 `processed_event` 테이블이 새로 생긴다.
현재 `SPRING_JPA_HIBERNATE_DDL_AUTO=validate` 다 (통제변인).
**DDL 을 어떻게 적용할지 명시해라** — 인프라가 수동 실행할 SQL 파일을
`deploy/seed/` 에 두는 쪽을 권한다. `ddl-auto` 를 건드리면 측정 조건이 바뀐다.
