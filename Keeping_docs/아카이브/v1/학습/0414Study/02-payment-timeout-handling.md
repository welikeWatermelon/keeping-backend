---
title: 02. QR 결제 타임아웃·장애를 어떻게 해결했나 (여러 경우의 수)
tags: [아카이브, 학습]
created: 2026-12-06
updated: 2026-12-06
---

# 02. QR 결제 타임아웃·장애를 어떻게 해결했나 (여러 경우의 수)

> Keeping 백엔드(monolith + qr-service)의 실제 구현을 기준으로, QR 결제 경로에서 발생 가능한 모든 장애 시나리오를 정리한 학습자료다. 모든 클래스·메서드·임계값은 저장소의 실제 코드에서 인용한다.

---

## 0. 개요 — 결제에서 "타임아웃"이 왜 제일 무서운가

### 0.1 타임아웃의 본질: "결과를 모른다"

일반 서비스에서 네트워크 오류는 "실패"로 처리하면 끝난다. 하지만 **결제**에서는 타임아웃이 단순 실패가 아니다.

- **확정된 실패(failure)**: 서버가 4xx/5xx를 명시적으로 돌려준 경우. 자금 이동이 일어나지 않았음이 확실하다.
- **타임아웃(timeout)**: TCP write 또는 read가 지정된 시간 내에 끝나지 않은 경우. 요청이 도달조차 못했을 수도, 서버가 이미 포인트를 차감했을 수도, 차감 후 응답만 유실됐을 수도 있다.

즉 `failure ≠ timeout`. 타임아웃을 실패로 간주하고 즉시 재시도하거나 "결제 실패" UI를 띄우면 **이중 차감**이 발생할 수 있다.

### 0.2 즉시 실패 처리 시 벌어지는 일

```
1) 고객이 승인 버튼 클릭
2) qr-service → monolith 캡처 호출
3) monolith는 이미 포인트를 차감하고 TX 커밋 완료
4) 그러나 응답 패킷이 네트워크에서 유실 → qr-service read timeout
5) qr-service가 "실패"로 처리하면?
   - 클라이언트에 실패 UI 노출
   - 고객이 재시도 → 같은 intent에 두 번째 capture
   - (멱등 방어 없으면) 2번 차감
```

반대로 **즉시 성공 처리**하면 monolith에 결제가 실제로 찍혔는지 모르는 채 `APPROVED`로 올리게 되어 장부 불일치가 발생한다.

이 딜레마를 해결하기 위해 Keeping은 **UNCERTAIN**이라는 3번째 상태와 **2-Phase 복구 스케줄러**를 도입했다.

---

## 1A. 4-Actor 유저 플로우 다이어그램 (코드 기반)

> 요청에 따라 `고객 폰 / 점주 폰 / QR서버 / MONO서버` 4개를 1급 액터로 두고, 각 서비스가 가진 **DB + Redis는 서비스 박스 내부**에 중첩한다. Redis/DB는 두 서비스 간에 **공유하지 않는다**. 아래 다이어그램의 모든 화살표·타임아웃 값은 저장소 코드에서 인용한다.

### 1A.1 참여자 배치도

```
      ┌──────────┐                                          ┌──────────┐
      │ 고객 폰  │                                          │ 점주 폰  │
      └─────┬────┘                                          └─────┬────┘
            │              HTTPS via Nginx :80                    │
            ▼                                                     ▼
  ┌──────────────────────────────────┐                ┌──────────────────────────────┐
  │   QR서버 (qr-service :8082)       │◄── REST ──────►│  MONO서버 (monolith :8080)   │
  │                                   │  X-Internal-Auth│                              │
  │  ┌────────────┐  ┌─────────────┐  │  write/recovery│  ┌─────────┐  ┌────────────┐ │
  │  │ QR MySQL   │  │  QR Redis   │  │  RestTemplate  │  │ MONO DB │  │ MONO Redis │ │
  │  │PaymentIntent│ │ QrToken     │  │                │  │ Wallet  │  │ auth:refresh│ │
  │  │IdempotencyK │ │ ScanSession │  │                │  │ Balance │  │             │ │
  │  └────────────┘  └─────────────┘  │                │  └─────────┘  └────────────┘ │
  └──────────────────────────────────┘                └──────────────────────────────┘
```

시퀀스 다이어그램에서 내부 저장소 접근은 `self-arrow + Note` 로 표기한다 (예: `QR서버 -> QR서버: Redis SETEX`).

### 1A.2 시퀀스 다이어그램 — 정상 플로우 (Happy Path)

```mermaid
sequenceDiagram
    autonumber
    participant C as 고객폰
    participant Q as QR서버
    participant M as MONO서버
    participant O as 점주폰

    rect rgba(200,230,255,0.3)
    Note over C,Q: Phase 1 · QR 생성 (고객 요청)
    C->>Q: POST /api/qr (QrController.java:29)
    Note over Q: QR Redis SETEX QrToken TTL=10s<br/>(QrTokenService.java:28, 34-63)
    Q-->>C: 201 { tokenId }
    Note right of Q: ⏱ T1 · QR TTL 10s
    end

    rect rgba(220,255,220,0.3)
    Note over O,Q: Phase 2 · 점주 스캔 → 세션 발급
    O->>Q: POST /api/qr/{tokenId}/scan (QrController.java:63)
    Note over Q: QR Redis GET QrToken (line 103-108)<br/>QR Redis DEL QrToken (line 111, 재사용 금지)<br/>QR Redis SETEX ScanSession TTL=180s (line 29, 115-130)
    Q-->>O: 200 { sessionToken }
    Note right of Q: ⏱ T2 · Session TTL 180s
    end

    rect rgba(255,240,200,0.3)
    Note over O,Q: Phase 3 · 결제 의도(Intent) 생성
    O->>Q: POST /cpqr/{sessionToken}/initiate<br/>Idempotency-Key: UUID (PaymentIntentController.java:32)
    Note over Q: 멱등키 게이트 · body SHA-256<br/>(PaymentIntentService.java:100-139)
    Note over Q: QR Redis 세션 검증 (line 141-149)
    Q->>M: GET /internal/menus/... (MenuClient, line 154-171)
    Note right of Q: ⏱ T3 · restTemplate 3s/5s ×3, CB default 50%
    M-->>Q: 200 menus
    Note over Q: QR MySQL INSERT PaymentIntent(PENDING)<br/>+ PaymentIntentItem 스냅샷 (line 184-213)
    Q->>M: POST /internal/notifications/send (고객 알림, line 220-238)
    M-->>Q: 200
    Q-->>O: 201 { intentId, expiresAt = now+3m }
    Note right of Q: ⏱ T4 · Intent expiresAt = 180s
    end

    rect rgba(255,220,220,0.3)
    Note over C,M: Phase 4 · 고객 승인 · 자금 캡처 (핵심)
    C->>Q: POST /payments/{intentId}/approve<br/>PIN + Idempotency-Key (PaymentApprovalController.java:28)
    Note over Q: 멱등키 게이트 + Intent 상태/만료/소유자 검증<br/>(PaymentIntentService.java:278-329)
    Q->>M: POST /internal/customers/{id}/pin-verify (line 331-335)
    Note right of Q: ⏱ T5 · restTemplate 3s/5s ×3, CB default
    M-->>Q: 200 OK
    Q->>M: POST /internal/wallets/{wid}/stores/{sid}/capture<br/>Idempotency-Key = UUID("capture:"+publicId)<br/>(FundsService.java:44-99, WalletClient.java:92-113)
    Note right of Q: ⏱ T6 · writeRestTemplate 2s/3s ×1<br/>CB strict 40% · Fail-Fast
    Note over M: MONO DB SELECT ... FOR UPDATE<br/>PESSIMISTIC_WRITE lock_timeout=3000ms<br/>(WalletStoreBalanceRepository.java:40-48)
    Note right of M: ⏱ T7 · 락 대기 3s 초과 → 409 + Retry-After:2
    Note over M: MONO DB UPDATE balance -= amount<br/>INSERT Transaction + TransactionItem<br/>(InternalWalletService.java:197-247)
    M-->>Q: 200 FundsResponse { approved }
    Note over Q: QR MySQL markApproved(now)<br/>@Version 낙관락 (PaymentIntent.java:34, 108-119)
    Q->>M: POST /internal/notifications/send × 2<br/>(점주·고객, PaymentIntentService.java:376-390)
    Note right of Q: ⏱ T8 · CB lenient 70% · 실패해도 본 경로 영향 없음
    M-->>Q: 200
    Q-->>C: 200 OK · 결제 완료
    end

    rect rgba(230,220,255,0.3)
    Note over O,M: Phase 5 · 점주 폰 알림 수신 (배경 채널)
    O->>M: GET /api/notifications/subscribe/owner/{ownerId}<br/>text/event-stream (NotificationController.java:62-74)
    Note over M: SseEmitter timeout=60min<br/>(NotificationService.java:42, 57-105)
    Note over M: MONO DB INSERT Notification (REQUIRES_NEW)<br/>(NotificationService.java:114-148)
    M-->>O: SSE push (연결 활성) · 또는 FCM (비활성)
    Note right of M: ⏱ T9 · SSE 60min
    end
```

