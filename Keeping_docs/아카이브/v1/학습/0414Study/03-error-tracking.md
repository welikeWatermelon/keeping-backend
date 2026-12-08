---
title: 03. 오류 추적 방법 — 장애 발생 시 원인을 어떻게 찾는가
tags: [아카이브, 학습]
created: 2026-12-06
updated: 2026-12-06
---

# 03. 오류 추적 방법 — 장애 발생 시 원인을 어떻게 찾는가

> Keeping 백엔드(monolith + qr-service + Nginx)의 실제 설정·코드를 기반으로 정리한 오류 추적 가이드.
> 참고 소스: `backend/CLAUDE.md`, `qr-service/CLAUDE.md`, `monolith/.../global/CLAUDE.md`, `docs/portfolio/payment-safety-design.md`, `docs/history/0318-troubleshooting.md`, `docs/operations/aws-load-test.md`, `docs/architecture/service-communication.md`, 양 서비스의 `application.yml`, `ErrorCode` / `GlobalExceptionHandler`.

---

## 0. 개요 — 오류 추적의 목표

장애가 터졌을 때 엔지니어가 가장 먼저 답해야 하는 질문은 네 가지다.

1. **어디서(Where)** — 어느 서비스(monolith / qr-service / Nginx / MySQL / Redis)의 어느 코드 경로인가.
2. **언제(When)** — 몇 시에, 얼마나 반복되는가, 배포 직후인가.
3. **왜(Why)** — 입력이 이상한가, 외부 API가 느린가, 락/트랜잭션 경합인가, 메모리 부족인가.
4. **얼마나(How much)** — 한 명인가 전체인가, 금액/건수로 얼마인가, 계속 번지는가.

Keeping은 두 Spring Boot 서비스가 **서로 REST로 호출**(qr-service → monolith)하고, **MySQL 두 논리 DB**(`keeping` / `payment_service`)와 **Redis**를 공유하며, **Toss / FCM / Clova OCR / OpenAI / CoolSMS** 같은 외부 API까지 물려 있다. 단일 프로세스라면 스택트레이스 한 번이면 끝나지만, 분산 환경에서는 "이 장애가 **어떤 한 요청** 때문에 어느 서비스 어느 지점에서 튀었는지" 재구성해야 한다. 이를 위해 Keeping은 아래 다섯 축을 쌓아두었다.

- **표준 예외 + ErrorCode** — 모든 비즈니스 예외가 한 enum에 집중.
- **Micrometer Brave MDC** — 모든 로그에 `traceId / spanId` 자동 주입(서비스 간 자동 전파).
- **멱등성 테이블** — 결제 계열 요청의 DB 기반 감사 로그.
- **Transaction 원장** — 자금 이동의 영구 이력(환불 자기참조, Lot 이동).
- **DLQ / Anomaly 알림 타입** — 자체 알림 도메인에 운영 이벤트 종류를 섞어 둠.

---

## 1. 예외 계층 설계

### 1.1 구조

```
global/exception/
├── CustomException                  // ErrorCode를 품는 단일 런타임 예외
├── constants/
│   ├── ErrorCode (enum)             // HTTP 상태 + 한국어 메시지
│   └── ExternalApiErrorMapper       // SSAFY 금융망 등 외부 에러 → ErrorCode
├── dto/ExceptionDto                 // 정의만 존재, 현재 핸들러 미사용
└── handlers/GlobalExceptionHandler  // @RestControllerAdvice
```

qr-service는 같은 철학으로 **별도 복제**되어 있다: `qr/common/exception/{CustomException, ErrorCode, GlobalExceptionHandler}`. 이는 MSA 경계에서 예외 타입을 직접 공유하지 않기 위한 의도적 분리다.

### 1.2 ErrorCode 네임스페이스 (실제 코드 기준)

monolith `ErrorCode` enum은 한 파일에 150개 가까운 항목이 모여 있지만 prefix로 의미 단위가 뚜렷하다.

| 네임스페이스 | 예시 | 용도 |
|---|---|---|
| `AUTH / TOKEN` | `UNAUTHORIZED`, `INVALID_TOKEN`, `EXPIRED_TOKEN`, `REFRESH_TOKEN_INVALID`, `BLACKLIST_TOKEN` | JWT/OAuth 계열 |
| `PIN` | `PIN_REQUIRED`, `PIN_INVALID`, `PIN_LOCKED`(423), `PIN_LENGTH_INVALID` | 결제 비밀번호 |
| `IDEMPOTENCY` | `IDEMPOTENCY_KEY_REQUIRED`, `_INVALID`, `_BODY_CONFLICT`, `_REPLAY_UNAVAILABLE`, `_BEGIN_FAILED` | 멱등성 처리 |
| `PAYMENT / PAYMENT_INTENT` | `PAYMENT_INIT_*`, `PAYMENT_INTENT_STATUS_CONFLICT/EXPIRED/OWNER_MISMATCH`, `PAYMENT_CONFIRM_FAILED`, `PAYMENT_CANCEL_FAILED` | 결제 흐름 |
| `FUNDS` | `FUNDS_INSUFFICIENT`(402), `FUNDS_CHANGED_BY_OTHER_PAYMENT`(409), `FUNDS_INVARIANT_VIOLATION`(500) | 자금/잔액 |
| `QR` | `QR_NOT_FOUND`(404), `QR_EXPIRED`(410), `QR_STORE_MISMATCH`(403) | QR 토큰 |
| `STORE / MENU` | `STORE_NOT_FOUND`, `MENU_CROSS_STORE_CONFLICT`, `MENU_UNAVAILABLE` | 매장/메뉴 |
| `GROUP / WALLET` | `ALREADY_GROUP_MEMBER`, `BEFORE_INDIVIDUAL_CHARGE`, `OVER_GROUP_POINT`, `WALLET_LOT_MOVE_DELTA_ZERO` | 모임/지갑/로트 |
| `OCR` | `OCR_EXTERNAL_API_FAILED`(502), `OCR_INFER_FAILED`(422), `OCR_FILE_TOO_LARGE` | Clova/GPT-4V |
| `EXTERNAL` | `EXTERNAL_API_ERROR`, `INVALID_HEADER`, `INVALID_USER_KEY`, `USER_KEY_ALREADY_EXISTS` | SSAFY 금융망 매핑 |

