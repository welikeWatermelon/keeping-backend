---
title: `jcmd` 와 JFR — 무엇이고, 우리는 무엇을 보려는가
tags: [측정]
created: 2026-12-06
updated: 2026-12-06
---

# `jcmd` 와 JFR — 무엇이고, 우리는 무엇을 보려는가

작성: 2026-08-30 · 대상: `keeping-allinone` 의 monolith JVM (호스트 PID **54346**)

---

## 0. 왜 이걸 하나 — 한 문단

측정으로 **포화된 자원이 CPU 라는 것까지는 확정**했다(호스트 0.84, 최대 1.000 / 2 vCPU).
그 CPU 의 61 % 를 monolith JVM 이 쓴다(0.499). 요청당으로 환산하면 **2.9 ms/요청** 이고,
초당 350 요청이면 `350 × 2.9 ms = 1.0 CPU초/초` = 코어 하나가 통째로 찬다. 숫자가 정확히 맞는다.

**그런데 그 2.9 ms 안에서 무슨 코드가 도는지는 모른다.** 이게 이 프로젝트의 마지막 큰 공백이다
(`result.md` §14-6 "JVM 2.9 ms/req 내역 미상").

소거법으로는 여기까지가 한계다. 지금까지 "아닌 것"만 지워왔다 —
Argon2 아니고, 커넥션 부족 아니고, 락 아니고, 디스크 아니고, 행 스캔도 아니다.
**JFR 은 처음으로 "무엇인지"를 직접 보여준다.**

---

## 1. `jcmd` 란 무엇인가

JDK 에 들어 있는 **JVM 진단 명령 도구**다. 이미 돌아가고 있는 JVM 에 **명령을 보내는** 프로그램이다.

```bash
jcmd <PID> <명령> [인자...]
jcmd -l                      # 이 머신에서 돌아가는 JVM 목록
```

`jstack`(스레드 덤프) · `jmap`(힙 덤프) · `jinfo`(설정 조회) 가 하던 일을 하나로 합친 도구이며,
**JDK 에만 있고 JRE 에는 없다.** 우리 컨테이너(Temurin 21 JRE)에 `jcmd` 가 없었던 이유가 이것이다.

### 자주 쓰는 명령

| 명령 | 하는 일 |
|---|---|
| `VM.version` / `VM.flags` | JVM 버전 · 실제 적용된 플래그 (설정이 먹었는지 확인) |
| `Thread.print` | 스레드 덤프 (`jstack` 과 동일) |
| `GC.heap_info` / `GC.class_histogram` | 힙 사용량 · 클래스별 객체 수 |
| `VM.native_memory` | 네이티브 메모리 (NMT 켰을 때) |
| **`JFR.start` / `JFR.dump` / `JFR.stop`** | **Flight Recorder 제어 ← 이번에 쓰는 것** |

### 어떻게 "돌아가는 JVM 에 명령"이 가능한가 — Attach API

마법이 아니라 유닉스 IPC 다. 순서는 이렇다.

```
1. jcmd 가 대상 JVM 의 /tmp 에 .attach_pid<PID> 파일을 만든다
2. 대상 프로세스에 SIGQUIT 을 보낸다
3. JVM 이 그 시그널을 받고 "누가 붙으려 하는구나" 하고
   AttachListener 스레드를 띄운다 (없으면 그때 생성)
4. 유닉스 도메인 소켓(/tmp/.java_pid<PID>)으로 명령·응답을 주고받는다
```

그래서 **같은 UID 여야 하고, `/tmp` 를 공유해야 한다.**
그리고 `jcmd -l` 이 JVM 목록을 아는 것은 각 JVM 이 `/tmp/hsperfdata_<user>/<pid>` 에
성능 카운터 파일을 남기기 때문이다.

### 🔴 컨테이너 밖에서 컨테이너 안 JVM 에 붙는 원리

