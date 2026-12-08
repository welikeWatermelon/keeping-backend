---
title: Phase 0 실행 가이드 — k6 성능 베이스라인 + 동시성 재현 (로컬)
tags: [아카이브, 명세]
created: 2026-12-06
updated: 2026-12-06
---

# Phase 0 실행 가이드 — k6 성능 베이스라인 + 동시성 재현 (로컬)

> 목표: **로컬에서** ① 성능 before 기준선을 찍고(주), ② 충전 confirm 동시성 결함을 재현(부수)해 학습한다.
> 산출물: 이 과정의 수치·관찰이 이력서/포폴의 "내가 직접 결함을 찾고 검증했다" 근거가 된다.
> 핵심 스크립트: `k6/concurrency/confirm-race.js` (이미 작성·문법검증 완료)

---

## 0. 이 Phase에서 k6의 역할 (다시 정리)

k6는 **성능 측정 도구**다. 부하를 주고 처리량·P95 지연·에러율을 잰다. 그게 8할.
부수적으로, 같은 키로 **동시 요청을 쏘는 능력**이 있어서 정합성 결함을 *유발*할 수 있다.
단 — **k6는 HTTP 응답까지만 본다.** "포인트가 2번 적립됐다"의 최종 판정은 **DB 확인**으로 한다.

이번 재현 타겟은 **충전(prepayment) confirm**이다. 이유:
- confirm은 멱등키 가드가 없고 예약 상태(read-then-write)만으로 중복을 막아서, 동시 요청에 race가 또렷하게 드러난다.
- 충전 흐름은 **monolith 단독**이라(QR 결제와 달리 qr-service 불필요) 로컬 기동이 가볍다.
- 이 결함이 바로 Phase 1.5(Toss saga/멱등) 작업의 동기가 된다.

---

## 1. 사전 준비

### 1-1. 필요한 것 (충전 재현은 monolith만 있으면 됨)