qr-service의 `ErrorCode`는 더 간결하지만 **Resilience4j 연계용 추가 코드**가 있다: `CIRCUIT_BREAKER_OPEN`(503), `SERVICE_TIMEOUT`(504), `MONOLITH_UNAVAILABLE`(503), `WALLET_SERVICE_UNAVAILABLE`, `CUSTOMER_SERVICE_UNAVAILABLE`, `STORE_SERVICE_UNAVAILABLE`, `MENU_SERVICE_UNAVAILABLE`. 즉 "장애가 어디서 났는가"를 HTTP 응답 자체로도 구분할 수 있다.

### 1.3 GlobalExceptionHandler의 역할

`monolith/.../handlers/GlobalExceptionHandler`는 9개의 `@ExceptionHandler`를 통해 다음을 처리한다.

1. `HttpMessageNotReadableException` — JSON 파싱 실패 → 400, `log.warn` + `getRootCauseMessage`로 원인 추적.
2. `HttpMediaTypeNotSupportedException` — 415.
3. `HttpRequestMethodNotSupportedException` — 405.
4. `MethodArgumentTypeMismatchException` — 400, 파라미터 타입 불일치.
5. `MethodArgumentNotValidException` — `@Valid` 실패, 400.
6. `ConstraintViolationException` — `@RequestParam/@PathVariable` 검증 실패.
7. `DataIntegrityViolationException` — 유니크 위반(`SQLState 23000/23505` 또는 MySQL `errorCode 1062`)을 감지해 409, 그 외 무결성 위반은 400. **원인 체인을 while 루프로 찍어서 SQL/SQLState/ErrorCode를 모두 기록**한다.
8. `InternalApiAuthException` — `X-Internal-Auth` 검증 실패, 401.
9. `CustomException` — `log.warn`으로 `errorCode.name()` + 메시지 + URI 기록, cause가 있을 때만 스택트레이스 로깅.
10. `Exception` fallback — `log.error` + 스택, 500.

핵심은 두 가지다. **(1) CustomException은 WARN, 예상치 못한 예외만 ERROR** — 로그 레벨 필터로 "진짜 조사해야 할 것"만 골라낼 수 있다. **(2) 응답은 전부 `ApiResponse.error(message, status)`**로 통일되어 프론트가 구조를 가정할 수 있다.

### 1.4 이유 / 대안 / 트레이드오프

- **이유**: 에러를 한 enum에 모으면 (a) 프론트가 한국어 메시지를 서버가 주는 대로 쓸 수 있고, (b) 로그 grep이 `errorCode.name()` 기준으로 바로 된다.
- **대안 A**: HTTP 상태 코드만 사용 — 409 하나에 멱등성 충돌/상태 전이 위반/유니크 위반이 섞여 세분화 불가. 탈락.
- **대안 B**: 예외 클래스마다 전용 타입(`IdempotencyBodyConflictException` 등) — 클래스가 수십 개로 폭발, 핸들러도 n배. 탈락.
- **트레이드오프**: 에러 하나 추가할 때마다 `ErrorCode.java` 재컴파일 필요 / 빌드 도메인이 넓어짐 ↔ 팀 전체가 한 파일만 보면 되고, 누구나 기존 코드를 재사용하게 된다. Keeping 규모(도메인 15개)에서는 후자가 더 이득.

### 1.5 ExternalApiErrorResponse — 외부 API 예외의 내부 표준화

외부 SSAFY 금융망, Toss 같은 호출의 에러 페이로드는 형식이 제각각이다. `global/response/ExternalApiErrorResponse` + `ExternalApiErrorMapper`가 이를 **내부 `ErrorCode`로 매핑**한다. 예: SSAFY 금융망의 "USER KEY 유효하지 않음" → `INVALID_USER_KEY`(401), "기관거래고유번호 중복" → `INVALID_INSTITUTION_TRANSACTION_NUMBER`(400/409). 이 덕분에 장애 로그에서 `INVALID_USER_KEY`만 grep해도 외부/내부 어느 쪽에서 났는지가 명확하다.

---

## 2. 로깅 전략

### 2.1 분산 추적 — Micrometer Tracing (Brave)

두 서비스 모두 `micrometer-tracing-bridge-brave`를 의존으로 둔다(루트 `CLAUDE.md` 기술 스택 표 참조). 결과적으로 **모든 HTTP 요청에 traceId/spanId가 자동 생성**되고, **MDC에 주입**되어 로그 패턴으로 노출된다.

실제 설정 (`monolith/src/main/resources/application.yml` 65~71):

```yaml
logging:
  pattern:
    level: "%5p [${spring.application.name:},%X{traceId:-},%X{spanId:-}]"
  level:
    org.springframework.security: INFO
    org.springframework.web: INFO
    com.ssafy.keeping: DEBUG
```

qr-service(`application.yml` 82~84)도 동일하다.

```yaml
logging:
  pattern:
    level: "%5p [${spring.application.name:},%X{traceId:-},%X{spanId:-}]"
```

즉 실제 출력되는 한 줄은 이런 형식이다.

