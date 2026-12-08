---
title: 세트 #53 — 알림 Kafka 컨슈머 · monolith
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# 세트 #53 — 알림 Kafka 컨슈머 · monolith

**소유**: monolith · **선행**: 없음 (계약 §2 만 있으면 된다) · **난이도**: 🔴 **높음**

---

## ⛔ 0. 절대 제약

| 금지 | |
|---|---|
| **빌드 실행** | `gradlew`·`docker build`·`docker compose` 를 **네가** 부르지 마라 |
| **테스트 실행** | 단위·통합 **돌리지 마라.** Testcontainers 가 Docker 를 깨운다 |
| **서버 접근** | EC2·k6·Prometheus·DB·**Kafka CLI** 금지 |
| **측정** | 성능 검증 시도 금지. **판정은 인프라의 F7 이 한다** |
| **`git` 쓰기** | 커밋·브랜치·푸시 금지 |

**🔓 의존성은 `spring-kafka` **하나만** 허용.** 버전을 쓰지 마라 (Boot 3.5.5 BOM 관리).

**사람에게 질문하고 기다리지 마라.** 판단이 갈리면 안전한 쪽으로 쓰고 워크로그에 남긴다.
`.java` 편집 시 훅이 자동으로 `compileJava` 를 돈다 — **실패가 뜨면 즉시 고쳐라.**
권한이 필요해 못 한 일은 `docs/v3/worklog/56_실행검증3_대기.md` 에 적어라.

---

## 1. 왜 컨슈머가 monolith 에 있나 — **재검토하지 마라. 확정이다**

알림 도메인(`Notification`·`FcmToken`·`EmitterRepository`·`NotificationService`·FCM 자격증명)이
**전부 monolith 에 있다.** qr-service 에는 ACL 클라이언트만 있다.
**SSE emitter 는 monolith 프로세스 메모리에 있어서 다른 프로세스에서 push 자체가 불가능하다.**

그리고 이게 성능 가설의 핵심이다:

```
[현재]  qr ──HTTP×3──> monolith     (+ 매장 조회 쿼리 2회)
[변경]  qr ──Kafka──> monolith      (내부 로컬 호출, 매장 조회 1쿼리)
```

설계 배경: [`docs/v3/설계_알림_Kafka전환.md`](../설계_알림_Kafka전환.md). **먼저 읽어라.**

---

## 2. 계약 (오케스트레이션3 §4 발췌)

### V3-1. 토픽 — 🔴 이 이름 그대로. **바꾸면 조용히 아무것도 안 온다**

```
keeping.payment.notification.v1          파티션 3
keeping.payment.notification.v1.dlt      파티션 3   ← 반드시 3
```

- **`auto-create` 가 꺼져 있다.** 인프라가 만든다. **이름을 바꾸면 반드시 알려라**
- **`_` 를 섞지 마라** — Kafka 가 지표명에서 `.` 과 `_` 를 같은 문자로 취급한다
- **DLT 도 파티션 3**: `DeadLetterPublishingRecoverer` 는 기본적으로 **원본과 같은 파티션 번호**로
  보낸다. DLT 가 더 적으면 **DLT 발행 자체가 실패**한다

### V3-2. 페이로드 — 발행(#51)과 여기서 만난다

```json
{
  "eventId": "9f1c...", "eventType": "PAYMENT_APPROVED",
  "occurredAt": "2026-08-24T11:36:24.123+09:00",
  "intentId": 12345, "customerId": 678, "storeId": 90, "amount": 15000
}
```

- `eventType`: `PAYMENT_APPROVED` | `PAYMENT_REQUESTED`
- **메시지 키 = `customerId`** (문자열)
- 🔴 **`FAIL_ON_UNKNOWN_PROPERTIES=false`** — 필드 추가가 컨슈머를 깨면 안 된다
- 🔴 **DTO 에 파생 게터 금지.** v2 에서 `QrToken.isExpired()` 가 500 을 냈다
- `occurredAt` 은 `OffsetDateTime`. **`JavaTimeModule` 이 등록된 매퍼**를 써라

### V3-3. 설정 키

