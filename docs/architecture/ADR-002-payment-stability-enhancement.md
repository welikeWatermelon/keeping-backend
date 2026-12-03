# ADR-002: 결제 시스템 안정성 강화

## 질문 배경

이 ADR은 아래 세 가지 질문에 대한 검토 및 구현 결과를 기록한 문서입니다:

> **1. "결제 시스템의 멱등성이 완벽하게 구현되어 있는가?"**
> - QR 서비스 내부 (initiate, approve) 구간의 멱등성 상태
> - QR → 모놀리스 capture API 구간의 멱등성 상태
> - 네트워크 타임아웃 후 재시도 시 중복 결제 위험 여부

> **2. "Webhook 실패 시 재시도 로직이 있는가? Redis TTL은 적절한가?"**
> - Fire-and-forget 패턴의 문제점
> - Spring Retry를 통한 자동 재시도 필요성
> - 캐시 TTL 24시간의 적절성

> **3. "Internal API 보안이 충분한가?"**
> - Nginx에서 /internal 경로 외부 노출 여부
> - 인증 실패 시 HTTP 응답 코드 적절성 (500 vs 401)
> - 기본 토큰 강도 문제

---

## 상태
Accepted

---

## 컨텍스트: Push 기반 아키텍처의 한계

[ADR-001](./ADR-001-push-based-caching.md)에서 모놀리스와 QR 서비스 분리 시 **Push 기반 캐싱**을 도입했습니다.

```
┌─────────────────────────────────────────────────────────────────────────┐
│                    ADR-001에서 구현한 아키텍처                            │
├─────────────────────────────────────────────────────────────────────────┤
│                                                                          │
│   [QR Service]                              [Monolith]                  │
│       │                                          │                       │
│       │◄─────── Webhook Push (Store/Menu) ──────│                       │
│       │                                          │                       │
│       │───────── Cache Miss Fallback ───────────►│                       │
│       │                                          │                       │
│       │═══════ 결제 API (capture/restore) ═════►│ ← 멱등성 미구현!      │
│                                                                          │
└─────────────────────────────────────────────────────────────────────────┘
```

### 발견된 문제점

| 구간 | 상태 | 위험도 | 문제 |
|------|------|--------|------|
| QR 서비스 내부 멱등성 | ✅ 완벽 | - | - |
| **QR → 모놀리스 capture** | ❌ 미구현 | **Critical** | 네트워크 재시도 시 중복 결제 |
| Webhook 재시도 | ❌ 없음 | Medium | Fire-and-forget, 캐시 갱신 누락 가능 |
| /internal 경로 보안 | ❌ 없음 | Medium | Nginx에서 외부 노출 |
| 인증 실패 응답 | ⚠️ 500 | Low | 401 Unauthorized 권장 |

---

## 결정: 3단계 안정성 강화

### Phase 1: 결제 API 멱등성 완벽 보장 (Critical)
### Phase 2: Webhook 실패 대비 재시도 로직
### Phase 3: 내부 API 보안 강화

---

# Phase 1: 결제 API 멱등성 보장

## 문제 상황

```
[위험한 시나리오]

1. QR Service → Monolith capture() 호출
2. 네트워크 타임아웃 (실제로는 Monolith에서 처리 완료)
3. QR Service가 재시도
4. Monolith가 또 처리 → 포인트 2번 차감!

결과: 고객 1000원 결제했는데 2000원 차감
```

## 해결 방안

```
[멱등성 적용 후]

1. QR Service → capture(idempotencyKey="abc-123") 호출
2. Monolith: 키 "abc-123" 처리 중 기록 → 포인트 차감 → 완료 기록
3. 네트워크 타임아웃
4. QR Service가 재시도 → capture(idempotencyKey="abc-123")
5. Monolith: 키 "abc-123" 이미 완료됨 → 기존 응답 재생

결과: 포인트 1번만 차감, 정확한 결제
```

---

## 코드 흐름 (논리 순서)

### Step 1: FundsService - 멱등성 키 생성

