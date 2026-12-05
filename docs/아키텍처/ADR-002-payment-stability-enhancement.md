# ADR-002: 결제 시스템 안정성 강화

## 상태
Accepted

## 컨텍스트: Push 기반 아키텍처의 한계

[ADR-001](./ADR-001-push-based-caching.md)에서 Push 기반 캐싱을 도입했으나, 결제 경로의 안정성 문제가 남아 있었다.

```
[QR Service]                              [Monolith]
    │                                          │
    │◄─────── Webhook Push (Store/Menu) ──────│
    │                                          │
    │───────── Cache Miss Fallback ───────────►│
    │                                          │
    │═══════ 결제 API (capture/restore) ═════►│ ← 멱등성 미구현!
```

### 발견된 문제점

| 구간 | 상태 | 위험도 | 문제 |
|------|------|--------|------|
| QR 서비스 내부 멱등성 | ✅ 완벽 | - | - |
| **QR → 모놀리스 capture** | ❌ 미구현 | **Critical** | 네트워크 재시도 시 중복 결제 |
| Webhook 재시도 | ❌ 없음 | Medium | Fire-and-forget, 캐시 갱신 누락 가능 |
| /internal 경로 보안 | ❌ 없음 | Medium | Nginx에서 외부 노출 |
| 인증 실패 응답 | ⚠️ 500 | Low | 401 Unauthorized 권장 |

## 결정: 3단계 안정성 강화

### Phase 1: 결제 API 멱등성 보장 (Critical)

**문제**: QR Service → Monolith capture() 호출이 네트워크 타임아웃 후 재시도되면 포인트가 2번 차감될 수 있음.

**해결**: `Idempotency-Key` 헤더 기반 멱등성 게이트를 capture API에 추가.

- `FundsService`: `PaymentIntent.publicId` 기반 결정적 멱등성 키 생성 (동일 intent → 동일 키)
- `WalletClient`: `Idempotency-Key` 헤더 전송
- `InternalWalletController`: 헤더 수신
- `InternalWalletService.captureIdempotent()`: beginOrLoad → 본문 충돌 검증 → DONE이면 replay → IN_PROGRESS면 202 → 실제 처리 → complete

**반환 시나리오**:
- 최초 요청: `200 OK` + FundsResponse
- 재요청 (완료됨): `200 OK` + 기존 응답 재생 (중복 차감 없음)
- 동시 처리 중: `202 Accepted` + `Retry-After: 2`

### Phase 2: Webhook 재시도 로직

**문제**: Fire-and-forget 패턴으로 Webhook 실패 시 캐시 갱신 누락.

**해결**: `QrServiceWebhookPublisher`에 Spring `@Retryable` 적용.

- Store/Menu의 CUD 4개 메서드에 `@Retryable(maxAttempts=3, backoff=500ms×2)` + `@Recover`
- `try-catch` 제거 → 예외가 전파되어야 `@Retryable`이 재시도 트리거
- 최종 실패 시 `@Recover`에서 로그만 남김 (Cache Miss로 자동 복구)

### Phase 3: 내부 API 보안 강화

**문제**: `/internal` 경로가 Nginx에서 외부 노출 + 인증 실패 시 500 응답.

**해결**:
1. `nginx.conf`: `/internal` 경로 403 차단
2. `InternalApiAuthException` 전용 예외 클래스 생성
3. `GlobalExceptionHandler`: 401 응답 핸들러 추가
4. 모든 Internal*Controller의 `validateInternalAuth()`: `InternalApiAuthException` 사용

## 결과

| 항목 | 이전 | 이후 |
|------|------|------|
| capture 멱등성 | ❌ 중복 결제 위험 | ✅ 완벽 보장 |
| Webhook 재시도 | ❌ Fire-and-forget | ✅ 3회 자동 재시도 |
| /internal 보안 | ❌ 외부 노출 | ✅ Nginx 차단 |
| 인증 실패 응답 | 500 | 401 Unauthorized |

### 트레이드오프

| 항목 | 트레이드오프 |
|------|-------------|
| 멱등성 | DB에 IdempotencyKey 테이블 추가 → 저장 비용 증가 |
| Webhook 재시도 | 최대 3.5초 지연 가능 (500 + 1000 + 2000ms) |
| 보안 | 인증 토큰 관리 운영 부담 증가 |

## 구현 상세

- 멱등성 → [../기술패턴/concurrency-and-idempotency.md](../기술패턴/concurrency-and-idempotency.md)
- Webhook 재시도 / CB → [../기술패턴/resilience.md](../기술패턴/resilience.md)
- 내부 API 보안 → [./service-communication.md](./service-communication.md)

## 관련 문서

- [ADR-001: Push 기반 Redis 캐싱 아키텍처](./ADR-001-push-based-caching.md)
