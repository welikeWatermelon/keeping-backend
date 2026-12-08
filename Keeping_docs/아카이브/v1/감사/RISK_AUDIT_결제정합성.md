---
title: Keeping 백엔드 위험 감사 — 결제·지갑 정합성 / 멱등성 / 복구
tags: [아카이브, 감사]
created: 2026-12-06
updated: 2026-12-06
---

# Keeping 백엔드 위험 감사 — 결제·지갑 정합성 / 멱등성 / 복구

> 범위: 결제·지갑 동시성/정합성, 멱등성, 결제 복구 스케줄러
> 방식: wallet / payment(intent·internal) / idempotency / recovery 도메인 코드 정독 + 핵심 결함 코드 교차검증
> 작성일: 2026-06-29

---

## 한 줄 요약

이 시스템의 가장 근본적인 위험은 **"서비스 간 캡처(monolith DB 커밋)와 intent 상태 전이(qr DB 커밋)를 하나의 `@Transactional`로 감싸 원자적인 것처럼 다루는 것"** 이다. 둘 사이엔 진짜 트랜잭션 경계가 있어서, 그 틈에서 죽으면 **돈은 빠졌는데 주문은 PENDING으로 남고 → 복구 스케줄러가 자동 환불** 해버린다. 멱등성 레이어도 동시 첫요청을 원자적으로 선점하지 못해 **이중 실행(이중 결제)** 창이 열려 있다.

> **인프라 전제 (정정됨, 2026-06-29):** 실제 2-EC2 배포에서 monolith와 qr-service는 **MySQL도 Redis도 물리적으로 완전히 분리된 별개 인스턴스**를 쓴다 (`keeping-mysql`/`keeping-redis` vs `qr-mysql`/`qr-redis`, `deploy/*` 기준). CLAUDE.md의 "공유 DB/Redis"는 로컬·테스트용 `docker-compose.msa.yml` 올인원 한정이며 프로덕션이 아니다. 두 서비스 간 데이터는 **REST/Webhook(HTTP)** 으로만 오간다 (예: monolith Store/Menu 변경 → webhook → qr가 자기 `qr-redis`에 캐시).
>
> **이 정정은 아래 CRITICAL/HIGH 결론을 바꾸지 않는다. 오히려 강화한다.** 공유 트랜잭션도, 서비스 간 공유 Redis 락도 물리적으로 존재할 수 없으므로 — C1~C4의 정합성 결함은 어떤 DB/Redis 트릭으로도 못 메운다. 정합성은 전적으로 **멱등성 + 보상(복구) 설계의 정확성**에 달려 있는데, 바로 그 두 축이 아래처럼 깨져 있다. (saga/outbox가 사실상 유일한 정답.)

---

## 🔴 CRITICAL (돈이 새거나 이중 결제)

### C1. 멱등키 선점이 원자적이지 않다 → 동시 첫 요청 이중 실행

**파일:** `qr-service/.../domain/idempotency/service/IdempotencyService.java#beginOrLoad` (39–62), monolith 동일 클론
**검증됨 (직접 읽음):**

```java
@Transactional                                    // 호출자 tx에 합류(REQUIRED)
public IdemBegin beginOrLoad(...) {
    Optional<IdempotencyKey> existing = repo.findByActorTypeAndActorIdAndPathAndKeyUuid(...); // SELECT
    if (existing.isPresent()) return new IdemBegin(existing.get(), false);
    ...
    return new IdemBegin(repo.save(idem), true);  // 단순 save, flush 없음, REQUIRES_NEW 없음
}
```

**문제:** SELECT → 조건부 INSERT인데 `SELECT FOR UPDATE`도, INSERT-우선-후-`DataIntegrityViolationException` 캐치도, flush도 없다. `@Transactional`이 호출자(approve/initiate/sharePoints/capture) 트랜잭션에 합류하므로 IN_PROGRESS 행은 **메서드 전체가 끝날 때까지 DB에 커밋되지 않는다.** 유니크 제약 `uk_idem_scope`는 커밋 시점에야 작동.