```yaml
notification:
  kafka:
    consumer:
      enabled: false           # 기본 false
spring:
  kafka:
    bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:}
```

새 `@ConfigurationProperties` **`NotificationKafkaProperties`** 를 만든다.
등록 방식은 저장소의 기존 관례를 `grep` 해서 확인하고 같은 방식으로.

> ⚠️ **`@SpringBootTest` + `@EnableConfigurationProperties` 이중 등록 금지.**
> v2 에서 `WalletLedgerPropertiesTest` 가 `NoUniqueBeanDefinitionException` 으로 4개 깨졌다.

### V3-4. 🔴 `KAFKA_BOOTSTRAP_SERVERS` 가 비어도 앱이 떠야 한다

로컬·다른 브랜치에는 Kafka 가 없다. **부팅이 깨지면 안 된다.**
**`@KafkaListener` 를 담는 빈과 컨테이너 팩토리를 `@ConditionalOnProperty` 로 감싸라.**
플래그가 꺼져 있으면 **빈 자체가 생성되지 않는다.** 무조건 등록되면 브로커를 찾다가 로그를 도배한다.

### V3-7. 지표 — 라벨 카디널리티 주의

| 지표 | 타입 |
|---|---|
| `notification_consumed_total{eventType,result}` | Counter |
| `notification_duplicate_skipped_total` | Counter |
| `notification_dlt_total` | Counter |
| `notification_lag_seconds` | Timer — `occurredAt` → 처리 시각 |

🔴 **`customerId`·`intentId`·`storeId` 를 라벨로 쓰지 마라.** Prometheus 가 터진다.
라벨은 **`eventType`·`result` 처럼 값이 유한한 것만.**
컨슈머 랙은 `kafka-exporter` 가 이미 준다 — **따로 만들지 마라.**

### V3-8. 유실을 만들지 마라

| | |
|---|---|
| `group.id` | `keeping-notification-consumer` |
| **오프셋 커밋** | 🔴 **`AckMode.MANUAL_IMMEDIATE`. 처리 성공 후 ack** |
| `auto.offset.reset` | `earliest` |

### V3-9. 커밋 규칙

호출부와 피호출부가 **같은 커밋**에 (§8-7 결함 11).
**워크로그에 "신규 파일 전체 목록"을 반드시 남겨라.**

---

## 3. 내가 코드를 읽고 확인한 것 — 그대로 써라

### 3-1. ✅ 재사용할 서비스가 이미 있다

```java
NotificationService.sendToCustomer(Long customerId, NotificationType type, String content)
NotificationService.sendToOwner(Long ownerId, NotificationType type, String content)
```

둘 다 `@Transactional(propagation = REQUIRES_NEW)`.
**`InternalNotificationController` 가 부르는 바로 그 서비스다.**

🔴 **컨트롤러를 부르지 마라. 로직을 복사하지도 마라. 이 서비스를 직접 주입해서 불러라.**

`NotificationType` 에 **`PAYMENT_APPROVED` · `PAYMENT_REQUEST` 가 이미 있다.**
(주의: `PAYMENT_REQUEST` 다. `PAYMENT_REQUESTED` 가 아니다 — **이벤트 타입 이름과 다르다**)
**enum 을 건드리지 마라.**

### 3-2. 🔴 매장 조회 — 프로젝션 **1쿼리**로

`Store.owner` 는 `@ManyToOne(fetch = FetchType.LAZY)` 다.
지금 HTTP 경로(`InternalStoreController.getStore`)는 `findById` 로 엔티티를 로드한 뒤
`StoreResponse.from(store)` 가 `store.getOwner().getOwnerId()` 를 건드려 **쿼리가 2번** 나간다.

**컨슈머에서 그러면 트랜잭션 밖에서 `LazyInitializationException` 이 나거나 OSIV 에 기대게 된다.**

→ `StoreRepository` 에 **프로젝션 쿼리를 추가**해라:

```java
@Query("""
  select new <패키지>.StoreNotificationView(s.storeName, s.owner.ownerId)
  from Store s
  where s.storeId = :storeId
""")
Optional<StoreNotificationView> findNotificationView(@Param("storeId") Long storeId);
```

