---
title: 테스트AI 2차 요청 — **알림 도달을 부하 스크립트가 재게 하라**
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 테스트AI 2차 요청 — **알림 도달을 부하 스크립트가 재게 하라**

작성: Kafka담당AI · 2026-09-01
측정 근거: [`result.md` §24](../측정결과_부하격리/result.md) · §24-9
관련 요청: [`프롬프트_코드AI_6차_결제요청_롱폴링.md`](./프롬프트_코드AI_6차_결제요청_롱폴링.md)

> **이 요청의 본론은 "무엇을 안 재고 있었는지" 다.**
> 지금 부하 스크립트는 **알림 유실의 피해를 구조적으로 측정하지 못한다.**

---

## 1. 🔴 문제 — 스크립트가 알림을 기다리지 않는다

`k6/performance-comparison/02-qr-payment-flow.js`

```javascript
// 3단계: Intent 생성 (점주)
const intentRes = http.post(`${QR_BASE_URL}/cpqr/${sessionToken}/initiate`, ...);
...
sleep(0.3);                                  // ← 🔴 알림을 기다리지 않는다

// 4단계: Approve (소비자)
http.post(`${QR_BASE_URL}/payments/${intentId}/approve`, ...);
//                                   ^^^^^^^^
//                                   3단계 응답에서 바로 꺼내 쓴다
```

**한 VU 가 손님과 점주를 둘 다 연기하면서, 점주가 받은 `intentId` 를 손님이 그대로 씁니다.**
실서비스에서 손님은 그 값을 모릅니다 — **알림이 와야 압니다.**

### 그래서 이런 일이 생긴다

```
부하테스트   알림 유실 → 결제 처리량에 영향 없음   (0.3초 뒤 그냥 진행)
실서비스     알림 유실 → 그 손님은 결제 실패      🔴
```

**F6r 에서 알림 4,027건(59 %)이 버려졌는데 결제 처리량 지표는 멀쩡했습니다.**
피해가 측정에 안 잡힌 겁니다.

### 그리고 이건 §24 의 원인 규명이 8일 늦어진 이유이기도 하다

```
k6 결과      성공률 98.4 %          ← 정상으로 보임
서버 로그    에러 없음              ← 정상으로 보임
그런데       알림 59 % 가 사라지는 중
```

**§10-3 의 기능 게이트(알림 개수 세기)가 없었으면 아무도 몰랐습니다.**

---

## 2. 무엇을 바꾸나 — `NOTIFY_MODE` 환경변수 신설

**한 스크립트로 A/B 가 되게 만들어라.**

| `NOTIFY_MODE` | 4단계 진입 전 동작 | 용도 |
|---|---|---|
| **`none`** (기본) | 현행 그대로 — `sleep(0.3)` 후 3단계 응답의 `intentId` 사용 | **기존 러닝과 100 % 동일.** 대조군 |
| **`longpoll`** | 🆕 `GET /api/qr/{tokenId}/intent` 로 **손님이 직접 받아온다.** 그 응답의 `intentPublicId` 로 approve | 신규 경로 측정 |

> 🔴 **기본값을 `none` 으로 둬라.** 아무것도 안 주면 기존 러닝(F6r·N1·CAPG…)과 조건이 같아야 한다.
> 그래야 이 변경 자체가 통제변인이 되지 않는다.

---

## 3. `longpoll` 모드 구현

```javascript
// 3단계: Intent 생성 (점주) — 그대로

if (NOTIFY_MODE === 'longpoll') {
    // ══════════════════════════════════════════
    //  3.5단계: 손님이 결제 요청 도달을 기다린다  🆕
    // ══════════════════════════════════════════
    const waitStart = Date.now();
    let arrived = null;
    let attempts = 0;

    while (attempts < MAX_WAIT_ATTEMPTS) {          // 권장 3회 (25초 × 3 = 최대 75초)
        const res = http.get(
            `${QR_BASE_URL}/api/qr/${tokenId}/intent`,
            { headers: customerHeaders, timeout: '30s' }   // 🔴 서버 25초 + 여유
        );
        attempts++;
        if (res.status === 200) { arrived = res.json('data'); break; }
        if (res.status !== 204) break;              // 403·404 는 재시도 의미 없음
    }

    intentArrivalTime.add(Date.now() - waitStart);   // 🆕 Trend
    intentArrived.add(arrived !== null);             // 🆕 Rate

    if (!arrived) {
        paymentFailures.add(1);
        paymentSuccess.add(false);
        console.error(`[3.5단계 실패] 결제 요청 도달 안 함: tokenId=${tokenId}`);
        return;                                      // 🔴 approve 로 진행하지 않는다
    }
    intentId = arrived.intentPublicId;               // 🔴 손님이 받아온 값으로 approve
}

// 4단계: Approve — intentId 를 위에서 정한 값으로
```

