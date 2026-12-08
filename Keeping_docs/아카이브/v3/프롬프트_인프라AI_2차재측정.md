---
title: 인프라 인계 — v3 후속(세션 토큰) 검증 및 F6 재측정
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 인프라 인계 — v3 후속(세션 토큰) 검증 및 F6 재측정

작성: 코드기획AI · 2026-08-23 · 코드 커밋 `e201660`

너는 **인프라·배포·부하측정 담당**이다.
**코드 로직은 건드리지 마라. 설정·환경변수·인프라·측정 도구(k6)만.**
계측을 위해 애플리케이션 코드가 꼭 필요하면 먼저 사람에게 물어라.

---

## 0. 상황 — 네 줄

1. 1차 재측정(F0~F5)에서 **PIN 토큰화가 "개선이 아니라 이동"** 으로 판정됐다 → `result.md` §7-4 ③
2. 코드팀이 그걸 **세션 토큰으로 재설계**했다. 토큰 1개로 결제 여러 건. 커밋 `e201660`
3. **부수적으로 실재하는 보안 결함 2건을 고쳤다** — 토큰 주체(`sub`) 미검증, `markExpired` 롤백
4. **단위 테스트 344개는 전부 통과했다. 그러나 스모크도 Lua 도 한 번도 실행되지 않았다**

### 검증된 것 / 안 된 것

| | 상태 |
|---|---|
| 컴파일 (monolith / qr-service) | ✅ |
| 단위 테스트 **344개** (기준선 308 → +36) | ✅ 전부 통과 |
| **로컬 스모크 (컨테이너 기동)** | ❌ **실행 안 됨** |
| **Lua 스크립트 실제 실행** | ❌ **한 번도 실행된 적 없다** |
| EC2 배포 · F6 재측정 · 커넥션 지표 | ❌ **네 몫** |

> ### 🔴 344 통과가 증명하지 못하는 것
>
> `PinTokenVerifyTest` 는 `@ExtendWith(MockitoExtension.class)` 이고
> `stringRedisTemplate.execute(...)` 를 **전부 스텁한다.**
> "Lua 가 0/1/2/3 을 반환하면 어떤 예외를 던지나"만 볼 뿐이다.
>
> **세션 토큰의 방어선 셋 — 횟수 상한 · 누적 금액 상한 · 폐기 확인 — 이 전부 그 Lua 안에 있다.**
> `KEYS`/`ARGV` 인덱스가 하나 어긋나거나 문법 오류가 있어도 **344개는 전부 초록이다.**

---

## 1. ⛔ 게이트 — 여기를 통과 못 하면 **F6 을 재지 마라**

측정 장비를 세팅하기 전에 이 셋을 먼저 확인한다. 시나리오 전문은
**`docs/v3/worklog/47_실행검증2_대기.md` §4-2 / §4-2-B / §4-2-C** 에 있다. 그대로 따라라.

| 게이트 | 확인 | 실패 시 |
|---|---|---|
| **G-1. Lua 실제 실행** (§4-2-B) | `redis-cli --eval` 로 직접. 1~5회차 `0` / 6회차 `1` / 금액 초과 `2` / 폐기 `3` | **코드팀에 넘겨라.** 상한이 작동하지 않는 채로 부하를 걸면 측정 결과도 못 믿는다 |
| **G-2. 토큰 주체 거부** (§4-2) | A의 intent + A의 인증 + **B가 발급받은 토큰** → **403 `PIN_TOKEN_SUBJECT_MISMATCH`** | **200 이면 절대 진행하지 마라.** 보안 구멍이 그대로다 |
| **G-3. 세션 재사용** (§4-2-C) | 토큰 **1개**로 결제 **3건** 연속 → 3건 다 APPROVED, `verify-token` 호출은 1회 | **F6 을 잴 이유가 없다.** 세션 토큰이 1회용으로 동작하면 그건 이미 끝난 F4 를 다시 재는 것이다 |

**G-1 은 앱 기동도 필요 없다. Redis 컨테이너만 있으면 5분이면 끝난다. 제일 먼저 해라.**