```
2026-04-14 12:34:56.789  WARN [monolith,8a3f...,c17e...] c.s.k.g.e.h.GlobalExceptionHandler : Custom exception at /api/payments/intent/XYZ: PAYMENT_INTENT_STATUS_CONFLICT (결제 요청 상태가 승인 가능 상태가 아닙니다.)
```

두 서비스의 로그를 시간순으로 섞어도 **같은 traceId**가 붙은 줄만 모으면 요청 경로(monolith → qr-service → monolith)가 재구성된다.

### 2.2 트레이스 전파

Brave의 기본 propagator는 **B3 헤더**(`X-B3-TraceId`, `X-B3-SpanId` 등)와 **W3C `traceparent`**를 모두 지원한다. qr-service가 `RestTemplate`으로 monolith의 `/internal/*`을 호출할 때 별도 코드 없이 헤더가 자동으로 따라붙는다. 반대로 monolith의 `QrServiceWebhookPublisher`가 qr-service로 캐시 푸시할 때도 같다. 이 "공짜" 전파가 가능하기 때문에 결제 경로 추적이 1회 grep로 끝난다.

### 2.3 레벨별 정책

코드와 application.yml로 본 실제 운용 기준:

- **DEBUG** — `com.ssafy.keeping` 패키지 전체(로컬 기본). 쿼리 자세히 볼 때. 프로덕션에선 보통 INFO로 올린다.
- **INFO** — 비즈니스 경계(로그인 성공, 결제 승인 완료, 캐시 워밍 완료 등).
- **WARN** — **복구 가능한 비즈니스 예외**: `CustomException`, `@Valid` 실패, `HttpMessageNotReadableException`, `Internal API 인증 실패`. 로그를 보면 "예상 범위 안"의 실패임을 바로 안다.
- **ERROR** — **복구 불가 / 상위 fallback** 계층: `DataIntegrityViolationException`(스택 포함), 최종 `Exception` 핸들러. 또 `FundsService.capture` 타임아웃/서킷 오픈 같은 외부 이상도 ERROR로 찍힌다.

### 2.4 민감정보 마스킹

- **JWT**: 쿠키 값 / Authorization 헤더는 로그 대상 아님. `JwtAuthenticationFilter`에서도 토큰 원문 로깅 금지.
- **PIN**: `approve` 본문 정규화 과정에서 공백 제거 후 `\d{6}` 검증만 하고 로그로 찍지 않음.
- **계좌번호 / 카드번호**: `INVALID_ACCOUNT_NUMBER`, `INVALID_CARD_NUMBER` 등은 에러 메시지만 기록, 값은 기록 금지.
- **Toss secret-key / JWT_SECRET / INTERNAL_AUTH_TOKEN**: 환경변수로 주입. 단 `application-prod.yml`에는 현재 **하드코딩된 default**가 있어(예: `JWT_SECRET=NbPg+...`) 빌드 아티팩트에서 노출되므로 주의 — `docs/operations/aws-load-test.md`가 "Docker Hub push 전 반드시 환경변수화"를 강조.

### 2.5 이유 / 대안 / 트레이드오프

- **이유(Brave 채택)**: Spring Boot 3.x에선 Sleuth가 deprecated되고 Micrometer Tracing이 표준. Brave는 B3/W3C 호환성이 넓어 Zipkin/Jaeger 어느 쪽으로 가도 붙는다.
- **대안 A**: 자체 `X-Request-Id` 헤더 + 수동 MDC 주입 — 라이브러리 없음의 이점은 있지만 Span(부모/자식), 타이밍 측정, 외부 HTTP 자동 계측 모두 잃는다.
- **대안 B**: Spring Cloud Sleuth — 이미 deprecated. 선택지 아님.
- **대안 C**: OpenTelemetry SDK 직접 — 더 표준적이지만 Spring Boot 자동설정과 충돌 여지, 실습 범위 밖.
- **트레이드오프**: sampling 1.0(현재)은 로그 용량 폭증. 프로덕션에서는 0.1 권장(양 yml 주석에 명시).

---

## 3. Zipkin / Trace 수집

### 3.1 현재 상태 — 리포터 비활성

두 서비스 모두 Zipkin reporter 의존은 포함되어 있으나 **전송은 꺼져 있다**.

`monolith/application.yml` 57~64:

```yaml
management:
  tracing:
    sampling:
      probability: 1.0
    enabled: true
  zipkin:
    tracing:
      enabled: false   # Zipkin 서버 없이 로그 기반 추적
```

qr-service도 똑같이 `zipkin.tracing.enabled: false`. 결과적으로 **traceId/spanId는 로그에만 찍히고 외부 수집기로는 송출되지 않는다**. 진단은 컨테이너 stdout을 grep하는 방식.

### 3.2 왜 현재 비활성인가

- EC2는 현재 t3.medium 두 대(`docs/history/0318-troubleshooting.md`의 아키텍처 다이어그램: `api.keeping.o-r.kr`와 `qr.keeping.o-r.kr`). 추가로 Zipkin 서버 하나를 띄우면 메모리 여유가 줄고, 이전에 이미 **t2.micro에서 OOM Killer로 QR Service가 죽어 인스턴스 업그레이드**를 겪었기 때문에(3.4절 참조) 신중.
- 실제 장애 해결 경험상 로그 grep + `docker logs -f` 로 충분했음 — 아직 분산 호출 깊이가 **2단(qr → monolith → DB/외부)** 수준.
- Prometheus + Grafana는 `monitoring/` 하위에 설정이 있어 메트릭 쪽은 이미 가시성을 갖춤. Zipkin은 추후.

### 3.3 대안 비교