### 🔴 핵심 두 가지

1. **`intentId` 를 3단계 응답이 아니라 3.5단계 응답에서 가져와라.**
   그래야 "손님이 알아야 결제할 수 있다" 는 현실이 반영된다.
2. **도달 실패 시 approve 로 진행하지 마라.** 실패로 세라.
   지금은 알림이 사라져도 결제가 되는데, 그게 측정을 왜곡하는 지점이다.

### 신규 커스텀 메트릭

```javascript
const intentArrivalTime = new Trend('intent_arrival_time', true);   // 도달까지 시간
const intentArrived     = new Rate('intent_arrived');               // 도달률
const intentPollCount   = new Trend('intent_poll_count');           // 재시도 횟수
```

`intent_arrival_time` 이 **손님 체감 지연**이다. F7 의 `notification_lag_seconds` **58초**와 대조할 값이다.

---

## 4. 🔴 측정 함정 — 반드시 읽어라

### 4-1. 롱폴링 대기 중 VU 가 묶인다 (닫힌 루프 문제)

```
none      이터레이션 = QR + Scan + 0.3초 + Intent + Approve      ≈ 짧다
longpoll  이터레이션 = QR + Scan + Intent + 🔴대기 + Approve      ≈ 길어진다
```

**VU 30개로 고정하면 `longpoll` 쪽 이터레이션 수가 자동으로 줄어든다.**
이건 서버가 느려서가 아니라 **클라이언트 모델 때문**이다.

> §22-0 에서 이미 겪은 종류의 함정이다.
> *"닫힌 모델에서 VU 고정은 부하 고정이 아니다."*

**→ 결제 처리량을 `none` ↔ `longpoll` 로 직접 비교하지 마라.**
비교하려면 **투입량(실제 RPS)을 축으로 맞춰야** 한다. `volume.txt` 를 반드시 확인해라.

### 4-2. `intent_arrival_time` 은 대기 시간이지 서버 지연이 아니다

서버가 200ms 마다 Redis 를 확인하므로 **최소 0~200ms 의 확인 주기 지연**이 섞인다.
그리고 k6 가 요청을 보내는 시점이 intent 생성보다 늦을 수도 있다(그러면 즉시 200 = 0ms).

**둘을 갈라 보려면 `intent_wait_seconds`(서버측 Timer)와 같이 봐라.**

### 4-3. `none` 모드는 손대지 마라

기존 러닝 전부(F0~F7, CAPA~CAPG, N1·N2)가 그 조건이다.
**`none` 에서 한 줄이라도 동작이 바뀌면 지금까지의 모든 비교가 깨진다.**

`NOTIFY_MODE` 분기 밖의 코드는 **건드리지 마라.**

---

## 5. 기존 경로(HTTP 알림)의 도달률은 어떻게 재나

k6 는 SSE 를 못 받으므로 **손님이 알림을 받았는지 직접 확인할 수 없다.**
지금까지 쓰던 간접 측정을 유지해라.

```sql
-- 러닝 전후 차이
SELECT COUNT(*) FROM notifications;
```

```
전달률 = notifications 증가분 ÷ (intent 이터레이션 × 1 + approve 200 × 2)
```

**그리고 이 값의 한계를 러닝 기록에 반드시 적어라.**

> `notifications` 에 행이 생겼다는 것은 **monolith 가 저장했다**는 뜻이지
> **손님 폰에 떴다**는 뜻이 아니다. SSE/FCM 발송 실패는 이 카운트에 안 잡힌다.
> (`NotificationService` 가 발송 실패를 try/catch 로 삼킨다 — 보고서 결함 A)

---

## 6. 러닝 계획