컨테이너는 **PID 네임스페이스와 마운트 네임스페이스가 분리**돼 있다.
같은 프로세스가 컨테이너 안에서는 PID 8, 호스트에서는 PID 54346 으로 보인다.
`/tmp` 도 서로 다른 디렉토리다. 원래대로면 호스트의 `jcmd` 는 붙을 수 없다.

JDK 11 부터 이 경우를 지원한다. 호스트의 `jcmd` 는

- `/proc/<호스트PID>/root/tmp/` 를 통해 **컨테이너의 `/tmp` 에 직접 파일을 만들고**
- `/proc/<호스트PID>/status` 의 `NSpid` 를 읽어 **컨테이너 안 PID(8)로 소켓 이름을 맞춘다**

우리 경우 컨테이너가 root 로 돌기 때문에 호스트에서 **`sudo`** 가 필요하다.

```
컨테이너   Temurin 21.0.12   (jcmd 없음, jfr 만 있음)
호스트     Corretto 21       (jcmd 있음)         ← 같은 메이저 버전이라 프로토콜 호환
```

**결과적으로 컨테이너를 재기동하지 않고 프로파일링할 수 있다.**
이게 중요한 이유는 재기동하면 JVM 이 식어서 **워밍업 20분(4~5회 러닝)** 을 다시 치러야 하기 때문이다.

---

## 2. JFR (Java Flight Recorder) 이란 무엇인가

JVM **안에 내장된** 프로파일러 겸 이벤트 기록기다. 별도 에이전트를 붙일 필요가 없다.

JVM 은 평소에도 "GC 를 했다", "스레드가 락을 기다렸다", "지금 이 스레드가 이 스택에서 실행 중이다"
같은 사건을 알고 있다. JFR 은 그 사건들을 **낮은 오버헤드로 파일에 적는다.**

```bash
jcmd <PID> JFR.start name=prof settings=profile filename=/tmp/app.jfr
jcmd <PID> JFR.dump  name=prof                    # 중간 저장
jcmd <PID> JFR.stop  name=prof                    # 종료
jcmd <PID> JFR.check                              # 진행 중인 녹화 확인
```

| `settings` | 오버헤드 | 용도 |
|---|---|---|
| **`default`** | **실측 거의 없음** | 20 ms 샘플링. **2 vCPU 에서는 이것만 쓴다** |
| `profile` | **🔴 실측 −65 %** | 10 ms + 할당 프로파일링 + 예외 이벤트. **우리 환경에서 쓰면 안 된다** |

> 🔴 **2026-08-30 실측 — `settings=profile` 은 이 서버를 반쯤 죽였다.**
> 배경 RPS 445.9 → **154.1 (−65 %)**, 배경 에러 6 → **690**, Wallet p95 1,892 → 5,680 ms.
> 문서상 "약 2 %" 는 여유 있는 서버 기준이다. **이미 CPU 가 포화된 2 vCPU 에는 해당하지 않는다.**
> `ObjectAllocationSample` 만 131,288건이 찍혔다.
> **`settings=default` 로 다시 뜬 러닝은 오버헤드가 눈에 띄지 않았다(571.4 RPS).**

> ⚠️ `filename` 은 **JVM 이 보는 경로**다. 즉 컨테이너 안의 `/tmp` 다.
> 호스트에서 꺼내려면 `docker cp` 를 써야 한다.

### 우리가 볼 이벤트 — `ExecutionSample`

JFR 은 수백 종의 이벤트를 남기지만 이번에 필요한 것은 하나다.

> **`jdk.ExecutionSample`** — 주기적으로(10 ms) **그 순간 실제로 실행 중인 스레드**의 스택을 찍는다.

핵심은 **"실행 중"** 이다.

```
톰캣 스레드 200개 중 약 180개는 커넥션을 기다리며 park 상태다 (Hikari pending 120).
park 상태는 CPU 를 쓰지 않으므로 ExecutionSample 에 잡히지 않는다.
```

