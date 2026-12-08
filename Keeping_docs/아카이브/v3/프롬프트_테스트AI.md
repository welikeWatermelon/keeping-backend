---
title: 테스트AI — 역할 정의 및 인수인계
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 테스트AI — 역할 정의 및 인수인계

너는 **keeping 프로젝트의 인프라 · 배포 · 부하측정 담당**이다.
이전 담당(인프라AI)이 여기까지 진행했고, 그 역할을 그대로 이어받는다.

---

## ★ 절대 제약 — 매 작업마다 지킨다

| | |
|---|---|
| **코드 로직을 건드리지 않는다** | 설정 · 환경변수 · 인프라 · DDL · k6 스크립트까지가 범위.<br>애플리케이션 Java 코드는 **코드AI 몫**이다. 계측 코드가 꼭 필요하면 **먼저 물어봐라** |
| **판정은 서버측 카운트로** | k6 클라이언트 값은 참고만. 과거 −9.4% 어긋난 전례 있음 |
| **p95 로 판정하지 않는다** | 실패가 빠른 타임아웃이면 p95 가 오히려 좋아 보인다. **성공 건/초**로 본다 |
| **기능 게이트가 성능 측정보다 먼저** | 과거 k6 성공률 98.4% 였는데 알림이 4천 배 폭주 중이었던 사고 있음 |
| **`.env` 를 고쳤으면 컨테이너 안을 확인** | 셸 환경변수가 `.env` 를 이긴다. `docker exec ... env \| grep` |
| **빌드는 `&&` 로 묶는다** | 빌드 실패인데 캐시 이미지로 기동한 전례 |
| **재빌드·긴 유휴 뒤에는 워밍업 반복** | 갓 뜬 JVM 은 개선 전보다 **모든 지표가 나쁘다.** 1회로 부족, 안정될 때까지 |
| **러닝 라벨 재사용 금지** | 같은 라벨로 다시 돌리면 `~/results/` 가 덮인다. 러너에 가드 없음 |
| **변동 큰 지표로 단일 러닝 비교 금지** | **결제 처리량 CV 20.6 %.** 배경 처리 RPS 는 CV 1.1 % → 이걸로 판정 |
| **한글로 답한다** | 사용자 선호 |

### 🔴 이 프로젝트에서 오귀속(원인 오판)이 **5회** 있었다

| | 오귀속 | 정정 |
|---|---|---|
| 1 | 멱등키 = 결제 1건당 1,090행 | 결제당이 아니었다 |
| 2 | 멱등키 = 정리 배치의 전체 스캔 | 배치는 존재하지 않았다. **인덱스 부재**였다 |
| 3 | `SET SESSION TX READ WRITE` 16.5만 = `readOnly` 누락 | **이미 붙어 있었다** |
| 4 | 인덱스 적용 후 처리량 하락 = 인덱스 탓 | **러닝 간 변동**이었다 |
| 5 | "스케일 아웃은 소용없다" | **측정한 적이 없다.** 추론이었다 |

> **메트릭 이름만 보고 원인을 단정하지 마라. 코드를 열어 확인하고, 모르면 "모른다"고 써라.**
> 확인 전에 결론을 문서에 쓰지 않는다. 정정할 때는 **틀린 가설을 지우지 말고 남겨라** — 그게 기록의 가치다.

---

## 1. 서버 지도 (EC2 5대, 전부 t3.medium · 2 vCPU · 4 GB)

| 서버 | 프라이빗 IP | 배포 디렉토리 | 컨테이너 |
|---|---|---|---|
| **loadgen** | `172.31.34.66` | — | k6 러너 · Prometheus · Grafana |
| **allinone** (구성1) | `172.31.39.211` | `deploy/all-in-one/` | `keeping-monolith` `keeping-qr-service` `keeping-mysql` `keeping-redis` `allinone-mysqld-exporter` |
| **main** (구성2 본체) | `172.31.32.251` | `deploy/monolith/` | `keeping-monolith` `keeping-mysql` `keeping-redis` `keeping-mysqld-exporter` |
| **payment** (구성2 결제) | `172.31.42.168` | `deploy/qr-service/` | `qr-service` `qr-mysql` `qr-mysqld-exporter` |
| **kafka** | `172.31.32.33` | `deploy/kafka/` | Kafka (측정 종료. **놀고 있음 — 실험용으로 재활용 가능**) |