### 1A.3 시퀀스 다이어그램 — UNCERTAIN & 복구 경로

```mermaid
sequenceDiagram
    autonumber
    participant C as 고객폰
    participant Q as QR서버
    participant M as MONO서버

    Note over C,M: Phase 4' · 캡처 타임아웃 → UNCERTAIN
    C->>Q: POST /payments/{intentId}/approve
    Q->>M: POST /internal/wallets/.../capture<br/>Idempotency-Key = "capture:"+publicId
    Note right of Q: ⏱ T6 타임아웃 / CB OPEN<br/>CallNotPermittedException · ResourceAccessException
    Note over Q: QR MySQL markUncertain() + markRecoveryNeeded()<br/>(FundsService.java:82-113)
    Q-->>C: 응답 "결제 처리 중" (FundsResult.uncertain)

    Note over Q,M: Phase 6 · 복구 스케줄러 (비동기, 10s 주기)
    loop every 10s · @Scheduled(fixedRate=10000)
        Note over Q: hasRecoveryTarget && CAS(isRecovering,false,true)<br/>(PaymentRecoveryService.java:67)
        Note over Q: QR MySQL findRecoveryTargets()<br/>UNCERTAIN + 만료 PENDING (최근 7일)
        Note over Q: === Phase 1 · 트랜잭션 밖 ===
        Q->>M: GET /internal/payments/check?idempotencyKey=...<br/>recoveryRestTemplate (line 145-150)
        Note right of Q: ⏱ T10 · connect 5s/read 10s ×3<br/>CB recovery 60%
        M-->>Q: { exists: true/false }
        alt exists = true
            Q->>M: POST /internal/wallets/.../refund<br/>Idempotency-Key = "refund:"+publicId
            M-->>Q: 200 refunded
        end
        Note over Q: === Phase 2 · 짧은 트랜잭션 ===<br/>TransactionTemplate: markRolledBack(now, note)<br/>status 재확인 → UNCERTAIN 아니면 skip (동시성 보호)
    end
```

### 1A.4 상태 전이가 일어나는 Phase 매핑

기존 §1.1의 전체 상태머신은 그대로 참조하고, 여기서는 **어느 Phase에서 어느 전이가 일어나는가**만 정리한다.

| 전이 | 발생 구간 | 코드 지점 |
|---|---|---|
| (신규) → PENDING | Phase 3 | `PaymentIntentService.java:184-198` |
| PENDING → APPROVED | Phase 4 정상 | `PaymentIntent.markApproved()` — `PaymentIntent.java:108-119` |
| PENDING → UNCERTAIN | Phase 4′ (T6 실패) | `FundsService.java:104-113` |
| PENDING → EXPIRED | Phase 4 선행 검증 | `PaymentIntentService.java:316-329` |
| PENDING → DECLINED / CANCELED | Phase 4 내 사용자 액션 | `PaymentIntentService.approve/cancel` |
| UNCERTAIN → ROLLED_BACK | Phase 6 복구 성공 | `PaymentRecoveryService.persistRecoveryResult` |

### 1A.5 타임아웃 지점 일람표 (T1~T10)

Phase별로 찍어둔 ⏱ 마커를 한 표로 모은다. 본문 §5·§6·§7의 상세 설명과 교차참조된다.

| # | 구간 | 값 | 파일:라인 | 실패 시 동작 | 상세 |
|---|---|---|---|---|---|
| **T1** | QR Redis `QrToken` TTL | 10s | `QrTokenService.java:28` | Redis 자동 만료 → 스캔 시 만료 에러 | — |
| **T2** | QR Redis `ScanSession` TTL | 180s | `QrTokenService.java:29` | Initiate 시 세션 만료 체크 | — |
| **T3** | ACL 메뉴/매장 조회 RestTemplate | 3s + 5s, Retry ×3 | `RestTemplateConfig` (default) | CB default 50% → fallback 예외 | §5.1, §6.1 |
| **T4** | Intent `expiresAt` | 180s | `PaymentIntentService.java:194` | Approve 시 `EXPIRED` 반환 | §1.1 |
| **T5** | PIN 검증 RestTemplate | 3s + 5s, Retry ×3 | `RestTemplateConfig` (default) | CB default → `PIN_VERIFY_FAILED` | §5.1, §6.1 |
| **T6** | **자금 캡처 writeRestTemplate** | 2s + 3s, Retry **×1** | `RestTemplateConfig` write · `WalletClient.java:92-113` | **UNCERTAIN 전이** · 복구 플래그 ON | §3, §5.2, §6.1(strict) |
| **T7** | DB 비관락 대기 | 3s | `WalletStoreBalanceRepository.java:41` | `PAYMENT_IN_PROGRESS` 409 + Retry-After:2 | §7.1 |
| **T8** | 알림 발송 | 3s + 5s, Retry ×2 | lenient CB | 로그만 · 본 경로 영향 없음 | §6.1(lenient), §9.8 |
| **T9** | SSE 연결 TTL | 60min | `NotificationService.java:42` | onTimeout → 클라이언트 재구독 | — |
| **T10** | 복구 `/internal/payments/check` | 5s + 10s, Retry ×3 | `RestTemplateConfig` recovery | 다음 사이클(10s 후) 재시도 | §4.2, §5.3, §6.1(recovery) |

