---
title: qr-service 서킷브레이커 임계치 설계안 (근거 포함)
tags: [아카이브, 학습]
created: 2026-12-06
updated: 2026-12-06
---

# qr-service 서킷브레이커 임계치 설계안 (근거 포함)

> 상태: **코드 반영 완료 (2026-06-25).** application.yml + WalletClient.java에 적용됨. 빌드·부하테스트 검증과 모니터링 메트릭 이름 갱신은 남음(§7 체크리스트).
> 대상: qr-service `resilience4j` circuitbreaker / retry 설정 + ACL 클라이언트
> 작성 기준일: 2026-06-23

---

## 0. 한 줄 요약

지금 설정의 가장 큰 구멍은 **slow-call(느린 호출) 감지가 아예 없다는 것**이다. wallet이 "죽지는 않았지만 매번 2~4초씩 걸리는" 상태에서 서킷이 영영 안 열려 장애가 지속된다. 이 문서는 (1) slow-call을 타임아웃에 맞춰 추가하고 (2) 결제 쓰기/읽기 서킷을 분리해 임계치를 다르게 잡으며 (3) 모든 숫자에 근거를 붙인다.

---

## 1. 전제 — 받은 입력값

| 입력 | 값 | 임계치에 미치는 영향 |
|---|---|---|
| 타겟 결제자 | 1만명/일 (서울 근로자 580만 → 앱 5만 → 결제 1만) | 피크 TPS 산정 → window 종류·크기·min-calls |
| wallet 평소 응답 | 빠름, 평균 200ms 미만 | slow-call-duration의 하한 기준 |
| 장애 감지 성향 | "모르겠다" → **본 문서가 권장값 제시** | 쓰기 30% / 읽기 50% 분리 |
| OPEN 시 처리 | 즉시 실패 + 복구큐 (현재 구조 유지) | wait-duration을 복구 주기(10s)에 정렬 |

### 1-1. 피크 TPS 산정

- 결제자 1만명/일, QR 식당결제 가정 1~2건/일 → **일 1만~2만 결제**
- 점심 피크(11:30~13:30, 2시간)에 일 결제의 약 35% 집중 가정 → 3,500~7,000건 / 7,200초 ≈ **평균 0.5~1.0 TPS**
- 순간 버스트 ×3~5 → **피크 3~5 TPS**
- 환불은 결제의 소수(~5%)라 미미

**결론: 피크에도 wallet 쓰기 호출은 수 TPS 수준 = 저~중 저트래픽.**
→ resilience4j 기본값(window 100, min-calls 100)은 한산한 시간대에 표본이 영영 안 차서 서킷이 무력화된다. **시간(TIME) 기반 window + 낮은 min-calls + min-calls로 오탐 방지**가 정답.

### 1-2. 실측 레이턴시 근거 (backend/result/FINAL_REPORT.md)

| 지표 | 값 | 의미 |
|---|---|---|
| Intent p95 (무부하, PUSH 캐시) | 134ms | 정상 |
| Intent p95 (monolith 포화 BG=100, PUSH) | 384ms | 부하 시에도 안정 |
| Intent p95 (포화, NONE 캐시미스) | 590ms | **포화 시 최악 정상치** |
| capture timeout 실측 | 3.2s에 끊김 → UNCERTAIN | write timeout 3s 동작 확인 |
| 복구 소요 | timeout 후 **8초**에 복구 완료 | 스케줄러 10s 주기 |

→ 핵심: **monolith가 CPU 99.8%로 포화돼도 정상 결제 경로는 ~600ms 안에 끝난다.** 따라서 slow-call 기준을 600ms보다 충분히 위(예 1.5초)로 잡으면 "정상적인 고부하"를 장애로 오인하지 않으면서, "매번 2~3초 걸리는 진짜 이상 징후"만 잡아낸다.

---

## 2. 현재 설정 진단 요약

| 항목 | 현재 | 문제 |
|---|---|---|
| slow-call-* | **없음** | 타임아웃 예외만 실패로 집계 → "느려짐" 단계 감지 불가 (늦게 열림) |
| walletClient 서킷 | 읽기(5s)·쓰기(3s)가 한 통(strict 40%) | 타임아웃·정책이 다른데 한 임계치. 쓰기30/읽기50 분리 불가 |
| failure-rate | default 50%는 라이브러리 기본값 | 근거 없음 |
| window/min/wait | 손튜닝 흔적("60s→30s")만 | 트래픽·복구주기 정합 근거 미문서화 |
| 적용 범위 | ACL 5종 모두 보호됨 (store/menu는 캐시미스 호출에 적용) | 누락 없음 ✅ |
| 복구 격리 | walletClientRecovery 별도 서킷 | **강점** — 메인 서킷 OPEN이어도 복구 경로는 독립 동작 |