| 대안 | 장점 | 단점 |
|---|---|---|
| **Zipkin 활성** | 의존성 이미 있음, 로컬 실행 쉬움 | 별도 컨테이너 + 스토리지(ES/MySQL) |
| **Jaeger** | OpenTelemetry 친화 | 리소스 부담 Zipkin보다 큼 |
| **Datadog APM** | 호스티드, 대시보드 훌륭 | 유료, 월 $31/호스트부터 |
| **Elastic APM** | ELK 스택 일체화 | ES 운영 비용 |
| **Sentry (+traces)** | 에러 집계와 동시에 trace | 트레이싱은 APM 전용 제품보다 얕음 |
| **AWS X-Ray** | 같은 VPC면 싸고 자연스러움 | SDK 추가 필요 |

Keeping이 향후 활성화 조건으로 제시할 기준: **(a) 요청 체인 3단 이상 증가 시(예: group settlement 비동기 처리 추가)**, **(b) 평균 응답 p95가 300ms 이상으로 저하되어 어느 구간이 느린지 눈으로 보기 어려울 때**, **(c) 일 로그 100MB 이상으로 grep이 느려질 때**.

---

## 4. 멱등성 로그 — "재시도 원인 추적"

멱등성 테이블은 겉보기엔 중복 방지용이지만, 실제로 **DB에 남는 감사 로그** 역할을 겸한다.

### 4.1 IdempotencyKey 테이블 구조 (실제 필드)

`domain/idempotency/model/IdempotencyKey` (CLAUDE.md 참조) 핵심 필드:

- 복합 유니크 `(actorType, actorId, path, keyUuid)` — 고객/점주/시스템 구분이 키 스코프에 녹아 있음.
- `bodyHash` — SHA-256, `canonicalObjectMapper` 정규화 후 해시.
- `status` — `IN_PROGRESS` / `DONE`.
- `httpStatus`, `responseJson` — 응답 스냅샷.
- `intentPublicId` — 연관된 결제 의도의 외부 공개 ID.
- `createdAt`, `updatedAt` — 타임스탬프.

### 4.2 장애 시 이 테이블로 뭘 확인할 수 있나

고객이 "결제가 빠졌다는 연락이 안 왔어요"라고 했을 때:

1. `customer_id`와 URL path로 `idempotency_keys` 조회.
2. `status=DONE`이면 "한 번 이상 처리됨" 확증. `httpStatus`에 최종 응답 코드가 박혀 있음.
3. `status=IN_PROGRESS`면 선점만 되고 완료 못 함 — 서버가 죽었거나 외부 API 타임아웃. 로그에서 같은 `keyUuid` grep.
4. `createdAt`과 `updatedAt` 차이로 처리 시간 확인. 5초 이상이면 외부 호출 지연 추정.

### 4.3 BODY_CONFLICT 추적

같은 `keyUuid`로 다른 body가 오면 `IDEMPOTENCY_BODY_CONFLICT`(409). 이때 테이블의 `bodyHash`와 현재 요청의 해시가 다름이 보장된다. 디버깅 시 두 해시와 원본 body(정규화된 JSON)를 로그에 찍어 두면 프론트가 왜 다른 값을 보냈는지 역추적 가능.

> [!warning]
> 현재 `IdempotencyService.isBodyConflict`는 `Arrays.equals(byte[], byte[])`로만 비교하고 **해시 원문까지 warn 로그로 찍는 코드는 명시 없음**. 실전 디버깅 시 임시로 두 해시 + `canonicalObjectMapper` 직렬화 결과를 DEBUG로 찍는 경로를 열어 두는 것을 권장.

### 4.4 이유

- 결제 장애는 "고객이 정말 두 번 요청했는가"를 **DB로 증명**해야 한다(로그만으로는 타임스탬프 변조 의심 여지가 남음).
- `responseJson` 스냅샷이 있으면 사후에 "그때 서버가 준 응답은 정확히 이것"이라고 재현 가능.
- qr-service도 **독립적으로** 같은 철학의 `IdempotencyService`를 복제함 — 한쪽이 다운돼도 다른 쪽의 멱등성 기록은 살아남는다.

---

## 5. 결제 원장(Transaction 테이블)을 이용한 역추적

### 5.1 구조

`domain/payment`의 `Transaction` + `TransactionItem`은 **모든 결제·환불·취소**의 영구 원장이다. 핵심 필드:

- `refTransaction` — 자기참조. 환불/취소 레코드는 원본 결제를 `refTransaction`으로 가리킨다.
- `amount`, `storeId`, `customerId|groupId`, `createdAt`.
- `TransactionItem` — 메뉴·수량 단위 명세. `TX_ITEM_STORE_MISMATCH` 에러 코드가 존재하는 건 이 무결성을 지키기 위함.

### 5.2 역추적 시나리오

- "이 환불은 어떤 원결제의 것인가" → `SELECT * FROM transaction WHERE id = ?refundId;` 의 `ref_transaction_id`로 한 번에 조회.
- "이 고객의 이 매장 최근 결제는?" → `(customer_id, store_id, created_at DESC)` 인덱스로 바로.
- "이 포인트는 어디서 왔나" → `WalletLotMove` 테이블이 **로트(Lot) 단위 FIFO 소진/적립 이력**을 기록. `WALLET_LOT_MOVE_DELTA_ZERO` 같은 에러 코드는 이 이동이 반드시 0이 아니어야 한다는 불변식을 지킨다. `FUNDS_INVARIANT_VIOLATION`(500)은 **잔액표와 로트 합계가 어긋날 때** 던져지는 최후의 경보.

### 5.3 로그만으로 부족할 때 DB를 보는 이유