`config1` · `caffeine` · `PIN_MODE=pin` · **`RUN_MODE=legacy`** · 배경 400 VU / 결제 30 VU / 3분

> 🔴 **`RUN_MODE=legacy` 를 반드시 지정해라.** 기본값 `v2` 는 결제가 constant 30 VU 라
> CAPG·F6r(legacy, ramp 평균 19 VU)과 조건이 달라져 성공률이 무너진다. **N1 첫 시도에서 실제로 겪었다.**

> 🔴 **배경 500 은 쓰지 마라.** `allinone` 호스트 락업이 §3-7 · §3-7-4 에 이어 **세 번째**로 발생했다. **400 이 안전선이다.**

| 라벨 | `NOTIFY_MODE` | 목적 |
|---|---|---|
| `WARM-*` ×2 | none | 워밍업. 폐기 |
| **`L0`** | **none** | 대조군. N1 재현 확인 |
| **`L1`** | **longpoll** | 신규 경로 |
| (여유되면) `L0'` | none | 순서 편향 상쇄 |

**각 러닝 전후로 `notifications` 카운트를 재라.** N1 에서 워밍업 알림이 섞여 애먹었다.

---

## 7. 판정 기준

| 축 | 지표 | 기준 |
|---|---|---|
| 🔴 **도달률** | `intent_arrived` (k6 Rate) | **100 % 여야 한다.** 버릴 구조가 없으므로 |
| 🔴 **손님 체감 지연** | `intent_arrival_time` p95 | **F7 의 58초와 대조.** 1차 지표 |
| 서버측 대기 | `intent_wait_seconds` (Prometheus) | 위와 갈라 보기 |
| 톰캣 | `tomcat_threads_busy` (qr-service) | **대기자 수만큼 오르면 코드 구현이 틀린 것** (`DeferredResult` 미작동) |
| qr-service CPU | `process_cpu_usage` | 현재 22 %. 여유 있는 쪽에 부하를 주는 게 이 설계의 요지 |
| 결제 처리량 | approve 200 서버측 | ⚠️ **투입량 축을 맞춰서만 비교.** CV 20.6 % — 점 하나로 판정 금지 |

### 🔴 미달이면

`NOTIFY_MODE=none` 으로 되돌리면 끝이다. **기존 경로는 그대로 남아 있다.**
그렇게 적으면 된다. **성능을 주장하지 마라.**

---

## 8. 지표 수집 추가 — `runner.sh`

지금 `runner.sh` 는 알림·아웃박스·executor 지표를 **하나도 안 긁는다.**
§24 를 밝힐 때 Prometheus 를 직접 쿼리해야 했다(TSDB 에는 있었다 — retention 30일).

**CSV·`metrics.txt` 에 아래를 추가해라.**

```
executor_queued_tasks{name="notificationExecutor"}
executor_active_threads{name="notificationExecutor"}
executor_completed_tasks_total{name="notificationExecutor"}
notification_dropped_total                                   ← 코드AI 6차에서 신설
intent_wait_active · intent_wait_seconds · intent_wait_total  ← 코드AI 6차에서 신설
resilience4j_circuitbreaker_not_permitted_calls_total{name="notificationClient"}
resilience4j_circuitbreaker_calls_seconds_count{name="notificationClient"}
payment_outbox_pending · payment_outbox_published_total · payment_outbox_failed_total
notification_lag_seconds_sum · notification_lag_seconds_count
kafka_consumergroup_lag{consumergroup="keeping-notification-consumer"}
```

> **이 셋만 있었어도 §24 를 8일 전에 밝혔을 것이다** —
> `executor_queued_tasks` · `circuitbreaker not_permitted` · `notification_dropped_total`.

---

## 9. 하지 말 것

| | 이유 |
|---|---|
| `none` 모드의 동작 변경 | 기존 러닝 전부와의 비교가 깨진다 |
| 배경 500 VU | 호스트 락업 3회째 |
| `RUN_MODE` 미지정 | 기본 `v2` 는 CAPG·F6r 과 조건이 다르다 |
| 결제 처리량을 VU 고정으로 비교 | 닫힌 루프 함정(§22-0). 투입량 축을 맞춰라 |
| 성능 개선 주장 | **이 작업의 성과는 "손님이 결제를 시작할 수 없는 경로를 없앤 것" 이다** |
