---
title: Keeping QR Service — 3가지 구현 작업
tags: [아카이브, 기타]
created: 2026-12-06
updated: 2026-12-06
---

# Keeping QR Service — 3가지 구현 작업

## 프로젝트 컨텍스트

Spring Boot 기반 QR 결제 마이크로서비스 (qr-service, 포트 8082).
Java 17, Spring Boot 3.5.5, Redis 7, MySQL 8, Resilience4j 사용.
패키지 루트: com.ssafy.keeping.qr

---

## 작업 1. QrToken Redis 저장 방식 변경 (@RedisHash → JSON String + GETDEL)

### 배경

현재 QrTokenService.scanAndConsumeQr()이 findById() + delete() 두 개의
Redis 명령으로 구현되어 있어 동시 스캔 시 race condition이 존재한다.
GETDEL 단일 커맨드로 원자성을 보장해야 한다.
단, GETDEL은 Redis String 타입에만 동작하므로 Hash 타입인 @RedisHash를
JSON String 저장 방식으로 전환해야 한다.

### 현재 코드

[domain/qr/model/QrToken.java]

    @RedisHash("qrToken")
    public class QrToken {
        @Id private String tokenId;
        @TimeToLive(unit = TimeUnit.SECONDS) private Long ttl;
        // storeId, amount 등 필드
    }

[domain/qr/repository/QrTokenRepository.java]

    public interface QrTokenRepository extends CrudRepository<QrToken, String> {}

[domain/qr/service/QrTokenService.java — 핵심 부분]

    public QrToken scanAndConsumeQr(String qrTokenId) {
        Optional<QrToken> token = qrTokenRepository.findById(qrTokenId); // 명령 1
        // 검증 로직
        qrTokenRepository.delete(token.get()); // 명령 2 — race condition 존재
        return token.get();
    }

### 변경 사항

1. QrToken.java에서 @RedisHash, @Id, @TimeToLive 어노테이션 제거
2. QrTokenRepository 인터페이스 제거
3. QrTokenRedisRepository 클래스 신규 생성 (RedisTemplate 직접 사용):

    @Repository
    @RequiredArgsConstructor
    public class QrTokenRedisRepository {
        private static final String PREFIX = "qrToken:";
        private static final long TTL_SECONDS = 10L;

        private final RedisTemplate<String, String> redisTemplate;
        private final ObjectMapper objectMapper;

        public void save(QrToken token) {
            String key = PREFIX + token.getTokenId();
            String json = objectMapper.writeValueAsString(token);
            redisTemplate.opsForValue().set(key, json, Duration.ofSeconds(TTL_SECONDS));
        }

        // GETDEL — 조회와 삭제를 단일 원자적 커맨드로 수행
        public Optional<QrToken> consumeToken(String tokenId) {
            String key = PREFIX + tokenId;
            String json = redisTemplate.opsForValue().getAndDelete(key);
            if (json == null) return Optional.empty();
            return Optional.of(objectMapper.readValue(json, QrToken.class));
        }
    }

4. QrTokenService에서 QrTokenRepository → QrTokenRedisRepository로 교체
5. scanAndConsumeQr()에서 findById + delete → consumeToken() 단일 호출로 변경
6. Redis 키 prefix는 기존 "qrToken:"과 동일하게 유지 (호환성 유지)

---

## 작업 2. PaymentIntent 상태 전이 구현 (DECLINED / EXPIRED / CANCELED)

### 배경

PaymentIntent에 markDeclined(), markCanceled(), markExpired() 메서드가
정의되어 있지만 PaymentIntentService에서 한 번도 호출되지 않는다.
현재는 PIN 오류·포인트 부족·QR 만료 시 PENDING 상태를 유지한 채 예외만 throw한다.

### PaymentIntent 기존 메서드 (변경 불필요, 이미 구현됨)

    public void markDeclined(LocalDateTime now) { ... }   // PENDING → DECLINED
    public void markCanceled(LocalDateTime now) { ... }   // PENDING → CANCELED
    public void markExpired(LocalDateTime now) { ... }    // PENDING → EXPIRED

### 변경 사항

2-1. PaymentIntentService.approve() 수정

approve() 내부에서 실패 케이스마다 상태 전이 후 저장, 그 다음 예외 throw:

QR 만료 시:
    intent.markExpired(now);
    paymentIntentRepository.save(intent);
    throw new CustomException(ErrorCode.PAYMENT_INTENT_EXPIRED);