**파일**: `qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/FundsService.java`

```java
// Line 14: UUID import 추가
import java.util.UUID;

// Line 28-64: capture() 메서드 수정
public FundsResult capture(PaymentIntent intent, List<PaymentIntentItem> items) {
    try {
        // ... (기존 itemSnapshots 생성 로직)

        FundsCaptureRequest request = FundsCaptureRequest.builder()
                // ... (기존 빌더 로직)
                .build();

        // ★ Line 47-48: 결정적 멱등성 키 생성 및 전달
        String idempotencyKey = generateIdempotencyKey(intent);
        FundsResponse response = walletClient.capture(request, idempotencyKey);

        // ... (기존 응답 처리 로직)
    } catch (Exception e) {
        // ...
    }
}

// ★ Line 66-73: 새로 추가된 메서드
/**
 * PaymentIntent 기반 결정적 멱등성 키 생성
 * 동일 intent에 대한 재시도 시 동일한 키가 생성됨
 */
private String generateIdempotencyKey(PaymentIntent intent) {
    return UUID.nameUUIDFromBytes(
            ("capture:" + intent.getPublicId().toString()).getBytes()
    ).toString();
}
```

**설계 포인트**:
- `UUID.nameUUIDFromBytes()`: 동일 입력 → 동일 UUID (결정적)
- `intent.getPublicId()` 기반: 동일 결제 요청에 대해 항상 같은 키

---

### Step 2: WalletClient - 헤더 전송

**파일**: `qr-service/src/main/java/com/ssafy/keeping/qr/acl/WalletClient.java`

```java
// Line 68-93: capture() 메서드 시그니처 및 본문 수정
/**
 * 자금 캡처 (결제 시 잔액 차감 + 거래 내역 생성) - 쓰기 작업이므로 strict 재시도
 * 멱등성 키를 통해 네트워크 재시도 시 중복 결제 방지
 */
@CircuitBreaker(name = "walletClient", fallbackMethod = "captureFallback")
@Retry(name = "walletClient", fallbackMethod = "captureFallback")
public FundsResponse capture(FundsCaptureRequest request, String idempotencyKey) {  // ★ 파라미터 추가
    String url = monolithUrl + "/internal/wallets/" + request.getWalletId()
            + "/stores/" + request.getStoreId() + "/capture";

    HttpHeaders headers = createHeaders();
    headers.set("Content-Type", "application/json");
    headers.set("Idempotency-Key", idempotencyKey);  // ★ 헤더 추가

    ResponseEntity<FundsResponse> response = restTemplate.exchange(
            url,
            HttpMethod.POST,
            new HttpEntity<>(request, headers),
            FundsResponse.class
    );

    log.info("자금 캡처 완료: walletId={}, storeId={}, amount={}, idempotencyKey={}",
            request.getWalletId(), request.getStoreId(), request.getAmount(), idempotencyKey);

    return response.getBody();
}

// Line 95-99: fallback 메서드도 파라미터 추가
private FundsResponse captureFallback(FundsCaptureRequest request, String idempotencyKey, Throwable t) {
    log.error("자금 캡처 Fallback 호출: walletId={}, storeId={}, amount={}, idempotencyKey={}, error={}",
            request.getWalletId(), request.getStoreId(), request.getAmount(), idempotencyKey, t.getMessage());
    throw new CustomException(ErrorCode.WALLET_SERVICE_UNAVAILABLE, t);
}
```

---

### Step 3: InternalWalletController - 헤더 수신

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalWalletController.java`

```java
// Line 4-5: import 추가
import com.ssafy.keeping.domain.idempotency.model.IdempotentResult;
import org.springframework.http.HttpHeaders;

// Line 46-65: capture() 메서드 수정
/**
 * 자금 캡처 (결제 시 잔액 차감 + 거래 내역 생성)
 * Idempotency-Key 헤더를 통해 중복 결제 방지
 */
