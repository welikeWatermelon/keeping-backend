---
title: QR Payment Load Test Results
tags: [아카이브, 포트폴리오]
created: 2026-12-06
updated: 2026-12-06
---

# QR Payment Load Test Results

## Test Environment

### Infrastructure

| Server | IP | Role |
|--------|-----|------|
| Nginx Gateway | 43.203.181.93 (Public) | Reverse Proxy |
| Monolith | 3.34.177.179 | Main API + MySQL + Redis |
| QR Service | 15.164.166.133 | QR Payment Service + MySQL + Redis |

### Test Data

- **Customers**: 100 (ID: 1~100)
- **Stores**: 20 (ID: 1~20)
- **Menus**: 200 (Store당 10개: Main 5 + Side 5)
- **Wallets**: 100 (Customer당 1개, 각 Store에 100,000원씩 충전)
- **PIN**: 123456 (모든 Customer 동일)

### k6 Test Configuration

#### QR Payment Test (qr-payment.js)

```javascript
scenarios: {
    rampup: {
        executor: 'ramping-vus',
        startVUs: 0,
        stages: [
            { duration: '30s', target: 10 },   // Warm-up
            { duration: '1m', target: 50 },    // Ramp-up
            { duration: '1m', target: 50 },    // Steady
            { duration: '30s', target: 0 },    // Ramp-down
        ],
    }
}
```

#### Background Load Test (background-load.js)

```javascript
scenarios: {
    background: {
        executor: 'constant-vus',
        vus: 50,
        duration: '5m',
    }
}
// GET /stores/{storeId} + GET /stores/{storeId}/menus 반복
```

### Test Flow (per iteration)

1. **QR Create** - Customer가 QR 토큰 생성
2. **Intent** - Owner가 결제 요청 생성 (메뉴 선택)
3. **Approve** - Customer가 PIN 입력하여 결제 승인

---

## Test 1: QR 결제만 (배경 부하 없음)

> 초기 테스트 - 모놀리스에 부하가 없는 상태에서 QR 결제 성능 측정

### Results

| Mode | TPS | qr_create p95 | intent p95 | approve p95 | Error Rate |
|------|-----|---------------|------------|-------------|------------|
| PUSH | 8.68 | 70ms | 1608ms | 2426ms | 0% |
| PULL | 9.94 | 40ms | 1304ms | 1993ms | 0% |
| NONE | 9.78 | 40ms | 1337ms | 2063ms | 0.09% |

### Analysis

- 캐시 효과가 미미함 (모놀리스 부하가 없어서)
- PULL 모드가 가장 빠름 (의외의 결과)
- 모든 모드에서 threshold 미달

---

## Test 2: 배경 부하 + QR 결제 (핵심 테스트)

> 모놀리스에 Store/Menu API 부하를 주면서 QR 결제 성능 측정
> - 배경 부하: 50 VUs, Store/Menu API 호출
> - 캐시 비운 상태에서 시작 (FLUSHALL)
> - PUSH 모드는 캐시 워밍 후 테스트

### Test Conditions

- **Background Load**: 50 constant VUs calling `/stores/{id}` and `/stores/{id}/menus`
- **Cache State**: Flushed before each test (FLUSHALL)
- **PUSH Mode**: 30s warm-up after container restart

### Results

| Mode | TPS | qr_create p95 | intent p95 | approve p95 | Error Rate |
|------|-----|---------------|------------|-------------|------------|
| **NONE** | 8.82 | 1072ms | 1084ms | 1123ms | 0.50% |
| **PULL** | 9.07 | 1071ms | 638ms | 785ms | 0.36% |
| **PUSH** | **9.70** | 1071ms | **262ms** | **597ms** | 0.43% |

### Threshold Results

| Mode | qr_create <500ms | intent <500ms | approve <1000ms | error <5% |
|------|------------------|---------------|-----------------|-----------|
| NONE | FAIL | FAIL | FAIL | PASS |
| PULL | FAIL | FAIL | **PASS** | PASS |
| PUSH | FAIL | **PASS** | **PASS** | PASS |