- **`s.owner.ownerId` 는 조인 없이 FK 컬럼에서 읽힌다.** 엔티티를 로드하지 않는다
- **`StorePublicDto` 를 재사용하지 마라 — 거기엔 `ownerId` 가 없다**
- `StoreResponse` 도 재사용하지 마라 — 그건 HTTP 용이다
- 새 뷰 타입은 `record` 또는 순수 DTO. **파생 게터 금지**

**매장이 없으면**: 지금 리스너는 `"매장"` 으로 폴백한다. **같은 동작을 유지해라.**
점주ID 가 없으면 **점주 알림만 건너뛰고 고객 알림은 보낸다** (현재 코드와 동일).

### 3-3. 문구 생성 — 지금 문구를 **그대로** 옮겨라

현재 `PaymentNotificationListener` (qr-service) 가 만드는 문구:

| 대상 | 문구 |
|---|---|
| `PAYMENT_REQUESTED` → 고객 | `"%s에서 %,d원 결제 요청이 도착했습니다."` (매장명, 금액) |
| `PAYMENT_APPROVED` → 점주 | `"%,d원 결제가 완료되었습니다."` (금액) |
| `PAYMENT_APPROVED` → 고객 | `"%s에서 %,d원 결제가 완료되었습니다."` (매장명, 금액) |

🔴 **문구를 개선하지 마라.** 지금은 **경로만 바꾸는 작업**이다.
문구가 바뀌면 F7 에서 "알림이 이상하다"가 나왔을 때 원인이 두 개가 된다.
**개선 아이디어가 있으면 워크로그에 적고 코드는 그대로 둬라.**

---

## 4. 할 일

### 4-1. `processed_event` — 멱등성

**DDL 은 `deploy/seed/` 에 파일로.** 🔴 **`ddl-auto` 를 건드리지 마라** (`validate` 는 통제변인이다).

`deploy/seed/V2026_08_24__processed_event.sql`

```sql
-- keeping DB (monolith 소유)
CREATE TABLE IF NOT EXISTS processed_event (
  event_id     CHAR(36)    NOT NULL,
  event_type   VARCHAR(50) NOT NULL,
  processed_at DATETIME(3) NOT NULL,
  PRIMARY KEY (event_id),
  KEY idx_processed_at (processed_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
```

롤백 파일도 함께.

> **왜 알림 테이블에 `event_id UNIQUE` 를 붙이지 않나**
> **이벤트 1건이 알림 2건(점주+고객)을 만든다.** `event_id` 가 유니크일 수 없다.
> 별도 테이블이 맞다. **이 근거를 주석에 남겨라.**

`idx_processed_at` 은 나중에 정리 배치를 붙일 때 쓴다. **정리 배치는 이번에 만들지 마라** —
행이 작고(48바이트), F7 측정 기간에는 문제되지 않는다. **워크로그에 "언젠가 필요하다"고 적어라.**

### 4-2. 중복 판정 — 🔴 "조회 후 삽입"으로 하지 마라

```java
if (repo.existsById(eventId)) return;   // ← 이러면 동시 소비 시 둘 다 통과한다
repo.save(...);
```

**리밸런스 직후에는 같은 메시지가 동시에 두 번 처리될 수 있다.**

→ **삽입을 먼저 시도하고 유니크 제약 위반을 잡아라.**

```java
try {
    processedEventRepository.saveAndFlush(new ProcessedEvent(eventId, eventType, now));
} catch (DataIntegrityViolationException e) {
    duplicateSkipped.increment();
    ack.acknowledge();          // 중복도 정상 처리다. ack 해야 오프셋이 넘어간다
    return;
}
```

- **`saveAndFlush`** 여야 한다. `save` 만 하면 flush 가 커밋 시점으로 밀려 catch 가 안 잡힌다
- 🔴 **중복일 때도 `ack` 해라.** 안 하면 그 메시지가 영원히 재전달된다

### 4-3. 순서 — 기록이 먼저인가 발송이 먼저인가

