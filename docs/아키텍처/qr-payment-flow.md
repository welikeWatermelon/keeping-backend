# QR 결제 전체 코드 흐름

사용자 흐름 순서대로 각 단계에서 어떤 파일의 어떤 메서드를 확인해야 하는지 정리합니다.

---

## 1단계: 고객이 QR 생성

> 고객이 앱에서 "QR 결제" 버튼을 누름

### 1.1 API 진입점

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../qr/controller/QrController.java` | 26~38라인 | `createQr()` |

```
POST /api/qr
Request Body: { walletId, mode, bindStoreId, ttlSeconds }
Header: X-Customer-Id
```

### 1.2 QR 토큰 생성 로직

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../qr/service/QrTokenService.java` | 27~57라인 | `createQrToken()` |

**처리 내용:**
- 30~35라인: 기존 QR 토큰이 있으면 삭제 (중복 방지)
- 37~51라인: 새 QR 토큰 생성 (UUID, walletId, customerId, expiresAt 등)
- 53라인: Redis에 저장 (`qrTokenRepository.save()`)

### 1.3 Redis 저장

| 파일 | 위치 | 설명 |
|------|------|------|
| `qr-service/.../qr/repository/QrTokenRepository.java` | - | Redis CrudRepository |
| `qr-service/.../qr/model/QrToken.java` | - | `@RedisHash("qrToken")`, TTL 180초 |

---

## 2단계: 점주가 QR 스캔 후 결제 시작 (initiate)

> 점주가 고객 QR을 스캔하고 주문 메뉴를 선택 후 "결제 시작" 버튼 클릭

### 2.1 API 진입점

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/controller/PaymentIntentController.java` | 26~45라인 | `initiate()` |

```
POST /cpqr/{qrTokenId}/initiate
Request Body: { storeId, orderItems: [{ menuId, quantity }] }
Header: Idempotency-Key, X-Owner-Id
```

### 2.2 결제 의도 생성 로직

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/service/PaymentIntentService.java` | 94~254라인 | `initiate()` |

**처리 순서:**

| 단계 | 라인 | 설명 |
|------|------|------|
| 1 | 100~108 | 요청 검증 (orderItems 비어있는지, storeId 있는지, idempotencyKey 있는지) |
| 2 | 110~140 | 멱등성 처리 (beginOrLoad, 이미 완료된 요청이면 replay 반환) |
| 3 | 148~161 | QR 토큰 검증 (Redis에서 조회, 만료/모드/매장 확인) |
| 4 | 163~180 | 메뉴 조회 및 검증 → **Monolith 호출** |
| 5 | 182~205 | PaymentIntent 엔티티 생성 및 저장 |
| 6 | 211~223 | PaymentIntentItem (메뉴 스냅샷) 저장 |
| 7 | 232~248 | 고객에게 알림 전송 → **Monolith 호출 (동기)** |
| 8 | 251 | 멱등성 완료 기록 |

### 2.3 메뉴 조회 (QR Service → Monolith)

**호출 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../acl/MenuClient.java` | 38~59라인 | `getMenus()` |

**수신 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `monolith/src/.../internal/controller/InternalMenuController.java` | 31~45라인 | `getMenusBatch()` |

```
POST /internal/menus/batch
Request Body: { menuIds: [1, 2, 3] }
Header: X-Internal-Auth
```

### 2.4 결제 요청 알림 발송 (동기)

**호출 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/service/PaymentIntentService.java` | 239~243라인 | `notificationClient.sendToCustomer()` 호출 |
| `qr-service/.../acl/NotificationClient.java` | 33~35라인 | `sendToCustomer()` |

**수신 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `monolith/src/.../internal/controller/InternalNotificationController.java` | 29~62라인 | `sendNotification()` |
| `monolith/src/.../notification/service/NotificationService.java` | 115~148라인 | `sendToCustomer()` |

**알림 처리 내용 (NotificationService):**
- 132~138라인: DB에 알림 저장 (`notificationRepository.saveAndFlush()`)
- 143라인: SSE/FCM으로 실시간 전송 (`sendNotificationWithStrategy()`)

---

## 3단계: 고객이 결제 승인 (approve)

> 고객이 알림을 받고 앱에서 PIN 입력 후 "결제 승인" 버튼 클릭

### 3.1 API 진입점

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/controller/PaymentApprovalController.java` | 28~57라인 | `approve()` |

```
POST /payments/{intentId}/approve
Request Body: { pin: "123456" }
Header: Idempotency-Key, X-Customer-Id
```

### 3.2 결제 승인 로직

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/service/PaymentIntentService.java` | 270~372라인 | `approve()` |

**처리 순서:**

| 단계 | 라인 | 설명 |
|------|------|------|
| 1 | 275~279 | 요청 검증 (idempotencyKey, PIN 있는지) |
| 2 | 282~317 | 멱등성 처리 |
| 3 | 319~333 | PaymentIntent 검증 (상태, 만료, 소유자) |
| 4 | 335~339 | PIN 검증 → **Monolith 호출** |
| 5 | 341~350 | 자금 캡처 (잔액 차감) → **Monolith 호출** |
| 6 | 353 | 상태 전이 (PENDING → APPROVED) |
| 7 | 363 | 알림 발송 (Saga Log로 비동기 발행) |
| 8 | 365~369 | 멱등성 완료 기록 |