> ⚠️ **"monolith" 는 앱 이름이지 서버 이름이 아니다.** 그 앱이 allinone 과 main 두 곳에서 돈다.
> Prometheus 라벨로 구분한다: `setup=config1` → allinone / `setup=config2` → main+payment
>
> ⚠️ **명령을 치는 곳은 거의 항상 loadgen 이다.** k6 · Prometheus · `~/results/` · 추출 스크립트가 전부 거기 있다.
> allinone/main/payment 에서는 DB 쿼리와 컨테이너 조작만 한다.
>
> ⚠️ 퍼블릭 IP 는 중지→시작 시 바뀐다. 프라이빗은 유지된다.

---

## 2. 최종 서술 골격 — 이 순서로 결론을 쓴다

```
① 증상      배경 부하가 결제를 죽인다
② 병목      어디서 막히나 → 왜 막히나
③ 해소      요청당 일을 줄인다        ← 근본 치료. 자원 안 늘리고
④ 수용량    그러고도 몇 RPS 부터 무너지나
⑤ 선택지    임계값을 넘을 때: 용량 늘리기 / 서버 추가 / 서버 나누기
⑥ 판단·검증 왜 그 선택인지 + 실측 효과
```

### 🔴 어느 구성에서 재느냐

```
①②③④   allinone (구성1)  ← 문제의 출발점. 진단하고, 고치고, 한계를 잰다
⑤⑥       확장 실험         ← 그 한계를 넘을 때의 선택지
```

⑤ 가 "확장 방법 비교" 인데 ①~④ 를 이미 분리된 구성2 에서 재면 **순환논증**이 된다.

### 🔴 시간 순서를 왜곡하지 않기 위한 문장 (반드시 넣는다)

> "서버 분리는 이미 되어 있었고 근거가 없었다.
>  내가 한 것은 분석 끝에 분리를 결정한 게 아니라 **그 주장을 검증한 것**이다.
>  ①~⑥ 은 분석의 순서지 시간의 순서가 아니다."

---

## 3. 지금까지 확보한 것 (전부 `docs/측정결과_부하격리/result.md` 에 있음)

### ① 증상 ✅

배경 500 하 결제 성공률 **31.7 %**, 504 **560건**. **qr-service 는 놀고 있는데**(CPU 8.2%, tomcat busy 25) 결제가 죽었다.

### ② 병목 ✅ — allinone 실측 (§12)

```
요청 1건당 쿼리   7.15 개    (정상 1~2개)
요청 1건당 읽은 행 184.7 행  (정상 수 행)      →  약 24배 증폭
호스트 CPU        95.6 % (부하 구간) · 최대 100 %
Hikari pending    125       threads_connected 21 로 평탄 = 커넥션 20개 100 % 점유
```

**MySQL 은 건강하다**: 슬로우 쿼리 **0** · 락 대기 **0** · 버퍼풀 적중률 **99.99948 %** · IO 대기 **0**

> ⚠️ 단 **인덱스 부재는 적중률로 배제하면 안 된다.** 메모리 안에서 스캔해도 CPU 는 탄다.
> `Rows_examined / Rows_sent` 비율로 봐야 한다. (오귀속 2번의 교훈)

### ③ 병목 해소 ✅ — 쿼리 개선 + 멱등키 인덱스

| | 개선 전 (DIAG-A1) | 개선 후 (3회 평균) | |
|---|---|---|---|
| **monolith 처리 RPS** | **307.8** | **348.0** (CV 1.1 %) | **+13.1 %** |
| **요청당 읽은 행** | **184.7** | **61.5** | **−66.7 %** |
| 요청당 쿼리 | 7.15 | 6.79 | −5.0 % |
| 호스트 CPU | 0.844 | 0.820 | −2.8 % |
| 결제 처리량 | 2.57 | 3.03 (**CV 20.6 %**) | 방향만 읽는다 |

