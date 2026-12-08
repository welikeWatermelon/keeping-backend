---
title: QR 결제 흐름
tags: [아키텍처]
created: 2026-12-06
updated: 2026-12-06
---

# QR 결제 흐름

---

## 인프라 구조

```
┌─────────────────────────────────────┐     ┌─────────────────────────────────────┐
│           QR Service                │     │           Monolith                  │
│  ┌─────────┐      ┌─────────┐       │     │  ┌─────────┐      ┌─────────┐       │
│  │  Redis  │      │  MySQL  │       │     │  │  Redis  │      │  MySQL  │       │
│  │ (캐시)  │      │ (Intent)│       │     │  │         │      │ (원본)  │       │
│  └─────────┘      └─────────┘       │     │  └─────────┘      └─────────┘       │
│       ↑                ↑            │     │                        ↑            │
│   메뉴/가게        QrToken          │     │                   메뉴/가게         │
│   캐시            세션/Intent        │     │                   고객/지갑         │
└─────────────────────────────────────┘     └─────────────────────────────────────┘

캐시 동기화 시점:
- 점주가 메뉴/가게 정보 변경 시 (Webhook Push)
- 서버 재시작 시
- Cache Miss 발생 시 (Pull)
```

---

## 전체 시퀀스

```
[고객 앱]        [점주 앱]        [QR Service]       [QR Redis]       [QR MySQL]       [모놀리스]
    |                |                 |                 |                 |                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
    |                |                 |                 |                 |                 |
    |      [ Phase 0: 점주 앱 초기화 - QR 결제 이전 ]    |                 |                 |
    |                |                 |                 |                 |                 |
    |                | GET /api/stores/{storeId}/menus   |                 |                 |
    |                |------------------------------------------------------------------>|
    |                |                 |                 |                 | 매장 메뉴 목록  |
    |                |                 |                 |         [{menuId, name, price}...]|
    |                |<------------------------------------------------------------------|
    |                |                 |                 |                 |                 |
    |                | (앱 내부에 메뉴 목록 저장)        |                 |                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
    |                |                 |                 |                 |                 |
    |      [ Phase 1: QR 토큰 생성 ]   |                 |                 |                 |
    |                |                 |                 |                 |                 |
(1) | POST /api/qr   |                 |                 |                 |                 |
    |----------------------------->|                 |                 |                 |
    |                |                 |                 |                 |                 |
(2) |                |                 | QrToken 저장    |                 |                 |
    |                |                 | (TTL 10초)      |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |       OK        |                 |                 |
    |                |                 |<----------------|                 |                 |
    |                |                 |                 |                 |                 |
(3) | {tokenId, expiresAt}            |                 |                 |                 |
    |<-----------------------------|                 |                 |                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
    |                |                 |                 |                 |                 |
    |      [ Phase 2: QR 스캔 ]        |                 |                 |                 |
    |                |                 |                 |                 |                 |
(4) |                | POST /api/qr/{tokenId}/scan       |                 |                 |
    |                |---------------->|                 |                 |                 |
    |                |                 |                 |                 |                 |
(5) |                |                 | QrToken 검증    |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |    QrToken      |                 |                 |
    |                |                 |<----------------|                 |                 |
    |                |                 |                 |                 |                 |
(6) |                |                 | QrToken 삭제    |                 |                 |
    |                |                 | (재사용 방지)   |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |                 |                 |                 |
(7) |                |                 | QrScanSession   |                 |                 |
    |                |                 | 생성 (TTL 180초)|                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |                 |                 |                 |
(8) |                | {sessionToken}  |                 |                 |                 |
    |                |<----------------|                 |                 |                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
    |                |                 |                 |                 |                 |
    |      [ Phase 3: 결제 의도 생성 ] |                 |                 |                 |
    |                |                 |                 |                 |                 |
(9) |                | POST /cpqr/{sessionToken}/initiate|                 |                 |
    |                | {storeId, [{menuId, qty}...]}     |                 |                 |
    |                | (Idempotency-Key)                 |                 |                 |
    |                |---------------->|                 |                 |                 |
    |                |                 |                 |                 |                 |
(10)|                |                 | 멱등성 키 기록  |                 |                 |
    |                |                 | (IN_PROGRESS)   |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(11)|                |                 | 세션 토큰 검증  |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |  QrScanSession  |                 |                 |
    |                |                 |<----------------|                 |                 |
    |                |                 |                 |                 |                 |
(12)|                |                 | 메뉴 캐시 조회  |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |                 |                 |                 |
    |                |                 |   [캐시 HIT]    |                 |                 |
    |                |                 |  {menuId, name, |                 |                 |
    |                |                 |   price, active}|                 |                 |
    |                |                 |<----------------|                 |                 |
    |                |                 |                 |                 |                 |
    |                |                 |   [캐시 MISS 시]|                 |                 |
    |                |                 |   POST /internal/menus/batch      |                 |
    |                |                 |------------------------------------------------->|
    |                |                 |                 |                 |  메뉴 정보      |
    |                |                 |<-------------------------------------------------|
    |                |                 |   캐시 저장     |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |                 |                 |                 |
(13)|                |                 | 메뉴 유효성 검증|                 |                 |
    |                |                 | - 해당 매장 메뉴?                 |                 |
    |                |                 | - 활성화 상태?  |                 |                 |
    |                |                 | - 품절 여부?    |                 |                 |
    |                |                 |                 |                 |                 |
(14)|                |                 | 총액 계산       |                 |                 |
    |                |                 | (서버 가격 사용)|                 |                 |
    |                |                 |                 |                 |                 |
(15)|                |                 | PaymentIntent   |                 |                 |
    |                |                 | 생성 (PENDING)  |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(16)|                |                 | PaymentIntentItem                 |                 |
    |                |                 | 저장 (가격 스냅샷)                |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(17)|                |                 | POST /internal/notifications/send |                 |
    |                |                 | (고객 결제요청 알림)              |                 |
    |                |                 |------------------------------------------------->|
    |  결제 요청 알림 |                 |                 |                 |                 |
    |<-------------------------------------------------------------------------------|
    |                |                 |                 |                 |                 |
(18)|                |                 | 멱등성 키 완료  |                 |                 |
    |                |                 | (DONE)          |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(19)|                | {intentPublicId,|                 |                 |                 |
    |                |  amount, items} |                 |                 |                 |
    |                |<----------------|                 |                 |                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
    |                |                 |                 |                 |                 |
    |      [ Phase 4: 결제 승인 ]      |                 |                 |                 |
    |                |                 |                 |                 |                 |
(20)| POST /payments/{intentId}/approve|                 |                 |                 |
    | (Idempotency-Key, PIN)           |                 |                 |                 |
    |----------------------------->|                 |                 |                 |
    |                |                 |                 |                 |                 |
(21)|                |                 | 멱등성 키 기록  |                 |                 |
    |                |                 | (IN_PROGRESS)   |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(22)|                |                 | PaymentIntent   |                 |                 |
    |                |                 | 조회 및 상태검증|                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |  PaymentIntent  |                 |                 |
    |                |                 |<----------------------------------|                 |
    |                |                 |                 |                 |                 |
(23)|                |                 | POST /internal/customers/{id}/pin-verify           |
    |                |                 | (PIN 검증)      |                 |                 |
    |                |                 |------------------------------------------------->|
    |                |                 |                 |                 |  PIN 검증 성공  |
    |                |                 |<-------------------------------------------------|
    |                |                 |                 |                 |                 |
(24)|                |                 | POST /internal/wallets/{id}/stores/{id}/capture   |
    |                |                 | (자금 캡처)     |                 |                 |
    |                |                 | [Idempotency-Key]                 |                 |
    |                |                 |------------------------------------------------->|
    |                |                 |                 |                 | {transactionId} |
    |                |                 |<-------------------------------------------------|
    |                |                 |                 |                 |                 |
(25)|                |                 | Intent 상태변경 |                 |                 |
    |                |                 | (APPROVED)      |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(26)|                |                 | 가게 캐시 조회  |                 |                 |
    |                |                 |---------------->|                 |                 |
    |                |                 |  {storeName,    |                 |                 |
    |                |                 |   ownerId}      |                 |                 |
    |                |                 |<----------------|                 |                 |
    |                |                 |                 |                 |                 |
(27)|                |                 | POST /internal/notifications/send |                 |
    |                |                 | (점주 결제완료 알림)              |                 |
    |                |                 |------------------------------------------------->|
    |                | 결제 완료 알림  |                 |                 |                 |
    |                |<----------------------------------------------------------------------|
    |                |                 |                 |                 |                 |
(28)|                |                 | POST /internal/notifications/send |                 |
    |                |                 | (고객 결제완료 알림)              |                 |
    |                |                 |------------------------------------------------->|
    |  결제 완료 알림 |                 |                 |                 |                 |
    |<-------------------------------------------------------------------------------|
    |                |                 |                 |                 |                 |
(29)|                |                 | 멱등성 키 완료  |                 |                 |
    |                |                 | (DONE)          |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
(30)| {status: APPROVED}               |                 |                 |                 |
    |<-----------------------------|                 |                 |                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
    |                |                 |                 |                 |                 |
    |      [ Phase 5: 에러 복구 - 타임아웃 발생 시 ]     |                 |                 |
    |                |                 |                 |                 |                 |
    |                |        @Scheduled(10초 간격)      |                 |                 |
    |                |                 |                 |                 |                 |
(31)|                |                 | UNCERTAIN Intent|                 |                 |
    |                |                 | 조회            |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |   복구 대상 목록|                 |                 |
    |                |                 |<----------------------------------|                 |
    |                |                 |                 |                 |                 |
(32)|                |                 | GET /internal/payments/check      |                 |
    |                |                 | (실제 결제 여부 확인)             |                 |
    |                |                 |------------------------------------------------->|
    |                |                 |                 |     {exists: true, transactionId}|
    |                |                 |<-------------------------------------------------|
    |                |                 |                 |                 |                 |
(33)|                |                 | POST /internal/wallets/{id}/refund|                 |
    |                |                 | (환불 처리)     |                 |                 |
    |                |                 | [Idempotency-Key]                 |                 |
    |                |                 |------------------------------------------------->|
    |                |                 |                 |                 | {success: true} |
    |                |                 |<-------------------------------------------------|
    |                |                 |                 |                 |                 |
(34)|                |                 | Intent 상태변경 |                 |                 |
    |                |                 | (ROLLED_BACK)   |                 |                 |
    |                |                 |---------------------------------->|                 |
    |                |                 |                 |                 |                 |
====|================|=================|=================|=================|=================|====
```