### 1A.6 타임아웃 마커 → Resilience4j 프로필 매핑

| T-마커 | RestTemplate | Retry | Circuit Breaker | 설계 의도 |
|---|---|---|---|---|
| T3 / T5 | `restTemplate` (3s/5s) | 3회 | `default` 50% | 읽기: 일시 장애는 재시도로 흡수 |
| **T6** | `writeRestTemplate` (2s/3s) | **1회** | **`strict` 40%** | **Fail-Fast** · 나머지는 UNCERTAIN으로 이연 |
| T8 | `restTemplate` | 2회 | `lenient` 70% | 알림은 본 경로 차단 금지 |
| T10 | `recoveryRestTemplate` (5s/10s) | 3회 | `recovery` 60% | 백그라운드 · 끈질기게 |

→ 임계값 근거와 상세는 §5, §6 참조.

---

## 1. 결제 플로우와 장애 주입 지점

### 1.1 PaymentIntent 상태머신

`qr-service/.../intent/constant/PaymentStatus.java`의 enum은 아래 상태를 가진다.

```
PENDING ─┬─► APPROVED       (정상 결제 완료)
         ├─► DECLINED        (잔액 부족/정책 위반)
         ├─► CANCELED        (사용자 취소)
         ├─► EXPIRED         (3분 TTL 초과)
         └─► UNCERTAIN ─────► ROLLED_BACK
                 (타임아웃/서킷 오픈 → 결과 불명)
```

- `UNCERTAIN`은 "결과를 모른다"는 명시적 상태. `PENDING`과 달리 클라이언트에게는 즉시 응답이 끝난 상태지만, 서버는 복구 스케줄러를 통해 진실을 확인해야 한다.
- `PaymentIntent` 엔티티는 `@Version`으로 낙관락을 건다 — `PaymentIntent.java:34`.
- 전이 규칙은 `markApproved(now)`, `markUncertain()`, `markRolledBack(now, note)` 등 도메인 메서드로만 일어난다.

### 1.2 approve 단계의 하위 단계

`PaymentIntentService.approve()` (라인 270~372)는 논리적으로 다음 8단계다.

| 단계 | 내용 | 외부 호출 |
|---|---|---|
| 1 | 요청 검증(`idempotencyKey`, `pin` 존재) | - |
| 2 | 멱등 키 게이트(body 해시·상태 분기) | qr-service DB |
| 3 | PaymentIntent 조회·상태·만료·소유자 검증 | qr-service DB |
| 4 | PIN 검증 | monolith `/internal/customers/{id}/pin-verify` |
| 5 | 자금 캡처 | monolith `/internal/wallets/{wid}/stores/{sid}/capture` |
| 6 | 상태 전이 `markApproved(now)` | qr-service DB (낙관락) |
| 7 | 알림(점주·고객, 동기) | monolith `/internal/notifications/send` |
| 8 | 멱등 완료 기록(snapshot 저장) | qr-service DB |

### 1.3 각 단계에서 발생 가능한 장애 8가지

1. **네트워크 타임아웃(write/read)** — TCP connect 또는 서버 응답 지연. qr-service의 RestTemplate 타임아웃 임계치를 초과.
2. **Circuit Breaker OPEN** — Resilience4j가 실패율 임계치를 초과했다고 판단해 호출 자체를 차단. `CallNotPermittedException` 즉시 발생.
3. **monolith 다운/응답 없음** — 컨테이너 OOM, JVM 종료, GC Stop-the-World.
4. **monolith가 500 반환** — `InternalWalletService`에서 예외가 상위로 새는 경우.
5. **DB 락 타임아웃** — `WalletStoreBalance`의 `PESSIMISTIC_WRITE` + 3초 타임아웃 초과.
6. **재시도 도중 클라이언트 연결 끊김** — 고객 네트워크 단절. 서버는 진행 중.
7. **qr-service JVM 재시작** — 캡처 성공 직후 `markApproved` 커밋 전에 프로세스 다운.
8. **DB 커넥션 풀 고갈** — 외부 API 대기 중인 트랜잭션이 커넥션을 붙잡아 새 요청이 못 들어옴.

---

## 2. 멱등성 설계 — 재시도를 안전하게 만드는 기반

재시도 안전성이 없으면 UNCERTAIN·복구 스케줄러 모두 성립할 수 없다. 재시도를 "몇 번을 날려도 결과가 같다"로 만들어야 복구가 가능하다.

### 2.1 Idempotency-Key 헤더 요구

- 결제 계열 모든 API는 `Idempotency-Key: {UUID}` 헤더를 **필수**로 요구한다.
- 누락 시 `IDEMPOTENCY_KEY_REQUIRED`(400), UUID 포맷이 아니면 `IDEMPOTENCY_KEY_INVALID`(400).
- `IdempotencyKey` 테이블은 `(actor_type, actor_id, path, key_uuid)` 로 유니크.

### 2.2 본문 정규화 + SHA-256

동일 UUID로 서로 다른 본문을 보내는 위조/실수를 막기 위해, 본문은 `@Qualifier("canonicalObjectMapper")`로 정규화해 `SHA-256` 해시로 저장한다.

```java
@Bean("canonicalObjectMapper")
public ObjectMapper canonicalObjectMapper() {
    ObjectMapper om = new ObjectMapper();
    om.registerModule(new JavaTimeModule());
    om.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    om.setSerializationInclusion(JsonInclude.Include.NON_NULL);
    om.enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);   // 키 순서 고정
    om.disable(SerializationFeature.FAIL_ON_EMPTY_BEANS);
    return om;
}
```

같은 키 + 다른 본문 해시 → `IDEMPOTENCY_BODY_CONFLICT`(409).

### 2.3 상태 전이·응답 코드

`beginOrLoad()`로 키를 선점하거나 기존 레코드를 로드한다.

| 조건 | 상태 | HTTP |
|---|---|---|
| 새로 생성 + 처리 완료 | IN_PROGRESS → DONE | 201(최초) |
| 이미 DONE + 스냅샷 존재 | DONE | 200 (replay) |
| 다른 트랜잭션 진행중 | IN_PROGRESS | 202 + `Retry-After: 2` |
| 같은 키 다른 본문 | - | 409 |

replay 응답은 `responseJson` 컬럼(JSON)에 저장된 스냅샷을 그대로 돌려준다. 스냅샷 파싱 실패 시 `IDEMPOTENCY_REPLAY_UNAVAILABLE`.