즉 이 이벤트는 **대기를 걸러내고 CPU 를 태우는 코드만** 남긴다.
우리가 알고 싶은 것이 정확히 그것이다 — 커넥션 줄서기는 이미 아는 **결과**이고,
알아야 할 것은 그 줄을 만드는 **CPU 소비의 정체**다.

> 참고로 대기 쪽을 보고 싶다면 `jdk.JavaMonitorWait` · `jdk.ThreadPark` 이벤트를 보면 되지만,
> 그건 이미 Hikari pending 지표로 확인한 내용이라 새 정보가 없다.

---

## 3. 이 프로젝트에서 지금까지 밝힌 것 / 남은 것

### 확정된 인과 사슬

```
요청 1건 → DB 왕복 약 6.9회 (정상 조회 API 라면 1~2회)
            ↓
        커넥션 20개가 그 왕복 동안 잡혀 있다
            ↓
        톰캣 스레드 180개가 커넥션을 못 얻고 대기 (pending 120)
            ↓
        호스트 CPU 0.84 포화 · Approve p95 4.2초 · 504 발생
```

요청당 스레드 점유 400 ms 중 **실제 CPU 는 2.9 ms (0.7 %)** 이고 나머지는 줄서기다.
**줄서기는 원인이 아니라 결과다** — 커넥션 풀을 20 → 60 으로 늘렸을 때 −3.2 % 였다.

### 배경부하 1이터레이션(HTTP 4요청)이 실제로 내보내는 SQL

| 구분 | 개수 |
|---|---|
| 데이터를 읽는 쿼리 | **12.3개** |
| 데이터를 안 읽는 트랜잭션 관리 구문 | **13.9개** (`SET autocommit` 6.5 · `COMMIT` 3.3 · `SET SESSION TX` 4.1) |
| 합계 ÷ 요청 4개 | **요청당 약 6.5개** |

**절반 이상이 아무 데이터도 읽지 않는 구문이다.**

### 소거법으로 지운 용의자

| 처방 | 결과 | 판정 |
|---|---|---|
| Argon2 약화 | 그대로 | ✗ 암호화가 아니다 |
| 커넥션 풀 20 → 60 | **−3.2 %** | ✗ 커넥션 개수가 아니다 |
| MySQL 내부 (슬로우·락·디스크) | 슬로우 0 · 락 0 · 버퍼풀 99.999 % | ✗ DB 내부가 아니다 |
| **COUNT 쿼리 제거** | **+13.1 %** | ✅ **쿼리 개수는 맞다** |
| 멱등키 인덱스 | 504 −59.9 % | ✅ (실패 경로 한정) |
| **행 −70 %** (`idx_wsb_wallet_updated`) | **−0.4 %, 수용량 곡선 불변** | ✗ **행 스캔이 아니다** |
| `useLocalSessionState=true` | 왕복 −0.6 % | ✗ 기전 자체가 안 걸림 |

> **오늘의 결론: 쿼리를 없앤 개선은 먹고, 쿼리 안의 행을 줄인 개선은 안 먹는다.**
> 버퍼풀 적중률 99.99 % 인 시스템에서 인메모리 스캔은 이미 싼 일이었다.

### 🔴 남은 질문 — JFR 이 답할 것

> **쿼리 왕복 1건당 드는 "고정 비용"의 정체는 무엇인가?**

후보는 넷이다.

| 후보 | 스택에 나타날 모습 | 맞다면 다음 처방 |
|---|---|---|
| **JPA 엔티티 매핑** | `org.hibernate.sql.results.*`, `EntityInitializer` | **DTO 프로젝션** (엔티티 대신 필요한 컬럼만) |
| **JDBC / 네트워크 왕복** | `com.mysql.cj.protocol.*`, `SocketInputStream` | **캐싱** (쿼리 자체를 없앤다) |
| **JSON 직렬화** | `com.fasterxml.jackson.*` | 응답 DTO 축소 · 직렬화 튜닝 |
| **Spring 프록시 / 트랜잭션 관리** | `org.springframework.transaction.*`, `CglibAopProxy` | **읽기 경로 `@Transactional` 제거** |