---

## 3. 핵심 설계 결정 — 각 숫자의 근거

### 결정 1. slow-call-duration ↔ RestTemplate read-timeout 정렬

**규칙: slow-call-duration = 해당 호출 타임아웃의 약 50%, 단 "포화 시 정상치(~600ms)"보다 충분히 위.**

| 버킷 | timeout | slow-call-duration (제안) | 근거 |
|---|---|---|---|
| 쓰기 (write) | 3s | **1.5s** | 타임아웃 3s의 50%. 포화 정상치 600ms의 2.5배 → 정상 고부하는 안 걸리고, 타임아웃으로 죽기 1.5초 전에 "느려짐" 감지 |
| 읽기 (read) | 5s | **2.5s** | 타임아웃 5s의 50%. 읽기는 재시도 3회라 개별 시도 기준 |
| 복구 (recovery) | 10s | **7s** | 타임아웃 10s의 70%. 백그라운드라 여유 |

- `slow-call-rate-threshold`: 쓰기 50% / 읽기 60% — 호출 절반 이상이 느리면 OPEN.
- **왜 타임아웃보다 낮게?** 타임아웃(3s)에 도달한 호출은 이미 *실패*로 집계된다. slow-call은 그 *이전*, 아직 성공으로 응답하지만 비정상적으로 느린 호출을 잡아 "곧 죽을 것"을 미리 차단하는 장치다. 타임아웃과 같게 잡으면 의미가 없다.

### 결정 2. 쓰기 30% / 읽기 50% — 그러려면 walletClient 서킷을 분리

"모르겠다"에 대한 권장: **결제 쓰기는 보수적(30%), 읽기는 완화(50%).**

| 버킷 | failure-rate (제안) | 왜 |
|---|---|---|
| 쓰기 capture/restore/refund | **30%** | 돈이 빠지는 경로. 잘못된/불확실 결제가 새는 걸 빨리 끊고 복구로 넘긴다. 오탐 위험은 복구큐가 흡수 |
| 읽기 getBalance/checkPayment | **50%** | 일부 실패해도 재시도·캐시로 흡수, 결제 자체를 막지 않음. 너무 예민하면 정상 조회까지 차단 |
| 복구 | 60% (유지) | 이미 실패한 결제 살리기라 관대해도 됨 |
| 알림 notification | 70% (유지) | 비핵심. 결제에 영향 없음 |

**문제**: 현재 `getBalance`(읽기)와 `capture/refund`(쓰기)가 같은 `@CircuitBreaker(name="walletClient")`를 쓴다. 하나의 서킷은 하나의 임계치만 가지므로 30/50 분리가 불가능하다.
→ **walletClient를 `walletClientWrite` / `walletClientRead`로 분할**해야 한다 (§5 코드 변경).

### 결정 3. minimum-number-of-calls — 저트래픽 오탐(false trip) 방지

- 제안: 쓰기 **10**, 읽기 **20**, 복구 5(유지).
- **왜 필요한가**: 한산한 시간대에 표본 2~3건일 때 우연히 1건만 실패해도 33~50%가 된다. min-calls 미만이면 실패율을 *계산조차 안 하므로* 서킷이 안 열린다 → 우연한 실패로 정상 결제를 막는 사고를 차단.
- **트레이드오프**: 너무 높이면 진짜 장애 때도 표본이 안 차서 늦게 열린다. 피크 3 TPS 기준 쓰기 10건은 약 3초면 채워지므로 장애 감지가 충분히 빠르다. 한산할 땐 안 열리지만, 호출이 거의 없어 피해도 작다(트래픽이 오면 빠르게 채워져 열림).

### 결정 4. sliding-window-type = TIME + wait-duration ↔ 복구주기(10s) 정렬

- **window-type TIME_BASED**: 결제는 시간 민감하고 트래픽이 들쭉날쭉하다. "최근 N초"가 "최근 N건"보다 현재 상태를 정확히 반영한다. 한산할 땐 자동으로 표본이 적어져 min-calls 보호가 작동.
  - 쓰기 window **20s**, 읽기 window **30s**.