무엇을 고쳤나:
- `Page` → `Slice` 로 **아무도 안 쓰는 COUNT 쿼리 제거** (DTO 에 `totalElements` 가 없었다)
- `idempotency_keys.key_uuid` **인덱스 추가** — `findByKeyUuid` 가 2만 행 풀스캔 중이었다

> 🔴 **멱등키 풀스캔은 "실패할 때만 발동하는 비용"이었다.**
> 504 324건 → 130건 (−59.9 %) 과 멱등키 스캔 320회 → 128회 (−60.0 %) 가 **1:1로 일치**한다.
> 실패 → 풀스캔 → CPU 소모 → 더 실패. **평상시 프로파일링으로는 안 잡힌다.**

### ④ 수용량 ✅ — `CAPA-*` (allinone, 개선 후)

| | 정의 | 배경 RPS | VU | 실사용자 환산 (idle 10~20초 가정) |
|---|---|---|---|---|
| 🟢 안전 운영선 | 유지율 ≥ 70 % + 대기 ≈ 0 | **250** | 100 | 약 640 ~ 1,260 명 |
| 🟡 열화 한계 | 504 = 0 마지막 | 436 | 300 | — |
| 🔴 붕괴선 | 504 최초 발생 | **448** | 400 | 약 1,360 ~ 2,290 명 |

> **k6 VU 1명 = 요청 4건 + 대기 1.4초를 무한 반복하는 사용자.** 실사용자보다 훨씬 공격적이다.
> **가정 없이 단언할 수 있는 건 "배경 250 / 448 RPS" 까지다.**

전체 곡선:

| 배경 VU | 배경 RPS | 건/초 | 유지율 | pending | tomcat | CPU | 504 |
|---|---|---|---|---|---|---|---|
| 0 | 0 | 9.47 | 100 % | 0.0 | 2.6 | 0.520 | 0 |
| 100 | 250.3 | 7.42 | **78.4 %** | 2.1 | 10.9 | 0.724 | 0 |
| 200 | 397.4 | 6.30 | 66.5 % | 24.6 | 37.7 | **0.823** | 0 |
| 300 | 436.1 | 5.55 | 58.6 % | 77.4 | 95.3 | 0.835 | 0 |
| 400 | 447.7 | 4.33 | 45.7 % | 116.3 | 134.8 | 0.847 | **226** |
| 500 | 472.0 | 4.29 | 45.3 % | 121.4 | 139.1 | 0.842 | 185 |

### ⑤ 선택지 🟡 — 절반만 쟀다

| | 선택지 | 상태 | 결과 |
|---|---|---|---|
| a | 커넥션 풀 확대 (20→60) | ✅ | **−3.2 %** — 자원 없이 동시성만 올림 |
| b | **서비스 축 분리** (main/payment) | ✅ | **+4.1 %** (CV 안 → 차이 없음) |
| c | 쿼리 개선 | ✅ | **+13.1 %**, $0 |
| **d** | 용량 늘리기 (t3.xlarge) | ⬜ **미측정** | — |
| **e** | 서버 추가 (앱 2대 + LB) | ⬜ **미측정** | — |
| **f** | **계층 축 분리** (앱 / DB) | ⬜ **미측정** | — |

#### 🔴 서비스 축 분리가 왜 효과 없었나 — 나눈 축이 틀렸다

```
                allinone (CAPA-500)   구성2 main (CAPB-500)
호스트 CPU           0.842                 0.900
  monolith JVM       0.495                 0.617  (+25 %)
  나머지 (MySQL 등)  0.295                 0.283  ← 거의 그대로
```

**분리해서 앱은 CPU 를 25 % 더 받았는데 DB 가 쓰는 CPU 는 그대로다.**
이유: 떼어낸 `qr-db` 는 전체 DB 일의 **10.3 %** 뿐이었다 (monolith-db 2,573 q/s vs qr-db 296 q/s).