**시나리오 (이중 결제):** 동일 Idempotency-Key의 R1, R2 동시 도착 →
1. R1: SELECT 빈 결과 → save(버퍼링, 미커밋)
2. R2: SELECT **여전히 빈 결과**(R1 미커밋) → save(버퍼링)
3. 둘 다 `isCreated()==true` → IN_PROGRESS 202 분기를 건너뛰고 **둘 다 실제 결제 실행**
4. 커밋 시 둘째가 유니크 위반으로 롤백 — 하지만 **DB 밖 효과(Toss confirm, FCM, 교차서비스 capture)는 롤백 안 됨** → 실제 이중 캡처/이중 외부호출, 클라이언트는 500.

설계 의도였던 "IN_PROGRESS 선점 → 202" 분기는 진짜 동시성에선 **도달 불가능한 죽은 코드**.

**개선 방향:** `beginOrLoad`를 `Propagation.REQUIRES_NEW` + `saveAndFlush`로 바꿔 IN_PROGRESS를 side-effect 전에 커밋, 유니크 위반을 캐치해 패자를 202/replay 경로로 전환. 또는 INSERT-first-then-catch 예약 패턴.

---

### C2. 캡처는 커밋됐는데 approve tx가 그 뒤에서 실패 → 돈 빠지고 주문 PENDING, 이후 자동 환불

**파일:** `qr-service/.../domain/intent/service/PaymentIntentService.java#approve` (260–387)
**검증됨 (직접 읽음):** `approve`는 `@Transactional`(260). 내부 순서:

```
334  customerClient.verifyPin(...)        // 원격 호출
343  fundsService.capture(...)            // 교차서비스 → monolith가 자기 DB에 잔액차감 커밋
366  intent.markApproved(now)             // dirty, 아직 미커밋
376  sendApprovalNotifications(...)       // 원격 호출 ×2
379  idempotencyService.completeStrict()  // 같은 qr tx에 합류
→ 메서드 반환 시점에 qr tx 커밋
```

**문제:** 343에서 monolith는 **자기 트랜잭션으로 잔액차감을 이미 커밋**한다. 그런데 그 이후(JVM 크래시, 파드 kill, DB 커넥션 드롭, `@Version` 충돌, 커밋 타임아웃)로 qr tx가 커밋 실패하면 → monolith: 돈 빠짐 / qr: `markApproved` 롤백 → **intent는 PENDING으로 남음.**

**더 나쁜 점:** 성공적 캡처 후 커밋 실패는 절대 `UNCERTAIN`이 안 된다(UNCERTAIN은 capture 타임아웃/서킷오픈 때만). 복구 쿼리는 `UNCERTAIN` 또는 `expiresAt < now`인 PENDING을 잡는데, 3분 뒤 expired-PENDING으로 걸리면 복구가 `checkPayment`로 "캡처 존재" 확인 후 **환불(refund)** 해버린다 → **고객은 물건 받고, 가맹점은 돈 못 받음.**

---

### C3. 복구는 UNCERTAIN→APPROVED 전이가 아예 없다 → 성공한 캡처를 항상 환불

**파일:** `qr-service/.../domain/intent/service/PaymentRecoveryService.java#performExternalRecovery`, `PaymentIntent.java`
**문제:** intent CLAUDE.md엔 "캡처가 실제 성공했으면 APPROVED"라고 적혀 있으나 **코드엔 APPROVED 전이가 없다.** `checkPayment.exists == true`면 하는 일은 오직 (1) 환불 발행, (2) `markRolledBack` 뿐. 복구는 "조정(reconciliation)"이 아니라 무조건 "되돌리기(undo)". C2와 합쳐지면 **정상 결제가 체계적으로 환불되는 돈 손실 경로**.

추가로 `markRolledBack`/`markRecoveryFailed`는 `status != UNCERTAIN`이면 `PAYMENT_STATUS_CONFLICT`를 던지는데, 복구 대상엔 expired-PENDING도 포함된다. PENDING이 들어오면 → 예외 → 롤백 → retryCount만 10까지 증가 → `markMaxRetryExceeded`도 또 throw → **영구히 PENDING에 박힘.** (`expirePendingIntents`는 존재하지만 **호출하는 스케줄러가 없다** → PENDING→EXPIRED 전이가 아무 데서도 안 일어남.)

---

### C4. 취소(cancel-charge): Toss 환불을 DB 반영 전에 호출 → 롤백 시 실제 돈만 환불, 포인트 미회수

**파일:** `monolith/.../domain/charge/service/CancelService.java#cancelPayment` (61–94) → `saveCancelAndRefundPoints` (148–197)
**검증됨 (직접 읽음):**