---

## Phase별 코드 매핑

### Phase 0: 점주 앱 초기화

| 순서 | 설명 | 위치 |
|:---:|------|------|
| - | 매장 메뉴 목록 조회 | 모놀리스 API (QR Service 아님) |

### Phase 1: QR 토큰 생성

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 1 | QR 생성 요청 `POST /api/qr` | `qr-service/.../qr/controller/QrController.java` | `createQr()` |
| 2 | 기존 토큰 삭제 후 새 QrToken 생성, Redis 저장 (TTL 180초) | `qr-service/.../qr/service/QrTokenService.java` | `createQrToken()` |
| 3 | 토큰 정보 반환 | `qr-service/.../qr/model/QrToken.java` | Entity (`@RedisHash("qrToken")`) |

### Phase 2: QR 스캔

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 4 | QR 스캔 요청 `POST /api/qr/{tokenId}/scan` | `qr-service/.../qr/controller/QrController.java` | `scanAndConsumeQr()` |
| 5 | Redis에서 QrToken 검증 | `qr-service/.../qr/service/QrTokenService.java` | `getValidToken()` |
| 6 | Redis에서 QrToken 삭제 (재사용 방지) | `qr-service/.../qr/repository/QrTokenRepository.java` | `deleteById()` |
| 7 | Redis에 QrScanSession 생성 (TTL 180초) | `qr-service/.../qr/service/QrTokenService.java` | `scanAndConsumeQr()` |
| 8 | 세션 토큰 반환 | `qr-service/.../qr/model/QrScanSession.java` | Entity |