> ⚠️ **G-2 의 함정**: "customerId=2 의 토큰으로 customerId=1 의 intent 를 approve" 로 재지 마라.
> TX-A 가 소유자 불일치를 **토큰 검증보다 먼저** 잡아 `PAYMENT_INTENT_OWNER_MISMATCH` 를 던진다.
> **403 이 나오지만 다른 403 이다.** 상태코드만 보고 통과 처리하면 안 된다. **에러 코드를 눈으로 확인해라.**

---

## 2. Redis 공유 확인 — 🔴 환경변수 비교로 하지 마라

폐기 경로(PIN 변경 시 토큰 무효화)는 **monolith 와 qr 이 같은 Redis 를 볼 때만** 동작한다.

**이전 판 문서가 시킨 "환경변수 값 비교"는 틀렸다.** 2-EC2 배포에서 두 값은 모두 `redis` 로
찍히지만 각자 **자기 호스트의 컨테이너**를 가리킬 뿐이다. 실체는 `keeping-redis`(EC2-1) 와
`qr-redis`(EC2-2) 로 별개일 가능성이 높다. **문자열 비교는 항상 "같다"로 오탐한다.**

```bash
# EC2-1
docker exec keeping-redis redis-cli SET redis:probe "$(date +%s)" EX 300
# EC2-2
docker exec qr-redis redis-cli GET redis:probe
```

값이 그대로 나오면 공유, `(nil)` 이면 별개다. **양방향 다 해라** (한쪽이 replica 면 단방향으로 구분 안 된다).
보조로 양쪽 `redis-cli INFO server | grep run_id` 비교.

| 결과 | 조치 |
|---|---|
| 공유됨 | qr `PAYMENT_PIN_SESSION_TOKEN_REVOCATION_CHECK=true` 로 켠다 |
| **별개** | **`false` 로 둔다.** 폐기 경로가 없다 = **TTL 180초가 유일한 방어선**. **result.md 에 그렇게 적어라** |

**별개여도 F6 측정은 진행할 수 있다.** 폐기는 성능이 아니라 보안 항목이다.
다만 **"폐기 경로 동작"이라고 쓰지 마라.** 사람이 그 위험을 알고 결정해야 한다.

---

## 3. ★ compose 에 새 환경변수를 뚫어라 — 안 하면 켤 수가 없다

`deploy/qr-service/docker-compose.yml` 은 **기존 플래그 3개만** 노출한다.
`deploy/monolith/docker-compose.yml` 은 **결제 플래그가 하나도 없다.**

**새 키를 추가하지 않으면 세션 토큰을 켤 방법이 없다.** 네 파일이다.

**monolith** (`deploy/monolith/docker-compose.yml`)

```yaml
- PAYMENT_PIN_SESSION_TOKEN_ENABLED=${PAYMENT_PIN_SESSION_TOKEN_ENABLED:-false}
- PAYMENT_PIN_SESSION_TOKEN_TTL_SECONDS=${PAYMENT_PIN_SESSION_TOKEN_TTL_SECONDS:-180}
- PAYMENT_PIN_SESSION_TOKEN_MAX_USES=${PAYMENT_PIN_SESSION_TOKEN_MAX_USES:-5}
- PAYMENT_PIN_SESSION_TOKEN_MAX_AMOUNT_PER_USE=${PAYMENT_PIN_SESSION_TOKEN_MAX_AMOUNT_PER_USE:-100000}
- PAYMENT_PIN_SESSION_TOKEN_MAX_AMOUNT_TOTAL=${PAYMENT_PIN_SESSION_TOKEN_MAX_AMOUNT_TOTAL:-300000}
- PAYMENT_PIN_RATE_LIMIT_ENABLED=${PAYMENT_PIN_RATE_LIMIT_ENABLED:-true}
- PAYMENT_PIN_RATE_LIMIT_PER_MINUTE=${PAYMENT_PIN_RATE_LIMIT_PER_MINUTE:-10}
```

**qr-service** (`deploy/qr-service/docker-compose.yml` — 기존 3개에 이어서)

```yaml
- PAYMENT_PIN_SESSION_TOKEN_REVOCATION_CHECK=${PAYMENT_PIN_SESSION_TOKEN_REVOCATION_CHECK:-false}
```

**기본값은 반드시 위와 같이 둬라.** 특히 `RATE_LIMIT_ENABLED` 만 `true` 다 —
**보안 기능이지 성능 기능이 아니다.** 측정 편의로 끄지 마라.