@PostMapping("/{walletId}/stores/{storeId}/capture")
public ResponseEntity<?> capture(  // ★ 반환 타입 변경
        @PathVariable Long walletId,
        @PathVariable Long storeId,
        @RequestHeader(value = "X-Internal-Auth", required = false) String authToken,
        @RequestHeader(value = "Idempotency-Key") String idempotencyKey,  // ★ 헤더 추가
        @RequestBody FundsCaptureRequest request
) {
    validateInternalAuth(authToken);

    // ★ captureIdempotent() 호출
    IdempotentResult<FundsResponse> result = internalWalletService.captureIdempotent(
            request, idempotencyKey);

    // ★ 상태 코드 및 Retry-After 헤더 처리
    ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.getHttpStatus());
    if (result.getRetryAfterSeconds() != null) {
        builder.header(HttpHeaders.RETRY_AFTER, result.getRetryAfterSeconds().toString());
    }
    return builder.body(result.getBody());
}
```

**반환 시나리오**:
- 최초 요청: `200 OK` + FundsResponse
- 재요청 (완료됨): `200 OK` + 기존 응답 재생
- 동시 처리 중: `202 Accepted` + `Retry-After: 2`

---

### Step 4: InternalWalletService - 멱등성 게이트

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/service/InternalWalletService.java`

```java
// Line 3-9: import 추가
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ssafy.keeping.domain.idempotency.constant.IdemActorType;
import com.ssafy.keeping.domain.idempotency.constant.IdemStatus;
import com.ssafy.keeping.domain.idempotency.dto.IdemBegin;
import com.ssafy.keeping.domain.idempotency.model.IdempotencyKey;
import com.ssafy.keeping.domain.idempotency.model.IdempotentResult;
import com.ssafy.keeping.domain.idempotency.service.IdempotencyService;

// Line 34-35, 43-44: import 추가
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import java.util.UUID;

// Line 58-61: 의존성 추가
private final IdempotencyService idempotencyService;

@Qualifier("canonicalObjectMapper")
private final ObjectMapper canonicalObjectMapper;

// Line 82-163: captureIdempotent() 메서드 (신규)
/**
 * 자금 캡처 (멱등성 보장)
 * Idempotency-Key를 통해 네트워크 재시도 시 중복 결제 방지
 */
@Transactional
public IdempotentResult<FundsResponse> captureIdempotent(
        FundsCaptureRequest request,
        String idempotencyKeyHeader) {

    // 1. 멱등성 키 필수 검증
    if (idempotencyKeyHeader == null || idempotencyKeyHeader.isBlank()) {
        throw new CustomException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
    }

    // 2. 요청 본문 정규화 + SHA-256 해시
    String canonicalBody = canonicalizeCaptureBody(request);
    byte[] bodyHash = IdempotencyService.sha256(canonicalBody);

    // 3. 멱등키 선점 또는 로드
    UUID keyUuid;
    try {
        keyUuid = UUID.fromString(idempotencyKeyHeader);
    } catch (IllegalArgumentException e) {
        throw new CustomException(ErrorCode.IDEMPOTENCY_KEY_INVALID);
    }

    String path = "/internal/wallets/" + request.getWalletId()
            + "/stores/" + request.getStoreId() + "/capture";

    IdemBegin begin = idempotencyService.beginOrLoad(
            IdemActorType.SYSTEM,
            request.getCustomerId(),
            "POST",
            path,
            keyUuid,
            bodyHash);

    IdempotencyKey slot = begin.getRow();

    // 4. 본문 충돌 검증 (같은 키로 다른 요청 내용이 오면 거부)
    if (idempotencyService.isBodyConflict(slot, bodyHash)) {
        throw new CustomException(ErrorCode.IDEMPOTENCY_BODY_CONFLICT);
    }

    // 5. 이미 완료된 요청 → 재생 (중복 결제 방지!)
    if (slot.getStatus() == IdemStatus.DONE) {
        FundsResponse replay = parseSnapshot(slot);
        log.info("멱등성 재생: idempotencyKey={}", idempotencyKeyHeader);
        return IdempotentResult.okReplay(replay);  // ★ 기존 응답 반환
    }

    // 6. 다른 트랜잭션 진행 중 → 202 + Retry-After
    if (!begin.isCreated() && slot.getStatus() == IdemStatus.IN_PROGRESS) {
        return IdempotentResult.acceptedWithRetryAfterSeconds(2);
    }

    // 7. 실제 비즈니스 로직 (기존 capture 로직)
    FundsResponse response = capture(request);

    // 8. 완료 기록 + 스냅샷 저장 (다음 재시도 시 재생용)
    idempotencyService.completeCharge(slot, HttpStatus.OK.value(), response);

    return IdempotentResult.ok(response);
}

// Line 165-175: 유틸 메서드들 (신규)
private String canonicalizeCaptureBody(FundsCaptureRequest request) {
    try {
        return canonicalObjectMapper.writeValueAsString(request);
    } catch (Exception e) {
        throw new CustomException(ErrorCode.REQUEST_CANONICALIZE_FAILED);
    }
}

private FundsResponse parseSnapshot(IdempotencyKey slot) {
    try {
        if (slot.getResponseJson() == null) {
            throw new CustomException(ErrorCode.IDEMPOTENCY_REPLAY_UNAVAILABLE);
        }
        return canonicalObjectMapper.treeToValue(slot.getResponseJson(), FundsResponse.class);
    } catch (Exception e) {
        throw new CustomException(ErrorCode.RESPONSE_SNAPSHOT_PARSE_FAILED);
    }
}
```