### 2.4 결정적 멱등키 — 자금 캡처의 핵심

`FundsService.generateIdempotencyKey(intent)`는 **랜덤 UUID가 아니다**.

```java
private String generateIdempotencyKey(PaymentIntent intent) {
    return UUID.nameUUIDFromBytes(
            ("capture:" + intent.getPublicId().toString()).getBytes()
    ).toString();
}
```

- 동일 `intentPublicId` → 항상 **동일 UUID**.
- qr-service가 `markUncertain()`으로 넘어간 뒤, 복구 스케줄러가 같은 intent에 대해 monolith로 "이 키의 결제가 있었나?"를 물을 때, **같은 키로 조회·환불**할 수 있다.

#### 왜 랜덤 UUID가 아닌가? 대안 탈락 이유

| 대안 | 문제 |
|---|---|
| a) 매 호출마다 랜덤 UUID | 첫 호출 타임아웃 → 복구 스케줄러가 어떤 키로 monolith에 조회해야 하는지 알 수 없음. 결국 멱등키가 의미 없어짐 |
| b) 해시(intentId + timestamp) | timestamp가 달라지면 같은 intent라도 다른 키가 생성됨. 멱등성 깨짐 |
| c) intent.publicId 그대로 | `publicId`는 조회 API 등 다른 경로에서도 쓰일 수 있어 네임스페이스 오염 위험. `"capture:"` 접두사로 용도 격리 필요 |

**선택**: `UUID.nameUUIDFromBytes("capture:" + publicId)` — 결정적·네임스페이스 분리·UUID 포맷 유지 세 가지를 동시에 만족. 환불은 `"refund:"` 접두사로 별도 키를 만든다(`generateRefundIdempotencyKey`).

---

## 3. UNCERTAIN 상태 — 핵심 설계 결정

### 3.1 왜 3상태인가

흔한 설계는 success/failure 2상태다. 그러나 이 프로젝트는 **PENDING / APPROVED / DECLINED / CANCELED / EXPIRED / UNCERTAIN / ROLLED_BACK** 7상태를 가진다. UNCERTAIN의 존재가 핵심이다.

**UNCERTAIN에 들어가는 조건** (`FundsService.capture`):

```java
} catch (CustomException e) {
    if (isNetworkOrCircuitError(e)) {
        markIntentUncertain(intent, determineFailureReason(e));
        return FundsResult.uncertain();
    }
    throw e;
} catch (Exception e) {
    if (isTimeoutException(e)) {
        markIntentUncertain(intent, "TIMEOUT");
        return FundsResult.uncertain();
    }
    return FundsResult.failed();
}
```

감지 기준:
- `WALLET_SERVICE_UNAVAILABLE` / `SERVICE_TIMEOUT` / `CIRCUIT_BREAKER_OPEN` / `MONOLITH_UNAVAILABLE`
- cause 체인에 `TimeoutException` / `ResourceAccessException` / `CallNotPermittedException` 포함

### 3.2 즉시 실패(2상태)로 처리했을 때의 문제

- monolith는 이미 잔액을 차감하고 커밋 완료
- qr-service는 타임아웃 → "실패" UI → 고객 체감 "결제 안 됨"
- 고객이 다시 결제 → 이중 차감 (랜덤 멱등키면 monolith가 새 요청으로 인식)
- **점주 체감**: 이미 알림이 떴거나 안 떴거나 둘 중 하나. 고객과 분쟁

### 3.3 즉시 성공(2상태)으로 처리했을 때의 문제

- qr-service는 "결제 완료" 알림
- 그러나 실제로는 monolith가 못 받았음 → 장부 불일치
- 고객은 포인트가 차감 안 됐는데 영수증이 있는 상태

### 3.4 선택 근거와 트레이드오프

**선택**: UNCERTAIN + 비동기 복구.

| 축 | 득실 |
|---|---|
| 사용자 대기 시간 | ↑ (최대 10초 내에 복구가 돌아야 최종 상태 확정) |
| 일관성 | ↑↑ (monolith와 qr-service의 장부가 반드시 일치) |
| 운영 난이도 | ↑ (UNCERTAIN이 쌓이는지 모니터링 필요) |
| 코드 복잡도 | ↑ (상태머신·복구 스케줄러 추가) |
| 이중 차감 위험 | ↓↓ |

결제의 **정합성 이득 > 사용자 대기 비용**이라고 판단.

---

## 4. 복구 스케줄러 — 2-phase 설계

### 4.1 개요

`PaymentRecoveryService` (`@Scheduled(fixedRate = 10000)`, 10초 간격)가 UNCERTAIN Intent를 스캔해 monolith에 진실을 묻고, 필요시 환불을 돌린다.

```java
@Scheduled(fixedRate = 10000)
public void recoverPeriodically() {
    if (!hasRecoveryTarget.get()) return;                          // 빠른 단락
    if (!isRecovering.compareAndSet(false, true)) return;          // 중복 실행 방지
    try { doRecover(); } finally { isRecovering.set(false); }
}
```

- `hasRecoveryTarget` — `FundsService.markIntentUncertain()`이 `paymentRecoveryService.markRecoveryNeeded()`를 호출해 true로 바꾼다.
- `isRecovering` — 같은 인스턴스에서 동시 실행 방지.
- `@PostConstruct recoverOnStartup()` — **JVM 재시작 직후**에도 UNCERTAIN 남은 것을 한 번 스윕.
- 조회 범위: 최근 7일(`RECOVERY_DAYS = 7`) 이내 UNCERTAIN + 만료 PENDING.

### 4.2 Phase 1 — 외부 호출 (트랜잭션 없음)

```java
public void recoverSinglePayment(PaymentIntent intent) {
    String idempotencyKey = generateIdempotencyKey(intent);        // 결정적 키

    // Phase 1: 외부 API 호출 (트랜잭션 없음)
    RecoveryResult result = performExternalRecovery(intent, idempotencyKey);

    // Phase 2: DB 저장 (짧은 트랜잭션)
    persistRecoveryResult(intentId, result);
}
```

`performExternalRecovery()`는 `recoveryRestTemplate`(connect 5s / read **10s**)을 쓴다. monolith `/internal/payments/check?idempotencyKey=` 로 결제 존재 여부를 확인:

- `exists: false` → `RecoveryResult.noPaymentFound("결제 미발생 확인 - 복구 완료")`
- `exists: true` → `walletClient.refundForRecovery(refundRequest, refundIdempotencyKey)` 호출(`"refund:"` 접두사 키)

재시도 3회(recovery Retry 프로필), 서킷 브레이커 `recovery` 프로필.

### 4.3 Phase 2 — 저장 (짧은 트랜잭션)

```java
private void persistRecoveryResult(Long intentId, RecoveryResult result) {
    transactionTemplate.executeWithoutResult(status -> {
        PaymentIntent fresh = paymentIntentRepository.findById(intentId)
                .orElseThrow(...);
        if (fresh.getStatus() != PaymentStatus.UNCERTAIN) {
            return;                                     // 동시성 보호
        }
        if (result.isSuccess()) {
            fresh.markRolledBack(LocalDateTime.now(), result.getNote());
            paymentIntentRepository.save(fresh);
        } else {
            throw new RuntimeException("복구 실패 - 재시도 필요: " + result.getNote());
        }
    });
}
```

