---
title: 인프라 요청 — 확정 토픽 · 파티션 · 환경변수 · DDL
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 인프라 요청 — 확정 토픽 · 파티션 · 환경변수 · DDL

작성: 코드기획AI · 2026-08-24
근거: [`오케스트레이션3.md`](./오케스트레이션3.md) §4 · [`설계_알림_Kafka전환.md`](./설계_알림_Kafka전환.md)

> **코드 작업(#50~#56)이 끝나기 전에 이 문서만으로 토픽 생성과 DDL 준비를 시작할 수 있다.**
> 코드 완료 후 최종본은 `docs/v3/worklog/인프라_인계3.md` 로 온다.
> **이 문서와 어긋나면 그쪽이 최신이다 — 다만 어긋난 것 자체가 결함이니 코드팀에 알려라.**

---

## 1. 🔴 토픽 — 지금 만들어도 된다

| 토픽 | 파티션 | replication |
|---|---|---|
| `keeping.payment.notification.v1` | **3** | 1 |
| `keeping.payment.notification.v1.dlt` | **3** | 1 |

```bash
docker exec keeping-kafka /opt/kafka/bin/kafka-topics.sh --create \
  --bootstrap-server localhost:9092 --partitions 3 --replication-factor 1 \
  --topic keeping.payment.notification.v1

docker exec keeping-kafka /opt/kafka/bin/kafka-topics.sh --create \
  --bootstrap-server localhost:9092 --partitions 3 --replication-factor 1 \
  --topic keeping.payment.notification.v1.dlt
```

### 왜 이 이름인가

- **`.` 만 쓰고 `_` 를 섞지 않았다.** Kafka 는 지표명에서 둘을 같은 문자로 취급해
  다른 토픽이 같은 지표로 뭉개진다 (`kafkaTroubleShooting.md` §8)
- `v1` 을 박았다 — **필드 추가는 허용, 삭제·의미변경은 `v2` 토픽으로**
- `auto-create` 가 꺼져 있으므로 **오타가 나면 조용히 아무것도 안 온다.** 위 명령을 복사해 써라

### 🔴 DLT 도 파티션이 **3이어야 한다**

Spring 의 `DeadLetterPublishingRecoverer` 는 기본적으로 **원본과 같은 파티션 번호**로 보낸다.
**DLT 파티션이 원본보다 적으면 DLT 발행 자체가 실패**하고,
그러면 처리 불가 메시지가 파티션을 막아 **그 고객의 이후 알림이 전부 멈춘다.**

### 확인

```bash
docker exec keeping-kafka /opt/kafka/bin/kafka-topics.sh --describe \
  --bootstrap-server localhost:9092 --topic keeping.payment.notification.v1
# PartitionCount: 3  ReplicationFactor: 1
```

---

## 2. 🔴 DDL — 애플리케이션 배포 **전에** 적용

**DB 가 둘이다. 바꿔 넣으면 부팅이 깨진다.**

| 파일 | DB | 테이블 |
|---|---|---|
| `deploy/seed/V2026_08_24__payment_outbox.sql` | **`payment_service`** (qr-service) | `payment_outbox` |
| `deploy/seed/V2026_08_24__processed_event.sql` | **`keeping`** (monolith) | `processed_event` |

> ⚠️ **파일은 코드 작업(#50·#53)이 만든다.** 지금은 없다.
> 이 절은 **"무엇이 올 예정인지"** 를 미리 알리는 것이다.

**규칙**
- 🔴 **운영은 `SPRING_JPA_HIBERNATE_DDL_AUTO=validate` 다. 테이블이 없으면 부팅 자체가 실패한다**
- 🔴 **`ddl-auto` 를 바꿔서 우회하지 마라.** 그건 통제변인이고, 건드리면 **F7 이 F6 과 비교 불가**가 된다
- 롤백 파일(`*_rollback.sql`)도 함께 온다

### 테이블 개요 (상세는 파일이 온 뒤)

**`payment_outbox`** — 아웃박스. 결제 트랜잭션 안에서 이벤트를 기록하고 폴러가 나중에 발행한다.
인덱스 `(status, id)`(폴링) · `(status, sent_at)`(정리) · `event_id` UNIQUE.
**`SENT` 는 7일 뒤 정리 배치가 지운다. `FAILED` 는 안 지운다** — 조사 대상이다.

**`processed_event`** — 컨슈머 멱등성. `event_id` PK.
정리 배치는 **이번에 안 만든다** (행이 작다). 장기 운영 시 필요하다.

---

## 3. 최종 환경변수 — 전체 목록

### qr-service (payment)

| 키 | 기본값 | 의미 |
|---|---|---|
| `PAYMENT_NOTIFICATION_TRANSPORT` | **`http`** | `http` \| `kafka` |
| `PAYMENT_OUTBOX_ENABLED` | **`false`** | 아웃박스 폴러 on/off |
| `PAYMENT_OUTBOX_POLL_INTERVAL_MS` | `500` | 폴링 주기 |
| `PAYMENT_OUTBOX_BATCH_SIZE` | `100` | 한 사이클 발행 건수 |
| `PAYMENT_OUTBOX_MAX_RETRY` | `10` | 초과 시 `FAILED` |
| `PAYMENT_OUTBOX_RETENTION_DAYS` | `7` | `SENT` 보관 기간 |
| `KAFKA_BOOTSTRAP_SERVERS` | **(빈 문자열)** | `172.31.32.33:9092` |

### monolith (main)

| 키 | 기본값 | 의미 |
|---|---|---|
| `NOTIFICATION_KAFKA_CONSUMER_ENABLED` | **`false`** | 컨슈머 on/off |
| `KAFKA_BOOTSTRAP_SERVERS` | **(빈 문자열)** | `172.31.32.33:9092` |

### F7 을 켜려면 이 넷

```bash
PAYMENT_NOTIFICATION_TRANSPORT=kafka
PAYMENT_OUTBOX_ENABLED=true
NOTIFICATION_KAFKA_CONSUMER_ENABLED=true
KAFKA_BOOTSTRAP_SERVERS=172.31.32.33:9092
```

### ⚠️ 주의 3가지

**① `SPRING_KAFKA_BOOTSTRAP_SERVERS` 를 쓰지 마라.**
Spring 완화 바인딩상 그 이름도 `spring.kafka.bootstrap-servers` 를 덮는다.
**두 이름이 공존하면 어느 쪽이 이겼는지 아무도 모른다.** `KAFKA_BOOTSTRAP_SERVERS` 하나로.

**② 🔴 `transport=kafka` + `outbox.enabled=false` 는 기동이 거부된다.**
`IllegalStateException` 으로 **일부러** 부팅을 막는다. 버그가 아니다.
그 조합은 **아웃박스에 행만 쌓이고 아무도 발행하지 않는** 상태 —
결제는 되고 알림은 영원히 안 가는데 **실패 로그조차 안 남는다**(실패가 아니라 "아직 PENDING" 이니까).
§9 결함 12 를 반복하지 않기 위한 방어다.

**③ `transport=kafka` 면 `PAYMENT_NOTIFICATION_ASYNC` 는 무시된다.**
알림이 HTTP 로 안 나가니 의미가 없다. `async=false` 로 재도 아무 변화가 없다.

---

## 4. 배포 순서

```
1. DDL 2개 적용 (각각 맞는 DB 에)
2. 토픽 2개 생성 (파티션 3)
3. monolith 배포   ← 컨슈머. 먼저 떠 있어야 한다
4. qr-service 배포 ← 프로듀서
5. 플래그 켜기
```

**컨슈머를 먼저 올리는 이유**: `auto.offset.reset=earliest` 라 놓친 메시지도 나중에 읽지만,
**컨슈머 없이 발행하면 `notification_lag_seconds` 가 처음부터 거대하게 찍혀 지표가 오염된다.**

> 🔴 **§8-7 결함 10 재발 방지 — 배포 명령을 `&&` 로 묶어라.**
> 지난번 `gradlew` 가 컴파일 에러로 실패했는데 줄바꿈으로 나열해서
> `docker build`(캐시 이미지) → `up` 이 그대로 이어졌고,
> **세션 토큰 코드가 없는 옛 이미지에 플래그만 붙어 기동했다.**
> 그 상태로 측정했으면 전부 실패했을 것이고 원인을 코드에서 찾았을 것이다.

---

## 5. 관측 — 새로 생기는 것

### 로그

| 키워드 | 서비스 | 의미 |
|---|---|---|
| `[OUTBOX] recorded` | qr | 결제 TX 안에서 이벤트 기록됨 |
| `[OUTBOX] published` | qr | 발행 성공 |
| `[OUTBOX] retry` | qr | 발행 실패, 재시도 예정 |
| 🔴 `[OUTBOX] FAILED` | qr | **상한 초과. 알림이 영구 유실됐다** (ERROR) |
| `[OUTBOX] cleanup` | qr | 정리 배치 |
| `[NOTI_CONSUME]` | monolith | 소비 결과 (정상/DUPLICATE/DLT) |

### 지표

| 지표 | 이렇게 읽어라 |
|---|---|
| `payment_outbox_pending` | 🔴 **계속 오르면 폴러가 밀리는 것.** 가장 중요 |
| `payment_outbox_published_total{result}` | 발행 성공/실패 |
| `payment_outbox_failed_total` | 🔴 **0이 아니면 알림이 영구 유실됐다.** 조사 대상 |
| `notification_consumed_total{eventType,result}` | 컨슈머 처리량 |
| `notification_duplicate_skipped_total` | **0이 아닌 게 정상이다** (at-least-once). 멱등 방어가 동작 중이라는 뜻 |
| `notification_dlt_total` | 0이 아니면 처리 불가 메시지가 있다 |
| `notification_lag_seconds` | `occurredAt` → 처리 시각. **사용자 체감 알림 지연** |
| `kafka_consumergroup_lag` | `kafka-exporter` 가 이미 준다. **따로 안 만들었다** |

**컨슈머 그룹**: `keeping-notification-consumer`

---

## 6. F7 측정 — 참고

| | |
|---|---|
| 비교 대상 | **F6 — 배경 500 하 7.03 건/초 · 무부하 60VU 33.57 건/초 (approve p95 212 ms)** |
| **F7** | F6 + `TRANSPORT=kafka` + `OUTBOX_ENABLED=true` + 컨슈머 on |
| 가설 | qr→monolith **HTTP 3회 + 매장조회 쿼리 2회**가 사라져 monolith 부하가 준다 |

### 🔴 반증 가능성 — 미리 적어둔다

| | |
|---|---|
| 아웃박스 insert 가 **결제 트랜잭션(TX-B)에 붙는다** | TX-B 가 길어진다 |
| 폴러가 **payment DB 를 500ms 마다 때린다** | 결제와 커넥션을 경쟁한다 |
| 컨슈머가 **monolith DB 에 쓴다** | HTTP 는 없어졌지만 DB 쓰기는 남는다 |

**§7 의 F1(알림 비동기화 단독)이 실제로 −10% 였다.**
"부하를 옮겼을 뿐 총량은 그대로"인 개선이 이 프로젝트에서 **이미 두 번** 나왔다
(F1, §7-4 ③ intent 토큰).

**미달이면 `PAYMENT_NOTIFICATION_TRANSPORT=http` 로 되돌린다. F6 은 그대로 남는다.**
코드팀은 성능을 주장하지 않는다. **판정은 네 측정이 한다.**

### 그리고 이건 측정과 무관하게 남는다

```
[현재]  결제 성공 → 알림 HTTP 실패 → log.warn → 끝.        재시도 경로 없음
[변경]  결제 성공 → 아웃박스 기록(같은 TX) → 폴러 재시도 → 상한 초과 시 FAILED + 지표
```

**"결제는 됐는데 알림이 안 갔다"를 구조적으로 막았다.** 그게 이 작업의 본론이다.

---

## 7. 🔴 수용한 리스크 — 문서에 남길 것

| # | 리스크 |
|---|---|
| 1 | **`replication.factor=1`.** 브로커·디스크가 죽으면 **미소비 메시지 유실.** 포트폴리오 범위의 제약이지 **운영에서 괜찮다는 뜻이 아니다** |
| 2 | **Outbox 가 지켜주는 범위는 "produce 하기 전"까지.** `SENT` 로 바뀐 뒤 브로커가 잃는 것은 못 막는다. 그 구간을 막으려면 replication ≥ 2 가 필요하고 그건 브로커를 늘리는 일이다 |
| 3 | **컨슈머는 "기록 → 발송" 순서.** 기록 후 발송 전 장애 시 그 알림은 유실된다 (중복보다 유실을 택한 판단 — 결제 완료 알림이 두 번 오면 결제가 두 번 된 것으로 오해한다) |
| 4 | **중복 발행 허용** (at-least-once). 컨슈머가 `event_id` 로 막는다 |
| 5 | **폴러 단일 인스턴스 전제.** qr 을 늘리면 같은 행을 중복 발행한다 (`SKIP LOCKED`/리더 선출 미구현 — 측정 변수를 늘리지 않기 위해) |
| 6 | **점주 알림 순서 미보장.** 파티션 키가 `customerId` 라 한 점주가 여러 고객 결제를 받으면 그 사이 순서는 임의다 |
| 7 | **알림 지연이 초 단위로 는다.** 폴링 500ms + 컨슈머 처리. `notification_lag_seconds` 로 실측한 뒤 다시 본다 |