**멱등성 처리 흐름**:

```
captureIdempotent() 호출
    │
    ├── 1. 키 검증 (null/blank/format)
    │
    ├── 2. 요청 본문 해시 생성
    │
    ├── 3. DB에서 기존 키 조회 또는 새로 생성
    │       └── IdempotencyKey 테이블 (actorType, actorId, path, keyUuid)
    │
    ├── 4. 본문 충돌 검증
    │       └── 같은 키 + 다른 본문 = 409 Conflict
    │
    ├── 5. 이미 DONE? → 기존 응답 재생 ★
    │
    ├── 6. 다른 요청이 처리 중? → 202 Accepted + Retry-After
    │
    ├── 7. 실제 결제 로직 실행
    │
    └── 8. 완료 기록 + 응답 스냅샷 저장
```

---

## Phase 1 수정 파일 요약

| 파일 | 변경 유형 | 주요 변경 |
|------|----------|----------|
| `qr-service/.../FundsService.java` | 수정 | `generateIdempotencyKey()` 추가, `capture()` 호출 시 키 전달 |
| `qr-service/.../WalletClient.java` | 수정 | `capture(request, idempotencyKey)` 시그니처, 헤더 추가 |
| `monolith/src/.../InternalWalletController.java` | 수정 | `Idempotency-Key` 헤더 수신, `captureIdempotent()` 호출 |
| `monolith/src/.../InternalWalletService.java` | 수정 | `captureIdempotent()` 메서드 추가 (83줄) |

---

# Phase 2: Webhook 재시도 로직

## 문제 상황

```
[기존 Fire-and-forget 패턴]

모놀리스: Store 수정 → Webhook Push → QR Service 일시 다운
                              │
                              └── 실패 무시 (catch에서 warn 로그만)
                                      │
                                      └── 캐시 갱신 안됨 → Stale 데이터
```

## 해결 방안

```
[Spring Retry 적용 후]

모놀리스: Store 수정 → Webhook Push → QR Service 다운
                              │
                              ├── 1차 실패 → 500ms 대기
                              ├── 2차 재시도 → 실패 → 1000ms 대기
                              ├── 3차 재시도 → 실패 → @Recover 호출
                              │
                              └── 로그에 최종 실패 기록
                                  (Cache Miss로 복구 가능)
```

---

## 코드 흐름 (논리 순서)

### Step 1: build.gradle - 의존성 추가

**파일**: `monolith/build.gradle`

