---
title: 커넥션 풀 실환경 부하테스트 가이드 (E2E)
tags: [qr-service]
created: 2026-12-04
updated: 2026-12-04
---

# 커넥션 풀 실환경 부하테스트 가이드 (E2E)

> 목적: **진짜 qr-service**(실 Tomcat + 실 Redis 캐시 + 풀)를 띄우고, 高 TPS로 결제 경로를
> 두드려 **풀 ON vs OFF**를 비교한다. "Redis 캐싱이 있으면 풀이 필요 없는가?"를 직접 검증한다.
>
> 결론 시나리오:
> - 문제 없음 → "우리 트래픽에선 풀 없어도 안정(과잉설계 아님)" — 근거 있는 판단
> - 문제 있음 → "풀 OFF에서 포트 고갈/지연, ON에서 해결" — 풀 정당화

## 구성

```
[k6] ──HTTP 高TPS──▶ [qr-service :8081]  ──ACL(풀링 RestClient)──▶ [WireMock monolith :18080]
                       │  ├─ MySQL :3306 (HikariCP, 별개 풀)
                       │  └─ Redis :6379 (캐시 — read 호출을 흡수)
                       │
   측정 대상 = qr-service → :18080 로 나가는 아웃바운드 연결의 TIME_WAIT
```

- read(Store/Menu) → Redis가 흡수(첫 호출 후 캐시 HIT)
- **capture(write) → 캐시 불가 → 매 결제 monolith로 직행** ← 풀 효과가 드러나는 지점
- 풀 ON/OFF = `rest-template-pool.enabled` 플래그 (ON=HttpClient5 풀, OFF=원래 SimpleClientHttpRequestFactory)

> [!note]
> monolith를 WireMock으로 대체해도 **풀 측정에는 영향 없다**(상대가 누구든 아웃바운드 연결 재사용 여부는 동일). 중요한 건 qr-service 쪽의 실 Redis/DB이며, 둘 다 포함된다.

---

## 0. 준비

- Docker Desktop, k6 설치(`choco install k6`), JDK 17.
- 먼저 컴파일 확인: `gradlew compileJava` (반드시 한 번).

## 1. 인프라 기동 (MySQL + Redis + WireMock)

```
cd C:\Projects\keeping\backend
docker compose -f docker-compose.loadtest.yml up -d
docker compose -f docker-compose.loadtest.yml ps   # mysql/redis/wiremock Up 확인
```

WireMock 매핑 확인: 브라우저로 `http://localhost:18080/internal/stores/1` → store JSON 200 이면 OK.

## 2. qr-service 기동 (풀 ON 또는 OFF)

별도 터미널에서, **백도어 활성 + monolith=WireMock + 캐시워밍 OFF + ACL 로그 WARN**(로그 스팸 방지):

```
cd C:\Projects\keeping\backend\qr-service

:: ── 풀 ON (HttpClient5 풀) ──
gradlew bootRun --args="--loadtest.backdoor.enabled=true --rest-template-pool.enabled=true  --monolith.url=http://localhost:18080 --cache.warming.enabled=false --logging.level.com.ssafy.keeping.qr.acl=WARN"

:: ── 풀 OFF (원래 SimpleClientHttpRequestFactory) ──
gradlew bootRun --args="--loadtest.backdoor.enabled=true --rest-template-pool.enabled=false --monolith.url=http://localhost:18080 --cache.warming.enabled=false --logging.level.com.ssafy.keeping.qr.acl=WARN"
```

기동 후 확인: `http://localhost:8081/loadtest/pool/health` → `{"status":"ok"}`.

## 3. TIME_WAIT 모니터 (PowerShell, 별도 창)

qr-service → WireMock(:18080) 아웃바운드 연결을 관찰:

```powershell
while ($true) {
  $tw  = (Get-NetTCPConnection -State TimeWait    -RemotePort 18080 -EA SilentlyContinue).Count
  $est = (Get-NetTCPConnection -State Established  -RemotePort 18080 -EA SilentlyContinue).Count
  "{0}  ESTABLISHED={1}  TIME_WAIT={2}" -f (Get-Date -Format HH:mm:ss), $est, $tw
  Start-Sleep -Seconds 1
}
```

## 4. 부하 (k6, 별도 창)