PIN 오류 시:
    intent.markDeclined(now);
    paymentIntentRepository.save(intent);
    throw new CustomException(ErrorCode.PIN_INVALID);

포인트 부족 시:
    intent.markDeclined(now);
    paymentIntentRepository.save(intent);
    throw new CustomException(ErrorCode.FUNDS_INSUFFICIENT);

2-2. 취소 API 신규 구현

엔드포인트: POST /api/payments/intent/{publicId}/cancel
인증: 기존 JWT 인증 동일하게 적용

Controller:

    @PostMapping("/{publicId}/cancel")
    public ResponseEntity<ApiResponse<Void>> cancelIntent(
        @PathVariable UUID publicId,
        @AuthenticationPrincipal CustomUserDetails user
    ) { ... }

Service:

    @Transactional
    public void cancel(UUID publicId, Long customerId) {
        PaymentIntent intent = paymentIntentRepository.findByPublicId(publicId)
            .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_INTENT_NOT_FOUND));

        if (!intent.getCustomerId().equals(customerId)) {
            throw new CustomException(ErrorCode.FORBIDDEN);
        }

        intent.markCanceled(LocalDateTime.now());
        paymentIntentRepository.save(intent);
    }

---

## 작업 3. Slack 알림 서비스 구현

### 알림 발송 케이스 3가지

1. RECOVERY_FAILED — 복구 10회 초과 또는 환불 영구 실패
2. 서킷브레이커 오픈 — WalletClient 서킷브레이커가 OPEN 상태 전환 시
3. 복구 재시도 5회 경고 — retry_count >= 5이고 아직 UNCERTAIN인 경우

알림 채널: #payment-alerts
Webhook URL: application.yml의 slack.webhook-url (환경변수 SLACK_WEBHOOK_URL로 주입)

### 구현 구조

[common/alert/AlertService.java — 인터페이스]

    public interface AlertService {
        void notifyRecoveryFailed(PaymentIntent intent, String reason);
        void notifyCircuitBreakerOpen(String clientName);
        void notifyRecoveryWarning(PaymentIntent intent, int retryCount);
    }

[common/alert/SlackAlertService.java — 구현체]

RestTemplate으로 Slack Incoming Webhook에 HTTP POST.
Webhook URL이 비어있으면 알림 skip 후 log.warn만 출력 (로컬 환경 대응).
알림 실패가 주요 로직을 block하지 않도록 try-catch로 감쌀 것.

메시지 형식:

RECOVERY_FAILED:
    🚨 [RECOVERY_FAILED] 수동 확인 필요
    • intentId: {intentId}
    • publicId: {publicId}
    • 고객 ID: {customerId} / 매장 ID: {storeId}
    • 금액: {amount}원
    • 실패 사유: {reason}
    • 발생 시각: {timestamp}

CIRCUIT_BREAKER_OPEN:
    ⚡ [CIRCUIT_BREAKER_OPEN] 서킷브레이커 오픈
    • 대상: {clientName}
    • 발생 시각: {timestamp}

RECOVERY_WARNING:
    ⚠️ [RECOVERY_WARNING] 복구 재시도 5회 이상
    • intentId: {intentId}
    • 현재 재시도 횟수: {retryCount}
    • 발생 시각: {timestamp}

### application.yml에 추가

    slack:
      webhook-url: ${SLACK_WEBHOOK_URL:}

### 호출 위치

- PaymentRecoveryService.markMaxRetryExceeded() → alertService.notifyRecoveryFailed()
- PaymentRecoveryService.performExternalRecovery() 환불 영구 실패 분기 → alertService.notifyRecoveryFailed()
- PaymentRecoveryService.recoverSinglePayment() retry_count >= 5 시점 → alertService.notifyRecoveryWarning()
- WalletClient Resilience4j 이벤트 리스너 → alertService.notifyCircuitBreakerOpen()

---

## 공통 주의사항

- 응답은 반드시 ApiResponse<T>로 래핑
- 예외는 CustomException + ErrorCode enum으로만 처리, 새 에러코드 필요 시 ErrorCode에만 추가
- @Transactional 범위 최소화 (외부 API 호출은 트랜잭션 밖에서)
- Redis String 저장 키 prefix는 기존 "qrToken:"과 동일하게 유지
- Slack 알림 실패가 주요 로직을 block하지 않도록 try-catch로 감쌀 것
- 각 변경 사항마다 단위 테스트 또는 통합 테스트 작성