```java
@Transactional
public CancelResponseDto cancelPayment(...) {
    Transaction tx = validateCancellation(...);     // lot 락
    TossCancelResponse r = tossPaymentClient.cancelPayment(...);  // 81: 외부 환불 먼저
    if (!r.isSuccess()) throw ...;
    return saveCancelAndRefundPoints(tx, r);         // 92: DB 반영 나중
}
// saveCancelAndRefundPoints:
WalletStoreBalance balance = repo.findByWalletAndStore(...);  // 177: 락 없음
balance.subtractBalance(lot.getAmountTotal());               // 181: 부족 시 IllegalArgument throw
```

**문제:** Toss 환불(외부, 비가역)이 DB 쓰기보다 먼저. `saveCancelAndRefundPoints`의 `subtractBalance`는 잔액 부족 시 예외 → **전체 tx 롤백, 그러나 Toss 환불은 이미 성공** → 실제 돈 환불 + 포인트 회수 안 됨 = 플랫폼 손실. 게다가 balance는 **락 없이** load-modify-save라 동시 capture와 경합 시 lost-update/underflow.

**개선 방향:** DB 차감을 (원자적 `decrementIfEnough` + 락) 먼저 커밋하고 Toss 환불은 그 이후, 혹은 환불 실패 시 보상까지 묶는 outbox 패턴. 최소한 balance를 PESSIMISTIC_WRITE로 락.

---

## 🟠 HIGH (멈춤·교착·복구불능)

### H1. capture()에서 balance와 lot 차감이 어긋나도 커밋된다 (원장 드리프트)

**파일:** `monolith/.../domain/internal/service/InternalWalletService.java#capture` (184–280)
balance는 차감하지만 lot 차감이 부족하면(`lotLeft != 0`) **롤백 없이 warn 로그만** 찍고 커밋. balance는 만료 개념이 없고 lot은 만료 제외 → 만료된 lot의 돈이 balance에 남아 있으면 **만료 자금으로 결제 성공 + 원장/`WalletLotMove` 감사 불완전** → 이후 환불 복원 로직이 깨짐.

### H2. share/reclaim/settle 다중 락 순서 비결정적 → AB-BA 교착

**파일:** `monolith/.../domain/wallet/service/WalletService.java`
`doSharePoints`는 `(개인, 그룹)` 순으로 잠그고 `settleShareToIndividual`은 `(그룹, 개인)` 순. 동일 두 행을 역순으로 잠그는 전형적 데드락. 게다가 `lockAllByWalletIdAndStoreIdOrderByAcquiredAt`엔 **락 타임아웃 힌트가 없어**(balance 락은 3초 있음) InnoDB 기본(약 50초) 대기 → 경합이 장기 스톨로.
**개선:** 락 키를 항상 오름차순(walletId→storeId)으로 정렬해 획득, lot 락에도 타임아웃 힌트.

### H3. 멱등 IN_PROGRESS가 동시 호출자에게 안 보임 → 202 분기 사실상 무력

C1의 다른 증상. IN_PROGRESS가 외부 tx 끝에야 커밋되므로 진짜 IN_PROGRESS-가시 창이 없다. `acceptedWithRetryAfterSeconds(2)` 202 경로는 동시성에선 죽은 코드.

### H4. qr stalled-cleanup이 IN_PROGRESS를 하드 삭제 → 5분 후 이중 실행 재개

**파일:** `qr-service IdempotencyService#cleanupStalledInProgress` (116–127, 직접 읽음)
`createdAt` 기준 5분 초과 IN_PROGRESS를 `deleteAll`. 처리 중이거나 DONE 전이가 느린 정상 요청도 5분 시점에 키가 사라짐 → 재시도 시 키 없음 → **side-effect 재실행.** (monolith는 반대로 cleanup이 **아예 없어** 크래시 시 IN_PROGRESS 영구 잔존 → 영구 202.)

### H5. 복구 트리거가 in-memory `AtomicBoolean` → 재시작 시 유실, 다중 인스턴스 미보호

**파일:** `PaymentRecoveryService` (`hasRecoveryTarget`/`isRecovering` AtomicBoolean)
ShedLock/Redis락/`SELECT ... FOR UPDATE SKIP LOCKED`/리더선출 **전무**(확인됨). 단일 t3.small 전제라 현재는 잠재적이지만, 수평 확장·롤링 재배포 겹침 시 같은 UNCERTAIN intent를 두 인스턴스가 동시 처리. 현재 이중 환불을 막는 건 오직 monolith의 `refund:<publicId>` 멱등키 한 겹뿐 → 방어 깊이 없음.