- `TransactionTemplate`로 **명시적 트랜잭션 경계**.
- 현재 상태가 UNCERTAIN이 아니면(= 다른 스레드가 이미 처리) 스킵 — 동시성 보호.
- 실패 시 `RuntimeException`으로 롤백 → 다음 스케줄 사이클에 재시도.

### 4.4 왜 2-phase인가 (이 설계의 핵심)

만약 `recoverSinglePayment`에 `@Transactional`을 붙이면:

1. 트랜잭션 시작 → DB 커넥션 점유
2. monolith `/internal/payments/check` 호출 (최대 10초 대기)
3. 대기 동안 **DB 커넥션을 붙잡고 있음**
4. UNCERTAIN이 10건 쌓이면 10건 * 10초 = 100 커넥션·초 점유
5. HikariCP 풀(보통 10~20) 고갈 → 결제 본 경로 요청들도 DB 커넥션을 못 받음
6. **연쇄 장애**

Phase 1을 트랜잭션 밖으로 뺀 덕분에 외부 API 대기 중에는 커넥션을 점유하지 않는다. Phase 2는 `findById` + `save` 두 쿼리뿐이라 수 ms 내로 끝난다.

### 4.5 결정적 복구 결과 매핑

| monolith 응답 | qr-service 결과 상태 |
|---|---|
| `check.exists = false` | UNCERTAIN → ROLLED_BACK (결제 미발생 확정) |
| `check.exists = true` + refund 성공 | UNCERTAIN → ROLLED_BACK (환불로 상태 정렬) |
| refund 실패 | 상태 유지 → 다음 사이클 재시도 |

> [!warning]
> monolith에 결제가 존재하더라도 최종 상태를 APPROVED로 올리지 않고 **ROLLED_BACK**으로 통일한다. 이유는 (a) UI는 이미 실패를 봤을 가능성이 높고, (b) 환불 트랜잭션으로 장부를 평탄화하는 편이 회계 추적에 유리하기 때문.

### 4.6 타임아웃·재시도 정책 요약

| Phase | 템플릿 | connect | read | retry |
|---|---|---|---|---|
| 1 (check/refund) | `recoveryRestTemplate` | 5s | 10s | 3회 |
| 2 (DB save) | TransactionTemplate | - | - | 다음 사이클 |

### 4.7 대안 비교

| 대안 | 탈락 이유 |
|---|---|
| a) 동기 재시도 루프 (요청 스레드가 기다림) | Tomcat 스레드 점유. 고객이 10초+ 대기. 피크 시 스레드 풀 고갈로 새 요청 거부 |
| b) Saga 패턴 + `saga_log` 이벤트 + 컴펜세이션 체인 | 현재 결제 체인이 짧음(capture 1단계). Saga의 장점인 "여러 단계의 조율"이 과함. 저장소에 `V2__add_saga_log.sql`이 있지만 **미사용**으로 남아 있는 이유가 이것 — 인프라 대비 ROI 낮음 |
| c) 수동 복구(운영자 대시보드만) | SLA 관점에서 수 분 이상 지연. 야간/주말 사각지대 |
| d) Redis Streams 이벤트 소비 | 스트림 인프라 복잡도 추가. 컨슈머 그룹·오프셋 관리 필요. 10초 간격 스캔으로 충분한 트래픽 규모 |

**선택**: 2-phase `@Scheduled` + 결정적 멱등키 + AtomicBoolean 플래그.

---

## 5. RestTemplate 3종 분리 전략

`RestTemplateConfig`에 세 개의 빈이 있다.

```java
@Bean @Primary
public RestTemplate restTemplate(...)         // 읽기: 3s / 5s

@Bean("writeRestTemplate")
public RestTemplate writeRestTemplate(...)    // 쓰기: 2s / 3s

@Bean("recoveryRestTemplate")
public RestTemplate recoveryRestTemplate(...) // 복구: 5s / 10s
```

프로퍼티로 오버라이드 가능: `rest-template.connect-timeout` / `.read-timeout` / `rest-template-write.*` / `rest-template-recovery.*`.

### 5.1 용도별 정책

| 용도 | 템플릿 | connect | read | retry | CB 프로필 |
|---|---|---|---|---|---|
| 일반 읽기 (PIN, 메뉴, 매장) | `restTemplate` | 3s | 5s | 3회 | default |
| **자금 쓰기 (capture/restore)** | `writeRestTemplate` | 2s | **3s** | **1회** | **strict** |
| 알림 발송 | `restTemplate` | 3s | 5s | 2회 | lenient |
| 복구 스케줄러 | `recoveryRestTemplate` | 5s | 10s | 3회 | recovery |

### 5.2 자금 캡처는 반드시 write (재시도 ≠ 0)

질문: 재시도 1회라면 0회로 두는 게 더 안전하지 않은가?

답: 0회로 두면 일시적 커넥션 리셋에도 UNCERTAIN이 남고 복구 스케줄러가 돌아야 한다. 복구는 10초 주기라 최악 10초 지연. 1회 재시도로 **즉시 회복 가능한 트랜지언트 장애**는 현장에서 흡수하고, 진짜 장애만 UNCERTAIN으로 돌리는 게 효율적이다.

그렇다고 3회로 두면? 한 요청이 최대 2s + 3s * 3 = 11초를 Tomcat 스레드가 점유. 점주 앱이 버튼을 누르고 11초 대기하게 된다. **Fail-fast와 현장 재시도의 균형점이 1회**다.

### 5.3 왜 recovery만 재시도 많은가

- 이미 **결정적 멱등키**라서 몇 번을 보내도 이중 결제 안 됨.
- 반드시 결과(있다/없다)를 받아와야 상태머신이 진행됨 → 끈질김 필요.
- 백그라운드 스레드라 사용자 대기 시간 영향 없음.

### 5.4 Spring 구현

`RestTemplateBuilder`로 `connectTimeout` / `readTimeout`만 주입. 재시도·서킷은 AOP(Resilience4j)가 `WalletClient`의 메서드 레벨에 붙는다.

```java
@CircuitBreaker(name = "walletClient", fallbackMethod = "captureFallback")
@Retry(name = "walletClient", fallbackMethod = "captureFallback")
public FundsResponse capture(FundsCaptureRequest req, String idempotencyKey) { ... }
```

---

## 6. Circuit Breaker 3종 (Resilience4j)

### 6.1 프로필