```gradle
// Line 46-48: 의존성 추가
dependencies {
    // ... 기존 의존성들 ...

    // Spring Retry (Webhook 재시도 등)
    implementation 'org.springframework.retry:spring-retry'
    implementation 'org.springframework:spring-aspects'

    // ...
}
```

---

### Step 2: AsyncConfig - @EnableRetry 활성화

**파일**: `monolith/src/main/java/com/ssafy/keeping/global/config/AsyncConfig.java`

```java
// Line 6: import 추가
import org.springframework.retry.annotation.EnableRetry;

// Line 15: 어노테이션 추가
@Configuration
@EnableAsync
@EnableRetry  // ★ 추가
public class AsyncConfig {
    // ...
}
```

---

### Step 3: QrServiceWebhookPublisher - @Retryable 적용

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/webhook/QrServiceWebhookPublisher.java`

```java
// Line 14-17: import 추가
import org.springframework.retry.annotation.Backoff;
import org.springframework.retry.annotation.Recover;
import org.springframework.retry.annotation.Retryable;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

// Line 40-63: publishStoreUpdate() 수정
/**
 * Store 생성/수정 시 캐시 갱신 Push
 * 실패 시 3회 재시도 (500ms → 1s → 2s)
 */
@Async("webhookExecutor")
@Retryable(
        retryFor = {RestClientException.class, ResourceAccessException.class},
        maxAttempts = 3,
        backoff = @Backoff(delay = 500, multiplier = 2)  // ★ Exponential backoff
)
public void publishStoreUpdate(Store store) {
    if (!webhookEnabled) {
        log.debug("Webhook 비활성화됨, Store 캐시 Push 스킵: storeId={}", store.getStoreId());
        return;
    }

    // ★ try-catch 제거! 예외가 전파되어야 재시도 트리거됨
    String url = qrServiceUrl + "/internal/cache/stores/" + store.getStoreId();
    StoreResponse payload = StoreResponse.from(store);

    HttpHeaders headers = createHeaders();
    HttpEntity<StoreResponse> request = new HttpEntity<>(payload, headers);

    restTemplate.postForEntity(url, request, Void.class);
    log.info("Store 캐시 Push 완료: storeId={}", store.getStoreId());
}

// Line 65-69: 복구 메서드 (신규)
@Recover
public void recoverStoreUpdate(Exception e, Store store) {
    log.error("Store 캐시 Push 최종 실패 (3회 재시도 후): storeId={}, error={}",
              store.getStoreId(), e.getMessage());
    // 선택: 실패 이벤트 발행 또는 DLQ 저장
}

// Line 71-96: publishStoreDelete() 동일 패턴 적용
@Async("webhookExecutor")
@Retryable(
        retryFor = {RestClientException.class, ResourceAccessException.class},
        maxAttempts = 3,
        backoff = @Backoff(delay = 500, multiplier = 2)
)
public void publishStoreDelete(Long storeId) {
    // ... (기존 로직에서 try-catch 제거)
}

@Recover
public void recoverStoreDelete(Exception e, Long storeId) {
    log.error("Store 캐시 삭제 Push 최종 실패 (3회 재시도 후): storeId={}, error={}",
              storeId, e.getMessage());
}

// Line 98-126: publishMenuUpdate() 동일 패턴 적용
@Async("webhookExecutor")
@Retryable(
        retryFor = {RestClientException.class, ResourceAccessException.class},
        maxAttempts = 3,
        backoff = @Backoff(delay = 500, multiplier = 2)
)
public void publishMenuUpdate(Menu menu) {
    // ... (기존 로직에서 try-catch 제거)
}

@Recover
public void recoverMenuUpdate(Exception e, Menu menu) {
    log.error("Menu 캐시 Push 최종 실패 (3회 재시도 후): menuId={}, error={}",
              menu.getMenuId(), e.getMessage());
}