- 로그는 24~72시간 보관 후 rotate되지만 원장은 영구.
- 원장에 `refTransaction` 체인이 있으면 **"환불 → 원결제 → 그 결제를 만든 Intent"**까지 이어진다.
- 금액 정합성은 로그가 아니라 **DB에서 `SUM(...) = balance` 검증**으로만 확증 가능.

---

## 6. 알림 DLQ / 이상감지 패턴

### 6.1 NotificationType enum

`domain/notification/entity/NotificationType`에는 **20개의 타입**이 정의되어 있고 그중 운영용 두 가지가 특이하다.

- **`DLQ_NOTICE`** — FCM 발송이 재시도까지 실패했을 때 관리자에게 "이 알림이 실패했다"는 사실을 알림 도메인 자체의 이벤트로 기록.
- **`ANOMALY_DETECTED`** — 자금 invariant 위반, Circuit Breaker OPEN 상태 지속 같은 이상징후를 운영 알림으로.

### 6.2 FCM 무효 토큰 자동 정리

`FcmService`는 Firebase의 `MessagingErrorCode`를 감지해 무효 토큰을 `deleteByToken`. 단순 재시도 루프보다 정확하게 **"실패 원인이 무효 토큰인가, 네트워크인가"**를 분기해 기록.

### 6.3 전달 전략 3단계

1. SSE 활성 → SSE push.
2. SSE 없음 + 로그인 상태(Redis `auth:rt:{ROLE}:{userId}`) → FCM push.
3. 로그아웃 → DB만.

이 분기에서 각 단계의 실패를 로그 레벨별로 찍어두면 "알림이 안 왔다"는 클레임이 왔을 때 **어느 경로에서 끊겼는지** 바로 판별된다.

### 6.4 이유 / 대안

- **이유**: 알림 도메인이 이미 존재하므로 운영 이벤트를 같은 파이프라인에 싣는 것이 추가 비용 거의 0. 관리자 계정을 수신자로 두면 곧바로 앱에서 확인 가능.
- **대안 A — Slack Webhook 직접 호출**: 외부 종속성 하나 추가. 장점은 팀이 Slack을 상시 보지만, 단점은 Webhook 장애 시 메시지 소실. 탈락(단, 향후 병행).
- **대안 B — Kafka DLQ topic**: Keeping은 현재 Kafka 미사용. 대신 **Redis Streams(ROLLBACK_STREAM_ENABLED)**로 부분적으로 비슷한 것을 구현 중 — 타임아웃 보상 트랜잭션 이벤트. 단, 본격 DLQ 브로커 수준은 아님.
- **대안 C — 별도 alerting 시스템(PagerDuty)**: 비용 / 연동 코드 추가. 현 규모엔 과함.

---

## 7. 헬스체크 / Readiness

### 7.1 현재 제공 엔드포인트

두 서비스 모두 `management.endpoints.web.exposure.include: health,info,metrics,prometheus`.

- `GET /actuator/health` — DB/Redis 연결까지 포함한 구성요소별 헬스(`show-details: always`).
- `GET /actuator/prometheus` — Prometheus scrape 대상.
- `GET /actuator/metrics` — 개별 메트릭 조회.

`docs/operations/aws-load-test.md` 6절의 헬스체크 예시:

```bash
curl http://localhost/health                  # Nginx 분기
curl http://localhost:8080/actuator/health    # monolith
curl http://localhost:8082/actuator/health    # qr-service (expose만 → EC2 SSH 내부에서만)
```

### 7.2 Nginx health 경로

`gateway/nginx.conf`에 `/health` 전용 분기가 있어 L4/L7 LB가 찌르기 좋은 진입점이 마련되어 있다.

### 7.3 k8s liveness/readiness는 미사용

현재는 docker-compose 기반이라 k8s의 `livenessProbe/readinessProbe`는 없다. 다만 Spring Boot가 `/actuator/health/liveness`, `/readiness`를 지원하므로 추후 k8s 전환 시 바로 연결 가능.

### 7.4 이유 / 대안

- **이유(Actuator 채택)**: Spring Boot 기본이며 DB/Redis 등 DataSource / RedisConnectionFactory 빈이 있으면 자동으로 헬스 인디케이터에 잡힌다. 작성 코드 0줄.
- **대안 A — 커스텀 컨트롤러 `GET /ping`**: 단순하지만 DB/Redis 상태가 빠진다. 탈락.
- **대안 B — DB ping 스크립트(docker compose healthcheck)**: 컨테이너 수준 감지에만 유용, 애플리케이션 내부 실패(빈 초기화 실패)는 못 잡음. 보조 수단.

---

## 8. 실제 장애 기록 분석 (docs/history/0318-troubleshooting.md)

**문서 위치**: `docs/history/0318-troubleshooting.md` — 2026-03-18 MSA 배포 중 겪은 실제 사건 기록.

### 8.1 MySQL Access denied (3.1)

- **증상**: `Access denied for user 'root'@'172.18.0.4'`.
- **발견**: 컨테이너 기동 직후 애플리케이션 로그에 즉시 ERROR. `docker logs -f monolith`로 확인.
- **진단**: MySQL 컨테이너가 `localhost`에서만 root 접속을 허용하도록 기본 설정됨. 클라이언트가 Docker 네트워크 IP로 접속해 거부됨.
- **해결**: `MYSQL_ROOT_HOST=%` 환경변수 추가.
- **재발방지**: `docker-compose.msa.yml`의 MySQL 서비스 env 섹션에 명시.
- **"이걸 안 해뒀으면"**: 스프링 기동 실패 스택이 DataSourceInit 단계에서 나오긴 해도 **실제 원인 메시지가 MySQL 드라이버 예외 깊숙이 숨어** 있어서 추적 시간 증가.