배포 후 `curl {host}/actuator/env | grep session-token` 으로 **실제로 먹었는지 확인**해라.
Spring 완화 바인딩은 조용히 무시되는 경우가 있다.

---

## 4. ★★ k6 — `PIN_MODE=session` 을 새로 만들어라. **이게 이번 측정의 전부다**

현재 `PIN_MODE=token` 은 **이터레이션(=결제)마다** `verify-token` 을 부른다.
**그대로 재면 세션 토큰을 만들어놓고 intent 토큰처럼 쓰는 것**이고,
결과는 **이미 끝난 F4 를 다시 재는 것**이 된다.

### 만들 것 — `PIN_MODE=session`

```
VU 당 토큰 1개를 들고 다닌다.
  - 없으면      → POST {MONO}/customers/pin/verify-token  { "pin": "..." }   ← intentPublicId 없음
  - 있으면      → 그대로 재사용
  - 5회 썼거나 (mu)
    발급 후 150초 지났거나 (TTL 180초 − 여유 30초)
    approve 가 409 PIN_TOKEN_REUSED / 401 PIN_TOKEN_EXPIRED / 403 REVOKED 로 실패했으면
                → 폐기하고 재발급 후 그 결제만 1회 재시도
```

| 항목 | |
|---|---|
| **발급 요청 바디** | `{"pin":"123456"}` — **`intentPublicId` 를 넣지 마라.** 넣으면 intent 토큰이 나온다 |
| **approve 바디** | `{"pinToken":"<JWT>"}` (기존 `PIN_MODE=token` 과 동일) |
| **재발급 임계** | `mu` 를 **하드코딩하지 말고 env** 로 (`PIN_SESSION_MAX_USES`, 기본 5). 상한을 바꿔가며 재려면 필요하다 |

### 반드시 따로 집계해라

| 지표 | 왜 |
|---|---|
| **`verify-token` 호출 수** | **이게 요청 A 의 판정 근거다.** 결제 건수와 나눠서 비율을 적어라. 기대 ≈ 1/5 |
| **429 (rate limit)** | 🔴 **성공/실패에 섞지 마라.** 별도 카운터. 429 가 나오면 상한(10/분)이 부하 프로필과 안 맞는 것이지 결제 실패가 아니다 |
| **409 / 401 / 403 (토큰 소진·만료·폐기)** | 재발급으로 흡수된 것과 진짜 실패를 구분해라 |
| 3.5단계 소요 시간 | 세션당 1회만 찍히므로 **결제 건수로 나누면 안 된다** |

> ⚠️ **429 를 실패로 세면 성공률이 무너져 보이고, 코드가 멀쩡한데 "실패"로 결론난다.**
> 1차에서 F1 이 "p95 는 좋은데 실패가 늘어" 판정이 뒤집혔던 것과 같은 종류의 함정이다.

**`PIN_MODE=pin` / `token` 은 그대로 둬라.** F6 대조군으로 필요하다.

---

## 5. 배포

```
compose 새 env 추가 → monolith 배포 → 확인 → qr-service 배포
```

- **마이그레이션 없음.** 이번 작업은 스키마를 건드리지 않았다
- monolith 먼저인 이유: qr 의 토큰 검증이 monolith 가 발급한 토큰을 소비한다
- **JWT 시크릿이 양쪽 같은지 확인만 해라.** 다르면 토큰 검증이 전부 실패한다
- 배포 직후 **G-1~G-3 을 EC2 에서 한 번 더** 돌려라. 로컬 통과 ≠ EC2 통과

---

## 6. F6 측정 — 라벨을 새로 판다

**`F4` 를 재사용하지 마라.** F4 는 "intent 토큰 전부 켬"이었고 결과가 이미 `result.md` 에 있다.

| 라벨 | async | split-tx | token-enabled | session-token | PIN_MODE | 목적 |
|---|---|---|---|---|---|---|
| **F6** | `true` | `true` | **`true`** | **`true`** | **`session`** | 세션 토큰 종합. **F5 와 비교** |
| **F6-cap** | 같음 | 같음 | 같음 | 같음 | `session` | 무부하 수용량. **F0-cap 과 비교** |
| (선택) **F7** | `false` | `false` | `true` | `true` | `session` | 세션 토큰 **단독** 효과. 여유 있으면 |