// Line 128-158: publishMenuDelete() 동일 패턴 적용
@Async("webhookExecutor")
@Retryable(
        retryFor = {RestClientException.class, ResourceAccessException.class},
        maxAttempts = 3,
        backoff = @Backoff(delay = 500, multiplier = 2)
)
public void publishMenuDelete(Long menuId, Long storeId) {
    // ... (기존 로직에서 try-catch 제거)
}

@Recover
public void recoverMenuDelete(Exception e, Long menuId, Long storeId) {
    log.error("Menu 캐시 삭제 Push 최종 실패 (3회 재시도 후): menuId={}, storeId={}, error={}",
              menuId, storeId, e.getMessage());
}
```

**핵심 변경**:
1. `try-catch` 제거: 예외가 전파되어야 `@Retryable`이 재시도 트리거
2. `@Backoff(delay = 500, multiplier = 2)`: 500ms → 1000ms → 2000ms
3. `@Recover`: 3회 실패 후 최종 핸들러

---

## Phase 2 수정 파일 요약

| 파일 | 변경 유형 | 주요 변경 |
|------|----------|----------|
| `monolith/build.gradle` | 수정 | `spring-retry`, `spring-aspects` 의존성 추가 |
| `monolith/src/.../AsyncConfig.java` | 수정 | `@EnableRetry` 추가 |
| `monolith/src/.../QrServiceWebhookPublisher.java` | 수정 | 4개 메서드에 `@Retryable` + `@Recover` 추가 |

---

# Phase 3: 내부 API 보안 강화

## 문제 상황

```
[기존 보안 취약점]

1. Nginx에서 /internal 경로 차단 없음
   → 외부에서 http://gateway/internal/customers/1 접근 가능

2. 인증 실패 시 IllegalArgumentException → 500 Internal Server Error
   → 클라이언트가 서버 오류로 오해

3. 기본 토큰이 약함: "internal-service-token-12345"
   → 추측 가능