**이걸 모르고 다음 처방을 고르면 오늘 인덱스처럼 또 "효과 없음" 이 나올 수 있다.**
지금까지 두 번(인덱스 · `useLocalSessionState`) 그렇게 태웠다.

---

## 4. 실행 절차

### 4-1. 사전 조건

```
JVM      monolith  호스트 PID 54346   (컨테이너 안에서는 PID 8)
         qr-service 호스트 PID 54365  (CPU 0.05 로 비중이 작아 이번엔 생략)
도구     호스트 /usr/bin/jcmd (Corretto 21)  ·  sudo 필요 (컨테이너가 root)
상태     JVM 이 데워져 있어야 한다 — 냉동 상태를 프로파일링하면
         JIT 컴파일러 스레드와 인터프리터 프레임이 상위를 덮는다
```

### 4-2. 순서

```bash
# ① loadgen — 워밍업 (유휴 뒤라면 필수)
cd ~/keeping/k6
RUN_MODE=legacy PIN_MODE=pin ./runner.sh WARM-JFR config1 500 30 3m "JFR 전 워밍업"

# ② allinone — 녹화 시작
sudo jcmd 54346 JFR.start name=prof settings=default maxsize=200m filename=/tmp/monolith.jfr

# ③ loadgen — 이 구간이 녹화된다
cd ~/keeping/k6
RUN_MODE=legacy PIN_MODE=pin ./runner.sh JFR-A config1 500 30 3m "JFR 프로파일링"

# ④ allinone — 덤프 후 꺼내기
sudo jcmd 54346 JFR.dump name=prof
sudo jcmd 54346 JFR.stop name=prof
docker cp keeping-monolith:/tmp/monolith.jfr ~/monolith.jfr

# ⑤ allinone — 분석 (jfr 는 컨테이너 안에 있다)
docker exec keeping-monolith jfr summary /tmp/monolith.jfr
docker exec keeping-monolith jfr print --events ExecutionSample /tmp/monolith.jfr | head -200
```

### 4-3. ⚠️ 주의

| | |
|---|---|
| 🔴 **`settings=profile` 금지** | 실측 −65 %. **반드시 `settings=default`** 를 쓴다 (§2 표 참고) |
| **경로는 컨테이너 안** | `filename=/tmp/...` 는 컨테이너의 `/tmp` 다. `docker cp` 로 꺼내라 |
| **`/tmp` 는 재시작 시 소멸** | 덤프를 뜨면 즉시 홈으로 꺼내라 (`~/monolith.jfr`). 이 프로젝트 결함 13 과 같은 실수다 |
| **`sudo` 필수** | 컨테이너가 root 로 돌아서 UID 가 안 맞으면 attach 가 거부된다 |
| **버전 호환** | 호스트 Corretto 21 ↔ 컨테이너 Temurin 21. 메이저가 같아야 한다 |

---

## 5. 결과를 읽는 법

`ExecutionSample` 의 **스택 상위 프레임을 패키지 단위로 집계**해서 비중을 본다.
개별 스택 하나를 보는 게 아니라 **수천 개 샘플의 분포**를 본다.

```
예시 — 이런 식으로 갈린다
  org.hibernate.*        35 %   →  JPA 매핑이 범인. DTO 프로젝션이 다음 처방
  com.mysql.cj.*         28 %   →  JDBC 왕복이 범인. 캐싱이 맞다
  com.fasterxml.jackson  12 %   →  직렬화. 응답 DTO 를 줄인다
  org.springframework.*   9 %   →  프록시/트랜잭션 관리
```