### 8.2 환경변수 네이밍 불일치 (3.2)

- **증상**: `Could not resolve placeholder 'spring.datasource.url'`.
- **진단**: `application-prod.yml`은 `${DB_URL}`을 참조하는데 docker-compose는 Spring 표준인 `SPRING_DATASOURCE_URL`로 주입.
- **해결**: yml도 Spring Boot 표준 이름에 맞추고 compose도 `SPRING_*` 방식으로 통일.
- **교훈**: 플레이스홀더 이름 하나로 기동이 완전히 막힘 — **환경변수 이름의 표준화가 장애 예방의 기본기**.

### 8.3 DDL 검증 실패 (3.3)

- **증상**: `Schema-validation: missing table [customer]`.
- **진단**: `ddl-auto: validate`(prod 기본)인데 테이블이 아직 없음. 빈 DB에 첫 배포였음.
- **해결**: 최초 배포 시에만 `SPRING_JPA_HIBERNATE_DDL_AUTO=update`로 덮어씀.
- **재발방지**: 향후 Flyway/Liquibase 도입 고려(현재 qr-service엔 `V2__add_saga_log.sql`만 존재, V1이 없어 완전한 마이그레이션은 아님).

### 8.4 EC2 메모리 부족 — OOM (3.4)

- **증상**: t2.micro(1GB) 인스턴스에서 MySQL + Redis + qr-service 기동 시 응답 없음.
- **발견**: 로그조차 안 남을 수 있음. `dmesg | grep -i oom`으로 **OOM Killer** 흔적 확인.
- **해결**: t3.small 이상(이후 t3.medium 권장).
- **"이걸 안 해뒀으면"**: OOM은 JVM 예외가 아니라 프로세스 강제 종료라 traceId조차 남지 않는다. **시스템 레벨 진단 필수**.

### 8.5 GitHub Actions — Docker Hub 인증 실패 (3.5, 3.8)

- `unauthorized: incorrect username or password` / `access token has insufficient scopes`.
- 진단: Docker Hub access token이 Read-only였음. Read/Write/Delete 권한으로 재발급.
- 교훈: **CI/CD 에러는 "인증 실패"라는 한 줄만 남는다** — 권한 스코프를 처음부터 명확히.

### 8.6 GitHub Actions — SSH 타임아웃 (3.6)

- `dial tcp ***:22: i/o timeout`.
- 진단: EC2 보안 그룹 SSH 포트가 특정 IP만 허용.
- 해결: 인바운드 규칙에 `SSH 22 / 0.0.0.0/0` 추가(운영에선 GitHub Actions IP 레인지 제한 권장).

### 8.7 Spring Boot — 연쇄 환경변수 누락 (3.9)

- **증상**: 기동할 때마다 하나씩 다른 placeholder 미해결: `fe.base-url`, `app.kakao.logout-redirect-uri`, `cloud.aws.credentials.access-key`, `app.auth.redirect-path`, `clova.ocr.url`.
- **진단**: `application-prod.yml`이 gitignore라 기존 설정 참조 불가. 하나 고치면 다음이 튀어나옴.
- **해결**: 코드베이스 전체 `@Value` grep으로 **필요한 변수 완전 목록**을 한 번에 뽑음.

  ```bash
  grep -r "@Value" monolith/src/main/java --include="*.java" | grep -oP '\$\{[^}]+\}'
  ```

- **재발방지**: compose env 섹션에 모두 선언.
- **"이걸 안 해뒀으면"**: 한 번 기동 실패 / 수정 / 재빌드 / 재배포를 매번 5~10분 소요 — **실패가 순차적이라 비용이 선형 누적**된다. 일괄 수집이 시간 절약의 핵심이었음.

---

## 9. 오류 추적 도구 스택 정리 (현재 + 향후)

| 단계 | 현재 (2026-04) | 향후 고려 |
|---|---|---|
| 로그 수집 | 각 EC2의 `docker logs` stdout | Loki (Grafana) 또는 ELK |
| 트레이싱 | Brave MDC (traceId/spanId 로그에만) | Zipkin 활성 / Jaeger / AWS X-Ray |
| 메트릭 | Prometheus + Grafana (monitoring/ 구성) | Grafana alerting 규칙 |
| 에러 집계 | 로그 수동 grep | Sentry / Elastic APM |
| 헬스 | `/actuator/health` + Nginx `/health` | k8s liveness/readiness |
| 알림 | `NotificationType.DLQ_NOTICE / ANOMALY_DETECTED` | PagerDuty / Slack Webhook |
| 감사 원장 | `transaction` + `idempotency_keys` + `wallet_lot_move` | 변경 없음(이미 충분) |
| 장애 격리 | Resilience4j(strict/lenient/recovery) + UNCERTAIN 복구 | Bulkhead / Rate Limiter 추가 |

---

## 10. 진단 시 치트시트 (실전 가이드)

### 10.1 "500 에러 떴어요"

1. 프론트에서 `ApiResponse.error` 응답 본문의 `timestamp`와 메시지 확보.
2. 해당 시각 ± 30초 구간에서 해당 URI grep.

   ```bash
   docker logs monolith 2>&1 | grep "URI_HERE" | grep -E "WARN|ERROR"
   ```

3. `[monolith,TRACE_ID,...]`의 **traceId만 추출**, 두 서비스 로그에 동일 ID로 grep → 전체 스팬 재구성.
4. `CustomException` WARN이면 `ErrorCode.name()`이 원인. fallback `Exception` ERROR면 스택트레이스 최하위 cause 확인.
5. 비즈니스 쪽이면 도메인 로직 / 트랜잭션 / 락 타임아웃(`PAYMENT_IN_PROGRESS`) 의심.