### Phase 3: 결제 의도 생성

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 9 | 주문 정보 전송 `POST /cpqr/{sessionToken}/initiate` | `qr-service/.../intent/controller/PaymentIntentController.java` | `initiate()` |
| 10 | 멱등성 키 기록 (IN_PROGRESS) | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `beginOrLoad()` |
| 11 | 세션 토큰 검증 | `qr-service/.../qr/service/QrTokenService.java` | `getValidSession()` |
| 12 | 메뉴 캐시 조회 (MISS 시 `/internal/menus/batch` 호출) | `qr-service/.../acl/MenuClient.java` | `getMenus()` |
| 13 | 메뉴 유효성 검증 (매장 소속·활성화·품절 확인) | `qr-service/.../intent/service/PaymentIntentService.java` | `initiate()` |
| 14 | 총액 계산 (서버 가격 사용) | `qr-service/.../intent/service/PaymentIntentService.java` | `initiate()` |
| 15 | PaymentIntent 생성 (PENDING) | `qr-service/.../intent/service/PaymentIntentService.java` | `initiate()` |
| 16 | PaymentIntentItem 저장 (가격 스냅샷) | `qr-service/.../domain/intent/model/PaymentIntentItem.java` | Entity |
| 17 | 고객에게 결제 요청 알림 전송 (동기) → 모놀리스 | `qr-service/.../acl/NotificationClient.java` | `sendToCustomer()` |
| 18 | 멱등성 키 완료 (DONE) | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `complete()` |
| 19 | 응답 반환 | `qr-service/.../domain/intent/dto/PaymentIntentDetailResponse.java` | DTO |

