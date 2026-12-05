# QR 결제 시퀀스 다이어그램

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

## 전체 흐름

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

## 상태 변경 요약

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

---

## 단계별 코드 매핑

### Phase 0: 점주 앱 초기화 (QR 결제 이전)

| 순서 | 설명 | 위치 |
|:---:|------|------|
| - | 매장 메뉴 목록 조회 | 모놀리스 API (QR Service 아님) |

### Phase 1: QR 토큰 생성

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 1 | QR 토큰 생성 요청 | `qr-service/.../domain/qr/controller/QrController.java` | `createQrToken()` |
| 2 | QR Redis에 QrToken 저장 | `qr-service/.../domain/qr/service/QrTokenService.java` | `createQrToken()` |
| 3 | 토큰 정보 반환 | `qr-service/.../domain/qr/model/QrToken.java` | Entity |

### Phase 2: QR 스캔

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 4 | QR 스캔 요청 | `qr-service/.../domain/qr/controller/QrController.java` | `scanAndConsumeQr()` |
| 5 | QR Redis에서 QrToken 검증 | `qr-service/.../domain/qr/service/QrTokenService.java` | `getValidToken()` |
| 6 | QR Redis에서 QrToken 삭제 | `qr-service/.../domain/qr/repository/QrTokenRepository.java` | `deleteById()` |
| 7 | QR Redis에 QrScanSession 생성 | `qr-service/.../domain/qr/service/QrTokenService.java` | `scanAndConsumeQr()` |
| 8 | 세션 토큰 반환 | `qr-service/.../domain/qr/model/QrScanSession.java` | Entity |

### Phase 3: 결제 의도 생성

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 9 | 주문 정보 전송 (storeId + menuId + qty) | `qr-service/.../domain/intent/controller/PaymentIntentController.java` | `initiate()` |
| 10 | QR MySQL에 멱등성 키 기록 | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `beginOrLoad()` |
| 11 | QR Redis에서 세션 토큰 검증 | `qr-service/.../domain/qr/service/QrTokenService.java` | `getValidSession()` |
| 12 | **QR Redis에서 메뉴 캐시 조회** (MISS시 모놀리스) | `qr-service/.../acl/MenuClient.java` | `getMenus()` |
| 13 | 메뉴 유효성 검증 | `qr-service/.../domain/intent/service/PaymentIntentService.java` | `initiate()` |
| 14 | 총액 계산 (서버 가격 사용) | `qr-service/.../domain/intent/service/PaymentIntentService.java` | `initiate()` |
| 15 | QR MySQL에 PaymentIntent 생성 | `qr-service/.../domain/intent/service/PaymentIntentService.java` | `initiate()` |
| 16 | QR MySQL에 PaymentIntentItem 저장 (스냅샷) | `qr-service/.../domain/intent/model/PaymentIntentItem.java` | Entity |
| 17 | 모놀리스로 고객 알림 전송 | `qr-service/.../acl/NotificationClient.java` | `sendToCustomer()` |
| 18 | QR MySQL에 멱등성 키 완료 | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `complete()` |
| 19 | 응답 반환 | `qr-service/.../domain/intent/dto/PaymentIntentDetailResponse.java` | DTO |

### Phase 4: 결제 승인

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 20 | 결제 승인 요청 | `qr-service/.../domain/intent/controller/PaymentApprovalController.java` | `approve()` |
| 21 | QR MySQL에 멱등성 키 기록 | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `beginOrLoad()` |
| 22 | QR MySQL에서 PaymentIntent 조회 | `qr-service/.../domain/intent/repository/PaymentIntentRepository.java` | `findByPublicId()` |
| 23 | 모놀리스로 PIN 검증 | `qr-service/.../acl/CustomerClient.java` | `verifyPin()` |
| 24 | 모놀리스로 자금 캡처 | `qr-service/.../acl/WalletClient.java` | `capture()` |
| 25 | QR MySQL에 Intent 상태 변경 | `qr-service/.../domain/intent/model/PaymentIntent.java` | `markApproved()` |
| 26 | **QR Redis에서 가게 캐시 조회** | `qr-service/.../acl/StoreClient.java` | `getStore()` |
| 27 | 모놀리스로 점주 알림 전송 | `qr-service/.../acl/NotificationClient.java` | `sendToOwner()` |
| 28 | 모놀리스로 고객 알림 전송 | `qr-service/.../acl/NotificationClient.java` | `sendToCustomer()` |
| 29 | QR MySQL에 멱등성 키 완료 | `qr-service/.../domain/idempotency/service/IdempotencyService.java` | `complete()` |
| 30 | 응답 반환 | `qr-service/.../domain/intent/dto/PaymentIntentDetailResponse.java` | DTO |

### Phase 5: 에러 복구

| 순서 | 설명 | 파일 경로 | 메서드 |
|:---:|------|----------|--------|
| 31 | QR MySQL에서 UNCERTAIN Intent 조회 | `qr-service/.../domain/intent/repository/PaymentIntentRepository.java` | `findRecoveryTargets()` |
| 32 | 모놀리스에서 실제 결제 여부 확인 | `qr-service/.../acl/WalletClient.java` | `checkPaymentForRecovery()` |
| 33 | 모놀리스로 환불 처리 | `qr-service/.../acl/WalletClient.java` | `refundForRecovery()` |
| 34 | QR MySQL에 Intent 상태 변경 | `qr-service/.../domain/intent/service/PaymentRecoveryService.java` | `persistRecoveryResult()` |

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

---

## PaymentIntent 상태 전이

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