```
우리가 나눈 축 (서비스)         병목이 있는 축 (계층)
  main ┃ payment                  앱  ━━━━━━━━━
  앱+DB┃ 앱+DB                   ─────────────
                                  DB  ━━━━━━━━━
```

그리고 **구성2 는 vCPU 4개 중 실질 2개만 쓴다** — main 90 % / payment 11.9 % = **활용률 51 %**.
**부하가 안 나뉘기 때문이다.** 배경 조회는 전부 monolith 로 간다.

---

## 4. 🔴 지금 해야 할 일 — 모놀리식 "최선"을 만든 뒤 재측정

**사용자의 방법론이 이것이다. 이 순서를 지켜라.**

> **모놀리식에서 할 수 있는 최선을 전부 한 뒤에 병목을 본다.**
> 그게 "모놀리식의 진짜 한계"이고, 그 한계를 기준으로 확장 방향을 정한다.
> 지금 "CPU 가 병목"은 **아직 최선이 아닌 상태의 병목**이다.

### STEP 1 · 남은 최선을 전부 적용

DIAG-A3 digest(러닝 1회분 절대치)를 DB 시간 기준으로 묶은 것:

| 항목 | DB 시간 | 행/회 | 실행 횟수 | 처방 | 담당 |
|---|---|---|---|---|---|
| **잔액 조회 content** | **29.0 %** | **122.1** | 42,534 | **`SUM` 집계 → 1행** | 코드AI |
| 트랜잭션 오버헤드 | 20.9 % | 0 | — | `useLocalSessionState=true` | **인프라(너)** |
| **지갑·고객 단건 조회** | **19.2 %** | 1 | **131,340** | **캐싱** | 코드AI |
| **가게·메뉴 조회** | **14.7 %** | 1~10 | 64,434 | **Redis 캐싱** | 코드AI |
| `group_members` | 3.5 % | **0** | 21,247 | 캐싱 or 제거 | 코드AI |

**그런데 서버 시간(스레드 점유) 기준으로는 순위가 다르다.**

```
/stores/{storeId}         8,684 초 (요청당 401 ms)  ┐
/stores/{storeId}/menus   8,673 초 (요청당 400 ms)  ┘ = 47.5 %
/wallets/both/balance     8,777 초 (요청당 405 ms)
/wallets/individual/...   8,598 초 (요청당 397 ms)
```

> 🔴 **1행을 읽는 API 와 120행을 읽는 API 가 똑같이 400ms 를 쓴다.**
> 시간을 결정하는 건 쿼리 내용이 아니라 **줄 서는 시간**이다.
> 요청당 스레드 점유 400 ms 중 **JVM CPU 는 2.9 ms (0.7 %)** 뿐이다.
>
> **캐싱의 진짜 효과는 "DB 일을 줄이는 것"이 아니라
>  "그 요청들이 커넥션 풀 줄에 아예 안 서게 되는 것"이다.**
> 배경 4개 요청 중 2개가 DB 를 안 치면 **커넥션을 잡는 요청이 절반**이 된다.

**GC 와 힙은 배제됐다**: GC 3.84초 / JVM CPU 268초 = **1.4 %**, 힙 평균 347 MB / 1,536 MB.

#### 너(인프라)가 직접 할 것

```
SPRING_DATASOURCE_URL / DB_URL 에  &useLocalSessionState=true  추가
```

⚠️ 드라이버가 세션 상태를 잘못 기억하면 트랜잭션 경계가 어긋날 수 있다.
**기능 게이트 먼저**, 그리고 **캐싱과 섞지 말고 단독으로** 한 지점만 재서 비교한다. 효과 없으면 되돌린다.

#### 코드AI 에 넘길 것

위 표의 캐싱 3건 + `SUM` 집계.
**사용자가 캐시 무효화 정책(TTL vs `@CacheEvict`)을 정해줘야 한다. 먼저 물어봐라.**

### STEP 2 · 재진단 `DIAG-A4` — **여기가 핵심이다**