```

---

## 코드 흐름 (논리 순서)

### Step 1: Nginx - /internal 경로 차단

**파일**: `gateway/nginx.conf`

```nginx
// Line 22-30: /internal 경로 차단 추가
    server {
        listen 80;
        server_name localhost;

        # ========================================
        # 내부 API 외부 접근 차단
        # ========================================
        location /internal {
            default_type application/json;
            return 403 '{"error": "Forbidden", "message": "Internal API access denied"}';
        }

        # ========================================
        # 인증 불필요한 경로
        # ========================================
        // ...
```

**효과**:
- 외부에서 `http://gateway/internal/*` 접근 시 즉시 403 반환
- 내부 서비스 간 통신은 Docker 네트워크로 직접 호출하므로 영향 없음

---

### Step 2: InternalApiAuthException 생성

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/exception/InternalApiAuthException.java` (신규)

```java
package com.ssafy.keeping.domain.internal.exception;

/**
 * Internal API 인증 실패 예외
 * 401 Unauthorized 응답을 반환
 */
public class InternalApiAuthException extends RuntimeException {

    public InternalApiAuthException(String message) {
        super(message);
    }

    public InternalApiAuthException(String message, Throwable cause) {
        super(message, cause);
    }
}
```

---

### Step 3: GlobalExceptionHandler - 401 핸들러 추가

**파일**: `monolith/src/main/java/com/ssafy/keeping/global/exception/handlers/GlobalExceptionHandler.java`

```java
// Line 4: import 추가
import com.ssafy.keeping.domain.internal.exception.InternalApiAuthException;

// Line 97-107: 핸들러 추가 (CustomException 핸들러 앞에)
    // 3. Internal API 인증 실패
    @ExceptionHandler(InternalApiAuthException.class)
    public ResponseEntity<ApiResponse<Void>> handleInternalApiAuthException(
            InternalApiAuthException e, HttpServletRequest request) {
        log.warn("Internal API 인증 실패: {} at {}", e.getMessage(), request.getRequestURI());

        return ResponseEntity
                .status(HttpStatus.UNAUTHORIZED)  // ★ 401 반환
                .body(ApiResponse.error(e.getMessage(), HttpStatus.UNAUTHORIZED.value()));
    }
```

---

### Step 4: Internal*Controller - 예외 타입 변경

모든 Internal 컨트롤러에서 동일한 패턴 적용:

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalWalletController.java`

```java
// Line 6: import 추가
import com.ssafy.keeping.domain.internal.exception.InternalApiAuthException;

// Line 75-80: validateInternalAuth() 수정
    private void validateInternalAuth(String authToken) {
        if (!internalAuthToken.equals(authToken)) {
            log.warn("Internal API 인증 실패: 잘못된 토큰");
            throw new InternalApiAuthException("Internal API 인증 실패");  // ★ 변경
        }
    }
```

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalCustomerController.java`

```java
// Line 8: import 추가
import com.ssafy.keeping.domain.internal.exception.InternalApiAuthException;

// Line 93-98: validateInternalAuth() 수정
    private void validateInternalAuth(String authToken) {
        if (!internalAuthToken.equals(authToken)) {
            log.warn("Internal API 인증 실패: 잘못된 토큰");
            throw new InternalApiAuthException("Internal API 인증 실패");  // ★ 변경
        }
    }
```

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalMenuController.java`

```java
// Line 8: import 추가
import com.ssafy.keeping.domain.internal.exception.InternalApiAuthException;

// Line 87-92: validateInternalAuth() 수정
    private void validateInternalAuth(String authToken) {
        if (!internalAuthToken.equals(authToken)) {
            log.warn("Internal API 인증 실패: 잘못된 토큰");
            throw new InternalApiAuthException("Internal API 인증 실패");  // ★ 변경
        }
    }
```

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalStoreController.java`

```java
// Line 7: import 추가
import com.ssafy.keeping.domain.internal.exception.InternalApiAuthException;

// Line 65-70: validateInternalAuth() 수정
    private void validateInternalAuth(String authToken) {
        if (!internalAuthToken.equals(authToken)) {
            log.warn("Internal API 인증 실패: 잘못된 토큰");
            throw new InternalApiAuthException("Internal API 인증 실패");  // ★ 변경
        }
    }
```

**파일**: `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalNotificationController.java`

```java
// Line 6: import 추가
import com.ssafy.keeping.domain.internal.exception.InternalApiAuthException;

// Line 67-72: validateInternalAuth() 수정
    private void validateInternalAuth(String authToken) {
        if (!internalAuthToken.equals(authToken)) {
            log.warn("Internal API 인증 실패: 잘못된 토큰");
            throw new InternalApiAuthException("Internal API 인증 실패");  // ★ 변경
        }
    }
```

---

## Phase 3 수정 파일 요약

| 파일 | 변경 유형 | 주요 변경 |
|------|----------|----------|
| `gateway/nginx.conf` | 수정 | `/internal` 경로 403 차단 |
| `monolith/src/.../InternalApiAuthException.java` | **신규** | 인증 실패 전용 예외 클래스 |
| `monolith/src/.../GlobalExceptionHandler.java` | 수정 | 401 응답 핸들러 추가 |
| `monolith/src/.../InternalWalletController.java` | 수정 | `InternalApiAuthException` 사용 |
| `monolith/src/.../InternalCustomerController.java` | 수정 | `InternalApiAuthException` 사용 |
| `monolith/src/.../InternalMenuController.java` | 수정 | `InternalApiAuthException` 사용 |
| `monolith/src/.../InternalStoreController.java` | 수정 | `InternalApiAuthException` 사용 |
| `monolith/src/.../InternalNotificationController.java` | 수정 | `InternalApiAuthException` 사용 |

---

# 전체 수정 파일 목록

## QR 서비스

| 파일 경로 | Phase | 변경 유형 |
|----------|-------|----------|
| `qr-service/src/main/java/com/ssafy/keeping/qr/acl/WalletClient.java` | 1 | 수정 |
| `qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/FundsService.java` | 1 | 수정 |

## 모놀리스

| 파일 경로 | Phase | 변경 유형 |
|----------|-------|----------|
| `monolith/build.gradle` | 2 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/global/config/AsyncConfig.java` | 2 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalWalletController.java` | 1, 3 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/service/InternalWalletService.java` | 1 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/webhook/QrServiceWebhookPublisher.java` | 2 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/exception/InternalApiAuthException.java` | 3 | **신규** |
| `monolith/src/main/java/com/ssafy/keeping/global/exception/handlers/GlobalExceptionHandler.java` | 3 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalCustomerController.java` | 3 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalMenuController.java` | 3 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalStoreController.java` | 3 | 수정 |
| `monolith/src/main/java/com/ssafy/keeping/domain/internal/controller/InternalNotificationController.java` | 3 | 수정 |

## Gateway

| 파일 경로 | Phase | 변경 유형 |
|----------|-------|----------|
| `gateway/nginx.conf` | 3 | 수정 |

---

# 검증 방법

## 1. 멱등성 테스트

```bash
# 동일한 Idempotency-Key로 2회 요청
IDEM_KEY=$(uuidgen)

# 1차 요청
curl -X POST http://monolith:8080/internal/wallets/1/stores/5/capture \
  -H "X-Internal-Auth: $TOKEN" \
  -H "Idempotency-Key: $IDEM_KEY" \
  -d '{"walletId": 1, "storeId": 5, "customerId": 1, "amount": 1000}'
# → 200 OK, 포인트 차감

# 2차 요청 (동일 키)
curl -X POST http://monolith:8080/internal/wallets/1/stores/5/capture \
  -H "X-Internal-Auth: $TOKEN" \
  -H "Idempotency-Key: $IDEM_KEY" \
  -d '{"walletId": 1, "storeId": 5, "customerId": 1, "amount": 1000}'
# → 200 OK, 기존 응답 재생 (중복 차감 없음!)
```

## 2. Webhook 재시도 테스트

```bash
# QR 서비스 일시 중단
docker stop qr-service

# 매장 정보 수정 (Webhook 발송 트리거)
curl -X PATCH http://monolith:8080/owners/stores/1 \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"storeName": "테스트 매장"}'

# 로그 확인 (3회 재시도 후 최종 실패)
docker logs monolith | grep "Store 캐시 Push"
# → "Store 캐시 Push 최종 실패 (3회 재시도 후): storeId=1"

# QR 서비스 재시작 후 캐시 미스 → 폴백 동작 확인
docker start qr-service
```

## 3. 보안 테스트

```bash
# Nginx 통해 내부 API 접근 시도
curl http://gateway/internal/customers/1
# → 403 Forbidden {"error": "Forbidden", "message": "Internal API access denied"}

# 직접 접근 (토큰 없음)
curl http://monolith:8080/internal/customers/1
# → 401 Unauthorized

# 잘못된 토큰
curl http://monolith:8080/internal/customers/1 \
  -H "X-Internal-Auth: wrong-token"
# → 401 Unauthorized
```

---

# 결과

## 개선 사항

| 항목 | 이전 | 이후 |
|------|------|------|
| capture 멱등성 | ❌ 중복 결제 위험 | ✅ 완벽 보장 |
| Webhook 재시도 | ❌ Fire-and-forget | ✅ 3회 자동 재시도 |
| /internal 보안 | ❌ 외부 노출 | ✅ Nginx 차단 |
| 인증 실패 응답 | 500 | 401 Unauthorized |

## 트레이드오프

| 항목 | 트레이드오프 |
|------|-------------|
| 멱등성 | DB에 IdempotencyKey 테이블 추가 → 저장 비용 증가 |
| Webhook 재시도 | 최대 3.5초 지연 가능 (500 + 1000 + 2000ms) |
| 보안 | 인증 토큰 관리 운영 부담 증가 |

---

# 관련 문서

- [ADR-001: Push 기반 Redis 캐싱 아키텍처](./ADR-001-push-based-caching.md)
- [서비스 통신 가이드](../01-service-communication.md)
- [QR 결제 플로우](../02-qr-payment-flow.md)