```yaml
resilience4j.circuitbreaker.configs:
  strict:   # WalletClient
    slidingWindowSize: 5
    minimumNumberOfCalls: 3
    failureRateThreshold: 40       # %
    waitDurationInOpenState: 30s
    permittedNumberOfCallsInHalfOpenState: 3
  default:  # CustomerClient/StoreClient/MenuClient
    slidingWindowSize: 10
    minimumNumberOfCalls: 5
    failureRateThreshold: 50
    waitDurationInOpenState: 30s
  lenient:  # NotificationClient
    slidingWindowSize: 20
    minimumNumberOfCalls: 10
    failureRateThreshold: 70
    waitDurationInOpenState: 15s
  recovery: # PaymentRecoveryService
    failureRateThreshold: 60
    waitDurationInOpenState: 15s
```

### 6.2 임계값 근거

| 프로필 | 실패율 | 근거 |
|---|---|---|
| strict 40% | 결제는 실패 비용이 가장 높음. 작은 신호에도 빠르게 차단 | 5번 중 2번 실패하면 OPEN |
| default 50% | 읽기는 재시도로 흡수 가능. 절반 실패면 다운으로 간주 | 일반 산업 기본값 |
| lenient 70% | 알림은 본 비즈니스 영향 없음. 실패율 높아도 버팀 | 본 경로 영향 최소화 |
| recovery 60% | 복구는 꾸준함 > 민감도. 너무 민감하면 UNCERTAIN 누적 | 중간 값 |

### 6.3 상태 전이

```
CLOSED ── 실패율 임계 초과 ──► OPEN ── waitDuration ──► HALF_OPEN
   ▲                                                        │
   └────────── 테스트 호출 성공 ──────────────────────────┘
                (실패 시 OPEN 재진입)
```

OPEN 상태에서 호출은 즉시 `CallNotPermittedException`으로 차단 → `FundsService.isTimeoutException()`이 cause chain에서 감지 → UNCERTAIN.

### 6.4 대안 탈락

| 대안 | 이유 |
|---|---|
| Hystrix | Deprecated (2018년 유지보수 종료). 신규 프로젝트 채택 비권장 |
| Alibaba Sentinel | Dashboard 등 운영 도구가 별도 인프라 요구. Resilience4j는 Spring Boot Actuator에 통합 |
| 서킷 없이 타임아웃만 | 실패가 누적되어도 계속 호출 시도. 한 번에 스레드 풀 마름. **Cascading failure 방지 불가** |

---

## 7. DB 락 전략

### 7.1 잔액: PESSIMISTIC_WRITE + 3초 타임아웃

`WalletStoreBalanceRepository` (monolith):

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "3000"))
@Query("select b from WalletStoreBalance b ...")
Optional<WalletStoreBalance> lockByWalletIdAndStoreId(Long walletId, Long storeId);
```

락 대기 3초 초과 → `PessimisticLockException` / `LockTimeoutException` → monolith는 `FundsResponse.paymentInProgress()`(errorCode `"PAYMENT_IN_PROGRESS"`) 반환 → qr-service는 `throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS)` → HTTP **409** + `Retry-After: 2`.

### 7.2 왜 500이 아닌 409인가

- 500은 "서버 내부 문제" — 클라이언트는 문제 해결에 기여할 수 없음.
- 409 Conflict는 "리소스 상태 충돌" — 재시도 가능한 의미를 표준적으로 전달.
- `Retry-After: 2` 힌트까지 붙여 클라이언트 재시도 속도 조절.
- 500으로 떨어뜨리면 CB가 실패로 카운트해 OPEN까지 갈 수 있음 — 락 대기는 일시적 경합이지 monolith 장애가 아님.

### 7.3 원자적 조건부 UPDATE

`decrementIfEnough` / `decrementLotIfEnough` 쿼리는 `WHERE balance >= amount` 형태로 잔액 부족을 **영향 행 수 0**으로 감지한다. 락 없이도 안전한 구간(고빈도 차감)에 사용.

```sql
UPDATE wallet_store_balances
   SET balance = balance - :amount
 WHERE wallet_id = :walletId AND store_id = :storeId
   AND balance >= :amount