### H6. 복구 스냅샷 직렬화 실패를 삼킴 → 성공 결제가 영구 replay 불가

**파일:** `IdempotencyService#complete`/`completeCharge`
`valueToTree` 실패를 `catch`로 삼키고 status는 DONE으로. 재시도 시 `responseJson == null`이라 `IDEMPOTENCY_REPLAY_UNAVAILABLE`. 돈은 움직였는데 클라이언트는 결과를 영영 못 받음. 고가치 경로(`sharePoints`/`capture`)가 하필 이 삼키는 버전을 호출.

---

## 🟡 MEDIUM (엣지·운영)

- **M1. expired-PENDING 무한 재시도/알림 폭주:** `expirePendingIntents` 미호출로 버려진 장바구니가 매 10초 복구 대상 → `/payments/check`·환불 시도 반복, retry 5부터 Slack 경보 폭주(인시던트 때 더 심함).
- **M2. canonical 매퍼가 POJO 필드 정렬 안 함:** `ORDER_MAP_ENTRIES_BY_KEYS`만 켜고 `SORT_PROPERTIES_ALPHABETICALLY`는 꺼짐. 지금은 고정형 DTO라 잠재적이나, raw Map/JsonNode 직렬화하는 순간 동일 의미 바디가 다른 해시 → 거짓 `BODY_CONFLICT`. `canonicalizeCaptureBody`는 raw DTO를 그대로 해싱해 부수 필드까지 해시에 흘러듦.
- **M3. capture 미인가 차단 부재:** `customerId`가 `walletId`를 소유/멤버인지 검증 안 함(내부 엔드포인트라 노출은 제한적이나 정합성 갭).
- **M4. 캐시 웹훅 순서/멱등성 없음:** `@Async`+`@Retryable` 재정렬로 삭제된 store/menu가 qr 캐시에 부활 가능 → 닫힌 매장에 intent 허용 위험.
- **M5. 복구 startup 블로킹:** `@PostConstruct`에서 동기로 외부 HTTP 복구 실행 → 백로그 클 때 기동 지연/헬스체크 실패.
- **M6. 복구 에러 `e.getMessage()`만 로깅:** OptimisticLock/NPE는 메시지가 null이라 트리아지 불가, 메트릭도 언더카운트.

---

## 우선순위 제안 (디벨롭 순서)

1. **C4** — 실제 돈 손실. cancel에서 DB 차감(락+원자적)을 Toss 호출보다 먼저, 또는 보상 포함 outbox.
2. **C1/H3/H4** — 멱등 선점을 `REQUIRES_NEW + saveAndFlush + 유니크위반 캐치`로 재설계. cleanup은 하드삭제 대신 terminal 상태(FAILED)로.
3. **C2/C3/H5** — capture 커밋과 intent 전이 사이의 saga/outbox 도입. 복구에 **APPROVED 전이 추가**(존재하면 환불 말고 승인). 복구에 DB 레벨 클레임/락(SKIP LOCKED 또는 ShedLock).
4. **H1** — `lotLeft != 0`을 로그가 아니라 롤백/에러로. balance의 lot 만료 추적 정책 결정.
5. **H2** — 락 키 결정적 정렬 + lot 락 타임아웃 힌트.
6. **M1** — `expirePendingIntents` 스케줄러 연결(PENDING→EXPIRED), 복구 알림 디바운스.

---

## 🧱 추가: 인프라·구조적 위험 (2차 — 분리 인프라/SSE 관점)

분리 인프라(서버별 Nginx+MySQL+Redis)와 SSE 구조를 다시 보면서 발견한, 결제 정합성과 별개의 구조적 폭탄들.

### S1. (HIGH·실배포 버그) `QR_SERVICE_URL` 기본값/누락으로 monolith→qr webhook 전부 실패

