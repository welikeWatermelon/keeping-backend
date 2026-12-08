---
title: 커넥션 풀 효과 측정 가이드 (부하테스트)
tags: [qr-service]
created: 2026-12-04
updated: 2026-12-04
---

# 커넥션 풀 효과 측정 가이드 (부하테스트)

> 목적: 풀 OFF(연결 재사용 X) vs 풀 ON(재사용)을 같은 부하로 비교해
> **TIME_WAIT 소켓 감소 · 포트 고갈 방지 · 처리량**을 숫자로 증명한다.
> DB/Redis 불필요 — HTTP 계층(RestClient + 풀)만 격리 측정한다.

## 구성

```
[PoolBenchmark]  ──HTTP 반복 호출──▶  [StubMonolith :8080]
 (풀 ON/OFF 토글)                      (monolith 역할, 200 응답만)
       │
       └ 같은 머신의 ephemeral 포트를 소비 → TIME_WAIT 관찰 대상
```

- `StubMonolith` : monolith 대역 스텁(순수 JDK, keep-alive 지원). `src/test/.../loadtest/`
- `PoolBenchmark` : 동일 RestClient 스택으로 `pooled` vs `nopool`만 바꿔 부하 생성.
- 두 프로세스만 띄우므로 메모리 부담 적음.

---

## 실행 순서 (Windows, 터미널 3개)

### 터미널 1 — 스텁 서버

```
cd C:\Projects\keeping\backend\qr-service
gradlew loadStub -PappArgs="8080"
```

`[StubMonolith] listening on http://localhost:8080` 뜨면 준비 완료.

### 터미널 2 — TIME_WAIT 모니터 (1초마다)

cmd:

```
for /l %i in (1,1,9999) do @( echo %time% TIME_WAIT=  & netstat -an ^| findstr ":8080" ^| find /c "TIME_WAIT" & timeout /t 1 >nul )
```

또는 PowerShell(권장, 더 정확):

```
while ($true) {
  $tw = (Get-NetTCPConnection -State TimeWait -RemotePort 8080 -ErrorAction SilentlyContinue).Count
  $est = (Get-NetTCPConnection -State Established -RemotePort 8080 -ErrorAction SilentlyContinue).Count
  "{0}  ESTABLISHED={1}  TIME_WAIT={2}" -f (Get-Date -Format HH:mm:ss), $est, $tw
  Start-Sleep -Seconds 1
}
```

### 터미널 3 — 벤치마크 (먼저 OFF, 그다음 ON)

```
:: (1) 풀 OFF — 재사용 안 함
gradlew loadBench -PappArgs="http://localhost:8080/internal/stores/1 nopool 200 30"

:: (2) 풀 ON — 재사용
gradlew loadBench -PappArgs="http://localhost:8080/internal/stores/1 pooled 200 30"
```

인자: `[url] [pooled|nopool] [동시성] [지속초]`

각 실행 동안 **터미널 2의 TIME_WAIT/ESTABLISHED 추이**를 보고, 끝나면 터미널 3의 **결과(throughput, err)** 를 기록.

---

## 무엇을 보게 되나 (예상)

| 지표 | nopool (풀 OFF) | pooled (풀 ON) |
|---|---|---|
| ESTABLISHED(:8080) | 계속 변동·다수 | **≤ maxTotal(50)로 안정** |
| TIME_WAIT(:8080) | **빠르게 수천까지 누적** | 거의 증가 안 함 |
| throughput | 핸드셰이크 비용으로 낮음 | 높음 |
| 에러 | 고부하 시 `BindException(port-exhaustion)` 발생 가능 | 거의 0 |

> Windows는 기본 ephemeral 포트가 약 16,384개(49152–65535)이고 TIME_WAIT가 **120초**라
> 리눅스보다 포트 고갈이 더 잘 재현된다. 동시성·지속시간을 올릴수록 nopool 쪽 신호가 커진다.

### 포트 고갈을 강하게 재현하려면

- 동시성↑ (예: `400`), 지속시간↑ (예: `60`).
- 그래도 부족하면 ephemeral 포트 범위를 임시로 좁힘(관리자 권한):

  ```
  netsh int ipv4 set dynamicport tcp start=60000 num=2000
  ```

  (원복: `netsh int ipv4 set dynamicport tcp start=49152 num=16384`)

---

## 결과 기록표 (이력서용)

| 지표 | 풀 OFF (nopool) | 풀 ON (pooled) | 개선 |
|---|---|---|---|
| TIME_WAIT 피크(:8080) |  |  | ↓ |
| ESTABLISHED 피크 |  |  | bounded |
| throughput(req/s) |  |  | ↑ |
| 포트고갈 에러 수 |  |  | ↓ |
| (조건) 동시성/지속 |  |  |  |

이력서 문구 예:
> "동일 부하(동시성 200) 부하테스트에서 커넥션 풀 적용 전후를 측정 — 대상 포트 TIME_WAIT 소켓 N→M, 처리량 X→Y req/s 개선, 고부하 시 포트 고갈(BindException) 제거를 검증."

---

## 주의 / 정리

- 측정이 끝나면 터미널 1(스텁), 터미널 2(모니터)는 Ctrl+C로 종료.
- `gradlew loadStub`/`loadBench`는 `src/test`의 `loadtest` 패키지를 쓰며 **운영 코드/빌드에 영향 없음**(테스트 클래스패스).
- 이 하니스는 풀의 "연결 재사용" 효과만 격리한다. 실제 결제 플로우의 종단 성능은 별도(qr-service+monolith+DB) 측정 영역.

## 관련 문서

- [[loadtest-e2e-howto]] — 격리 테스트와 E2E 테스트의 보완 관계