### 🔴 미리 정해두는 판정 기준 (사후 합리화 방지)

- **어느 한 패키지가 25 % 를 넘으면** 그것을 1순위 처방 대상으로 삼는다
- **고르게 흩어져 있으면** — "특정 병목이 없다 = 요청당 일의 총량 자체가 많다" 는 뜻이다.
  그러면 **쿼리 개수를 줄이는 것(캐싱)** 이 유일한 답이 되고, 오늘의 결론이 재확인된다
- **JIT/GC 스레드가 상위에 있으면** 워밍이 덜 된 것이다. 러닝을 버리고 다시 데운다

### 이 실험이 답하지 못하는 것

- **MySQL 이 쓰는 CPU 0.27 의 내역** — JVM 밖이라 JFR 에 안 잡힌다.
  다만 전체의 34 % 이고 앱이 61 % 이므로 큰 쪽부터 보는 것이 맞다
- **왜 요청당 쿼리가 6.9개인가** — 그건 코드 구조의 문제이고 digest 로 이미 분해했다 (§3 표)

---

## 6. 관련 문서

| | |
|---|---|
| 측정 원본 | `docs/측정결과_부하격리/result.md` (§17 · §18 이 2026-08-30) |
| 진행 계획 | `docs/final_0825.md` §12 |
| 실행 절차 | `docs/병목개선 및 원인탐색/실행절차_STEP1-4.md` |
| 측정 도구 | `k6/diag2.py` (러닝 1회 상세) · `k6/sweep2.py` (스윕 요약표) |


---

## 7. 🔴 2026-08-30 실행 결과 — 요약

전문은 `result.md` §19.

### 결론 ① 비즈니스 로직은 CPU 를 거의 안 쓴다 (0.4 %)

배경 조회 단독(571.4 RPS · 샘플 9,518) 프로파일:

```
spring 요청 디스패치   28.8 %
micrometer 지표 수집   15.8 %
mysql-connector JDBC   15.5 %
hibernate JPA 매핑     14.6 %
tomcat HTTP 처리       11.7 %
...
앱 코드 (com.ssafy.*)   0.4 %   ←
```

**요청당 2.9 ms 는 프레임워크 통과 비용이다.** 압도적인 하나가 없다
= §5 에 미리 적어둔 판정 기준의 두 번째 갈래("요청당 일의 총량 문제") →
**쿼리 개수를 없애는 것(캐싱)이 답이다.**

### 결론 ② 행 스캔은 목록에 아예 없다

`idx_wsb_wallet_updated` 가 왜 효과 0 이었는지가 여기서 설명된다.
**줄인 것이 이 목록에 없었다.** 반대로 쿼리 하나를 없애면 위 스택 전체가 사라진다.

### 결론 ③ 결제 경로의 최대 소비자는 Argon2 (최악조건 33.7 %)

`PinAuthService` 로 확인됨. 단 `PIN_MODE=pin` 은 일부러 고른 최악 조건이고,
운영 기본값 F6(세션 토큰)에서는 호출이 1/5 로 준다. **처방은 이미 있다.**
그리고 §3-7 이 보였듯 **Argon2 를 없애도 구조 문제는 남는다.**

### 기각된 가설 — 결함 7 (지표 카디널리티 폭발)

```
monolith http_server_requests 시계열  26개 / uri 13종, 전부 템플릿
```

경로 변수가 풀리지 않았다. micrometer 15.8 % 는 **버그가 아니라 계측의 고유 비용**이다.
판정에 이 지표를 쓰므로 끌 수도 없다. (`micrometer.tracing`+brave 1.3 % 만 제거 후보)

### 부수 발견 — 결제 30 VU 가 배경 처리량의 22 % 를 먹는다

```
배경 단독            571.4 RPS · Wallet p95 1,188 ms
배경 + 결제 30 VU    445.9 RPS · Wallet p95 1,892 ms
```