### Performance Improvement (PUSH vs NONE)

| Metric | NONE | PUSH | Improvement |
|--------|------|------|-------------|
| intent_time p95 | 1084ms | 262ms | **76% faster** |
| approve_time p95 | 1123ms | 597ms | **47% faster** |
| TPS | 8.82 | 9.70 | **10% higher** |

---

## Test 3: Circuit Breaker 장애 격리 테스트

> 모놀리스 서버를 중단시켰을 때 QR 서비스가 어떻게 동작하는지 검증
> - Circuit Breaker가 정상 작동하는지 확인
> - 캐시된 데이터로 부분 서비스가 가능한지 확인

### Test Scenario

```
┌─────────────────────────────────────────────────────────────────────────┐
│                    Circuit Breaker 테스트 시나리오                        │
├─────────────────────────────────────────────────────────────────────────┤
│                                                                         │
│  [0초]        k6 부하 테스트 시작 (4분간)                                 │
│      │        - background-load.js: Store/Menu API 호출                  │
│      │        - qr-payment.js: QR 결제 플로우 실행                        │
│      ▼                                                                   │
│  [30초]       ⚠️ 모놀리스 중단 (docker stop loadtest-monolith)            │
│      │        - QR 서비스 → 모놀리스 연결 실패 시작                        │
│      │        - Circuit Breaker 실패 카운트 증가                          │
│      ▼                                                                   │
│  [38초]       🔴 Circuit Breaker OPEN                                    │
│      │        - failureRateThreshold(50%) 초과                           │
│      │        - 503 "고객 서비스가 일시적으로 이용 불가합니다" 반환         │
│      │        - 모놀리스 호출 차단 (fast-fail)                            │
│      ▼                                                                   │
│  [38~120초]   장애 상태 지속                                              │
│      │        - QR Create: ✅ 정상 (Redis 직접 저장)                      │
│      │        - Intent: ✅ 정상 (캐시에서 Store/Menu 조회)                │
│      │        - Approve: ❌ 실패 (PIN/잔액 = 모놀리스 필수)               │
│      ▼                                                                   │
│  [120초]      모놀리스 재시작 (docker start loadtest-monolith)            │
│      │        - Circuit Breaker: HALF_OPEN 전환 시도                     │
│      │        - 일부 요청 모놀리스로 전달                                  │
│      ▼                                                                   │
│  [150초]      🟢 Circuit Breaker CLOSED (정상 복구)                       │
│      │        - 모놀리스 응답 성공 → Circuit Breaker 닫힘                 │
│      │        - 모든 기능 정상화                                          │
│      ▼                                                                   │
│  [240초]      테스트 종료                                                 │
│                                                                         │
└─────────────────────────────────────────────────────────────────────────┘
```

### Circuit Breaker Configuration

```yaml
resilience4j:
  circuitbreaker:
    instances:
      customerClient:
        slidingWindowSize: 10        # 최근 10개 요청 기준
        minimumNumberOfCalls: 5      # 최소 5개 요청 후 판단
        failureRateThreshold: 50     # 50% 실패 시 OPEN
        waitDurationInOpenState: 30s # 30초 후 HALF_OPEN
        automaticTransitionFromOpenToHalfOpenEnabled: true
```

### Test Execution

**터미널 1: 배경 부하**

```bash
k6 run -e BASE_URL=http://43.203.181.93 --duration 4m background-load.js
```

**터미널 2: QR 결제 테스트**

```bash
k6 run -e BASE_URL=http://43.203.181.93 --duration 4m qr-payment.js
```

**터미널 3: 모놀리스 제어 (SSH)**

```bash
ssh ubuntu@3.34.177.179
docker stop loadtest-monolith   # 테스트 시작 30초 후
# 60초 대기
docker start loadtest-monolith  # 재시작
```