**모놀리스 수신 (Phase 3):**

| 역할 | 파일 경로 | 메서드 |
|------|----------|--------|
| 메뉴 조회 `POST /internal/menus/batch` | `monolith/.../internal/controller/InternalMenuController.java` | `getMenusBatch()` |
| 고객 알림 수신 `POST /internal/notifications/send` | `monolith/.../internal/controller/InternalNotificationController.java` | `sendNotification()` |
| 알림 저장 + SSE/FCM 전송 | `monolith/.../notification/service/NotificationService.java` | `sendToCustomer()` |

### Phase 4: 결제 승인

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 20 | 결제 승인 요청 `POST /payments/{intentId}/approve` | `qr-service/.../intent/controller/PaymentApprovalController.java` | `approve()` |
| 21 | 멱등성 키 기록 (IN_PROGRESS) | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `beginOrLoad()` |
| 22 | PaymentIntent 조회 및 상태·만료·소유자 검증 | `qr-service/.../domain/intent/repository/PaymentIntentRepository.java` | `findByPublicId()` |
| 23 | PIN 검증 → 모놀리스 `POST /internal/customers/{id}/pin-verify` | `qr-service/.../acl/CustomerClient.java` | `verifyPin()` |
| 24 | 자금 캡처 (잔액 차감) → 모놀리스 `POST /internal/wallets/{id}/stores/{id}/capture` | `qr-service/.../acl/WalletClient.java` | `capture()` |
| 25 | Intent 상태 PENDING → APPROVED | `qr-service/.../domain/intent/model/PaymentIntent.java` | `markApproved()` |
| 26 | 가게 캐시 조회 (ownerId 추출) | `qr-service/.../acl/StoreClient.java` | `getStore()` |
| 27 | 점주 결제 완료 알림 → 모놀리스 | `qr-service/.../acl/NotificationClient.java` | `sendToOwner()` |
| 28 | 고객 결제 완료 알림 → 모놀리스 | `qr-service/.../acl/NotificationClient.java` | `sendToCustomer()` |
| 29 | 멱등성 키 완료 (DONE) | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `complete()` |
| 30 | 응답 반환 `{status: APPROVED}` | `qr-service/.../domain/intent/dto/PaymentIntentDetailResponse.java` | DTO |

**모놀리스 수신 (Phase 4):**

| 역할 | 파일 경로 | 메서드 |
|------|----------|--------|
| PIN 검증 | `monolith/.../internal/controller/InternalCustomerController.java` | `verifyPin()` |
| PIN 검증 로직 (BCrypt, 5회 실패 시 5분 잠금) | `monolith/.../auth/pin/service/PinAuthService.java` | `verify()` |
| 자금 캡처 수신 | `monolith/.../internal/controller/InternalWalletController.java` | `capture()` |
| 잔액 조회+행잠금(3초 타임아웃) → 차감 → Transaction 생성 | `monolith/.../internal/service/InternalWalletService.java` | `capture()` |
| 점주·고객 알림 | `monolith/.../notification/service/NotificationService.java` | `sendToOwner()` / `sendToCustomer()` |