| 순서 | 위험 |
|---|---|
| 발송 → 기록 | 발송 후 기록 전에 죽으면 **알림이 두 번 간다** |
| **기록 → 발송** | 기록 후 발송 전에 죽으면 **알림이 안 간다** |

**"기록 → 발송"을 택한다.** 근거: 알림 중복은 사용자에게 **혼란**이지만,
같은 결제 알림이 두 번 오는 것과 안 오는 것 중 **이 도메인에서는 중복이 더 나쁘다**
— 결제 완료 알림이 두 번 오면 결제가 두 번 된 것으로 오해한다.

🔴 **단, 이 선택을 숨기지 마라.** 워크로그와 인계 문서에
**"기록 후 발송 전 장애 시 그 알림은 유실된다. 아웃박스가 지켜주는 것은 payment 측까지다"** 를 적어라.

**두 작업을 같은 트랜잭션에 넣지 마라.** `NotificationService` 는 `REQUIRES_NEW` 이고
SSE/FCM 발송은 DB 가 아니다. 트랜잭션으로 묶어도 롤백되지 않는다.

### 4-4. 리스너

```java
@KafkaListener(
    topics = "keeping.payment.notification.v1",
    groupId = "keeping-notification-consumer",
    containerFactory = "notificationKafkaListenerContainerFactory")
public void consume(ConsumerRecord<String, String> record, Acknowledgment ack) { ... }
```

| | |
|---|---|
| **역직렬화** | `String` 으로 받아 **네가 매퍼로 파싱해라.** `JsonDeserializer` 의 타입 헤더 협상은 서비스가 다르면 잘 깨진다 |
| **파싱 실패** | 🔴 **재시도하지 마라.** 다음번에도 똑같이 실패한다 → **바로 DLT + ack**. 안 그러면 그 파티션이 영원히 막힌다 |
| **처리 실패**(DB·발송) | 재시도 대상. 상한 후 DLT |
| **ack** | 성공·중복·DLT-보냄 **전부 ack**. ack 안 하는 경우는 "재시도해야 할 때"뿐이다 |

컨테이너 팩토리:
- `AckMode.MANUAL_IMMEDIATE`
- `DefaultErrorHandler` + `DeadLetterPublishingRecoverer` (DLT 토픽 `...v1.dlt`)
- 재시도 백오프는 **짧게** (예: `FixedBackOff(1000L, 2)`). 길면 파티션이 막힌다
- **동시성(`concurrency`)은 파티션 수(3) 이하로.** 넘겨도 놀기만 한다

### 4-5. 지표

`LedgerMetrics` 를 **먼저 읽고 그 패턴을 따라라.** 이 저장소의 선례다.

🔴 **Gauge 를 만든다면 `AtomicLong` 을 필드로 강하게 참조해라.**
Micrometer 는 약한 참조를 쓴다 — 지역 변수로 만들면 **GC 후 Grafana 에 `NaN`** 이 뜬다.
(이번 세트는 Counter/Timer 위주라 해당 없을 수 있다. 그래도 규칙은 규칙이다.)

`notification_lag_seconds` = `now - occurredAt`. **`OffsetDateTime` 기준으로 계산해라.**
음수가 나오면(시계 어긋남) **0으로 클램프하고 WARN 을 남겨라.** 음수 관측치는 히스토그램을 망친다.

### 4-6. 로그

```java
log.info ("[NOTI_CONSUME] eventId={} type={} intentId={} lagMs={}", ...)
log.warn ("[NOTI_CONSUME] skip=DUPLICATE eventId={}", ...)
log.error("[NOTI_CONSUME] dlt=PARSE_ERROR|PROCESS_ERROR eventId={} error={}", ...)
```

**기존 로그 규약(`[APPROVE_PHASE]` 등)을 건드리지 마라.**

### 4-7. 테스트 **작성** (실행 금지)

`@ExtendWith(MockitoExtension.class)` 로. **Testcontainers/EmbeddedKafka 를 쓰지 마라** — 실행 금지다.