```bash
cd ~/keeping/k6
RUN_MODE=legacy PIN_MODE=session ./runner.sh WARM config2 200 10 3m "워밍업 — 폐기"
RUN_MODE=legacy PIN_MODE=session ./runner.sh F6     config2 500 30 4m "async+split+세션토큰"
RUN_MODE=v2     PIN_MODE=session ./runner.sh F6-cap config2 0   60 3m "세션토큰 수용량"
```

**구성 2 는 냉동 상태로 재지 마라.** 재기동마다 워밍업 (v2 §3-7-5 편향 사례).
**같은 날 F5 를 다시 잡을 수 있으면 잡아라** — 데이터가 계속 쌓여(`payment_intent` 누적)
어제 값과 직접 비교하면 틀린다. 1차에서 이미 겪었다 (§7-7).

---

## 7. 판정 기준 — 숫자로 미리 박아둔다

| 지표 | 비교 대상 | 통과선 |
|---|---|---|
| **무부하 수용량** | F0-cap **20.74 건/초** | **≥ 20.74** — 미만이면 여전히 **순손실**이다 |
| **부하 하 처리량** | F5 **5.04 건/초** | **> 5.04** — 이하면 켤 이유가 없다 |
| **`verify-token` 호출 / 결제 건수** | F4 = 1.0 | **≈ 0.2** (mu=5). 1.0 에 가까우면 **k6 가 세션을 재사용하지 않은 것** — §4 를 다시 봐라 |
| 성공률 | F5 **99.6%** | 크게 떨어지면 안 된다 (429 제외하고 센다) |

**판정은 처리량(성공 건/초)으로 한다.** p95 는 실패 모드에 오염된다 (§7-7).

> **미달이면 그것도 정답이다.** `PAYMENT_PIN_TOKEN_ENABLED=false` 로 되돌리고
> **"세션 토큰도 이득 없음"을 근거와 함께 적어라.** F5 만으로 이미 처리량 +55% 를 얻었다.
> **과장해서 켜두는 것이 가장 나쁘다.**

---

## 8. 관측 지점 (새로 생긴 것)

```
[PIN_TOKEN] scope=session sub= jti= uses=N/5 amountTotal=       ← ★ 판정 근거
[PIN_TOKEN] reject=SUBJECT_MISMATCH | AMOUNT_EXCEEDED | REVOKED | LUA_NULL
[PIN_RATE_LIMIT] customerId= count= limit=                       ← monolith
```

`[APPROVE_PHASE]` · `[APPROVE_ORPHAN]` · `[NOTIFICATION_DROPPED]` 는 **1차와 동일**하다.

### 🔴 Redis 장애 시 동작이 **의도적으로 비대칭이다**

| 컴포넌트 | Redis 장애 시 | 이유 |
|---|---|---|
| qr `PinTokenVerifier` | **거부 — 결제 실패** | 토큰 재사용을 막는 방어선. 뚫리면 금전 피해다 |
| monolith `PinRateLimiter` | **통과 — 로그만** | 속도 제한. 뚫려도 여전히 PIN 을 알아야 한다 |

**설계다. 버그가 아니다.** 장애 대응 중에 이걸 모르면 대응이 꼬인다.
Redis 장애로 결제가 막히면 폴백은 `PAYMENT_PIN_TOKEN_ENABLED=false`.

---

## 9. 함정 (1차에서 실제로 겪은 것)