### 3.3 PIN 검증 (QR Service → Monolith)

**호출 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../acl/CustomerClient.java` | 62~84라인 | `verifyPin()` |

**수신 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `monolith/src/.../internal/controller/InternalCustomerController.java` | 49~68라인 | `verifyPin()` |
| `monolith/src/.../auth/pin/service/PinAuthService.java` | 76~114라인 | `verify()` |

```
POST /internal/customers/{customerId}/pin-verify
Request Body: { pin: "123456" }
Header: X-Internal-Auth
```

**PIN 검증 로직 (PinAuthService.verify()):**
- 81~82라인: PIN 설정 여부 확인 (없으면 `PIN_NOT_SET` 예외)
- 87~89라인: 잠금 상태 확인 (잠겨있으면 `PIN_LOCKED` 예외)
- 92라인: BCrypt로 PIN 비교
- 93~103라인: 불일치 시 실패 카운트 증가, 5회 실패 시 5분 잠금
- 106~113라인: 일치 시 실패 카운트 초기화

### 3.4 자금 캡처 - 잔액 차감 (QR Service → Monolith)

**호출 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/service/PaymentIntentService.java` | 342~343라인 | `fundsService.capture()` 호출 |
| `qr-service/.../intent/service/FundsService.java` | 28~63라인 | `capture()` |
| `qr-service/.../acl/WalletClient.java` | 65~90라인 | `capture()` |

**수신 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `monolith/src/.../internal/controller/InternalWalletController.java` | 44~55라인 | `capture()` |
| `monolith/src/.../internal/service/InternalWalletService.java` | 71~148라인 | `capture()` |

```
POST /internal/wallets/{walletId}/stores/{storeId}/capture
Request Body: { walletId, storeId, customerId, amount, items: [...] }
Header: X-Internal-Auth
```

**자금 캡처 로직 (InternalWalletService.capture()):**

| 단계 | 라인 | 설명 |
|------|------|------|
| 1 | 78~86 | 엔티티 조회 (Wallet, Store, Customer) |
| 2 | 89~96 | 잔액 조회 + 행잠금 (3초 타임아웃) |
| 3 | 98~102 | 잔액 부족 확인 |
| 4 | 105 | 잔액 차감 (`balance.subtractBalance()`) |
| 5 | 108~116 | Transaction 생성 (거래 내역) |
| 6 | 119~142 | TransactionItem 생성 (거래 항목) |
| 7 | 147 | `FundsResponse.ok(transactionId)` 반환 |

**락 타임아웃 처리:**
- 93~96라인: `PessimisticLockException` / `LockTimeoutException` 발생 시 `FundsResponse.paymentInProgress()` 반환

### 3.5 에러 코드별 예외 처리 (QR Service)

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/service/PaymentIntentService.java` | 345~350라인 | `approve()` 내부 |

```java
if (!funds.isSufficient()) {
    String errorCode = funds.getErrorCode();
    if ("PAYMENT_IN_PROGRESS".equals(errorCode)) {
        throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
    } else if ("FUNDS_CHANGED_BY_OTHER_PAYMENT".equals(errorCode)) {
        throw new CustomException(ErrorCode.FUNDS_CHANGED_BY_OTHER_PAYMENT);
    }
    throw new CustomException(ErrorCode.FUNDS_INSUFFICIENT);
}
```

---

## 4단계: 결제 승인 알림 발송 (비동기 - Saga Log)

> 결제 승인 후 고객/점주에게 알림 발송

### 4.1 Saga Log 발행

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../intent/service/PaymentIntentService.java` | 374~404라인 | `publishApprovalNotifications()` |
| `qr-service/.../saga/service/SagaLogService.java` | 34~58라인 | `publish()` |

**처리 내용:**
- 381~388라인: 점주 알림 Saga Log 발행
- 391~398라인: 고객 알림 Saga Log 발행
- SagaLog 테이블에 `PENDING` 상태로 INSERT