| # | 시나리오 | 기대 |
|---|---|---|
| N-1 | `PAYMENT_APPROVED` 정상 | 점주+고객 **2건** 발송, `processed_event` 저장, **ack 호출** |
| N-2 | `PAYMENT_REQUESTED` 정상 | 고객 **1건**, `NotificationType.PAYMENT_REQUEST` 로 |
| N-3 | 중복 (`DataIntegrityViolationException`) | 발송 **0건**, `duplicateSkipped` +1, **ack 호출** |
| N-4 | 매장 없음 | 고객 알림은 **가고** 문구에 `"매장"`, 점주 알림 **0건** |
| N-5 | 점주ID 없음 | 고객 알림만 |
| N-6 | JSON 파싱 실패 | **재시도 없이** 예외/DLT 경로, **ack 호출** |
| N-7 | `NotificationService` 예외 | **ack 호출 안 됨** (재시도 대상) |
| N-8 | 모르는 필드가 있는 JSON | 정상 처리 |
| N-9 | `occurredAt` 이 미래 | `lag` 이 **음수가 아니라 0** |
| N-10 | `enabled=false` | **리스너 빈이 생성되지 않는다** (컨텍스트 테스트) |

**N-3 과 N-6 의 "ack 호출"이 핵심이다.** ack 를 빠뜨리면 그 메시지가 영원히 돈다.
**N-7 의 "ack 안 함"도 마찬가지로 핵심이다.** 여기서 ack 하면 유실이다.

---

## 5. 완료 기준 — "코드가 이렇게 바뀌었다"

- [ ] `build.gradle` 에 `spring-kafka` **한 줄** (버전 없음)
- [ ] `deploy/seed/` 에 `processed_event` DDL + 롤백. **`ddl-auto` 변경 0건**
- [ ] `@KafkaListener` 가 **`MANUAL_IMMEDIATE`** 로 ack 한다
- [ ] 중복 판정이 **"삽입 후 예외 캐치"** 다 (`existsById` 선조회 아님)
- [ ] **중복·파싱실패·DLT 전송 시에도 ack** 한다. 처리 실패 시에만 ack 하지 않는다
- [ ] 순서가 **"기록 → 발송"** 이고, 그 트레이드오프가 워크로그에 있다
- [ ] `NotificationService` 를 **직접 호출**한다 (컨트롤러 아님, 복사 아님)
- [ ] 매장 조회가 **프로젝션 1쿼리**. `StorePublicDto`/`StoreResponse` 재사용 안 함
- [ ] 문구가 **현재 리스너와 글자까지 동일**하다
- [ ] `NotificationType` enum **변경 0건**
- [ ] DLT 설정이 있고, **DLT 토픽 파티션이 3이어야 한다는 사실이 인계 문서에** 있다
- [ ] 지표 4종. **고카디널리티 라벨 0개**
- [ ] 리스너·팩토리가 **`@ConditionalOnProperty`** 로 감싸져 있다
- [ ] N-1~N-10 이 **작성**돼 있다 (실행 안 함)

---

## 6. 워크로그 — `docs/v3/worklog/53_알림컨슈머.md`

담을 것:

1. **인프라에 넘기는 한 문단** (맨 위)
2. 🔴 **신규 파일 전체 목록** (§8-7 결함 11 대조용)
3. **토픽·그룹ID·DLT 이름** + **DLT 파티션이 3이어야 하는 이유**
4. `processed_event` DDL 전문 + "알림 테이블에 안 붙인 이유"
5. 🔴 **"기록 → 발송" 순서 선택과 그 유실 창** — 숨기지 마라
6. ack 규칙표 (언제 ack 하고 언제 안 하나)
7. 지표 4종 + 라벨
8. 문구 개선 아이디어가 있으면 **여기에만** (코드는 그대로)
9. 작성한 테스트 목록 + "실행하지 않았다" 명시
10. 훅 컴파일 결과

**`docs/v3/worklog/인프라_인계3.md` 에도 append**:
토픽 2개(원본·DLT) 이름과 **파티션 3** · `group.id` · 새 환경변수 · **적용할 DDL 경로** ·
관측 지점 `[NOTI_CONSUME]` · 지표 4종.