**자금 캡처 에러 분기:**

```java
// qr-service: FundsService.capture() 이후
if (!funds.isSufficient()) {
    String errorCode = funds.getErrorCode();
    if ("PAYMENT_IN_PROGRESS".equals(errorCode)) {
        throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);       // 락 타임아웃
    } else if ("FUNDS_CHANGED_BY_OTHER_PAYMENT".equals(errorCode)) {
        throw new CustomException(ErrorCode.FUNDS_CHANGED_BY_OTHER_PAYMENT);
    }
    throw new CustomException(ErrorCode.FUNDS_INSUFFICIENT);
}
```

### Phase 5: 에러 복구

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 31 | UNCERTAIN Intent 조회 (`@Scheduled` 10초 간격) | `qr-service/.../domain/intent/repository/PaymentIntentRepository.java` | `findRecoveryTargets()` |
| 32 | 모놀리스에서 실제 결제 여부 확인 `GET /internal/payments/check` | `qr-service/.../acl/WalletClient.java` | `checkPaymentForRecovery()` |
| 33 | 결제 확인 시 환불 처리 `POST /internal/wallets/{id}/refund` | `qr-service/.../acl/WalletClient.java` | `refundForRecovery()` |
| 34 | Intent 상태 UNCERTAIN → ROLLED_BACK | `qr-service/.../domain/intent/service/PaymentRecoveryService.java` | `persistRecoveryResult()` |

---

## 상태 전이

### IdempotencyKey 상태 변경

| 순서 | 테이블 | 변경 | 설명 |
|:---:|--------|------|------|
| 10 | IdempotencyKey | status: **IN_PROGRESS** (생성) | 결제 의도 생성 요청 시작 |
| 18 | IdempotencyKey | status: IN_PROGRESS → **DONE** | 결제 의도 생성 완료 |
| 21 | IdempotencyKey | status: **IN_PROGRESS** (생성) | 결제 승인 요청 시작 |
| 29 | IdempotencyKey | status: IN_PROGRESS → **DONE** | 결제 승인 완료 |

### PaymentIntent 상태 변경

| 순서 | 테이블 | 변경 | 설명 |
|:---:|--------|------|------|
| 15 | PaymentIntent | status: **PENDING** (생성) | 결제 의도 생성 |
| 25 | PaymentIntent | status: PENDING → **APPROVED** | 결제 승인 성공 |
| (24 실패 시) | PaymentIntent | status: PENDING → **UNCERTAIN** | 자금 캡처 타임아웃 |
| 34 | PaymentIntent | status: UNCERTAIN → **ROLLED_BACK** | 복구 완료 |

### 상태 변경 흐름도

```
[Phase 3: 결제 의도 생성]

IdempotencyKey                    PaymentIntent
     │                                 │
(10) ●─── IN_PROGRESS                  │
     │                                 │
     │                            (15) ●─── PENDING
     │                                 │
(18) ●─── DONE                         │
     │                                 │


[Phase 4: 결제 승인]

IdempotencyKey                    PaymentIntent
     │                                 │
(21) ●─── IN_PROGRESS                  │
     │                                 │
     │    ┌─────── 성공 ───────┐       │
     │    │                    │       │
     │    │               (25) ●─── APPROVED
     │    │                    │       │
(29) ●─── DONE                 │       │
     │    │                    │       │
     │    └────────────────────┘       │
     │                                 │
     │    ┌─────── 실패 (타임아웃) ────┐│
     │    │                    │       │
     │    │               (24) ●─── UNCERTAIN
     │    │                    │       │
     │    └────────────────────┘       │


[Phase 5: 복구]

                              PaymentIntent
                                   │
                              (34) ●─── ROLLED_BACK
                                   │
```

### PaymentIntent 전체 상태 다이어그램