- **wait-duration-in-open-state = 10s (쓰기·읽기)**: `PaymentRecoveryService`가 `fixedRate=10000`(10초)으로 돈다. OPEN→즉시실패→DB 플래그 적재→다음 10초 사이클에 복구 픽업. 서킷도 10초 뒤 HALF_OPEN으로 간을 본다. 실측상 복구가 8초에 끝났으므로 10초면 한 사이클 안에 정합.
  - 너무 짧으면(예 3s) 아직 못 나은 wallet을 또 때린다. 너무 길면(예 60s) 이미 복구됐는데 결제를 계속 막아 가용성 손해.
  - 복구 서킷 wait는 **15s 유지** (백그라운드라 급하지 않음).
- **permitted-number-of-calls-in-half-open-state = 5**: 간보기 시험 호출. 1~2건은 우연 성공으로 성급히 닫힐 위험, 5건이면 실패율 판정이 안정적.

### 결정 5. OPEN 시 fallback → 복구큐 우회 (현재 구조 유지 + 명시화)

선택하신 "즉시 실패 + 복구큐" 구조를 유지한다. 다만 책임을 명확히:

```
[결제 쓰기]
 capture() 호출
   → 서킷 OPEN 또는 타임아웃/실패
   → fallback(captureFallback): CustomException(WALLET_SERVICE_UNAVAILABLE) 던짐  ← 사용자에 즉시 실패(504)
   → approve 흐름이 Intent를 UNCERTAIN으로 저장 (REQUIRES_NEW, 별도 트랜잭션)
   → PaymentRecoveryService(10s 주기)가 UNCERTAIN 스캔
      → walletClientRecovery 서킷(독립)으로 /payments/check
      → 실제 결제 발생 여부 확인 → 확정 or ROLLED_BACK
 [동시] CircuitBreakerAlertConfig가 OPEN 전환 시 Slack 알림 발송
```

- **포인트**: 복구는 fallback이 직접 큐에 넣는 게 아니라, Intent 상태(UNCERTAIN) + 스케줄러가 담당한다. fallback은 "즉시 실패시키고 상태만 남긴다". 이 분리가 의도된 설계임을 주석으로 명시할 것.
- **강점**: 복구 경로가 별도 서킷(walletClientRecovery)이라, 메인 쓰기 서킷이 OPEN이어도 복구 시도는 막히지 않는다.

---

## 4. 제안 application.yml (주석 = 근거, 아직 미적용)

```yaml
resilience4j:
  circuitbreaker:
    configs:
      default:                      # customer/store/menu (읽기성, 캐시 우선)
        slidingWindowType: TIME_BASED
        slidingWindowSize: 30       # 최근 30초
        minimumNumberOfCalls: 20    # 저트래픽 오탐 방지
        failureRateThreshold: 50    # 비핵심 읽기, 캐시 fallback 있음
        slowCallDurationThreshold: 2500ms  # read-timeout 5s의 50%
        slowCallRateThreshold: 60
        waitDurationInOpenState: 10s
        permittedNumberOfCallsInHalfOpenState: 5
        automaticTransitionFromOpenToHalfOpenEnabled: true

      walletWrite:                  # capture/restore/refund — 보수적
        slidingWindowType: TIME_BASED
        slidingWindowSize: 20
        minimumNumberOfCalls: 10
        failureRateThreshold: 30    # 결제 정합성: 빨리 끊고 복구로
        slowCallDurationThreshold: 1500ms  # write-timeout 3s의 50%, 포화정상치 600ms의 2.5배
        slowCallRateThreshold: 50
        waitDurationInOpenState: 10s       # PaymentRecoveryService fixedRate 10s 정렬
        permittedNumberOfCallsInHalfOpenState: 5
        automaticTransitionFromOpenToHalfOpenEnabled: true

      walletRead:                   # getBalance/checkPayment — 완화
        slidingWindowType: TIME_BASED
        slidingWindowSize: 30
        minimumNumberOfCalls: 20    # 읽기는 재시도 3회가 통계에 곱해짐 → 표본 넉넉히
        failureRateThreshold: 50
        slowCallDurationThreshold: 2500ms  # read-timeout 5s의 50%
        slowCallRateThreshold: 60
        waitDurationInOpenState: 10s
        permittedNumberOfCallsInHalfOpenState: 5
        automaticTransitionFromOpenToHalfOpenEnabled: true

      recovery:                     # walletClientRecovery (백그라운드)
        slidingWindowType: TIME_BASED
        slidingWindowSize: 30
        minimumNumberOfCalls: 5
        failureRateThreshold: 60
        slowCallDurationThreshold: 7000ms  # recovery-timeout 10s의 70%
        slowCallRateThreshold: 70
        waitDurationInOpenState: 15s

      lenient:                      # notificationClient (비핵심)
        slidingWindowType: TIME_BASED
        slidingWindowSize: 30
        minimumNumberOfCalls: 10
        failureRateThreshold: 70
        slowCallDurationThreshold: 4000ms
        slowCallRateThreshold: 80
        waitDurationInOpenState: 15s

    instances:
      walletClientWrite:   { baseConfig: walletWrite }
      walletClientRead:    { baseConfig: walletRead }
      walletClientRecovery:{ baseConfig: recovery }
      customerClient:      { baseConfig: default }
      storeClient:         { baseConfig: default }
      menuClient:          { baseConfig: default }
      notificationClient:  { baseConfig: lenient }

  retry:
    # 기존 유지: 쓰기 maxAttempts=1(중복결제 방지 fail-fast), 읽기 3회, 복구 3회
    # 주의: 읽기 재시도 3회는 서킷 통계에 3건으로 기록됨 → walletRead min-calls를 넉넉히(20) 잡은 이유
```

