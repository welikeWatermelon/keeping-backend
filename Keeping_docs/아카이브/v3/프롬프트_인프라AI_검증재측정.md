---
title: 인프라 담당 인계 — v3 개선 재측정
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 인프라 담당 인계 — v3 개선 재측정

작성: 2026-08-23 · 코드팀 실행 검증(세트 #35) 완료 후 갱신

너는 **인프라·배포·부하측정 담당**이다.
**코드 로직은 건드리지 마라. 설정·환경변수·인프라·측정 도구(k6)만.**
계측을 위해 애플리케이션 코드가 꼭 필요하면 먼저 사람에게 물어라.

---

## 0. 지금 상황 — 네 줄

1. **v2 에서 부하측정을 마쳤다.** 결제 지연의 원인 3가지를 특정했다 → `docs/측정결과_부하격리/result.md`
2. **v3 에서 코드팀이 그 3가지를 고쳤다.** → `docs/v3/worklog/`
3. **코드팀이 컴파일·테스트·로컬 스모크까지 끝냈다.** 308개 테스트 전부 통과. 커밋 `9afd75c`.
   → 이전 버전의 이 문서는 "전부 미검증"을 전제로 했다. **그 전제는 이제 거짓이다.**
4. **네 임무는 배포와 before/after 재측정 하나다.** "돌아가는지 확인"은 이미 끝났다.

### 코드팀이 실제로 검증한 것 (= 네가 다시 안 해도 되는 것)

| 항목 | 결과 |
|---|---|
| monolith 컴파일 · qr-service 컴파일 | ✅ BUILD SUCCESSFUL |
| monolith 테스트 264 / qr-service 테스트 44 | ✅ **308개 전부 통과** |
| 로컬 스모크 결제 4단계 (QR→scan→initiate→approve) | ✅ 전부 2xx |
| **D-1 승인 알림 발송** (`fallbackExecution=true` 수정) | ✅ **발송 확인** — 점주+고객 2건, monolith DB 저장 |
| S-6 토큰 경로 결제 | ✅ `phase=PIN_TOKEN 3ms`, `verifyPin` 호출 0건 |
| **S-7 다른 intent 토큰 거부** | ✅ **403** `PIN_TOKEN_INTENT_MISMATCH` (보안 핵심) |
| S-8 jti 재사용 차단 | ✅ Redis `pin-token:jti:*` 기록 확인 |
| S-11 `[APPROVE_PHASE]` 로그 | ✅ TX_A/PIN_TOKEN/FUNDS/TX_B/COMPLETE 전부 출력 |

로컬 무부하 구간 분해 (**구조 확인용 — 절대값은 운영 지표가 아니다**):

```
PIN 경로 :  TX_A 13ms → PIN 271ms      → FUNDS 210ms → TX_B 14ms   (DB 점유 27ms / 밖 481ms)
토큰 경로:  TX_A 12ms → PIN_TOKEN 3ms  → FUNDS  93ms → TX_B  2ms   (DB 점유 14ms / 밖  96ms)
```

→ HTTP 왕복이 트랜잭션 밖으로 나갔고 DB 커넥션 점유가 TX_A+TX_B 로 한정됐다. **세트 #31이 노린 구조가 실제로 만들어졌다.** 이게 부하 하에서도 성립하는지가 네 측정의 핵심이다.

### 여전히 미검증 — 전부 네 몫

| # | 항목 |
|---|---|
| 1 | **EC2 배포** (monolith → qr-service 순서 제약, §4) |
| 2 | **부하 재측정** (플래그 조합별, §5) |
| 3 | **Hikari 커넥션 지표** (active / pending) |
| 4 | **`/actuator/health` 실측** (부하 하) — TX 분리 효과의 가장 명확한 증거 |
| 5 | **k6 스크립트 수정** — `pinToken` 필드 + 토큰 발급 API (§3). **안 하면 토큰 경로를 아예 안 탄다** |
| 6 | **NTP 동기화** — monolith/qr 시계가 30초 이상 어긋나면 PIN 토큰 `exp`·jti TTL 오동작 |
| 7 | **새 엔드포인트 보안** — `POST /customers/pin/verify-token` (monolith:8080) 이 SecurityConfig·백도어 필터와 맞물리는지 |
| 8 | `mysql/ops/v2_스키마조사.sql` 실행 (3대 판정) — 코드팀이 Windows 로컬 제약으로 못 돌렸다 |

**push 는 아직 안 됐다.** `infra/loadtest-setup` 브랜치가 `9afd75c` 로 로컬 1커밋 앞서 있다. 사람이 PowerShell 에서 push 한 뒤 EC2 에서 pull 해라.

---

## 1. 실행 순서

```
[1] pull (9afd75c 확인)
[2] 마이그레이션 적용    → ★ 배포보다 먼저 (§2)
[3] k6 스크립트 수정     → PIN 토큰 경로 (§3)
[4] 배포                → ★ monolith 먼저, 그다음 qr-service (§4)
[5] 스모크              → 플래그 조합별로 결제 4단계 확인
[6] 측정                → 플래그 한 번에 하나씩 (§5)
```

컴파일·테스트는 이미 통과했으므로 다시 돌릴 필요 없다. 다만 EC2 에서 빌드한다면 그 자체가 재확인이 된다.
**만약 EC2 빌드에서 컴파일 에러가 나면 고치지 말고 코드팀에 넘겨라.** 네 범위 밖이다.

---

## 2. 스키마 — 배포보다 먼저

`mysql/migration/V2025_08_21__lot_expiry_columns.sql` 을 **애플리케이션 배포 전에** 적용한다.

- 운영 프로필은 `ddl-auto=validate` 다. 컬럼이 없으면 부팅 자체가 실패한다.
- `ddl-auto=update` 로 우회하지 마라. Hibernate `update` 는 **기존 컬럼 타입을 절대 변경하지 않는다** → `transactions.transaction_type` ENUM 에 `REFUND` 가 추가되지 않아 환불이 `Data truncated` 로 죽는다. 인덱스 `idx_lot_expiry_sweep` 도 엔티티 `@Table(indexes=…)` 에 없어서 생성되지 않는다.
- 롤백 스크립트: `V2025_08_21__lot_expiry_columns_rollback.sql`

---

## 3. ★ k6 스크립트 수정이 필요하다 (네 영역)

`qr-service` 의 `ApproveRequest` 에 **`pinToken` 필드가 추가**됐다.

```java
public class ApproveRequest {
  private String pin;
  private String pinToken;   // ← 신규
}
```

현재 `k6/performance-comparison/02-qr-payment-flow.js` 는 `pin` 만 보낸다.
**그대로 재면 `pin.token-enabled=true` 여도 토큰 경로를 타지 않는다. 측정이 무의미해진다.**

### 추가할 단계

```
3)   POST /cpqr/{sessionToken}/initiate                        → intentPublicId
3.5) POST http://{MONOLITH}:8080/customers/pin/verify-token    ← ★ 신규
       Authorization: Bearer <accessToken>
       {"pin":"123456","intentPublicId":"<UUID>"}   →  200 {"pinToken":"<JWT>"}
4)   POST /payments/{intentPublicId}/approve
       Idempotency-Key: <UUID>
       {"pinToken":"<위 JWT>"}
```

기존 PIN 경로(F0~F2 측정용)는 그대로 `{"pin":"123456"}`.
토큰 수명은 60초다. 발급 직후 approve 하면 문제없지만, 램프 중 대기가 길어지면 만료가 난다 — `[PIN_TOKEN]` WARN 을 지켜봐라.

- **`PIN_MODE=token|pin` 환경변수로 켜고 끌 수 있게 만들어라.** 플래그 조합별 측정에 필요하다
- 정확한 스키마는 `monolith/.../PinTokenController.java` 와 `docs/v3/worklog/32_PIN토큰발급.md` 참조

### ⚠️ 그리고 이걸 반드시 함께 관찰해라 — 개선인가 이동인가

토큰이 **intent 단위로 발급**되면 결제 1건당 Argon2 계산 횟수는 **줄지 않는다.**
`approve()` 안에서 하던 것을 **클라이언트가 미리 하는 것**으로 위치만 바뀐다.

| | 기대 |
|---|---|
| `approve` p95 | **크게 개선** (monolith 왕복 1회 제거, 로컬 JWT 검증 ~3ms) |
| **전체 플로우 p95** | **덜 개선.** 토큰 발급 호출이 새로 붙는다 |
| 처리량 | **개선** (qr 스레드·커넥션이 덜 묶인다) |

**`approve` 만 좋아지고 전체 플로우가 그대로면 그건 개선이 아니라 이동이다.**
반드시 둘 다 적어라. 처리량(초당 건수)이 진짜 판정 기준이다.

---

## 4. 배포 제약

```
마이그레이션 → monolith 배포 → 확인 → qr-service 배포
```

qr-service 의 PIN 토큰 검증은 monolith 가 발급한 토큰을 소비한다. 역순이면 발급처가 없다
(치명적이진 않다 — 프론트가 발급 실패 → PIN 폴백으로 동작한다. 다만 의도하지 않은 경로다).

**JWT 시크릿은 이미 공유돼 있다** — 양쪽 다 `${JWT_SECRET:...}` 로 읽고 `.env` 에 같은 값이 들어 있다. 확인만 하고 넘어가라.
**서명 키가 다르면 토큰 검증이 전부 실패한다.** 배포 후 스모크 1건으로 먼저 확인해라.

---

## 5. 측정 계획 — 플래그를 한 번에 하나씩

새 설정 키 3개(전부 qr-service, 기본값 `true`):

| 환경변수 | 의미 |
|---|---|
| `PAYMENT_NOTIFICATION_ASYNC` | 알림을 커밋 후 비동기 발송 |
| `PAYMENT_APPROVE_SPLIT_TRANSACTION` | approve 를 TX-A / NO-TX / TX-B 로 분리 |
| `PAYMENT_PIN_TOKEN_ENABLED` | PIN 토큰 로컬 검증 (monolith 왕복 제거) |

### ★ 라벨 주의 — 인계 문서의 A0~B0 를 그대로 쓰지 마라

`docs/v3/worklog/인프라_인계.md` §3 이 조합을 `A0~A3/B0` 로 불렀는데,
**그 라벨은 v2 측정에서 이미 다른 뜻으로 쓰였다**(A0=구성1 무부하, B0=구성2 무부하 …).
`~/results/` 와 `result.md` 가 통째로 오염된다. **`F0~F4` 로 바꿔 쓴다.**

| 라벨 | async | split-tx | token | PIN_MODE | 목적 |
|---|---|---|---|---|---|
| **F0** | false | false | false | pin | **개선 전 재현.** B1 과 같아야 한다 = 회귀 없음 확인 |
| **F1** | **true** | false | false | pin | 알림 비동기 단독 효과 |
| **F2** | false | **true** | false | pin | 트랜잭션 분리 단독 효과 |
| **F3** | false | false | **true** | **token** | PIN 토큰 단독 효과 |
| **F4** | **true** | **true** | **true** | **token** | 전체 (운영 기본값) |

**F4 를 먼저 재지 마라.** 개별 효과를 분리할 수 없게 된다.
**F0 이 B1 과 크게 다르면 거기서 멈춰라.** 개선 측정이 아니라 회귀 조사다.

### 러닝 명령 (구성 2 · B1 과 완전히 같은 조건)

```bash
cd ~/keeping/k6
RUN_MODE=legacy ./runner.sh F0 config2 500 30 4m "flags: 전부 false — B1 재현"
RUN_MODE=legacy ./runner.sh F1 config2 500 30 4m "flags: async만"
RUN_MODE=legacy ./runner.sh F2 config2 500 30 4m "flags: split-tx만"
RUN_MODE=legacy ./runner.sh F3 config2 500 30 4m "flags: token만"
RUN_MODE=legacy ./runner.sh F4 config2 500 30 4m "flags: 전부 true"

# 수용량 (constant 모드) — S2-60 과 비교
RUN_MODE=v2 ./runner.sh F4-cap config2 0 60 3m "flags: 전부 true, 수용량"
```

**구성 2 는 냉동 상태로 재면 안 된다.** 매번 배포 후 워밍업을 돌려라
(v2 에서 이걸 한쪽에만 적용해 A0↔B0 비교가 편향됐다 — `result.md` §3-7-5).

```bash
RUN_MODE=legacy ./runner.sh WARM config2 200 10 3m "워밍업 — 폐기"
```

---

## 6. before 기준선 — 이것과 비교한다

| | **B1** (배경 500 / 결제 30, legacy) | **S2-60** (무부하 60 VU, constant) |
|---|---|---|
| 성공률 | 99.1% | 100% |
| **처리량** | **4.03 건/초** | **22.30 건/초** |
| approve p95 | 6,686.6 ms | 1,148.7 ms |
| Intent p95 | 2,881.4 ms | 568.7 ms |
| 전체 플로우 p95 | 9,629.4 ms | 2,080.4 ms |
| qr Hikari active 최대 | **15 (포화)** | — |
| qr Hikari pending 최대 | **12** | — |
| **`/actuator/health`** | **424 ms** | — |
| PIN 검증 (monolith 서버측) | 627.3 ms | — |
| 알림 (monolith 서버측) | 196.7 ms | — |

원본: `docs/측정결과_부하격리/raw/B1/`, `raw/S2-60/`
(`meta.txt` 조건 · `metrics.csv` 5초 시계열 · `volume.txt` 실투입량)

### 항목별로 봐야 할 것

| 개선 | 확인할 지표 | 기대 |
|---|---|---|
| 알림 비동기 (F1) | approve 에서 알림 구간 소멸 / monolith 쓰기 감소 / `[NOTIFICATION_DROPPED]` 빈도 | 196.7 ms 제거 |
| **TX 분리 (F2)** | **`/actuator/health`** ← 가장 명확<br>`hikaricp_connections_active{qr}` 최대, `pending` | **424 ms → 수십 ms**<br>15 → 15 미만, 12 → 0 |
| PIN 토큰 (F3) | `[APPROVE_PHASE] phase=PIN_TOKEN elapsedMs=` | 627 ms → ~3 ms |

`[APPROVE_PHASE]` 는 서버가 스스로 구간을 찍어준다. **k6 의 외부 관측과 서버 내부 구간이 어긋나면 그 차이가 큐 대기 시간이다** — 그게 진짜 병목의 위치다.

새로 생긴 로그 관측 지점은 `docs/v3/worklog/인프라_인계.md` §5 에 전부 있다
(`[APPROVE_PHASE]` · `[APPROVE_ORPHAN]` · `[NOTIFICATION_DROPPED]` · `[PIN_TOKEN]`).

### ★ 정직한 기대치 — 셋을 다 해도 SLO 는 아마 미달이다

측정된 서버측 구간은 PIN 627.3 ms + 알림 196.7 ms 이고, approve 서버측 총합은 2,177.8 ms 였다.

```
2,177.8 − 627.3 − 196.7 ≈ 1,354 ms
```

**즉 이 세 개선을 전부 적용해도 approve p95 는 1,000 ms 를 넘길 가능성이 높다.**
남은 1,354 ms 는 monolith MySQL 영역이다 — 인덱스·쿼리·스케일아웃.
**"SLO 달성"으로 포장하지 마라. 개선폭을 숫자로 적고, 남은 격차도 숫자로 적어라.**

---

## 7. 함정 목록 (v2 에서 실제로 겪은 것)

| | |
|---|---|
| **러너가 대상 생존을 확인한다** | 사전 실패 시 `exit 2`. 대상이 죽었으면 살리고 다시 실행하라. **무시하고 강행하지 마라** |
| **호스트가 두 번 멎었다** | payment(t3.small→medium), main(결제 150 VU). SSH 가 멈추면 콘솔에서 재부팅 |
| **k6 는 닫힌 모델이다** | VU 수는 RPS 가 아니다. 서버가 느려지면 투입량도 줄어든다. **`volume.txt` 의 실측 RPS 를 적어라** |
| **램프 vs constant** | `RUN_MODE=legacy` 는 ramp(1차 재현용), 기본 `v2` 는 constant(절대값 주장용). **섞어서 비교하지 마라** |
| **Windows git 이 실행 비트를 지운다** | EC2 에서 `chmod +x` 하면 다음 `git pull` 이 충돌한다. `git checkout -- <파일>` 후 pull |
| **git 은 사람이 PowerShell 에서 실행** | 마운트가 `unlink` 를 막아 `.git/index.lock` 이 남는다 |
| **`docs/**/*.md` 는 gitignore 대상** | 의도된 정책이다. 문서는 로컬 파일이 원본. 커밋 로그에서 찾지 마라 |
| **Redis 장애 = 토큰 경로 결제 실패** | jti 기록에 Redis 를 쓴다. 의도된 동작(재사용 공격 방지). 대응은 `PAYMENT_PIN_TOKEN_ENABLED=false` 폴백 |

---

## 8. 측정이 끝나면 (아직 하지 마라)

- [ ] `LOADTEST_BACKDOOR_ENABLED=false` (allinone / main / payment 3대)
- [ ] `SPRING_PROFILES_ACTIVE` 에서 `loadtest` 제거
- [ ] 보안그룹에서 8080/8081 의 `keeping-loadgen-sg` 규칙 삭제
- [ ] 측정 전용 시크릿 폐기 (`JWT_SECRET` / `INTERNAL_AUTH_TOKEN` / `MYSQL_ROOT_PASSWORD`)
- [ ] `~/results/` 를 로컬로 회수 (**loadgen 을 손대기 전에**)
- [ ] EC2 정지

그다음이 **Kafka** 다 (v3 [3]). **[2] 재측정이 끝나기 전에는 시작하지 마라** — 측정 중 브로커를 올리면 변인이 하나 더 늘어 F0~F4 비교가 오염된다.
`keeping-allinone` 에 올린다 (구성 1 은 측정이 끝나 역할이 없다). KRaft 단일 브로커, `replication.factor=1` — **단일 브로커는 디스크 손실 시 메시지가 사라진다는 점을 문서에 명시해라.** Transactional Outbox 는 세트로 함께 온다.
`keeping-loadgen` 은 건드리지 마라 — 재측정 능력을 잃는다.

---

## 9. 결과 기록

**`docs/측정결과_부하격리/result.md` 에 이어서 적는다.** 새 파일 만들지 마라.

- 러닝마다 조건·실투입량·서버지표를 전부 남긴다 (러너가 `meta.txt`·`volume.txt`·`metrics.csv` 로 자동 저장)
- **실패하거나 무효인 러닝도 지우지 말고 사유와 함께 남긴다** (v2 에 그렇게 했다)
- 개선 효과를 과장하지 마라. **"approve 만 빨라지고 전체는 그대로"면 그렇게 적는다**

### 끝나면 코드팀에 넘길 것

- F0~F4 표 (성공률 · 처리량 · approve p95 · 전체 플로우 p95 · Hikari active/pending · `/actuator/health`)
- `[APPROVE_PHASE]` 구간 분해 (부하 하 실측 — 로컬 무부하 수치와의 차이)
- **개선 후에도 남은 병목의 위치** — 이게 다음 작업의 입력이다

---

## 10. 읽을 문서

| | |
|---|---|
| `docs/v3/worklog/인프라_인계.md` | **코드팀이 남긴 인계. 제일 먼저 읽어라** (설정키·배포순서·관측지점·위험) |
| `docs/v3/worklog/35_실행검증.md` | 실행 검증 결과 전문 (테스트·스모크·구간분해) |
| `docs/v3/worklog/34_검증.md` | 정적 검증 보고서 + 알려진 결함 |
| `docs/v3/README.md` | v3 전체 계획 |
| `docs/측정결과_부하격리/result.md` | v2 측정 전체 (§3-9 측정 결함 이력 포함) |
| `docs/v2/infra/` | 인프라 설계 근거 9종 |