### 10.2 "결제가 성공했다는데 반영이 안 됐어요"

세 군데를 **동시에** 본다.

1. `idempotency_keys` — 같은 `(actorId, path, keyUuid)` 레코드의 `status`, `httpStatus`, `responseJson`.
2. `transaction` — 해당 `customerId/storeId/storeId/createdAt`로 원장 조회. 없으면 자금 캡처 자체가 일어나지 않음.
3. `payment_intent`(qr-service `payment_service` DB) — `status`가 `APPROVED`인지 `UNCERTAIN`인지. `UNCERTAIN`이면 `PaymentRecoveryService`의 로그 확인.

### 10.3 "QR이 안 만들어져요"

1. qr-service `/actuator/health`의 Redis 상태 확인.
2. `CACHE_MODE`가 `PUSH`인데 Redis가 비어 있으면 워밍 실패 의심(`CACHE_WARMING_ENABLED`).
3. JWT 서명 실패? → monolith와 qr-service의 `JWT_SECRET` 일치 여부.
4. `JwtAuthenticationFilter` 로그에서 issuer가 `kakao-oauth2-jwt`인지.

### 10.4 "점주 알림이 안 왔어요"

1. `notification` 테이블에 행이 생성됐는가 → 서비스 로직은 돌았음.
2. 없다면 `sendToOwner`가 **호출자 트랜잭션에 참여**하므로 본 트랜잭션 롤백 시 알림도 롤백됨(주의사항 2). 결제 트랜잭션 로그 재확인.
3. FCM 토큰 테이블(`fcm_token`)에 owner의 레코드 존재?
4. 로그인 상태 키 `auth:rt:OWNER:{ownerId}` Redis 존재?
5. SSE Emitter 연결? → `EmitterRepository` 로그.

### 10.5 "앱이 502 떠요"

1. `curl http://localhost/health` — Nginx는 살아 있는가.
2. `curl http://localhost:8080/actuator/health` — monolith 살아 있는가. 죽었으면 `docker logs`로 마지막 ERROR.
3. `docker stats --no-stream` — CPU/RAM 포화?
4. `docker ps -a`로 컨테이너 재시작 이력 확인 (`Restarting (137)`이면 OOM).
5. MySQL health인가? 선결제/회원가입 API가 초기 응답이 느리면 MySQL 준비 안 된 상태 가능성.

---

## 11. 면접/시험 대비 Q&A

**Q1. 분산 트레이싱이 왜 필요한가요?**
> 한 요청이 monolith → qr-service → monolith(자금 캡처)로 두 프로세스를 오가기 때문에 **한쪽 로그만으로는 원인을 특정할 수 없습니다**. traceId로 양쪽 로그를 묶어야 타임라인이 재구성됩니다.

**Q2. traceId는 어떻게 전파되나요?**
> Micrometer Tracing Brave가 HTTP 클라이언트/서버 자동 계측을 붙입니다. RestTemplate 호출 시 B3/W3C `traceparent` 헤더가 자동으로 들어가고, 수신 쪽 서버는 그 값을 읽어 같은 trace에 span을 붙입니다. 개발자가 코드로 할 일은 없습니다.

**Q3. Zipkin 없이 어떻게 추적하나요?**
> `logging.pattern.level: "%5p [app,%X{traceId:-},%X{spanId:-}]"` 덕분에 모든 로그 줄에 MDC 값이 찍힙니다. traceId 하나를 grep하면 양쪽 서비스의 로그가 한 흐름으로 정렬됩니다. 로그가 충분한 규모라 아직 Zipkin이 필요 없었습니다.

**Q4. 멱등성 테이블이 감사 로그 역할을 한다는 게 무슨 뜻이죠?**
> `idempotency_keys`에 `(actorType, actorId, path, keyUuid, bodyHash, status, httpStatus, responseJson, createdAt, updatedAt)`이 저장됩니다. 결제 클레임이 들어왔을 때 응답 JSON과 상태까지 DB에 영구 보관되어 있어 사후 재현이 가능합니다. 로그가 rotate돼도 DB는 남습니다.

**Q5. DLQ는 꼭 Kafka가 있어야 하나요?**
> 아닙니다. Keeping은 Kafka 미사용이지만 `NotificationType.DLQ_NOTICE`를 자체 알림 도메인에 넣어 FCM 전송 실패를 이벤트화합니다. 중요한 건 "실패를 유실시키지 않는 저장소"이고, 그 저장소가 DB여도 됩니다. 규모가 커지면 Kafka / Redis Streams로 확장.

**Q6. `ErrorCode` enum 하나에 모든 에러를 넣은 이유는?**
> 팀 전체가 한 파일만 보면 되고, 로그 grep이 `ErrorCode.name()` 기준으로 일관됩니다. 트레이드오프는 enum 추가마다 재컴파일이지만, 도메인 15개 규모에선 허용 가능합니다. 대안(예외 클래스 난립)은 관리 비용이 더 큽니다.

**Q7. `CustomException`은 WARN, `Exception` fallback은 ERROR인 이유?**
> `CustomException`은 **예상된 비즈니스 실패**입니다. 로그 모니터링 알람을 ERROR로 걸면 WARN은 소음 없이 기록만 됩니다. 반대로 fallback ERROR는 "설계에 없던 예외"라 반드시 사람 눈이 가야 합니다.

**Q8. 현재 샘플링 1.0인데 괜찮은가요?**
> 개발·배포 초기엔 괜찮습니다. 트래픽이 늘면 로그 용량이 문제가 되므로 `management.tracing.sampling.probability: 0.1`로 낮추고, 에러 경로는 별도로 **항상 기록**되도록 구성해야 합니다(Sentry 같은 도구에서 에러-전용 100% 샘플 + 일반 10%가 전형적).