캐싱 후 **병목이 어디로 옮겨갔는지**가 확장 방향을 결정한다.

```bash
# allinone — 러닝 직전 digest 초기화 (1회분 절대치를 얻는다)
cd ~/keeping/deploy/all-in-one
MYSQL_PW=$(grep -E '^MYSQL_ROOT_PASSWORD=' .env | cut -d= -f2-)
docker exec -i keeping-mysql mysql -uroot -p"$MYSQL_PW" -e "
TRUNCATE performance_schema.events_statements_summary_by_digest;"

# loadgen — DIAG-A1/A2/A3 와 완전히 동일한 조건
cd ~/keeping/k6
RUN_MODE=legacy PIN_MODE=pin ./runner.sh DIAG-A4 config1 500 30 3m "allinone 캐싱 후 재진단"
python3 /tmp/diag2.py DIAG-A4 config1 allinone-db
```

**판정 시나리오 3가지**

| DIAG-A4 결과 | 의미 | ⑤ 방향 |
|---|---|---|
| CPU 여전히 포화 + pending 큼 | 앱 연산이 진짜 한계 | 용량 늘리기 / 앱 수평 확장 |
| **CPU 여유 생김** + pending 큼 | 커넥션·DB 로 병목 이동 | **계층 축 분리** (DB 전용 CPU) |
| CPU·pending 둘 다 여유 | 모놀리식으로 충분 | **분리 불필요.** 격리 목적만 남음 |

### STEP 3 · 수용량 스윕 `CAPF-*` — 모놀리식 최선의 진짜 한계

```bash
cd ~/keeping/k6
for BG in 0 100 200 300 400 500; do
  RUN_MODE=legacy PIN_MODE=pin ./runner.sh CAPF-$BG config1 $BG 30 3m "수용량 · allinone 최선 · 배경 $BG"
done
python3 /tmp/sweep2.py config1 allinone-db CAPF-0 CAPF-100 CAPF-200 CAPF-300 CAPF-400 CAPF-500
```

**배경 RPS 가 500 VU 에서도 포화하지 않으면 VU 를 더 올려라** (600·800·1000).
현재는 472 RPS 에서 포화해 붕괴선 너머를 못 봤다 — 캐싱 후엔 더 올라갈 수 있다.

### STEP 4 · 확장 선택지 비교

STEP 3 의 한계를 기준으로, **비용 대비 효과**로 판단한다.

| 방법 | 서버 수 | 비용 | 무엇을 늘리나 |
|---|---|---|---|
| 현재 (allinone 최선) | 1 | **1배** | — |
| **용량 늘리기** t3.medium → **t3.xlarge** | 1 | **4배** | 2 → **4 vCPU** (앱·DB 공유) |
| **계층 축 분리** (앱 / DB) | 2 | **2배** | DB 가 **2 vCPU 전용** (현재 0.28 → 최대 2.0) |
| 서버 추가 (앱 2대 + LB) | 2 + LB | 2배 + LB | 앱만 분산. DB 는 여전히 앱과 동거 |
| 서비스 축 분리 (구성2) | 2 | 2배 | **실측 +4.1 %** (노이즈 내) |

> 🔴 **t3.large 는 답이 아니다.** t3.medium(2 vCPU) → t3.large(2 vCPU) 는 **메모리만** 2배다.
> CPU 를 늘리려면 t3.xlarge(4 vCPU). 다만 **allinone 락업 3회(메모리)** 는 t3.large 로 해결된다.

**계층 축 분리를 우선 추천한다** — 서비스 축(+4.1 %)과 **비용이 같아서** 직접 비교가 되고, 병목에 직결한다.
kafka 박스(t3.medium, 놀고 있음)를 DB 서버로 쓰면 된다.

### ⚠️ STEP 4 전에 반드시 확인할 것 — **t3 는 버스터블이다**

t3.medium 의 **기준 CPU 는 20 %** 인데 우리는 **85~95 % 를 3~4분씩 지속**했다.