```
                                    +------------------+
                                    |                  |
                    +-------------->|    DECLINED      |  (잔액 부족)
                    |               |                  |
                    |               +------------------+
                    |
                    |               +------------------+
                    |               |                  |
                    +-------------->|    CANCELED      |  (사용자 취소)
                    |               |                  |
+----------+        |               +------------------+
|          |        |
| PENDING  |--------+               +------------------+
|          |        |               |                  |
+----------+        +-------------->|    EXPIRED       |  (3분 타임아웃)
     |              |               |                  |
     |              |               +------------------+
     |              |
     |              |               +------------------+        +------------------+
     |              |               |                  |        |                  |
     |              +-------------->|   UNCERTAIN      |------->|   ROLLED_BACK    |
     |                              |                  |        |                  |
     |                              +------------------+        +------------------+
     |                                 (네트워크 에러)              (복구 완료)
     |
     |                              +------------------+
     |                              |                  |
     +----------------------------->|    APPROVED      |  (결제 성공)
                                    |                  |
                                    +------------------+
```

---

## 데이터 저장소 분리

### QR Service

| 저장소 | 데이터 | TTL |
|--------|--------|-----|
| **QR Redis** | QrToken | 10초 |
| **QR Redis** | QrScanSession | 180초 |
| **QR Redis** | 메뉴 캐시 (MenuResponse) | 설정에 따름 |
| **QR Redis** | 가게 캐시 (StoreResponse) | 설정에 따름 |
| **QR MySQL** | PaymentIntent | - |
| **QR MySQL** | PaymentIntentItem | - |
| **QR MySQL** | IdempotencyKey | - |

### Monolith

| 저장소 | 데이터 |
|--------|--------|
| **Monolith MySQL** | Menu (원본) |
| **Monolith MySQL** | Store (원본) |
| **Monolith MySQL** | Customer |
| **Monolith MySQL** | Wallet |
| **Monolith MySQL** | Transaction |

두 서비스의 Redis와 MySQL은 물리적으로 분리된 별개 인스턴스다. 서비스 간 데이터 동기화는 REST/Webhook(`X-Internal-Auth`)으로만 이뤄진다.

---

## 캐시 동기화

```
[모놀리스]                              [QR Service]
    |                                        |
    | 점주가 메뉴 수정                         |
    |                                        |
    | POST /webhook/menu-updated             |
    |--------------------------------------->|
    |                                        | QR Redis 캐시 갱신
    |                                        |

[서버 재시작 시]

[QR Service]                            [모놀리스]
    |                                        |
    | 서버 시작                               |
    |                                        |
    | GET /internal/menus/all                |
    |--------------------------------------->|
    |                    전체 메뉴 목록        |
    |<---------------------------------------|
    | QR Redis에 캐시 저장                    |
    |                                        |
```

캐시 전략(`NONE` / `CACHE_ASIDE` / `WRITE_THROUGH`)과 Warming 상세는 `docs/기술패턴/caching.md` 참조.

---

## 파일 위치 요약

### QR Service

| 역할 | 파일 경로 |
|------|----------|
| QR 생성·스캔 API | `qr-service/.../qr/controller/QrController.java` |
| QR 토큰 관리 | `qr-service/.../qr/service/QrTokenService.java` |
| QR 토큰 모델 | `qr-service/.../qr/model/QrToken.java` |
| 세션 모델 | `qr-service/.../qr/model/QrScanSession.java` |
| QR 토큰 Repository | `qr-service/.../qr/repository/QrTokenRepository.java` |
| 결제 시작 API | `qr-service/.../intent/controller/PaymentIntentController.java` |
| 결제 승인 API | `qr-service/.../intent/controller/PaymentApprovalController.java` |
| 결제 의도 로직 | `qr-service/.../intent/service/PaymentIntentService.java` |
| 자금 서비스 | `qr-service/.../intent/service/FundsService.java` |
| 복구 서비스 | `qr-service/.../domain/intent/service/PaymentRecoveryService.java` |
| Intent Repository | `qr-service/.../domain/intent/repository/PaymentIntentRepository.java` |
| 고객 ACL | `qr-service/.../acl/CustomerClient.java` |
| 지갑 ACL | `qr-service/.../acl/WalletClient.java` |
| 메뉴 ACL | `qr-service/.../acl/MenuClient.java` |
| 가게 ACL | `qr-service/.../acl/StoreClient.java` |
| 알림 ACL | `qr-service/.../acl/NotificationClient.java` |
| 멱등성 서비스 | `qr-service/.../domain/idempotency/service/IdempotencyService.java` |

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