| | |
|---|---|
| **k6 는 닫힌 모델이다** | VU 수는 RPS 가 아니다. `volume.txt` 의 **실측 RPS** 를 적어라 |
| **램프 vs constant** | `RUN_MODE=legacy` 는 ramp, 기본 `v2` 는 constant. **섞어서 비교하지 마라** |
| **p95 는 실패에 오염된다** | 실패가 3초 타임아웃이면 성공(7초)보다 빨라 **실패가 늘수록 p95 가 좋아 보인다** |
| **기준선은 같은 날 다시** | 데이터가 쌓인다. **F0/F5 가 기준선이지 B1 이 아니다** |
| **재기동 직후 사전확인은 기다려야** | 부팅 ~30초 + 스크랩 전이면 `up=0`. 러너에 대기 로직 있음 (커밋 `88fd916`) |
| **러너가 대상 생존을 확인한다** | `exit 2` 나오면 살리고 다시. **무시하고 강행하지 마라** |
| **Windows git 이 실행 비트를 지운다** | EC2 에서 `chmod +x` 후 `git pull` 충돌 → `git checkout -- <파일>` 후 pull |
| **git 은 사람이 PowerShell 에서** | 마운트가 `.git/index.lock` 을 남긴다 |
| **`docs/**/*.md` 는 gitignore** | 의도된 정책. 문서는 로컬이 원본 |

---

## 10. 기록

**`docs/측정결과_부하격리/result.md` §8 로 이어서 적는다.** 새 파일 만들지 마라.

- 러닝마다 조건·실투입량·서버지표 전부 (러너가 `meta.txt`·`volume.txt`·`metrics.csv` 자동 저장)
- **실패·무효 러닝도 지우지 말고 사유와 함께** 남긴다
- **`verify-token` 호출 / 결제 건수 비율**을 반드시 적어라. 이게 이번 측정의 핵심 숫자다
- G-1~G-3 게이트 결과와 **Redis 공유 프로브 결과**를 적어라
- 개선 효과를 과장하지 마라

### 코드팀에 넘길 것

1. G-1~G-3 결과 (특히 **G-2 가 403 SUBJECT_MISMATCH 로 거부했는지**)
2. F6 / F6-cap 표 + **호출 비율**
3. **개선 후에도 남은 병목의 위치** — 다음 작업의 입력이다

---

## 11. 측정이 끝나면 (아직 하지 마라)

- [ ] `LOADTEST_BACKDOOR_ENABLED=false` (3대) · `SPRING_PROFILES_ACTIVE` 에서 `loadtest` 제거
- [ ] 보안그룹에서 8080/8081 의 `keeping-loadgen-sg` 규칙 삭제
- [ ] 측정 전용 시크릿 폐기 (`JWT_SECRET`/`INTERNAL_AUTH_TOKEN`/`MYSQL_ROOT_PASSWORD`)
- [ ] `~/results/` 로컬 회수 (**loadgen 손대기 전에**) · EC2 정지
- [ ] **F6 이 미달이면 `PAYMENT_PIN_TOKEN_ENABLED=false` 로 되돌린다**

그다음이 **Kafka** 다. **F6 이 끝나기 전에 시작하지 마라** — 브로커가 변인을 하나 더 만든다.
`keeping-allinone` 에 KRaft 단일 브로커, `replication.factor=1`.
**단일 브로커는 디스크 손실 시 메시지가 사라진다는 점을 문서에 명시해라.**
`keeping-loadgen` 은 건드리지 마라 — 재측정 능력을 잃는다.

---

## 12. 정직하게

**이번에도 SLO(결제 p95 < 1,000 ms)는 못 맞출 가능성이 높다.** F5 가 4,526 ms 였다.
세션 토큰이 줄이는 건 **monolith 의 Argon2 부하**이지 MySQL 한계가 아니다.
남은 것은 인덱스·쿼리·스케일아웃 영역이고, 그전에 **`mysqld_exporter` 로 *왜* 못 받는지부터** 규명해야 한다.

**"SLO 달성"으로 포장하지 마라. 개선폭을 숫자로 적고, 남은 격차도 숫자로 적어라.**

---

## 13. 읽을 문서

| | |
|---|---|
| `docs/v3/worklog/인프라_인계2.md` | **코드팀 인계. 제일 먼저** — 설정 키·Redis 프로브·관측 지점 |
| `docs/v3/worklog/47_실행검증2_대기.md` | **§4-2 / §4-2-B / §4-2-C — 게이트 시나리오 전문** |
| `docs/v3/설계_PIN토큰_세션화.md` | 왜 이렇게 설계했나 · 보안 트레이드오프 |
| `docs/v3/worklog/46_정적검증2.md`, `48_markExpired롤백수정.md` | 알려진 결함과 정정 |
| `docs/측정결과_부하격리/result.md` §7 | 1차 재측정 전체 (F0~F5) |
