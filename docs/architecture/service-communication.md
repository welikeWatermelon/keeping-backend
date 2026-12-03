# 서비스 간 통신

## 1. 개요

Keeping의 서비스 간 통신은 두 축이다.

- **동기 REST (ACL 계층)**: `qr-service → monolith`. 자금 캡처, PIN 검증, 매장·메뉴 조회, 알림 발송.
- **Webhook Push**: `monolith → qr-service`. Store/Menu CUD 시 캐시 갱신(fire-and-forget).

```
┌──────── monolith :8080 ────────┐
│ /internal/* (qr-service 호출처) │
│ QrServiceWebhookPublisher ─┐   │
└────────────────────┬───────┼───┘
                     │       │ POST /internal/cache/*
            REST     │       ▼
                     │  ┌──────── qr-service :8082 ──┐
                     └──▶ acl/ (WalletClient 등)     │
                        │ Resilience4j 3등급 CB+Retry│
                        │ IdempotencyService         │
                        └───────────────────────────┘
```

## 2. ACL 계층 (qr-service)

패키지: `qr-service/src/main/java/com/ssafy/keeping/qr/acl/`

| 클라이언트 | 용도 | CB 프로필 | RestTemplate |
|---|---|---|---|
| `WalletClient` | 잔액 조회·캡처·복원·환불 | strict | write/read/recovery |
| `CustomerClient` | 고객 조회, PIN 검증 | default | read |
| `StoreClient` | 매장 조회 (캐시 우선) | default | read |
| `MenuClient` | 메뉴 조회·배치 | default | read |
| `NotificationClient` | 알림 발송 | lenient | read |

상세 설계는 [../patterns/acl-pattern.md](../patterns/acl-pattern.md), 회복탄력성은 [../patterns/resilience.md](../patterns/resilience.md).

## 3. `/internal` API 엔드포인트

모든 요청에 **`X-Internal-Auth: {INTERNAL_AUTH_TOKEN}`** 헤더 필수. 기본값은 `internal-service-token-12345` 지만 프로덕션에서는 환경변수 `INTERNAL_AUTH_TOKEN`으로 반드시 오버라이드해야 한다. Nginx는 외부로부터의 `/internal/*`을 **403**으로 차단하고, 애플리케이션 컨트롤러에서 한 번 더 토큰을 검증한다.

### 3.1 인바운드: qr-service → monolith

| 메서드 | 경로 | 멱등성 | 비고 |
|---|---|---|---|
| GET | `/internal/customers/{customerId}` | - | 고객 조회 |
| POST | `/internal/customers/{customerId}/pin-verify` | - | PIN 검증 |
| GET | `/internal/wallets/{walletId}/stores/{storeId}/balance` | - | 잔액 조회 |
| POST | `/internal/wallets/{walletId}/stores/{storeId}/capture` | ○ `Idempotency-Key` | 자금 캡처 |
| POST | `/internal/wallets/{walletId}/stores/{storeId}/restore` | - | 캡처 복원 |
| POST | `/internal/wallets/{walletId}/refund` | ○ `Idempotency-Key` | 환불 |
| GET | `/internal/payments/check?idempotencyKey=` | - | 결제 존재 여부(복구용) |
| GET | `/internal/stores/{storeId}`, `/internal/stores/all` | - | 매장 단건/전량 |
| GET | `/internal/menus/{menuId}` | - | 메뉴 단건 |
| POST | `/internal/menus/batch` | - | 메뉴 배치 조회 |
| GET | `/internal/menus/all` | - | 메뉴 전체(캐시 워밍용) |
| POST | `/internal/notifications/send` | - | 알림 발송 |

### 3.2 아웃바운드: monolith → qr-service (Webhook)

| 메서드 | 경로 | 비고 |
|---|---|---|
| POST | `{qr-service.url}/internal/cache/stores/{storeId}` | Store CUD 반영. body=null이면 캐시 삭제 |
| POST | `{qr-service.url}/internal/cache/menus/{menuId}` | Menu CUD 반영 |

## 4. X-Internal-Auth 검증

```
외부 요청 /internal/* ──→ Nginx ──→ 403 Forbidden (차단)
내부 호출 /internal/* + X-Internal-Auth ──→ 컨트롤러 validateInternalAuth()
   ├─ 토큰 불일치 → InternalApiAuthException(401)
   └─ 일치 → 정상 처리
```

`internal.auth-token` 설정값은 두 서비스에서 **반드시 동일**해야 한다.

## 5. 캐시 Webhook (WRITE_THROUGH)

### 5.1 발행 쪽(monolith) — `QrServiceWebhookPublisher`

```
StoreService.createStore/update/delete
   └─ publishStoreUpdate(store)  @Async("webhookExecutor")
        └─ @Retryable(500ms → 1s → 2s, 3회)
             └─ POST {qr-service.url}/internal/cache/stores/{id}
                   @Recover  실패 시 로그만 (fire-and-forget)
```

- 토글: `qr-service.webhook.enabled=false` 로 OFF 가능.
- 비즈니스 영향 없음 — 캐시 불일치는 다음 CUD 또는 Cache Miss 시 자동 복구.

### 5.2 수신 쪽(qr-service) — `CacheWebhookController`

```
POST /internal/cache/stores/{storeId}
   ├─ X-Internal-Auth 검증
   ├─ body == null → Redis DEL
   └─ body 존재 → Redis SET
```

자세한 내용: [../patterns/caching.md](../patterns/caching.md).

## 6. 장애 처리 개요

- qr-service의 ACL 호출은 **Circuit Breaker + Retry + 용도별 RestTemplate**로 격리. 자세히는 [../patterns/resilience.md](../patterns/resilience.md).
- `FundsService.capture()`가 타임아웃·서킷 오픈으로 실패하면 Intent는 **UNCERTAIN** 상태로 전이되고, `PaymentRecoveryService`(10초 주기)가 자동 복구한다. 복구 API는 `/internal/payments/check`, `/internal/wallets/{id}/refund` 사용.
- monolith webhook은 fire-and-forget이므로 캐시 일관성은 **Eventually Consistent**. 원자적 정합성이 필요하면 조회 시 모놀리스 호출로 폴백(`CACHE_MODE=CACHE_ASIDE/NONE`).

## 7. 멱등성

자금 캡처/환불은 `Idempotency-Key: <UUID>` 헤더 필수. 본문 SHA-256 해시 + 복합 유니크 제약으로 중복 요청을 판정하고, 동일 키 재요청은 저장된 응답 스냅샷을 200으로 replay한다. 자세히는 [../patterns/concurrency-and-idempotency.md](../patterns/concurrency-and-idempotency.md).

## 8. 관련 문서

- [overview.md](./overview.md), [jwt-authentication.md](./jwt-authentication.md), [qr-payment-flow.md](./qr-payment-flow.md), [nginx-gateway.md](./nginx-gateway.md)
- [../patterns/acl-pattern.md](../patterns/acl-pattern.md), [../patterns/resilience.md](../patterns/resilience.md), [../patterns/caching.md](../patterns/caching.md), [../patterns/concurrency-and-idempotency.md](../patterns/concurrency-and-idempotency.md)