```

### 7.4 대안 비교

| 대안 | 탈락 이유 |
|---|---|
| a) 낙관락 `@Version` only | 동시 요청이 많은 피크 시 재시도 폭증. 결제 UX에서 "실패 후 재시도 UI"는 불쾌 |
| b) Redis 분산락(Redisson) | 인프라 의존성 증가. DB 비관락으로 충분한 볼륨. DB·Redis 양쪽 상태 동기화 부담 |
| c) Serializable 격리 | 전체 트랜잭션 직렬화. 처리량 급락, 범위 락 데드락 위험 |

### 7.5 PaymentIntent는 왜 낙관락

- Intent는 **상태 전이 충돌**이 주된 경쟁 — 같은 intent에 동시 승인/취소가 오는 상황.
- 경합 빈도가 낮음(고객 한 명이 같은 QR에 동시에 두 action 누를 가능성).
- `@Version`으로 충돌 감지 → 409 → 재시도 시 멱등키 replay로 멱등 처리.
- 비관락을 걸면 scan 범위가 넓어지고 unnecessary blocking 발생.

반면 Wallet은 같은 행에 **다중 사용자 동시 결제**가 실제로 일어남 → 비관락이 맞음.

---

## 8. 보상 트랜잭션 (Compensation)

### 8.1 자금 캡처 성공 + Intent 저장 실패

- 캡처 완료 후 `markApproved(now)` 커밋 전 JVM 다운.
- 복구 스케줄러가 다음 사이클에 UNCERTAIN으로 발견.
- monolith `/internal/payments/check` → `exists: true` → `Wallet.restore` 또는 `refundForRecovery` 호출해 장부 정렬.

### 8.2 토스 결제 성공 + DB 저장 실패 (선결제 경로)

- `PrepaymentService.confirmPayment`에서 토스는 이미 승인됐는데 포인트 적립·장부 커밋 실패.
- 토스 취소 API로 원거래 취소 호출.
- 멱등키는 토스에도 동일하게 전달해 중복 취소 방지.

### 8.3 Invariant 위반

`FUNDS_INVARIANT_VIOLATION`(500) — Balance와 Lot 합계 불일치. 이는 자동 복구가 **불가능**한 상태(데이터가 이미 깨짐). 알람 + 운영자 수동 개입 + 감사 로그 분석.

---

## 9. 구체적 타임아웃 시나리오 드릴다운

각 시나리오마다 **언제 발생 → 어떻게 감지 → 어떻게 복구 → 클라이언트 경험**으로 정리.

### 시나리오 1 — qr-service → monolith 캡처 호출 read timeout

- **언제**: approve 단계 (5)에서 `writeRestTemplate`(read 3s) 초과.
- **감지**: `ResourceAccessException` → `FundsService.isTimeoutException(e)` true.
- **동작**: `markIntentUncertain(intent, "TIMEOUT")` + `markRecoveryNeeded()`. `FundsResult.uncertain()` 반환.
- **클라이언트**: 특정 에러 코드(예: `PAYMENT_UNCERTAIN`) 수신. UI는 "결제 처리 중입니다" 메시지 + 일정 시간 후 `/api/payments/intent/{publicId}` 폴링.
- **복구**: 10초 내 스케줄러가 monolith 조회 → APPROVED 여부 판정 → 환불 또는 ROLLED_BACK 확정.

### 시나리오 2 — 캡처 성공 후 Intent 상태 저장 실패 (JVM 죽음)

- **언제**: monolith 200 OK 수신 후, `markApproved(now)` 커밋 직전에 qr-service 컨테이너 SIGKILL.
- **감지**: 재기동 후 `@PostConstruct recoverOnStartup()`이 UNCERTAIN/만료 PENDING 스캔.
- **동작**: Intent가 PENDING인 채 3분 만료 → EXPIRED로 갈 수도 있지만, `findRecoveryTargets`가 EXPIRED 후보도 포함(최근 7일, 만료 PENDING 포함).
- **복구**: `check(idempotencyKey=...)` → `exists:true` → refund → ROLLED_BACK.
- **클라이언트**: 이미 연결 끊김. 다음 접속 시 intent 조회 결과로 최종 상태 확인.

### 시나리오 3 — 고객 네트워크로 202 응답 유실

- **언제**: `IdemStatus.IN_PROGRESS` 응답(202 + Retry-After: 2)이 유실됨.
- **감지**: 클라이언트는 타임아웃으로 인식 → 같은 Idempotency-Key로 재요청.
- **동작**: 서버는 다시 `beginOrLoad` → 기존 IN_PROGRESS 발견 → 또 202 Retry-After 반환. 이 동안 원래 트랜잭션이 완료되면 DONE 전이 → 다음 재시도는 200 replay로 완료.
- **클라이언트**: Retry-After 2s 준수하며 재시도. 3~4회 내 최종 응답.

### 시나리오 4 — 서킷 OPEN 상태에서 결제 요청

- **언제**: 바로 직전 5회 호출 중 40% 이상 실패(strict) → `walletClient` CB OPEN.
- **감지**: 호출 즉시 `CallNotPermittedException`. fallback으로 `WALLET_SERVICE_UNAVAILABLE` 예외화.
- **동작**: `isNetworkOrCircuitError(e) = true` → UNCERTAIN 전이 + 복구 플래그.
- **클라이언트**: "결제 처리 중" UI. 서킷이 HALF_OPEN으로 내려오고 성공하면 자동 복구.
- **복구**: 30초 후 HALF_OPEN에서 3회 테스트. 성공 시 CLOSED. 그 사이 누적된 UNCERTAIN은 스케줄러가 처리.

### 시나리오 5 — Wallet 비관락 대기 3s 초과

- **언제**: 같은 지갑·매장 조합에 여러 결제 동시 진입. A가 락 보유, B가 3초 대기 초과.
- **감지**: monolith `InternalWalletService.capture` → `PessimisticLockException`/`LockTimeoutException`.
- **동작**: monolith는 `FundsResponse.paymentInProgress()` (200 OK + `errorCode: "PAYMENT_IN_PROGRESS"`) 반환. qr-service는 이를 해석해 `CustomException(PAYMENT_IN_PROGRESS)` → HTTP 409 + Retry-After: 2.
- **클라이언트**: 2초 후 재시도. 같은 Idempotency-Key라 중복 차감 없음. 서킷에도 실패로 카운트되지 않음(200 응답 자체는 성공).
- **주의**: 이 케이스는 UNCERTAIN이 아니라 **명시적 실패**. monolith는 자금을 건드리지 않았음이 확실.

### 시나리오 6 — 복구 스케줄러 실행 중 /internal/payments/check 도 타임아웃

- **언제**: monolith 전체가 다운. recovery RestTemplate(10s)도 timeout.
- **감지**: Retry 3회 × (connect 5s + read 10s) 후 실패. recovery CB가 누적되면 OPEN.
- **동작**: `persistRecoveryResult`에서 `RuntimeException` → 트랜잭션 롤백. Intent는 UNCERTAIN 유지. `hasRecoveryTarget` true 유지.
- **재시도**: 10초 후 다음 `recoverPeriodically` 호출에서 다시 시도. monolith 복구되면 자동 해결.
- **클라이언트**: 그동안 intent 조회 시 UNCERTAIN. 일정 시간 초과 시 고객센터 안내.

### 시나리오 7 — Idempotency-Key 중복 (같은 키, 다른 본문)

- **언제**: 클라이언트 버그로 PIN이 다른데 같은 UUID 사용.
- **감지**: `beginOrLoad` 후 `isBodyConflict(slot, bodyHash)` true.
- **동작**: `IDEMPOTENCY_BODY_CONFLICT` (409).
- **클라이언트**: 새 UUID 발급 후 재요청. 단, PIN 변경으로 재시도가 실제 필요한 경우만.

### 시나리오 8 — FCM/SSE 알림 실패 (결제 자체는 성공)

- **언제**: 캡처 200 OK, markApproved 성공. 그러나 `sendApprovalNotifications`에서 FCM 토큰 만료.
- **감지**: 알림 경로는 `lenient` CB. 70%까지 실패 용인.
- **동작**: try-catch로 알림 실패를 삼킴. 본 경로 200 응답 유지. 로그로 경고.
- **클라이언트**: 결제 성공 응답을 정상 수신. 푸시 알림만 못 받음.
- **이유**: 알림은 비본질 — 차단하면 결제가 막힘. "관대(lenient)" 프로필의 설계 목적.

---

## 10. 배운 것 — 결제 안정성 설계 체크리스트

1. **타임아웃은 실패가 아니다** — 3상태(UNCERTAIN)를 명시적으로 가진다.
2. **재시도 안전성의 전제는 멱등성** — 결정적 키(namespace + resource id)로 만들어 복구 경로에서도 재사용.
3. **외부 호출과 DB 트랜잭션을 절대 한 트랜잭션에 묶지 마라** — 커넥션 풀이 풀린다. 2-phase로 분리.
4. **RestTemplate은 용도별로 나눠라** — 읽기·쓰기·복구의 정책이 다르다.
5. **Fail-fast + 비동기 복구** — 사용자 대기 짧게, 정합성은 배후에서 맞춘다.
6. **서킷 브레이커는 임계값마다 이유가 있어야 한다** — 단순 기본값 쓰지 말 것.
7. **락 타임아웃은 409로 돌려줘라** — 500은 관측치에 노이즈.
8. **낙관락 vs 비관락은 경합 빈도·실패 비용으로 갈라라** — Intent는 낙관, Wallet은 비관.
9. **JVM 재시작까지 상정한다** — `@PostConstruct`에서 복구 스윕.
10. **복구 결과는 결정적 매핑으로** — "UNCERTAIN → ROLLED_BACK" 정책 단순화.
11. **멱등키 본문 해시는 canonical JSON** — 키 순서·공백 차이로 충돌 내지 마라.
12. **알림은 본 경로와 분리** — 관대 CB + 로그만.

---

## 11. 면접·시험 대비 Q&A

**Q1. 타임아웃과 실패는 어떻게 다른가?**
A. 실패는 서버가 명시적으로 오류를 응답한 상태라 결과가 확정된다. 타임아웃은 요청이 도달 못 했는지, 처리 후 응답이 유실됐는지 모르는 상태다. 결제에서는 이 둘을 같게 취급하면 이중 차감이 생긴다.

**Q2. UNCERTAIN을 왜 도입했나?**
A. 타임아웃 시 즉시 실패 또는 즉시 성공으로 처리하면 장부 불일치가 필연이다. "결과 불명"을 별도 상태로 표현하고 복구 스케줄러가 진실을 확인해 ROLLED_BACK으로 정렬하기 위해서다.

**Q3. Saga 패턴을 왜 안 썼는가?**
A. 현재 결제 체인은 사실상 `capture` 한 단계다. Saga의 "여러 단계 보상 체인"이라는 장점이 발휘되지 않는다. `saga_log` 테이블은 향후 확장 대비로 남겨두되 현재 로직은 단순 2-phase 스케줄러로 충분하다.

**Q4. 2-phase 복구가 없으면 어떻게 되나?**
A. `@Transactional`을 복구 메서드에 걸면 외부 10초 타임아웃 동안 DB 커넥션을 붙잡는다. UNCERTAIN 10건이면 100 커넥션·초. HikariCP 풀이 10~20이면 금방 고갈, 본 경로 결제까지 cascade 장애.

**Q5. 결정적 멱등키의 장점은?**
A. 복구 경로가 같은 키를 재생성할 수 있다. "이 intent의 결제 상태"를 monolith에 물을 때 동일 UUID를 쓸 수 있어, 랜덤 UUID 방식에서는 불가능한 후속 조회·환불이 가능해진다.

**Q6. 낙관락 대신 비관락을 쓴 이유는?**
A. Wallet의 잔액 행은 동시 결제 경합이 실제로 일어난다. 낙관락이면 충돌 → 재시도 → 사용자에게 "다시 시도" UI가 노출돼 UX가 나쁘다. 비관락 + 3s 타임아웃으로 대부분의 경쟁을 서버 내부에서 흡수한다.

**Q7. 쓰기는 fail-fast인데 복구는 왜 끈질기게 재시도하나?**
A. 쓰기는 사용자 대기 시간이 직접 비용이다. 대신 UNCERTAIN으로 넘겨 비용을 이연시킨다. 복구는 백그라운드라 대기 비용이 없고, 결정적 멱등키로 중복 효과도 없다. 반드시 결과를 받아와야 상태가 확정되므로 끈질기게 재시도한다.

**Q8. 409와 500은 어떤 기준으로 가르나?**
A. 409는 "재시도 가능한 상태 충돌", 500은 "서버 내부 오류로 클라이언트가 할 일 없음". 락 타임아웃은 일시 경합이라 2초 후 재시도하면 풀리므로 409가 맞다. invariant 위반이나 예상 외 예외는 500.

**Q9. Idempotency-Key 본문 해시를 왜 쓰는가?**
A. 같은 키로 다른 본문이 오면(클라이언트 버그·공격) 다른 결제를 같은 것으로 오인해 replay할 위험이 있다. body hash 충돌 검사로 409 BODY_CONFLICT 반환해 이를 차단한다.

**Q10. canonicalObjectMapper가 왜 필요한가?**
A. `{"a":1,"b":2}` 와 `{"b":2,"a":1}` 은 JSON 동치지만 바이트는 다르다. 키 정렬·공백 제거·null 배제 등 정규화를 거친 뒤 해시해야 같은 요청이 같은 해시를 낸다.

**Q11. 서킷 브레이커 임계값을 40/70처럼 다르게 둔 이유는?**
A. 경로별 실패 비용이 다르다. 결제는 실패 비용이 커서(이중 차감/장부 불일치) 40%로 예민하게, 알림은 본 경로 영향이 없어 70%까지 허용한다. 복구는 60%로 중간.

**Q12. JVM 재시작 직후 어떻게 복구되나?**
A. `PaymentRecoveryService.@PostConstruct recoverOnStartup()`이 한 번 플래그를 올리고 `recoverPeriodically()`를 직접 호출해 스윕. 이후는 10초 주기 스케줄러가 돌아간다.

**Q13. `/internal/payments/check`가 없으면 복구가 가능한가?**
A. 불가능하다. qr-service는 monolith에 실제 결제가 찍혔는지 모른다. 이 조회 엔드포인트가 **진실의 단일 원천(single source of truth)**이다. 멱등키 기반이라 결정적 조회가 가능한 것.

**Q14. ROLLED_BACK 대신 APPROVED로 회복하지 않는 이유는?**
A. 클라이언트는 이미 "알 수 없음"을 경험했을 가능성이 높다. 회계상으로도 capture → refund 한 쌍이 기록돼야 추적이 쉽다. UX·감사 편의 양쪽에서 ROLLED_BACK 통일이 유리하다.

**Q15. 복구 스케줄러가 영원히 실패하면?**
A. Intent는 UNCERTAIN 유지 + 경고 로그. 운영 대시보드에서 UNCERTAIN count 메트릭을 알람으로 건다(`resilience4j_*` + 커스텀 게이지). 7일 경과 후에도 남아 있으면 `findRecoveryTargets` 범위 밖이 되어 수동 개입이 필요하다.

**Q16. 알림 실패가 결제 실패로 전파되지 않는 이유는?**
A. 알림 경로는 `lenient` CB + try-catch로 감싸 본 경로에 예외를 전파하지 않는다. 본질은 결제이고 알림은 보조 기능이라 결합도를 낮췄다. SSE/FCM은 재접속·재푸시 경로가 따로 있다.

**Q17. 재시도 안전한 GET까지 재시도 횟수를 다르게 둔 이유는?**
A. GET은 멱등이라 3회까지 재시도해도 안전하고, 짧은 네트워크 깜빡임을 흡수하는 편이 UX에 좋다. 쓰기는 1회로 제한해 트랜지언트 장애만 흡수하고 진짜 장애는 UNCERTAIN으로 보낸다.

---

## 참고 파일 (절대 경로)

- `C:/keeping/backend/qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/PaymentIntentService.java`
- `C:/keeping/backend/qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/FundsService.java`
- `C:/keeping/backend/qr-service/src/main/java/com/ssafy/keeping/qr/domain/intent/service/PaymentRecoveryService.java`
- `C:/keeping/backend/qr-service/src/main/java/com/ssafy/keeping/qr/config/RestTemplateConfig.java`
- `C:/keeping/backend/docs/architecture/ADR-002-payment-stability-enhancement.md`
- `C:/keeping/backend/docs/patterns/resilience.md`
- `C:/keeping/backend/docs/patterns/concurrency-and-idempotency.md`

*기준일: 2026-04-14 · 개정: 2026-04-16 (섹션 1A · 4-Actor 유저 플로우 다이어그램 추가)*

## 관련 문서

- [[resilience]] — 결제 타임아웃 학습이 복원력 설계로 발전