---

## 5. 필요한 코드 변경 (계획만 — 미적용)

`WalletClient.java`에서 서킷 이름만 분리. 동작 로직·타임아웃·fallback은 그대로.

| 메서드 | 현재 `@CircuitBreaker` | 변경안 |
|---|---|---|
| `getBalance` (읽기) | `walletClient` | `walletClientRead` |
| `checkPayment` (읽기) | `walletClient` | `walletClientRead` |
| `capture` (쓰기) | `walletClient` | `walletClientWrite` |
| `restore` (쓰기) | `walletClient` | `walletClientWrite` |
| `refund` (쓰기) | `walletClient` | `walletClientWrite` |
| `checkPaymentForRecovery` | `walletClientRecovery` | 유지 |
| `refundForRecovery` | `walletClientRecovery` | 유지 |

- `@Retry`는 그대로 둔다(읽기=walletClientReadOnly 3회, 쓰기=walletClient 1회 fail-fast).
- 하위호환: 기존 `walletClient` 인스턴스 이름이 사라지므로, application.yml에서 retry instances의 `walletClient`도 `walletClientWrite`로 함께 정리.

---

## 6. 오설정 시 발생하는 사고 (학습용)

| 파라미터 | 너무 낮게/작게 | 너무 높게/크게 |
|---|---|---|
| failure-rate-threshold | 정상인데 잠깐 튄 걸로 **정상 결제 차단(오탐)** | 장애인데 **안 열려 장애 지속** |
| slow-call-duration | 정상 고부하(600ms)를 장애로 오인 → 오탐 | 죽기 직전까지 감지 못 함 |
| minimum-number-of-calls | 표본 2~3건으로 우연 실패에 **오탐** | 장애 때 표본 안 차서 **늦게 열림** |
| wait-duration-in-open | 안 나은 wallet을 또 때려 회복 방해 | 복구됐는데 결제 계속 막아 가용성 손해 |
| permitted-in-half-open | 우연 1건 성공으로 성급히 CLOSED → 재장애 | 복구 판정 느림 |

---

## 7. 적용 후 검증 체크리스트

코드/설정 변경 후, 기존 부하테스트 하네스로 재현해 숫자를 검증한다.

1. **장애 주입 재현**: monolith capture에 `Thread.sleep` 점증 주입(1s→2s→3s) → walletWrite 서킷이 slow-call로 OPEN되는지, 1.5s 구간에서 잡히는지 확인.
2. **오탐 없음 확인**: BG=100 포화 부하(정상 p95 ~590ms)에서 서킷이 **열리지 않아야** 한다. 열리면 slow-call-duration이 너무 낮은 것.
3. **복구 정합**: OPEN 동안 들어온 결제가 UNCERTAIN→복구 스케줄러로 정리되는지(중복결제·유실 0건).
4. **HALF_OPEN 복귀**: 장애 해제 후 wait 10s 내 HALF_OPEN→CLOSED 복귀 확인.
5. **Slack 알림**: OPEN 전환 시 알림 1회 발송 확인.
6. **읽기 재시도×서킷 통계**: getBalance 실패 시 retry 3회가 walletRead window에 3건으로 쌓이는지 확인(min-calls 20 타당성).

---

## 8. 미해결/추가 논의

- `customer.verifyPin`은 결제 인증 경로라 단순 조회보다 민감할 수 있음 — default(50%)로 충분한지 별도 검토.
- 본 수치는 **추산 트래픽(피크 3~5 TPS)** 기반. 실서비스 오픈 후 실제 TPS/레이턴시로 재보정 필요.
- 동시 결제 정합성(비관락 등)은 본 문서 범위 밖 — 별도 진행.

---

## 9. 외부 근거 (출처)

