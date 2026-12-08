---
title: ACL 패턴 (Anti-Corruption Layer)
tags: [기술패턴]
created: 2026-12-06
updated: 2026-12-06
---

# ACL 패턴 (Anti-Corruption Layer)

## 1. 배경

DDD의 **Anti-Corruption Layer**는 두 바운디드 컨텍스트가 만날 때 **한쪽의 모델이 다른 쪽을 오염시키지 않도록 경계를 두는 계층**이다. MSA에서는 이 경계가 네트워크를 가로지르므로 ACL은 추가로 타임아웃·서킷브레이커·캐시·정규화 같은 **장애 격리 장치**도 함께 담게 된다.

qr-service에서 monolith를 부르는 모든 통신은 `qr/acl/` 패키지를 반드시 거친다. 결제 도메인 모델이 monolith의 DTO 구조에 직접 묶이지 않고, 통신 실패의 파편도 도메인 계층까지 올라오지 않는다.

## 2. 구조

```
qr-service/src/main/java/com/ssafy/keeping/qr/acl/
├── WalletClient.java         ── monolith /internal/wallets/*     [strict CB]
├── CustomerClient.java       ── /internal/customers/*            [default CB]
├── StoreClient.java          ── /internal/stores/* (캐시 우선)    [default CB]
├── MenuClient.java           ── /internal/menus/*  (캐시 우선)    [default CB]
├── NotificationClient.java   ── /internal/notifications/send     [lenient CB]
├── cache/
│   ├── StoreCacheRepository.java
│   └── MenuCacheRepository.java
├── warming/
│   └── CacheWarmingService.java   ── 기동 시 전량 프리로드
└── webhook/
    └── CacheWebhookController.java ── monolith PUSH 수신
```

```
┌────────────────────── qr-service ──────────────────────┐
│ domain (PaymentIntent, QrToken ...)                    │
│     ↑                                                  │
│ ┌───┴────────── acl ───────────────────────────────┐  │
│ │ Clients (Wallet / Customer / Store / Menu / Noti)│  │
│ │   + Resilience4j CB/Retry (strict/default/…)     │  │
│ │   + 용도별 RestTemplate (read/write/recovery)    │  │
│ │                                                  │  │
│ │ cache/StoreCacheRepository  ◄── Redis            │  │
│ │ warming/CacheWarmingService  (startup 프리로드)  │  │
│ │ webhook/CacheWebhookController (PUSH 수신)       │  │
│ └──────────────────────────────────────────────────┘  │
│                ↓ X-Internal-Auth + REST                │
└────────────────────────────────────────────────────────┘
                          ▼
                 monolith /internal/*
```

## 3. 각 Client의 역할

### WalletClient — 자금 이동 (strict)

- `getBalance(...)` — 읽기, `restTemplate` (재시도 3회)
- `capture(..., idempotencyKey)` — 쓰기, `writeRestTemplate` (재시도 1회, fail-fast)
- `restore(...)` — 쓰기
- `refund(...)` — 쓰기 (멱등성 키 필수)
- `checkPaymentForRecovery(...)`, `refundForRecovery(...)` — 복구 스케줄러 전용, `recoveryRestTemplate` (10초)

장애 반응: 타임아웃/서킷 OPEN → `PaymentIntent`가 UNCERTAIN 전이 → 별도 스케줄러가 복구. 자세한 내용은 [[resilience]].

### CustomerClient — 인증 (default)

- `verifyPin(customerId, pin)` — 결제 승인 시 PIN 위임.
- `getCustomer(customerId)` — 고객 정보.

Fallback: 예외 → 결제 차단. 안전이 우선.

### StoreClient / MenuClient — 카탈로그 조회 (default + cache)

```
StoreClient.getStore(id)
   ├─ cache/StoreCacheRepository.findById(id)
   │    ├─ HIT  → 즉시 반환 (monolith 호출 없음)
   │    └─ MISS → monolith /internal/stores/{id} + cache SET
   └─ 반환
```

3가지 캐시 모드(NONE/PULL/PUSH) 중 `CACHE_MODE` 환경변수로 선택. 상세: [[caching]].

### NotificationClient — 알림 (lenient)

- `sendToCustomer(...)`, `sendToOwner(...)`
- **실패해도 본 비즈니스에 영향 없음**. Fallback에서 로그만 남기고 return (예외 미발생).
- `@Retry` lenient(`maxAttempts: 2`) 설정이 있지만 fallback이 예외를 삼키므로, 재시도 횟수는 Circuit Breaker OPEN 판정 input으로만 활용되는 구조.

## 4. 서킷브레이커·캐시·워밍의 조합

| 요소 | 적용 Client | 효과 |
|---|---|---|
| Circuit Breaker (strict) | Wallet | 결제 민감 → 40% 실패만 나도 차단 |
| Circuit Breaker (default) | Customer/Store/Menu | 50% 기준 |
| Circuit Breaker (lenient) | Notification | 70%까지 용인 |
| 캐시 Warming | Store/Menu | 기동 직후 Cold Start 없음 |
| PUSH Webhook | Store/Menu | monolith 변경을 즉시 반영 |
| Fallback | 전 클라이언트 | 예외 또는 로그 삼킴 결정이 분명 |

결과적으로:

- monolith 지연/중단 시 **조회(캐시)**는 계속 가능.
- **알림**은 실패해도 결제가 진행됨.
- **자금 쓰기**만 엄격하게 빨리 실패하고 UNCERTAIN으로 스케줄러에 위임.

## 5. 변경 영향 격리

monolith가 `storeName` → `name`으로 필드를 리네이밍했다고 가정하자.

- qr-service 도메인은 `acl.dto.StoreResponse` 같은 ACL 전용 DTO만 본다.
- 변경 흡수는 `StoreClient`의 역직렬화 매핑 한 곳에서 끝난다.
- 더 강한 방어가 필요하면 **Contract Testing**([[contract-testing]])이 빌드 단계에서 괴리를 잡아낸다.

도메인 패키지에 monolith DTO를 직접 import하는 코드가 나타난다면 ACL 경계가 깨진 것이다.

## 6. 관련 문서

- [[resilience]] — CB/Retry/복구 스케줄러 상세
- [[caching]] — PUSH/PULL/NONE 모드
- [[contract-testing]] — 계약 기반 호환성 보장
- [[service-communication]] — /internal 엔드포인트 전체 목록
- [[overview]] — overview의 서비스 간 통신 구조를 ACL 패턴이 구체화
- [[01-qr-service-separation-and-caching]] — QR 분리 학습에서 ACL 패턴 도출