### 4.2 OutboxProcessor (30초마다 실행)

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../saga/scheduler/OutboxProcessor.java` | 32~45라인 | `processPendingEvents()` |
| `qr-service/.../saga/scheduler/OutboxProcessor.java` | 76~106라인 | `processNotification()` |

**처리 순서:**
1. 34라인: PENDING 상태 이벤트 조회
2. 50라인: 상태를 `PROCESSING`으로 변경
3. 56라인: 이벤트 타입에 따라 처리 분기
4. 84~95라인: NotificationClient로 알림 전송
5. 98라인: 완료 시 `COMPLETED`로 변경

### 4.3 알림 전송 (OutboxProcessor → Monolith)

**호출 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `qr-service/.../acl/NotificationClient.java` | 33~42라인 | `sendToCustomer()` / `sendToOwner()` |

**수신 측:**

| 파일 | 위치 | 메서드 |
|------|------|--------|
| `monolith/src/.../internal/controller/InternalNotificationController.java` | 29~62라인 | `sendNotification()` |
| `monolith/src/.../notification/service/NotificationService.java` | 115~148라인 | `sendToCustomer()` |
| `monolith/src/.../notification/service/NotificationService.java` | 156~188라인 | `sendToOwner()` |

**NotificationService 알림 전송 전략 (228~258라인):**
- 236~239라인: SSE 연결 있으면 → 실시간 전송
- 244~247라인: 로그인 상태면 → FCM 푸시
- 249~251라인: 로그아웃 상태면 → 알림 전송 차단 (DB에만 저장)

---

## 전체 흐름 요약

```
[고객 앱]                    [QR Service]                    [Monolith]
    │                            │                               │
    │ 1. QR 생성 요청            │                               │
    │ POST /api/qr ──────────────>                               │
    │                            │ Redis에 QR 토큰 저장          │
    │ <────────────── QR 토큰 ID │                               │
    │                            │                               │
────────────────────────────────────────────────────────────────────────
    │                            │                               │
[점주 앱]                        │                               │
    │ 2. 결제 시작               │                               │
    │ POST /cpqr/{qr}/initiate ──>                               │
    │                            │ ── 메뉴 조회 ──────────────────>
    │                            │ <───── 메뉴 정보 ──────────────│
    │                            │                               │
    │                            │ PaymentIntent 저장 (MySQL)    │
    │                            │                               │
    │                            │ ── 고객 알림 (동기) ──────────>│
    │ <───── PaymentIntent ──────│                               │ FCM/SSE
    │                            │                               │
────────────────────────────────────────────────────────────────────────
    │                            │                               │
[고객 앱]                        │                               │
    │ (알림 수신)                │                               │
    │                            │                               │
    │ 3. 결제 승인               │                               │
    │ POST /payments/{id}/approve>                               │
    │                            │ ── PIN 검증 ─────────────────>│
    │                            │ <───── verified: true ────────│
    │                            │                               │
    │                            │ ── 자금 캡처 (잔액 차감) ────>│
    │                            │    + 락 획득 (3초 타임아웃)   │
    │                            │    + Transaction 생성         │
    │                            │ <───── transactionId ─────────│
    │                            │                               │
    │                            │ 상태 APPROVED로 변경          │
    │                            │ Saga Log 발행 (알림 이벤트)   │
    │                            │                               │
    │ <───── 결제 완료 응답 ─────│                               │
    │                            │                               │
────────────────────────────────────────────────────────────────────────
    │                            │                               │
    │                    [OutboxProcessor]                       │
    │                    (30초마다 실행)                          │
    │                            │ ── 점주 알림 ────────────────>│
    │                            │ ── 고객 알림 ────────────────>│ FCM/SSE
    │                            │                               │
```

---

## 파일 위치 요약

### QR Service

| 역할 | 파일 경로 |
|------|----------|
| QR 생성 API | `qr-service/.../qr/controller/QrController.java` |
| QR 토큰 관리 | `qr-service/.../qr/service/QrTokenService.java` |
| 결제 시작 API | `qr-service/.../intent/controller/PaymentIntentController.java` |
| 결제 승인 API | `qr-service/.../intent/controller/PaymentApprovalController.java` |
| 결제 로직 | `qr-service/.../intent/service/PaymentIntentService.java` |
| 자금 서비스 | `qr-service/.../intent/service/FundsService.java` |
| 고객 ACL | `qr-service/.../acl/CustomerClient.java` |
| 지갑 ACL | `qr-service/.../acl/WalletClient.java` |
| 메뉴 ACL | `qr-service/.../acl/MenuClient.java` |
| 알림 ACL | `qr-service/.../acl/NotificationClient.java` |
| Saga 로그 서비스 | `qr-service/.../saga/service/SagaLogService.java` |
| Outbox 프로세서 | `qr-service/.../saga/scheduler/OutboxProcessor.java` |

### Monolith

| 역할 | 파일 경로 |
|------|----------|
| 고객 Internal API | `monolith/src/.../internal/controller/InternalCustomerController.java` |
| 지갑 Internal API | `monolith/src/.../internal/controller/InternalWalletController.java` |
| 메뉴 Internal API | `monolith/src/.../internal/controller/InternalMenuController.java` |
| 알림 Internal API | `monolith/src/.../internal/controller/InternalNotificationController.java` |
| 자금 캡처 로직 | `monolith/src/.../internal/service/InternalWalletService.java` |
| PIN 검증 로직 | `monolith/src/.../auth/pin/service/PinAuthService.java` |
| 알림 서비스 | `monolith/src/.../notification/service/NotificationService.java` |
| 잔액 Repository | `monolith/src/.../wallet/repository/WalletStoreBalanceRepository.java` |

---

## 변경 이력

| 날짜 | 변경 내용 |
|------|----------|
| 2025-02-12 | 초기 문서 작성 |