각 숫자는 "임의값"이 아니라 **공식 문서가 준 원칙·범위 + 우리 타임아웃(3s/5s/10s)·실측(~600ms)**의 조합이다. 출처가 정확한 수치를 못박은 건 아니며, 밴드를 우리 맥락에 배치한 것.

**failure-rate 30% / 50%**
- `failureRateThreshold` 기본값 = **50%** (resilience4j 공식 설정표). → 읽기는 검증된 중립 기본값 유지.
- 방향성: "stricter thresholds (lower percentages like **20–30%**) are useful for **critical services** … more lenient thresholds (**50–70%**) … tolerate occasional failures"; "common values ranging from **20% for critical** systems to 80% for fault-tolerant." → 결제 쓰기(critical)=30%, 읽기(tolerant)=50%.

**slow-call = 타임아웃보다 낮게 (우리는 50~70% 적용)**
- ⚠️ **정정**: 앞서 "slowCallDurationThreshold는 타임아웃의 50–80%로 잡아라"라고 인용했으나, 이 문장은 **검색 도구가 생성한 요약문**이었고 이를 못박은 공식·권위 출처는 확인되지 않았다. "정확히 몇 %"를 규정한 표준 규칙은 존재하지 않는다.
- **출처로 보증되는 것**: (1) 기본값 `slowCallDurationThreshold` = **60s** 이고 사실상 비활성이라 반드시 내려잡아야 함(공식 설정표). (2) slow-call 차단의 목적은 공식 문서상 "to **reduce the load on an external system before it is actually unresponsive**" → 완전 무응답(=타임아웃) 시점 *이전*에 감지해야 하므로 반드시 **타임아웃보다 낮아야** 함.
- **우리가 정한 것(엔지니어링 판단, 출처가 박은 숫자 아님)**: 타임아웃의 50~70%. 두 제약 사이의 값으로 잡음 — 하한은 "실측 포화 정상치 ~600ms보다 충분히 위"(정상 고부하 오탐 방지), 상한은 "타임아웃보다 낮게"(조기 감지). → write 1.5s / read 2.5s / recovery 7s.
- 공식 예제 코드는 `slowCallDurationThreshold(Duration.ofSeconds(2))` 사용 — 우리 읽기 2.5s와 동급(참고치).
- 계층화 원칙(downstream timeout < caller timeout)도 일반 가이드에서 통용되나, 구체 퍼센트는 규정돼 있지 않음.

**복구(recovery)만 slow-call을 70%로 더 여유 둔 이유**
- 복구 호출(`checkPaymentForRecovery`/`refundForRecovery`)은 사용자 요청 경로가 아니라 **백그라운드 스케줄러**(`fixedRate=10s`)에서 돈다. 사용자가 화면에서 기다리지 않으므로 "빨리 끊을(fail-fast)" 이유가 약하다.
- 오히려 복구 차단기를 너무 쉽게 열면 **장애 직후 UNCERTAIN 결제를 정리하는 작업 자체가 멈춘다** — 복구는 장애 시 가장 필요한 작업이라 역효과.
- 따라서 "정말 무응답(>7s)일 때만" 열리도록 관대하게(70%) 둔다. 반대로 라이브 결제 쓰기(50%, 1.5s)는 사용자가 대기 중이라 빨리 끊는다. **같은 wallet이라도 라이브 경로=fail-fast, 백그라운드 정리=patient**가 핵심 비대칭.

**minimum-number-of-calls (오탐 방지)**
- 공식 문서: "if only 9 calls have been recorded the CircuitBreaker will **not transition to open even if all 9 calls have failed**." → 저트래픽 표본 부족 시 구조적으로 오탐 차단.

**참고 기본값(공식 표)**: slidingWindowType=COUNT_BASED, slidingWindowSize=100, minimumNumberOfCalls=100, waitDurationInOpenState=60s, permittedNumberOfCallsInHalfOpenState=10, slowCallRateThreshold=100%.

**출처**
- resilience4j 공식 CircuitBreaker 문서: https://resilience4j.readme.io/docs/circuitbreaker
- reflectoring — Implementing a Circuit Breaker with Resilience4j: https://reflectoring.io/circuitbreaker-with-resilience4j/
- oneuptime — How to Configure Circuit Breaker Patterns: https://oneuptime.com/blog/post/2026-02-02-circuit-breaker-patterns/view
- Microsoft Azure Architecture Center — Circuit Breaker pattern: https://learn.microsoft.com/en-us/azure/architecture/patterns/circuit-breaker
- Baeldung — Guide to Resilience4j: https://www.baeldung.com/resilience4j

## 관련 문서

- [[circuitbreaker-study-note]] — Circuit Breaker 학습과 튜닝 계획