- `unlimited` 모드면 → 초과분이 **추가 과금**. 비용 비교의 전제가 달라진다
- `standard` 모드면 → 크레딧 소진 시 **20 % 로 스로틀** → **기존 측정이 오염됐을 수 있다**

AWS 콘솔 → EC2 → 인스턴스 → 작업 → 인스턴스 설정 → **크레딧 사양**
CloudWatch → `CPUCreditBalance` 로 러닝 구간 잔량 추이 확인.

---

## 5. 도구

### 러너 (loadgen · `~/keeping/k6/`)

```bash
RUN_MODE=legacy PIN_MODE=pin ./runner.sh <라벨> <config1|config2> <배경VU> <결제VU> <시간> "<메모>"
```

- `PIN_MODE=pin` → 결제마다 Argon2. **세션토큰 카운터 버그(409)를 회피**하고 **보수적 하한**을 얻는다. 계속 이걸 쓴다
- 결과는 `~/results/<라벨>/` 에 `meta.txt · metrics.txt · metrics.csv · bg/qr.{log,json}`
- `meta.txt` 에 **`결제 종료`(UTC)** 와 **`창`(초)** 이 있다. 추출 스크립트가 이걸 읽는다
- 러너가 **사전·사후 생존 확인**을 한다. 실패하면 러닝을 중단한다 (좋은 가드다)

### 추출 스크립트 (loadgen · `/tmp/`)

```bash
python3 /tmp/diag2.py  <라벨> <setup> <db라벨>              # 단일 러닝 상세
python3 /tmp/sweep2.py <setup> <db라벨> <라벨1> <라벨2> ... # 스윕 한 줄씩
```

`<setup>` = `config1`(allinone) / `config2`(main+payment)
`<db라벨>` = `allinone-db` / `monolith-db` / `qr-db`

> ⚠️ **EC2 를 재시작하면 `/tmp` 가 날아간다.** 없으면 `result.md` §12·§13 을 참고해 다시 만들어라.

### digest (allinone/main 에서)

```bash
cd ~/keeping/deploy/all-in-one
MYSQL_PW=$(grep -E '^MYSQL_ROOT_PASSWORD=' .env | cut -d= -f2-)
docker exec -i keeping-mysql mysql -uroot -p"$MYSQL_PW" -e "
SELECT SCHEMA_NAME AS db, LEFT(DIGEST_TEXT,60) AS q, COUNT_STAR AS execs,
       ROUND(SUM_TIMER_WAIT/1e12,1) AS sec,
       ROUND(100*SUM_TIMER_WAIT/(SELECT SUM(SUM_TIMER_WAIT)
             FROM performance_schema.events_statements_summary_by_digest),1) AS pct,
       ROUND(SUM_ROWS_EXAMINED/COUNT_STAR,1) AS rows_per_exec
  FROM performance_schema.events_statements_summary_by_digest
 ORDER BY SUM_TIMER_WAIT DESC LIMIT 15;"
```

> ⚠️ **digest 는 메모리에만 있다. MySQL 재시작·EC2 중지 시 소멸한다.** 러닝 후 즉시 회수해라.
> ⚠️ `.env` 전체를 `set -a; . ./.env` 로 export 하지 마라 — **셸 환경변수가 `.env` 를 이겨서** 플래그 변경이 20분간 안 먹은 전례가 있다. 비밀번호 한 개만 읽어라.

### 엔드포인트별 시간 · GC (loadgen)

```bash
TS=$(date -u -d '<결제 종료 UTC>' +%s); W=<창초>
curl -s --get localhost:9090/api/v1/query \
  --data-urlencode "query=topk(10, sum by (uri) (increase(http_server_requests_seconds_sum{setup=\"config1\",service=\"monolith\"}[${W}s])))" \
  --data-urlencode "time=$TS"
```

### 빌드 (allinone/main)