```
cd C:\Projects\keeping\backend\qr-service\docs

:: capture(write 풀) 집중 — 결제마다 무조건 monolith로 나가는 경로
k6 run -e TARGET=/loadtest/pool/capture -e PEAK=3000 k6-pool.js

:: 또는 결제 fan-out 모사(store 캐시 + capture)
k6 run -e TARGET=/loadtest/pool/payment  -e PEAK=3000 k6-pool.js
```

각 실행 동안 3번 창의 TIME_WAIT/ESTABLISHED 추이를 보고, k6 요약(http_req_failed, p95, RPS)을 기록.

## 5. 풀 ON / OFF 각각 반복

2번에서 `rest-template-pool.enabled` 만 바꿔 재기동 → 같은 k6 부하 → 비교.

---

## 결과 기록표

| 지표 | 풀 OFF | 풀 ON | 개선 |
|---|---|---|---|
| TIME_WAIT 피크(:18080) |  |  | ↓ |
| ESTABLISHED 피크(:18080) |  |  | bounded ≤ maxPerRoute |
| k6 RPS(달성 TPS) |  |  | ↑/유지 |
| http_req_failed |  |  | ↓ |
| p95 지연(ms) |  |  | ↓ |
| 포트고갈 에러(qr 로그 BindException) |  |  | ↓ |

이력서 문구 예:
> "실 환경(qr-service + Redis + MySQL) 부하테스트에서 결제 capture 경로를 PEAK N TPS로 가압, 커넥션 풀 ON/OFF 비교 — 대상 포트 TIME_WAIT P→Q, p95 X→Y ms, 포트 고갈 에러 Z→0 검증."

---

## 해석 가이드 (형의 가설 검증)

- **read(Store)는 캐시가 흡수** → `/store` 부하에선 monolith 호출이 거의 없어 풀 차이가 작다. (= "캐시 있으면 read엔 풀 영향 적다" 확인)
- **capture(write)는 캐시 불가** → `/capture` 부하에선 매 요청 monolith 직행 → 여기서 풀 OFF의 TIME_WAIT/포트 압박이 드러난다.
- 그래서 **"풀이 필요한가"의 답은 write 경로에서 갈린다.** 결제 서비스는 이 경로가 핵심이므로, capture 부하 결과로 판단하는 게 맞다.
- 만약 PEAK를 충분히 올려도(예: 3000+) 풀 OFF에서 TIME_WAIT가 안정적이고 에러도 없다면 → "우리 규모에선 풀 없어도 됐다"는 정직한 결론. (단 Windows는 ephemeral 포트 ~16k/TIME_WAIT 120s라 리눅스보다 먼저 터진다.)

### WireMock 응답 지연(50ms)이 드러내는 트레이드오프

- 매핑(`internal-*.json`)에 `fixedDelayMilliseconds: 50`을 넣어 monolith 느림을 모사했다. 연결이 50ms 동안 점유된다.
- **풀 ON**: 동시 in-flight가 maxPerRoute(read 50 / write 30)를 넘으면 "연결 빌리기 대기"가 생기고, connectionRequestTimeout(write 500ms)에 걸리면 fail-fast로 실패할 수 있다 → **풀이 작으면 여기서 throttle**(= 풀 사이징의 중요성).
- **풀 OFF**: 무제한으로 연결을 열어 대기는 없지만 → TIME_WAIT·포트 고갈로 터진다.
- 즉 지연 조건에서 풀은 "**무제한 연결을 안전하게 상한 거는 장치**"임이 드러난다. 지연(50→0 또는 100)과 PEAK를 바꿔가며 두 모드의 한계점을 비교하면 풍부한 스토리가 된다.
- 지연을 끄려면 각 매핑에서 `fixedDelayMilliseconds` 줄을 지우면 된다.

## 정리

- 측정 종료: `docker compose -f docker-compose.loadtest.yml down`, qr-service/k6/모니터 종료.
- 백도어·풀토글은 모두 **플래그 기반**(`loadtest.backdoor.enabled`, `rest-template-pool.enabled`)이라 운영 기본값(백도어 OFF, 풀 ON)에는 영향 없음.
- 이 테스트는 "풀의 연결 재사용/포트고갈 방지"를 실 컨텍스트에서 검증한다. 순수 격리 측정은 `loadtest-howto.md`(StubMonolith + PoolBenchmark) 참고.

## 관련 문서

- [[resttemplate-connection-pool]] — 커넥션풀 설계의 E2E 부하테스트 검증
- [[loadtest-howto]] — 격리 테스트와 E2E 테스트의 보완 관계