- 로컬 **MySQL** (`localhost:3306`) + **Redis** (`localhost:6379`)
- **monolith** 기동 (qr-service는 이번 테스트에 불필요)
- **k6** 설치 (`brew install k6` / `choco install k6` / [공식](https://k6.io/docs/get-started/installation/))

### 1-2. monolith를 loadtest 백도어로 기동

JWT 발급 없이 테스트하려면 백도어 인증 필터(`LoadTestAuthenticationFilter`)가 떠야 한다. 이 필터는 `X-Test-User-Id` / `X-Test-Role` 헤더를 읽어 인증을 우회한다.

```bash
# 예시 (프로필 조합은 환경에 맞게 조정)
cd monolith
SPRING_PROFILES_ACTIVE=local,loadtest ./gradlew bootRun
```

> ⚠️ `LoadTestSecurityConfig`/`LoadTestAuthenticationFilter`가 활성화되는 프로필인지 한 번 확인할 것. 안 뜨면 `X-Test-*` 헤더가 무시돼 401이 난다.

### 1-3. 시드 데이터 확인 (중요)

재현 스크립트는 **customer #1**로 **store #1**에 충전한다. 최소한:
- `customers`에 id=1 존재
- `stores`에 id=1 존재
- customer #1의 `wallets` + (store #1에 대한) `wallet_store_balances` 행이 생성 가능해야 함

`mysql/init/`의 시드 SQL이나 기존 loadtest 데이터로 채워두면 된다. 없으면 reserve가 실패(스크립트가 에러로 멈춤)하니 먼저 확보.

---

## 2. Step 1 — 성능 베이스라인 측정 (주 목적, "before")

수정 전 성능 수치를 먼저 박제한다. 충전 흐름 부하는 기존 `k6/prepayment/prepayment.js`를 그대로 쓰면 된다.

```bash
cd k6/prepayment
k6 run -e BASE_URL=http://localhost:8080 -e STORE_ID=1 \
       -e TEST_CUSTOMER_ID=1 -e MODE=RESERVE_THEN_CONFIRM prepayment.js
```

출력에서 다음을 **캡처해 저장**(Phase 4에서 after와 비교):
- `http_req_duration` p(95), p(99)
- `http_reqs` (처리량 RPS)
- `http_req_failed` (에러율)

> QR 결제 성능까지 보고 싶으면 `k6/performance-comparison/02-qr-payment-flow.js`도 있지만, 그건 qr-service까지 띄워야 한다. Phase 0 학습 목적이면 충전 베이스라인만으로 충분.

---

## 3. Step 2 — 동시성 재현 (부수, confirm-race.js)

같은 예약 1건에 confirm을 **동시에 30개** 쏜다.

```bash
cd k6/concurrency
k6 run -e BASE_URL=http://localhost:8080 -e STORE_ID=1 \
       -e TEST_CUSTOMER_ID=1 -e AMOUNT=10000 -e VUS=30 confirm-race.js
```

스크립트 동작:
1. `setup()`이 충전 예약 **1개**를 만들어 `orderId` 확보
2. 30개 VU가 그 **같은 orderId**로 confirm을 거의 동시에 호출
3. 요약에 `성공(2xx)` 개수 출력 → **2건 이상이면 이중 적립 의심**

출력 예시:

```
====================  CONFIRM RACE 결과  ====================
  동시 요청 수(VUS)   : 30
  성공(2xx)           : 3      ← 1을 초과하면 race 재현!
  거절(4xx, 상태충돌) : 27
  ...
  [!] 성공 2건 이상 -> 이중 적립 의심! DB 잔액/거래건수를 확인하세요.
```

> 한 번에 안 터지면 `-e VUS=50`으로 올리거나 여러 번 반복. race는 타이밍 의존이라 확률적이다.

---

## 4. Step 3 — DB로 진짜 이중 적립 확인 (최종 판정)

k6 응답만으론 부족하다. MySQL에 직접 붙어 확인한다.

```sql
-- 0) 방금 만든 예약의 orderId 로 상태/금액 확인
SELECT reservation_id, order_id, status, amount
FROM payment_reservations
ORDER BY reservation_id DESC LIMIT 5;

-- 1) 그 orderId 로 적립 트랜잭션이 '몇 건' 생겼는지  ← 핵심 지표
--    (정상이면 1건, race면 2건 이상)
SELECT COUNT(*) AS charge_tx_count, SUM(amount) AS total_charged
FROM transactions
WHERE transaction_unique_no = '여기에_orderId_또는_paymentKey'  -- 컬럼은 스키마에 맞게
ORDER BY transaction_id DESC;

-- 2) customer #1 의 store #1 잔액 — 한 번 충전했는데 2배면 이중 적립
SELECT b.wallet_id, b.store_id, b.balance
FROM wallet_store_balances b
JOIN wallets w ON w.wallet_id = b.wallet_id
WHERE b.store_id = 1
ORDER BY b.updated_at DESC;
```

**판정 기준:**
- 예약 1건(10,000원)인데 `balance`가 20,000↑이거나 적립 트랜잭션이 2건↑ → **이중 적립 재현 성공** ✅
- 1건/10,000원 그대로 → 상태 가드가 막아낸 것. `VUS`를 올리거나 반복해서 race 윈도우를 더 벌려본다.

> 실험 재현성을 위해 매 실행 전 잔액/예약을 초기화하거나, 매번 새 customer를 쓰면 깔끔하다.

---

## 5. 학습 노트 — 무엇을, 왜 봤나

- **결함의 본질:** confirm이 `예약 PENDING인지 확인 → 적립 → COMPLETED로 변경`을 **하나의 원자 단위로 보호하지 않는다.** 동시 요청 둘이 모두 PENDING을 읽는 순간 둘 다 적립된다(check-then-act race).
- **왜 멱등키가 답인가:** 같은 결제 요청을 "정확히 한 번"으로 만들려면, 상태 확인이 아니라 **요청 단위 멱등 선점(유니크 제약 + 트랜잭션 분리)** 이 필요하다. → 이게 Phase 1.5에서 confirm에 멱등키를 붙이는 이유.
- **k6의 한계 체득:** k6는 "응답"만 본다. 정합성 진실은 DB에 있다. 그래서 부하 도구 + DB 검증을 **세트로** 써야 한다.

---

## 6. 이력서/포폴에 쓰는 법 (Phase 4에서 완성)

지금은 "재현"까지. Phase 1.5/3에서 고친 뒤 같은 스크립트로 "이제 0건"을 보이면 문장이 완성된다:

> k6로 동일 예약에 대한 동시 confirm 부하 시나리오를 작성해 충전 포인트 이중 적립 race를 **재현·계측**하고, DB 트랜잭션 건수로 결함을 입증. (이후 멱등 처리로 수정 후 동일 시나리오에서 이중 적립 0건을 회귀 검증)

---

## 다음 단계

Phase 0가 끝나면(베이스라인 확보 + 재현 성공) → **Phase 1(ShedLock)** 또는 바로 **Phase 1.5(Toss saga + confirm 멱등)** 로. confirm 멱등을 먼저 붙이면 이 스크립트가 곧장 "고쳐졌는지" 검증 도구가 된다.