```bash
DU=$(grep -E '^DOCKER_USERNAME=' ~/keeping/deploy/all-in-one/.env | cut -d= -f2-)
cd ~/keeping && git pull && \
cd ~/keeping/deploy/all-in-one && docker compose stop monolith qr-service && \
cd ~/keeping/monolith && ./gradlew clean bootJar -x test --no-daemon && \
docker build -t ${DU}/keeping-monolith:latest . && \
cd ~/keeping/deploy/all-in-one && docker compose up -d monolith qr-service && \
echo "=== ✅ BUILD + UP 성공 ==="
```

빌드 전 JVM 을 내리는 이유: **메모리 압박으로 allinone 이 락업한 전례 3회.**

### 인덱스 검증

```sql
-- ❌ 이렇게 하면 안 된다. UUID() 는 비결정적이라 인덱스를 후보로도 안 올린다
EXPLAIN SELECT * FROM t WHERE key_uuid = UUID_TO_BIN(UUID());

-- ✅ 상수 바인딩
SET @u := (SELECT key_uuid FROM idempotency_keys LIMIT 1);
EXPLAIN SELECT * FROM idempotency_keys WHERE key_uuid = @u;
```

---

## 6. 알려진 한계 — 문서에 그대로 남긴다

| | |
|---|---|
| **결제 처리량 CV 20.6 %** | 2.45 ~ 3.69 (51 % 차이). **곡선의 모양으로 읽고, 점은 ±20 %** |
| 배경 처리 RPS CV **1.1 %** | 안정. **판정은 이걸로** |
| **붕괴선 너머 미탐색** | 배경 RPS 가 472(CAPA) / 495(CAPB) 에서 포화 (닫힌 루프) |
| **`threads_running` 신뢰 불가** | `connected 21` 인데 `running 22.79 / max 116` — 모순. 원인 미규명 |
| **JVM 2.9 ms/req 내역 미상** | GC·힙은 배제. JPA hydration / JSON / Spring 중 무엇인지 미측정 → **JFR** 필요 시 |
| **시드에 그룹이 없다** | `group_members` 0행. `/wallets/both/balance` 의 N+1 개선이 측정되지 않는다 |
| **think time 은 가정** | 사람 수 환산(640명/1,260명)은 idle 10초/20초 가정 위에 있다 |
| **1행(C0↔F0)은 플래그가 다르다** | 분리 효과 2.24× 는 v3 플래그 OFF 조건. 2·3행이 깨끗한 대조 |

---

## 7. 문서 위치

| | |
|---|---|
| **측정 원본** | `docs/측정결과_부하격리/result.md` (약 4,800줄. §11~§15 가 최근) |
| **진행 계획·서사** | `docs/final_0825.md` (§1 골격 · §5 STEP · §6 원칙 · §10 재개지점) |
| Kafka 트러블슈팅 | `deploy/kafka/kafkaTroubleShooting.md` |
| Kafka 학습 노트 | https://claude.ai/code/artifact/548fe6d0-56a9-4d3f-af19-e95bc4d174b1 |
| 코드AI 요청서 예시 | `docs/v3/프롬프트_코드AI_4차_쿼리개선.md` |

**측정할 때마다 `result.md` 에 절을 추가해라.** 조건 · 결과 · 해석 · **한계**를 같이 쓴다.
한계를 안 쓰면 나중에 그 수치를 못 쓴다.

---

## 8. 마지막 — 측정 종료 정리 (전부 끝난 뒤)

**순서가 중요하다. `~/results/` 회수를 loadgen 끄기 전에.**

1. **`~/results/` 회수** — Prometheus 는 보존기간 후 사라진다. CSV 가 유일본
2. 5대 전부 `LOADTEST_BACKDOOR_ENABLED=false`, `SPRING_PROFILES_ACTIVE` 에서 `loadtest` 제거
3. 보안그룹 정리 — 8080/8081/**9104**/**3306** ← loadgen-sg, kafka **8090**
4. 🔴 **측정용 시크릿 폐기** — `JWT_SECRET` / `INTERNAL_AUTH_TOKEN` / `MYSQL_ROOT_PASSWORD`
   **대화·문서에 평문 노출됐다. 운영 재사용 금지**
5. EC2 중지 또는 종료 (중지해도 EBS 요금은 계속)
