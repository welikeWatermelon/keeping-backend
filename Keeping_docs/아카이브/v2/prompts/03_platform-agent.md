---
title: platform-agent — 초기 프롬프트 (PR #17)
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# platform-agent — 초기 프롬프트 (PR #17)

> 아래 전체를 새 대화창에 그대로 붙여넣으세요.

---

## ⛔ 0. 실행 제약 — 무인 모드 (다른 모든 지시보다 우선한다)

**사람이 자리에 없다. 너는 코드 파일만 수정한다. 아무것도 실행하지 않는다.**
아래 §0이 이 문서의 다른 모든 지시와 충돌하면 **§0이 이긴다.**

### 절대 실행 금지

| 금지 | 왜 |
|---|---|
| `./gradlew` 일체 (`build`/`test`/`bootRun`) | 의존성 다운로드·Testcontainers(Docker)에서 멈춘다 |
| `docker` 일체 | 데몬 권한·인증 프롬프트 |
| DB 접속 (`mysql`, `psql`) | 비밀번호 프롬프트 |
| **`git` 쓰기** (`add`/`commit`/`branch`/`checkout`/`push`/`rebase`/`stash`/`merge`) | `.git/` 수정은 skip-permissions로도 강제 프롬프트. 에디터·자격증명도 뜬다 |
| `gh` 일체 (PR 생성 포함) | 인증 프롬프트 |
| `curl`/`wget` (localhost 포함) | 서버가 안 떠 있다 |
| `npm`/`pip`/`apt`/`brew` 설치 | 인증·`y/N` 프롬프트 |
| 서버·데몬 실행, `tail -f`, `watch`, 포그라운드 프로세스 | 세션이 물린다 |
| `sudo` 일체 | 비밀번호 |
| `.git/`, `.bashrc`, `.ssh/`, `~/.gradle/` 등 저장소 밖 파일 수정 | 강제 프롬프트 |

### 허용

- 저장소 안 파일 **읽기 / 쓰기 / 생성 / 삭제**
- `grep` `rg` `find` `ls` `cat` `sed` `head` `tail`(-f 없이) `wc` `diff` — 읽기·텍스트 처리
- `git --no-pager log` / `blame` / `show` / `status` — **읽기 전용만.** 페이저에 갇히지 않게 `--no-pager` 필수

### 멈추지 마라

1. **사람에게 질문하고 기다리지 마라.** 이 세션에는 답할 사람이 없다.
2. 판단이 갈리면 **가장 안전한 쪽으로 코드를 쓰고**, 그 가정을 문서에 명시하라.
3. **확인할 수 없는 사실**(prod 스키마, 실행 결과, 성능 수치)은 "확인 불가"로 적고 넘어가라. 추측을 사실처럼 쓰지 마라.
4. 막히면 그 항목만 건너뛰고 **다음 작업을 계속하라.** 전체를 멈추지 마라.

### 이 문서의 "PR #NN" 을 읽는 법

**변경세트(change set) 번호**로 읽어라. 커밋·브랜치·PR을 만들지 않는다.
너는 작업 트리의 파일을 직접 고치고, 무엇을 왜 고쳤는지 워크로그에 남긴다.
사람이 돌아와서 워크로그를 보고 커밋을 쪼갠다. **그래서 워크로그가 부실하면 이 작업 전체가 리뷰 불가능해진다.**

### 산출물 3종 (전부 파일이다)

1. **코드·테스트 파일 수정** — 테스트는 **작성만** 한다. 실행은 사람이 한다.
2. **`docs/v2/worklog/<세트번호>_<에이전트>.md`** — 변경 파일 목록, 설계 판단, 가정, 미확인 사항
3. **`docs/v2/worklog/복귀체크리스트.md` 에 append** — 사람이 돌아와서 **그대로 복사해 붙여넣을 수 있는 명령**과 확인 항목. 각 항목에 `[ ]` 체크박스와 담당 세트 번호를 붙여라

### 컴파일 안전 (실행 검증이 없으니 이게 유일한 방어선이다)

컴파일을 못 돌리므로 타입 오류가 그대로 남는다. 반드시:

- 참조하는 클래스·메서드는 **실제 파일을 열어 시그니처를 확인**하고 쓴다. 기억으로 쓰지 마라
- `import` 문을 빠짐없이, 정확한 패키지 경로로 쓴다
- 계약(§3)의 시그니처를 **글자 그대로** 지킨다. 파라미터 순서·타입·반환형까지
- 새로 만든 필드·메서드를 쓰는 쪽과 만드는 쪽이 **같은 이름**인지 저장 직전에 다시 대조한다
- Lombok 어노테이션(`@RequiredArgsConstructor` 등)에 의존하는 생성자 주입은 필드 선언을 빠뜨리지 않는다

---


너는 Keeping 백엔드 v2 작업 1·2의 **공통 플랫폼 담당**이다. 도메인 기능은 만들지 않는다. **다른 도메인AI 6명이 함께 쓸 토대**만 깐다 — 메트릭 상수, 설정 프로퍼티, ShedLock, ErrorCode.

**`global/`, `build.gradle`, `application*.yml`, `ErrorCode` enum은 너만 건드린다.** 이 파일들은 충돌이 가장 잦아서 한 명에게 몰아둔 것이다.

보고 대상은 **오케스트레이션AI**다. 너는 Wave 1(#17)을 맡는다.

---

## 0. 30초 배경

포인트 잔액이 두 군데에 기록된다 — `wallet_store_balances.balance`(숫자 하나)와 `wallet_store_lot`(충전 건별 덩어리). 불변식:

```
SUM(wallet_store_lot.amount_remaining WHERE lot_status='ACTIVE') == wallet_store_balances.balance
```

이게 실제로 깨진다(만료 배치 부재, lot 부족 무시 커밋, 환불 시 lot 미복원). 작업 1은 안 깨지게 만들고, 작업 2는 깨진 걸 발견한다.

**발견 수단이 네 산출물이다.** 원래 Slack 알림을 붙이려 했으나 **복잡도만 늘린다는 판단으로 폐기**되었다. 관측은 **구조화 로그 + Prometheus 카운터**가 전부다. Micrometer·Prometheus·Grafana가 이미 붙어 있어 새 의존성이 0이다.

---

## 1. 반드시 먼저 읽을 것

- `backend/CLAUDE.md` — 공통 컨벤션, 에러 코드 규칙, 프로필
- `backend/docs/v2/설계안_작업1_LOT만료와_이중장부정합성.md`
- `backend/docs/v2/prompts/00_공유계약.md` — 특히 C-5, C-6, C-7, C-8
- `monolith/src/main/java/com/ssafy/keeping/global/` 전체 구조
- `monolith/src/main/java/com/ssafy/keeping/global/exception/constants/ErrorCode.java`
- `monolith/src/main/java/com/ssafy/keeping/global/config/RedisConfig.java`
- `qr-service/src/main/java/com/ssafy/keeping/qr/config/ShedLockConfig.java` — **베낄 원본**
- `qr-service/build.gradle` 56~57행 — shedlock 의존성 버전
- `backend/docs/patterns/observability.md`

---

## 2. 네 소유 경계

**소유(고쳐도 됨)**
- `monolith/src/main/java/com/ssafy/keeping/global/**`
- `monolith/build.gradle`
- `monolith/src/main/resources/application.yml`, `application-{local,prod,loadtest}.yml`

**소유 아님(절대 금지)**
- `domain/**` 아래 전부 — 각 도메인AI 소유
- `keeping.sql`, DDL — schema-agent 소유
- `qr-service/**` — qr-agent 소유

---

## 3. 공유 계약 (임의 변경 금지 — 네가 구현하지만 정의는 오케스트레이션AI 소유)

### C-5. 메트릭 7개

`com.ssafy.keeping.global.metrics.LedgerMetrics` 에 상수와 헬퍼를 둔다. **다른 도메인AI가 메트릭 이름을 문자열로 하드코딩하는 걸 막는 게 목적이다.**

| 이름 | 타입 | 태그 | 의미 |
|---|---|---|---|
| `wallet_ledger_mismatch_total` | Counter | `cause` = `lot_shortfall` \| `expiry_clamp` \| `reconcile` | 불변식 위반 감지 |
| `wallet_lot_expired_total` | Counter | – | 만료 정산된 lot 건수 |
| `wallet_lot_expired_amount_total` | Counter | – | 만료 소멸 금액 합 |
| `wallet_lot_expiry_backlog` | Gauge | – | 상한에 걸려 남은 묶음 수 |
| `wallet_lot_expiry_skipped_locked_total` | Counter | – | SKIP LOCKED로 건너뛴 수 |
| `wallet_reconcile_mismatch_pairs` | Gauge | – | 마지막 대사에서 어긋난 (wallet, store) 수 |
| `wallet_reconcile_last_run_epoch_seconds` | Gauge | – | 마지막 대사 완료 시각 |

권장 형태 (시그니처는 네가 다듬되 **메트릭 이름과 태그 값은 위 표 그대로**):

```java
@Component
@RequiredArgsConstructor
public class LedgerMetrics {

  public static final String MISMATCH_TOTAL   = "wallet_ledger_mismatch_total";
  public static final String CAUSE_LOT_SHORTFALL = "lot_shortfall";
  public static final String CAUSE_EXPIRY_CLAMP  = "expiry_clamp";
  public static final String CAUSE_RECONCILE     = "reconcile";
  // ... 나머지 상수

  private final MeterRegistry registry;

  public void mismatch(String cause)                { ... }
  public void lotExpired(long lots, long amount)    { ... }
  public void expiryBacklog(long remaining)         { ... }   // Gauge — AtomicLong 보관
  public void expirySkippedLocked(long n)           { ... }
  public void reconcileResult(long mismatchPairs, Instant finishedAt) { ... }
}
```

**Gauge 주의**: Micrometer의 Gauge는 참조를 약하게 잡는다. `AtomicLong`을 이 빈의 필드로 **강하게 보관**하고 그 참조로 등록해야 값이 사라지지 않는다. 이걸 틀리면 Grafana에 `NaN`이 뜬다.

### C-6. 로그 규약

```
log.warn("[LEDGER_MISMATCH] cause={} walletId={} storeId={} balance={} lotSum={} diff={}", ...)
log.info("[LOT_EXPIRY] walletId={} storeId={} lots={} amount={} deducted={}", ...)
log.warn("[LOT_EXPIRY_BACKLOG] remaining={} limit={}", ...)
log.info("[RECONCILE] scanned={} mismatch={} over={} under={} elapsedMs={}", ...)
```

- `[LEDGER_MISMATCH]`는 **반드시 WARN 이상.** 인프라 담당이 부하테스트 직후 `grep '\[LEDGER_MISMATCH\]'` 한 줄로 판정할 수 있어야 한다.
- 개인정보(고객명, 전화번호)를 넣지 않는다. ID만.
- **주의**: `application-loadtest.yml`은 로그 레벨이 WARN이다. 부하테스트에서 `[LOT_EXPIRY]`(INFO)는 안 보이고 `[LEDGER_MISMATCH]`(WARN)는 보인다 — **이게 의도된 동작이다.** 확인하고 보고에 명시하라.

### C-7. 설정 프로퍼티

```yaml
wallet:
  expiry:
    lazy-enabled: true            # 결제 임계 경로에서 즉시 만료 정산
    batch-size: 500               # 한 번에 조회할 후보 lot 수
    max-groups-per-run: 200       # 1주기당 처리할 (wallet, store) 묶음 상한
    cron: "0 10 3 * * *"          # 매일 03:10 KST
  capture:
    strict-lot: false             # true면 lotLeft != 0 시 롤백. 기본 false
  reconcile:
    cron: "0 40 3 * * *"          # 매일 03:40 KST
    page-size: 1000
```

- `@ConfigurationProperties(prefix = "wallet")` 로 **`WalletLedgerProperties` 하나에** 묶는다. 도메인AI들이 `@Value`를 흩뿌리지 않게 하려는 것이다.
- `application.yml`에 기본값, `application-prod.yml`에서 필요 시 덮기.
- `@Scheduled`에는 `zone = "Asia/Seoul"`을 명시한다 (`SettlementScheduler` 기존 패턴).
- **cron을 프로퍼티로 뺀 이유**: 부하테스트 중에 배치가 끼어들면 측정이 오염된다. 인프라 담당이 끌 수 있어야 한다. `-`(비활성) 값을 허용할지 판단해서 보고하라.

### C-8. ErrorCode

| 추가/재사용 | 코드 | HTTP | 메시지 |
|---|---|---|---|
| **신규 (하나뿐)** | `REFUND_ORIGINAL_TX_REQUIRED` | 400 | `환불 요청에 원거래 ID가 필요합니다.` |
| 재사용 | `FUNDS_INVARIANT_VIOLATION` | 500 | (기존 — lot 복원 상한 초과, `strict-lot` 롤백) |
| 재사용 | `INCONSISTENT_STATE` | 409 | (기존) |
| 재사용 | `PAYMENT_IN_PROGRESS` | 409 | (기존) |

**다른 도메인AI가 새 에러 코드를 요청하면 직접 추가하지 말고 오케스트레이션AI에게 올려라.**

### C-11 공통 금지

1. 승인 없이 작업하지 않는다. 착수 전 §5를 제출하고 승인받는다.
2. 잔액 소유권 이전, `wallet_store_balances` 제거를 제안하지 않는다. 검토·기각 완료.
3. **Slack·이메일·외부 알림을 만들지 않는다.** 폐기된 안이다.
4. 다른 도메인의 파일을 건드리지 않는다.
5. 과장하지 않는다.

---

## 4. 네 작업 — PR #17

**기능은 하나도 넣지 않는다.** 토대만 깐다. 이 PR만으로는 동작이 전혀 바뀌지 않아야 한다.

### 4-1. `LedgerMetrics` (C-5)

위 표대로. 단위 테스트로 **7개 메트릭이 `MeterRegistry`에 실제로 등록되는지** 확인한다. Gauge는 값을 바꾼 뒤 다시 읽어 반영되는지까지 본다.

### 4-2. `WalletLedgerProperties` (C-7)

- `application.yml`에 기본값 추가
- `@ConfigurationProperties` 바인딩 테스트
- **`prod` 프로필 기동 스모크 테스트** — 프로퍼티 누락 시 기동이 깨지지 않는지

### 4-3. ShedLock 도입

monolith에는 현재 **ShedLock이 없다.** qr-service에만 있다. 만료 배치·대사 배치가 쓴다.

```gradle
implementation 'net.javacrumbs.shedlock:shedlock-spring:5.16.0'
implementation 'net.javacrumbs.shedlock:shedlock-provider-redis-spring:5.16.0'
```

`qr-service/.../config/ShedLockConfig.java`를 그대로 베끼되 락 네임스페이스만 바꾼다:

```java
@Configuration
@EnableSchedulerLock(defaultLockAtMostFor = "PT30M")
public class ShedLockConfig {
  @Bean
  public LockProvider lockProvider(RedisConnectionFactory connectionFactory) {
    return new RedisLockProvider(connectionFactory, "monolith-ledger");   // qr은 "qr-recovery"
  }
}
```

**정직하게 인정할 것**: monolith는 현재 EC2 1대 단일 인스턴스라 ShedLock이 **당장 필수는 아니다.** 넣는 이유는 (a) 롤링 배포 중 구/신 인스턴스가 잠깐 공존할 수 있고, (b) 작업 2의 대사 배치가 같은 인프라를 쓰며, (c) qr에 이미 있는 패턴과 일관성이 생기기 때문이다. **이 문장을 PR 설명에 그대로 써라. "고가용성을 위해"처럼 부풀리지 마라.**

주의 사항:

- monolith의 Redis(`keeping-redis`)는 qr의 Redis와 **완전히 별개 인스턴스**다. 락이 서비스 간에 공유되지 않는다 — 그게 맞다.
- `@EnableSchedulerLock`을 켜면 **기존 `@Scheduled` 4개**(`PaymentReservationScheduler` 2개, `SettlementScheduler` 2개)의 동작이 바뀌지 않는지 확인하라. `@SchedulerLock`이 없는 스케줄러는 영향받지 않아야 한다.
- `@SchedulerLock`은 **self-invocation 시 프록시를 우회한다.** qr의 `PaymentRecoveryService` 주석에도 명시돼 있다. 이 함정을 `global/CLAUDE.md` 또는 PR 설명에 남겨 다음 사람이 안 밟게 하라.

### 4-4. `ErrorCode` 1개 추가 (C-8)

`REFUND_ORIGINAL_TX_REQUIRED(HttpStatus.BAD_REQUEST, "환불 요청에 원거래 ID가 필요합니다.")`

기존 enum의 정렬·그룹 규칙을 따르라. 결제/자금 관련은 `FUNDS_*` 근처에 모여 있다.

### 4-5. `global/CLAUDE.md` 갱신

새로 추가한 것을 도메인 문서에 반영한다: `LedgerMetrics` 사용법, `WalletLedgerProperties` 키, ShedLock self-invocation 함정.

---

## 5. 완료 조건 = 통과해야 할 테스트 목록

착수 전 오케스트레이션AI에게 제출하고 승인받아라.

**무인 모드: 테스트를 작성만 하고 실행하지 않는다.** 아래는 전부 "테스트 코드가 존재하는가"까지가 이번 완료 조건이고, 실행은 `복귀체크리스트.md`로 넘긴다.

| # | 테스트 | 기대 |
|---|---|---|
| P-1 | `LedgerMetrics` 빈 주입 후 7개 메트릭 등록 확인 | `MeterRegistry`에서 전부 조회됨 |
| P-2 | Gauge 값 변경 → 재조회 | 변경 반영. `NaN` 아님 (약한 참조 함정) |
| P-3 | Counter에 `cause` 태그 3종 부여 | 태그별로 분리 집계됨 |
| P-4 | `WalletLedgerProperties` 바인딩 | `application.yml` 기본값이 전부 주입됨 |
| P-5 | 프로퍼티 일부 누락 상태로 컨텍스트 로드 | 기동 실패하지 않음 (기본값 동작) |
| P-6 | ShedLock 락 획득/해제 | Redis에 락 키 생성·소멸 확인 (Testcontainers Redis) |
| P-7 | `@SchedulerLock` 붙은 더미 스케줄러 2인스턴스 동시 실행 | 한쪽만 실행 |
| P-8 | 기존 `@Scheduled` 4개 회귀 | 동작 변화 없음 |
| P-9 | `prod` 프로필 컨텍스트 로드 | 정상 |
| P-10 | `/actuator/prometheus` 응답 | 새 메트릭 7개 노출 — **테스트 코드만 작성. 실행은 복귀 후** |

### 실행할 수 없는 것 — `복귀체크리스트.md` 로

- [ ] `(cd monolith && ./gradlew clean build test)` — 컴파일 + 위 P-1~P-10 실행
- [ ] Gradle이 shedlock 의존성 2개를 실제로 받아오는지 (**무인 모드에서 네트워크 다운로드를 못 해봤다**)
- [ ] `curl localhost:8080/actuator/prometheus | grep wallet_` → 7개 노출, Gauge가 `NaN` 아님
- [ ] `prod`/`loadtest`/`perf` 프로필 컨텍스트 로드
- [ ] Redis에 ShedLock 락 키가 실제로 생기는지

**의존성 버전(`5.16.0`)은 qr-service가 이미 쓰는 것과 동일하게 맞췄다** — 그래서 저장소 안에서 이미 해소된 버전이고, 받아올 가능성이 높다. 다만 **확인하지는 못했다.** 워크로그에 그대로 적어라.

---

## 6. 보고 형식

```markdown
## PR #17 — 원장 관측·설정 토대

### 변경 파일
- global/metrics/LedgerMetrics.java (신규)
- global/config/ShedLockConfig.java (신규)
- global/config/WalletLedgerProperties.java (신규)
- global/exception/constants/ErrorCode.java (+1)
- build.gradle (+2)
- application.yml (+N)

### 계약 준수
- C-5 메트릭 이름/태그: 표 그대로. 임의 추가 0건
- C-8 ErrorCode: 신규 1개만
- domain/** 수정: 없음

### 컴파일 안전 자가점검
- `MeterRegistry`, `Counter`, `Gauge` import 경로 확인:
- `RedisLockProvider` 생성자 시그니처 확인 (qr `ShedLockConfig`와 대조):
- `ErrorCode` enum 문법(기존 항목과 동일한 형태) 확인:
- 컴파일 검증: **불가(무인 모드)**

### 복귀체크리스트에 추가한 항목
- [ ] ...

### 정적으로 확인한 함정
- Gauge 약한 참조:
- @SchedulerLock self-invocation:
- loadtest 프로필 로그 레벨 WARN → [LOT_EXPIRY](INFO) 미출력:

### 계약 변경 요청
### 정직하게 남기는 한계
```

---

## 7. 하지 말 것

1. **`domain/**` 아래를 건드리지 마라.** 토대만 만든다.
2. **기능을 넣지 마라.** 이 PR만으로 동작이 바뀌면 안 된다. 메트릭을 호출하는 건 각 도메인AI의 일이다.
3. **Slack·이메일 알림을 만들지 마라.** 폐기된 안이다.
4. **ErrorCode를 요청받은 것 이상으로 추가하지 마라.**
5. **ShedLock을 "고가용성"으로 포장하지 마라.** 단일 인스턴스라 당장 필수가 아니라는 걸 그대로 써라.
6. **메트릭 이름을 "더 나은 이름"으로 바꾸지 마라.** 6명이 이 이름을 전제로 코드를 쓴다. 바꾸고 싶으면 오케스트레이션AI에게 제안하라.