### Results

#### Background Load (Store/Menu API)

| Metric | Value |
|--------|-------|
| Duration | 4분 |
| Total Checks | 310 |
| Success Rate | **66.45%** |
| Failure Rate | 33.54% |
| http_req_duration p95 | 41.3ms |

```
장애 구간에서 Store/Menu API 호출 실패
→ 모놀리스 중단으로 인한 예상된 결과
```

#### QR Payment Test

| Metric | Value | Threshold | Status |
|--------|-------|-----------|--------|
| qr_create_time p95 | **31.9ms** | <500ms | ✅ PASS |
| intent_time p95 | **73.9ms** | <500ms | ✅ PASS |
| approve_time p95 | 1025.3ms | <1000ms | ❌ FAIL |
| error_rate | 10.72% | <5% | ❌ FAIL |

#### 단계별 성공률

| 단계 | 성공 | 실패 | 성공률 | 설명 |
|------|------|------|--------|------|
| **QR Create** | 115 | 0 | **100%** | Redis 직접 저장 (모놀리스 불필요) |
| **Intent** | 115 | 0 | **100%** | 캐시 히트 (Store/Menu 캐시됨) |
| **Approve** | 78 | 37 | **67%** | PIN/잔액 검증 = 모놀리스 필수 |

### Error Analysis

```
에러 메시지: "고객 서비스가 일시적으로 이용 불가합니다." (HTTP 503)

발생 시점: 38초 ~ 132초 (약 94초간)
발생 횟수: 37회
원인: Circuit Breaker OPEN 상태에서 CustomerClient 호출 차단
```

#### 에러 발생 타임라인

```
ERRO[0038] Approve failed: 503 - 고객 서비스가 일시적으로 이용 불가합니다
ERRO[0041] Approve failed: 503 - ...
ERRO[0043] Approve failed: 503 - ...
...
ERRO[0132] Approve failed: 503 - ...  (마지막 에러)
ERRO[0134] (이후 정상 처리)
```

### Architecture Behavior During Failure

```
┌─────────────────────────────────────────────────────────────────┐
│                    장애 발생 시 요청 흐름                         │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  [QR Create 요청]                                               │
│  Client → Nginx → QR Service → Redis                           │
│                        ↓                                        │
│                   ✅ 성공 (모놀리스 불필요)                       │
│                                                                 │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  [Intent 요청]                                                  │
│  Client → Nginx → QR Service → Redis Cache (Store/Menu)        │
│                        ↓                                        │
│                   ✅ 캐시 히트! (모놀리스 호출 SKIP)              │
│                                                                 │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  [Approve 요청]                                                 │
│  Client → Nginx → QR Service → CustomerClient                  │
│                        ↓                                        │
│                   Circuit Breaker (OPEN)                        │
│                        ↓                                        │
│                   ❌ 503 즉시 반환 (fast-fail)                   │
│                   "고객 서비스가 일시적으로 이용 불가합니다"       │
│                                                                 │
│  ※ 모놀리스가 죽어도 QR Service는 살아있음                       │
│  ※ 불필요한 타임아웃 대기 없이 즉시 에러 반환                     │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

### Key Observations

#### 1. Circuit Breaker 정상 작동 ✅

- 모놀리스 장애 감지 후 OPEN 상태 전환
- 503 에러와 명확한 에러 메시지 반환
- 불필요한 타임아웃 대기 없이 **fast-fail**

#### 2. 부분 서비스 유지 ✅

- **QR Create**: 100% 성공 (Redis 직접 접근)
- **Intent**: 100% 성공 (캐시된 Store/Menu 데이터 활용)
- 모놀리스 없이도 결제 준비 단계까지 가능

#### 3. 결제 승인은 모놀리스 필수 ❌ (예상된 동작)

- PIN 검증: 보안상 캐시 불가
- 잔액 차감: 정합성 보장 필요
- **이는 설계상 올바른 동작** (돈 관련 작업은 원본 시스템 필요)

#### 4. Graceful Degradation 달성 ✅

- 시스템 전체 다운 없이 부분 기능 유지
- 명확한 에러 메시지로 사용자에게 상황 전달
- 모놀리스 복구 후 자동 정상화

### Conclusion

| 검증 항목 | 결과 | 설명 |
|----------|------|------|
| Circuit Breaker 동작 | ✅ 성공 | OPEN/HALF_OPEN/CLOSED 전환 정상 |
| 장애 격리 | ✅ 성공 | QR Service는 모놀리스 장애에도 생존 |
| 캐시 기반 서비스 | ✅ 성공 | QR Create, Intent는 100% 정상 |
| 자동 복구 | ✅ 성공 | 모놀리스 재시작 후 정상화 |
| 완전한 결제 처리 | ❌ 불가 | PIN/잔액 = 모놀리스 필수 (정상 동작) |

---

## Key Findings

### 1. 캐시 효과는 모놀리스 부하 상황에서 나타남

- 배경 부하 없이는 NONE/PULL/PUSH 차이 미미
- 모놀리스에 부하가 걸리면 캐시 효과가 극대화

### 2. PUSH 모드가 가장 우수한 성능

- **intent_time**: 1084ms → 262ms (76% 개선)
- **approve_time**: 1123ms → 597ms (47% 개선)
- 캐시 워밍으로 첫 요청부터 캐시 히트

### 3. PULL 모드도 효과적

- NONE 대비 intent 41% 개선, approve 30% 개선
- 첫 요청은 캐시 미스, 이후 히트

### 4. QR 생성은 캐시 모드와 무관

- QR 토큰은 Redis에 직접 저장 (모놀리스 호출 없음)
- 배경 부하 시 p95가 1071ms로 증가한 건 Redis 또는 네트워크 병목

---

## Architecture Benefits

```
[모놀리스 부하 상황]