**파일:** `monolith/.../resources/application-prod.yml` (`qr-service.url`), `deploy/monolith/docker-compose.yml`, `deploy/monolith/.env.example`
프로덕션 기본값이 `http://qr-service:8082`였는데 — (1) qr-service는 **8081**에서 listen(8082는 오기), (2) 2-EC2 구조에서 호스트명 `qr-service`는 monolith EC2의 도커 네트워크에 없어 **DNS resolve 자체가 안 됨**. 게다가 `deploy/monolith` compose·`.env.example`엔 `QR_SERVICE_URL`이 **누락**되어 그대로 틀린 기본값으로 떨어진다. 결과: **monolith→qr Store/Menu 캐시 동기화 webhook이 프로덕션 구성 그대로면 100% 실패** → qr 캐시가 영구 stale(닫은 매장/바뀐 메뉴가 결제에 그대로 노출). 감사의 M4(웹훅 순서 문제)는 "순서"가 아니라 아예 "작동 안 함" 수준이었던 셈.
**조치(반영됨):** prod 기본값 8081로 수정, `deploy/monolith`의 compose/.env에 `QR_SERVICE_URL`(qr EC2 Private IP:8081) + `QR_WEBHOOK_ENABLED` 추가. 배포 시 실제 Private IP로 설정 필수.

### S2. (HIGH) SSE 상태가 전부 in-memory → monolith 수평 확장 시 알림 유실 + 단일장애점

**파일:** `monolith/.../domain/notification/repository/EmitterRepository.java`
`emitters`(SseEmitter)·`eventCache`가 인스턴스 로컬 `ConcurrentHashMap`. Redis pub/sub 같은 외부 팬아웃이 없다. 분리 인프라라 **공유 Redis pub/sub 기반도 없으므로**, monolith를 2대 이상으로 늘리는 순간 — A 인스턴스에 SSE 연결된 사용자에게 B 인스턴스에서 발생한 알림(결제 완료 등)은 **도달하지 못한다.** 재배포·재시작 시 모든 SSE 연결이 끊기고 in-memory 캐시도 소멸. 현재 단일 t3.medium이라 잠재적이지만, **결제 알림이 SSE 의존이면 이게 곧 monolith의 수평 확장 천장.**
> Tomcat→Netty 전환은 안 하기로 했으니, 대안은 Netty가 아니라 **이벤트 분배를 외부화**하는 것: 알림 발생을 Redis pub/sub(또는 monolith 전용 redis의 채널)로 publish하고 각 인스턴스가 자기 로컬 emitter로 fan-out. 이러면 Tomcat 블로킹 모델 그대로 두고도 다중 인스턴스 알림이 산다. (Tomcat 유지 시 장기 연결 수만큼 `server.tomcat.max-connections`/`threads` 여유와 타임아웃·heartbeat 설정만 점검.)

### S3. (HIGH·메모리 누수) `EmitterRepository.eventCache` 무한 증가

**파일:** 같은 파일, `saveEventCache` (39–41)
`eventCache.put(...)`만 있고 **제거 로직이 어디에도 없다**(`deleteById`는 `emitters`만 지움). Last-Event-ID 재전송용 캐시가 영원히 쌓여 → t3.medium에서 시간이 지나면 OOM. 연결 종료/완료 이벤트 시 해당 사용자 prefix의 eventCache도 TTL·정리해야 함.

### S4. (MED) jjwt·Springdoc 버전이 서비스 간 어긋남

monolith jjwt **0.12.5** / qr **0.12.3**, Springdoc **2.7.0 / 2.3.0**, qr-service build.gradle은 Java 17인데 Docker는 21-jre. JWT는 두 서비스가 같은 키로 교차검증하므로 jjwt 마이너 차이가 당장 깨지진 않지만, 토큰 파싱·클레임 처리 미묘한 차이가 생길 수 있는 잠재 리스크. 버전 핀을 맞추는 게 안전.

---

## 근본 원인 한 줄

교차서비스 캡처(monolith 커밋)와 로컬 intent 전이(qr 커밋)를 하나의 `@Transactional`로 "원자적인 척" 묶었고, 안전망인 복구 스케줄러는 (a) 성공-후-커밋실패 경로를 못 잡고 (b) UNCERTAIN→APPROVED 전이가 없어 무조건 환불하며 (c) 분산 락이 없다. 멱등 레이어는 동시 첫요청을 원자 선점하지 못한다. `saga_log` 스켈레톤이 비어 있는 게 이 구조적 공백을 그대로 보여준다.

## 관련 문서

- [[concurrency-and-idempotency]] — 결제 정합성 감사가 동시성·멱등성 패턴을 검증
- [[failures]] — 장애 기록과 결제 정합성 위험 감사