**Q9. UNCERTAIN 결제는 어떻게 복구되나요?**
> `FundsService.capture`가 타임아웃/서킷 오픈으로 실패하면 `PaymentIntent.status`를 `UNCERTAIN`으로 두고 리턴. `PaymentRecoveryService`가 10초 주기로 `/internal/payments/check?idempotencyKey=`에 물어 "monolith 쪽에 실제 결제가 있었는가"를 확인한 뒤, 있으면 APPROVED로 확정, 없으면 ROLLED_BACK. **외부 호출 트랜잭션과 저장 트랜잭션을 2-phase로 분리**해 DB 커넥션 점유 중 API 대기를 금지합니다.

**Q10. `FUNDS_INVARIANT_VIOLATION`은 언제 발생하나요?**
> 잔액 테이블과 Lot 합계가 어긋났을 때. 코드에서 검증 실패 시 즉시 500으로 끊고 로그를 남겨, 사람이 개입해 원인 조사 후 복구합니다. 자금 무결성은 자동 복구 대상이 아니라 **멈추는 쪽이 안전**합니다.

**Q11. 민감정보는 어떻게 마스킹하나요?**
> JWT / PIN / 계좌·카드번호는 애초에 로그에 남기지 않습니다. `GlobalExceptionHandler`의 PIN 관련 핸들링도 값이 아닌 `ErrorCode`(PIN_INVALID / PIN_LOCKED 등)만 기록합니다. Toss secret, JWT secret, Internal auth token은 환경변수화가 원칙이지만 일부 default가 yml에 남아 있어 아티팩트 공개는 금지입니다.

**Q12. 헬스체크로 어디까지 보장되나요?**
> `/actuator/health`는 DB/Redis 연결을 자동 포함하므로 "프로세스가 살아 있고 외부 자원 연결이 가능"까지 확인 가능합니다. 다만 **비즈니스 로직 이상**(예: 자금 invariant)은 별도 모니터링이 필요하며, 그것이 `ANOMALY_DETECTED` 알림이 존재하는 이유입니다.

**Q13. 왜 두 서비스가 같은 `IdempotencyService`를 공유하지 않나요?**
> MSA 경계에서 코드 공유는 배포 결합을 강하게 만듭니다. `qr-service/domain/idempotency`는 monolith 버전을 **철학만 이식한 독립 복제**입니다. 한쪽 DB가 다운돼도 다른 쪽의 기록은 살아남고, 스키마 변경이 한쪽에만 필요할 때 영향도가 없습니다.

**Q14. "JSON 파싱 실패"가 500이 아니라 400인 이유?**
> `HttpMessageNotReadableException` 핸들러가 명시적으로 400을 돌려주기 때문입니다(`GlobalExceptionHandler` 0번 핸들러). 없으면 최종 `Exception` fallback에 걸려 500이 나갔을 것입니다. 이는 **프론트 입력 오류**를 서버 오류로 혼동하지 않기 위한 구분입니다.

**Q15. Prod에서 `ddl-auto=validate`를 쓰는 이유?**
> 스키마 변경이 배포 순간 자동 반영되면 **데이터 손상 위험**이 있습니다. validate는 "코드와 스키마가 맞지 않으면 기동 거부"라 안전합니다. 단점은 최초 배포나 테이블 추가 시 수동 마이그레이션이 필요하다는 점 — 실제로 3.3절의 "missing table [customer]" 장애가 이 함정이었습니다.

---

## 12. 정리 — 오류 추적 체크리스트

배포 전:
- [ ] `JWT_SECRET`, `INTERNAL_AUTH_TOKEN` 환경변수화 확인.
- [ ] `logging.pattern.level`에 `traceId`, `spanId` 포함 확인.
- [ ] `/actuator/health`가 Nginx health 경로와 연결되는지.
- [ ] `docker compose ps` + `docker stats` 정상.
- [ ] `application-prod.yml`의 `ddl-auto: validate` 전제 하에 스키마가 준비됐는지.

장애 발생 시:
- [ ] 응답의 timestamp + 에러 메시지 확보.
- [ ] traceId 추출 → 양 서비스 로그 grep.
- [ ] `idempotency_keys` + `transaction` + `payment_intent` 세 테이블 교차 확인.
- [ ] `docker logs --since` 로 컨테이너 재시작 이력.
- [ ] `dmesg | grep -i oom` 시스템 레벨 사건 확인.
- [ ] Resilience4j 메트릭(`resilience4j_circuitbreaker_state`)로 회로 상태 확인.

재발 방지:
- [ ] 원인 `ErrorCode`가 없었다면 신규 추가 — 다음에 같은 장애는 WARN 한 줄로 끝나도록.
- [ ] 해결 과정은 `docs/history/*` 에 기록(0318 파일의 패턴 계승).
- [ ] 장기 추세는 Prometheus/Grafana 대시보드에 지표 패널 추가.

---

오류 추적은 "도구 하나"가 아니라 **예외 계층 + 로깅 규약 + DB 원장 + 헬스 + 알림 + 역사 문서**의 합주다. Keeping은 아직 Zipkin·Sentry·ELK를 붙이지 않았지만, traceId MDC와 원장 테이블, DLQ 알림 타입만으로도 지금까지의 장애(MSA 배포 초기 MySQL·환경변수·OOM·CI 인증 이슈)를 모두 잡아냈다. 이 문서는 그 경험을 기준점으로 삼아, 다음 장애가 왔을 때 처음부터 어떻게 움직일지를 정리한 가이드다.

## 관련 문서

- [[observability]] — 에러 추적 학습이 관측성 패턴으로 발전