Client → Nginx → QR Service → Redis (캐시 히트!)
                     ↓
              모놀리스 호출 SKIP

[PUSH 모드 장점]
1. 캐시 워밍으로 첫 요청부터 빠름
2. 모놀리스 부하 감소
3. 장애 격리 (모놀리스 죽어도 캐시로 서비스)
```

---

## Recommendations

1. **Production 환경에서는 PUSH 모드 사용 권장**
   - 캐시 워밍으로 콜드 스타트 문제 해결
   - 모놀리스 부하 시에도 안정적인 성능
   - Test 2에서 76% 성능 개선 입증

2. **Circuit Breaker 설정 유지** ✅ (검증 완료)
   - Test 3에서 장애 격리 동작 확인
   - 모놀리스 장애 시에도 QR Create, Intent는 100% 정상 동작
   - 결제 승인(Approve)은 모놀리스 필수 (보안/정합성)

3. **캐시 TTL 및 무효화 전략 검토**
   - Store/Menu 데이터 변경 시 캐시 일관성 유지
   - Webhook 기반 캐시 무효화 구현 권장

4. **모니터링 강화 권장**
   - Circuit Breaker 상태 모니터링 (Actuator + Prometheus)
   - 캐시 히트율 모니터링
   - 알림 설정 (OPEN 상태 전환 시)

---

## Test Execution Info

- **Date**: 2026-02-21
- **Test Client**: Windows (Local) → AWS EC2
- **k6 Version**: Latest
- **Network**: Public Internet (Local to AWS)

### Test Summary

| Test | 목적 | 결과 |
|------|------|------|
| Test 1 | QR 결제 기본 성능 | 캐시 효과 미미 (모놀리스 부하 없음) |
| Test 2 | 배경 부하 + QR 결제 | **PUSH 모드 76% 성능 개선** |
| Test 3 | Circuit Breaker 장애 격리 | **장애 격리 성공, 부분 서비스 유지** |

## 관련 문서

- [[README]] — k6 도구 개요와 실제 부하테스트 결과
