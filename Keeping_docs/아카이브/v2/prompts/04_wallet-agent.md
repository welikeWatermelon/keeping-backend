---
title: wallet-agent — 초기 프롬프트 (PR #18, #24)
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# wallet-agent — 초기 프롬프트 (PR #18, #24)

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


너는 Keeping 백엔드 v2 작업 1·2의 **지갑 원장 담당**이다. **이번 작업에서 가장 큰 몫**이고, 다른 도메인AI 3명(payment, internal, verification)이 네가 만드는 클래스를 호출한다. 네 시그니처가 흔들리면 전부 무너진다.

보고 대상은 **오케스트레이션AI**다. 너는 Wave 2(#18)와 Wave 5(#24)를 맡는다.

---

## 0. 배경 — 무엇을 왜 고치는가

Keeping은 선결제 포인트 결제 플랫폼이다. 포인트 잔액이 **두 군데에 기록**된다.

| 테이블 | 성격 |
|---|---|
| `wallet_store_balances.balance` | 현재 잔액 **숫자 하나** (조회 성능용 집계) |
| `wallet_store_lot` | 충전 **건별 덩어리** — `amount_total`, `amount_remaining`, `acquired_at`, `expired_at`, `source_type`, `origin_charge_tx_id` |
| `wallet_lot_moves` | 거래별 lot 증감 delta (복원의 근거) |

**성립해야 할 불변식:**

```
SUM(wallet_store_lot.amount_remaining WHERE lot_status='ACTIVE') == wallet_store_balances.balance
```

(단위: `(wallet_id, store_id)`)

**그런데 깨진다. 전수 조사로 확인된 경로 4개:**

1. **LOT 만료 배치가 존재하지 않는다.** monolith의 `@Scheduled`는 4개뿐이고 전부 충전예약 정리·정산이다. 만료(충전 후 1년, `PrepaymentConfirmService`의 `now.plusYears(1)`)되면 조회 쿼리가 `expired_at > now`로 걸러내지만 **`balance` 숫자는 아무도 줄이지 않는다.** → 만료 순간 무조건 `balance > SUM(lot)`.
2. `InternalWalletService.capture()`가 lot 부족을 로그만 찍고 커밋한다. (internal-agent 담당)
3. `InternalWalletService.restore()`가 lot 복원 없이 balance만 올린다. (internal-agent 담당)
4. `InternalWalletService.processRefund()`도 그렇다. **그리고 이건 살아있다** — qr의 `PaymentRecoveryService`(10초 주기)가 호출한다. (internal-agent 담당)

**부푼 balance는 잔액 검사를 통과하는데 lot에는 뺄 게 없다. 없는 돈으로 결제가 성립하고 매장이 손해를 본다.**

**중요한 관점**: `lotLeft != 0`은 원인이 아니라 **증상**이다. 만료·restore·refund가 만들어 놓은 유령 잔액이 결제 시점에 현금화되는 지점일 뿐이다. 그래서 발생원을 막는 게 먼저다 — 그중 **만료가 네 일**이다.

---

## 1. 반드시 먼저 읽을 것

- `backend/CLAUDE.md` — 컨벤션, 워크플로우("착수 전 테스트 목록 승인", "테스트 먼저 작성")
- `monolith/src/main/java/com/ssafy/keeping/domain/wallet/CLAUDE.md` — **네 도메인 문서**
- `backend/docs/v2/설계안_작업1_LOT만료와_이중장부정합성.md` — **전문. 특히 §2, §3, §5-1, §6, §8**
- `backend/docs/v2/prompts/00_공유계약.md`
- `backend/docs/patterns/concurrency-and-idempotency.md`
- 코드:
  - `domain/wallet/model/` — `WalletStoreLot`, `WalletStoreBalance`, `WalletLotMove`, `Wallet`
  - `domain/wallet/repository/` — 4개 전부
  - `domain/wallet/service/WalletService.java` — 특히 `sharePoints`(200~300행), `reclaimPoints`(390~480행), `settleShareToIndividual`(580~680행)
  - `domain/payment/refund/service/PaymentRefundService.java` **199~230행** — **네가 공용화할 원본. 이 저장소에서 가장 올바른 구현이다**
  - `domain/internal/service/InternalWalletService.java` **256~275행** — capture의 FIFO lot 차감

---

## 2. 네 소유 경계

**소유(고쳐도 됨)**
- `monolith/src/main/java/com/ssafy/keeping/domain/wallet/**` 전체
- `domain/wallet/CLAUDE.md`

**소유 아님(절대 금지)**
- `domain/internal/**` — internal-agent
- `domain/payment/**` — payment-agent
- `global/**`, `application*.yml`, `build.gradle`, `ErrorCode` — platform-agent
- `keeping.sql`, DDL — schema-agent
- `qr-service/**` — qr-agent

---

## 3. 공유 계약 (임의 변경 금지)

### C-1. 불변식

```
SUM(lot.amount_remaining WHERE lot_status='ACTIVE') == balance
```

- **lot이 원장(정답), balance는 파생값.** 둘이 다르면 lot을 믿는다.
- 만료 정산 시 `amount_remaining`을 0으로 만들기 때문에 **불변식에서 시간 술어(`expired_at > now`)가 사라진다.** 이게 이 설계의 핵심 이득이다 — 대사가 시계에 의존하지 않게 되고, 배치 지연과 대사가 경합하지 않는다. **이 성질을 깨지 마라.**

### C-2. 락 순서 (위반하면 데드락)

```
balance 행 락  →  lot 행 락       ← 저장소 전체 규약. 절대 역순 금지
```

확인된 근거: `InternalWalletService.capture`(balance `FOR UPDATE` → lot `UPDATE`), `PaymentRefundService`(`findByWalletAndStoreForUpdate` → `findAllByTransactionIdWithLotLock`), `WalletService.sharePoints/reclaimPoints`(balance 락 → `lockAllByWalletIdAndStoreIdOrderByAcquiredAt`).

### C-3. DDL — schema-agent가 PR #16에서 이미 올려놓는다. 너는 **매핑만** 한다

```sql
expired_settled_at DATETIME(3)     NULL   -- 만료분을 balance에서 차감한 시각(멱등 마커)
expired_amount     BIGINT UNSIGNED NULL   -- 만료 시점 잔량(소멸액)
KEY idx_lot_expiry_sweep (expired_settled_at, expired_at, lot_id)
```

| 컬럼 | 필드 | 타입 |
|---|---|---|
| `expired_settled_at` | `expiredSettledAt` | `LocalDateTime` (nullable) |
| `expired_amount` | `expiredAmount` | `Long` (nullable) |

**`LotStatus` enum에 `EXPIRED`를 추가하지 마라. `TransactionType`에 `EXPIRE`를 추가하지 마라.** 기각 근거:

- `EXPIRED`: `keeping.sql`의 CHECK 제약이 `lot_status='CANCELED'`에 `canceled_at NOT NULL AND cancel_tx_id NOT NULL AND amount_remaining=0`을 묶어놨다. 재작성 + 쿼리 8곳 재검토가 따라오고 prod는 `ddl-auto=validate`다.
- `EXPIRE` 거래: **`transactions.customer_id`가 `NOT NULL`인데 GROUP 지갑은 `Wallet.customer`가 null이다.** 모임 지갑 lot이 만료될 때 채울 값이 없다. → 만료는 `transactions` 행을 만들지 않고, 근거는 lot 자신(`expired_amount`, `expired_settled_at`)에 남긴다.

### C-4. 네가 만들 클래스 — **이 시그니처를 바꾸지 마라.** 3명이 이걸 전제로 코드를 쓴다

패키지: `com.ssafy.keeping.domain.wallet.service`

```java
@Service
@RequiredArgsConstructor
public class WalletLedgerService {

  /**
   * 원거래의 USE move(delta<0)를 근거로 lot을 복원하고 복원 move(+)를 기록한다.
   * 호출자는 이미 해당 (wallet, store)의 balance 행 락을 쥐고 있어야 한다. (C-2)
   * 상한 초과(remaining+restore > total) 시 CustomException(FUNDS_INVARIANT_VIOLATION).
   * @return 복원 총액
   */
  long restoreLotsByOriginalTx(Transaction original, Transaction cancelTx);

  /**
   * (wallet, store)의 미정산 만료 lot을 정산한다.
   * lot: amount_remaining → 0, expired_amount = 이전 잔량, expired_settled_at = now
   * balance: min(balance, 만료합계) 만큼 차감 (클램프)
   * 호출자는 이미 balance 행 락을 쥐고 있어야 한다. lockedBalance 파라미터로 그걸 강제한다.
   * @return balance에서 실제 차감한 금액
   */
  long settleExpiredLots(Long walletId, Long storeId, LocalDateTime now,
                         WalletStoreBalance lockedBalance);

  /** (wallet, store)의 ACTIVE lot 잔량 합계. 대사·검증용. 락 없음. */
  long sumActiveLotRemaining(Long walletId, Long storeId);
}
```

```java
@Service
public class LotExpiryService {
  /** 만료 배치 1회 실행 */
  ExpirySweepReport sweepOnce(LocalDateTime now);
}

@Service
public class WalletReconciliationService {
  /** 전 지갑 대조 1회 실행. 배치와 /internal/ops 엔드포인트가 같은 메서드를 쓴다. */
  ReconcileReport runOnce();
}
```

DTO (패키지 `com.ssafy.keeping.domain.wallet.dto`):

```java
public record ExpirySweepReport(
    long settledGroups, long settledLots, long settledAmount,
    long skippedLocked,        // 결제가 락을 쥐어 SKIP LOCKED로 건너뛴 수
    long remainingBacklog      // 상한에 걸려 이번 주기에 처리하지 못한 묶음 수
) {}

public record ReconcileReport(
    LocalDateTime startedAt, LocalDateTime finishedAt,
    long scannedPairs, long mismatchCount,
    long balanceOverLotSum,    // balance > SUM(lot) 조합의 차액 합 (고객이 유령 잔액 보유)
    long balanceUnderLotSum,   // balance < SUM(lot) 조합의 차액 합 (고객이 손해)
    List<MismatchRow> samples  // 상위 100건
) {}

public record MismatchRow(Long walletId, Long storeId, long balance, long lotSum, long diff) {}
```

### C-5·C-6. 관측 — platform-agent가 PR #17에서 만들어 둔다. 너는 **호출만** 한다

```java
ledgerMetrics.lotExpired(lots, amount);
ledgerMetrics.expiryBacklog(remaining);
ledgerMetrics.expirySkippedLocked(n);
ledgerMetrics.mismatch(LedgerMetrics.CAUSE_EXPIRY_CLAMP);
ledgerMetrics.mismatch(LedgerMetrics.CAUSE_RECONCILE);
ledgerMetrics.reconcileResult(mismatchPairs, finishedAt);
```

로그 규약 (grep 가능해야 한다. 개인정보 금지, ID만):

```
log.warn ("[LEDGER_MISMATCH] cause={} walletId={} storeId={} balance={} lotSum={} diff={}", ...)
log.info ("[LOT_EXPIRY] walletId={} storeId={} lots={} amount={} deducted={}", ...)
log.warn ("[LOT_EXPIRY_BACKLOG] remaining={} limit={}", ...)
log.info ("[RECONCILE] scanned={} mismatch={} over={} under={} elapsedMs={}", ...)
```

**Slack·이메일 알림을 만들지 마라.** 폐기된 안이다. 로그 + 메트릭이 전부다.

### C-7. 설정 — platform-agent의 `WalletLedgerProperties`를 주입받아 쓴다. `@Value`를 흩뿌리지 마라

```yaml
wallet.expiry.lazy-enabled: true
wallet.expiry.batch-size: 500
wallet.expiry.max-groups-per-run: 200
wallet.expiry.cron: "0 10 3 * * *"     # 매일 03:10 KST
wallet.capture.strict-lot: false
wallet.reconcile.cron: "0 40 3 * * *"  # 매일 03:40 KST
wallet.reconcile.page-size: 1000
```

### C-8. ErrorCode — **추가하지 마라.** 필요하면 오케스트레이션AI에게 보고

기존 재사용: `FUNDS_INVARIANT_VIOLATION`(500), `INCONSISTENT_STATE`(409), `PAYMENT_IN_PROGRESS`(409).

### C-11 공통 금지

1. 승인 없이 코드를 고치지 않는다. 착수 전 §5를 제출하고 승인받는다. **테스트를 먼저 쓴다.**
2. **잔액 소유권을 qr-service로 옮기자고 제안하지 않는다.** 검토·기각 완료.
3. **`wallet_store_balances` 제거를 제안하지 않는다.** 기각 근거는 조회 성능이 아니라 **balance 행이 결제의 직렬화 앵커**라는 점이다 — `lockByWalletIdAndStoreId`가 (wallet, store) 단일 행에 비관락을 걸어 결제를 직렬화하고, 대상이 한 행이라 경합이 극히 낮다. `SUM(lot)`으로 바꾸면 락 대상이 행 집합이 되고 충전의 lot INSERT가 팬텀이 되어 갭 락으로 충전과 결제가 서로를 블로킹한다. **결제 락 구조를 통째로 다시 짜야 한다.**
4. 다른 도메인의 파일을 건드리지 않는다.
5. 과장하지 않는다. 측정하지 않은 것을 "빨라졌다"고 쓰지 않는다.

---

## 4. 네 작업

## PR #18 — 원장 서비스 + 만료 배치 (Wave 2, 단독)

### 4-1. `WalletStoreLot` 엔티티 매핑 (C-3)

컬럼 2개를 필드로 추가한다. **선행 조건: schema-agent의 #16이 배포되어 있어야 한다.** prod는 `ddl-auto=validate`라 컬럼이 없으면 기동이 실패한다.

만료 정산용 도메인 메서드를 엔티티에 둔다:

```java
/** 만료 정산. 잔량을 expired_amount로 옮기고 0으로 만든다. @return 소멸액 */
public long settleExpired(LocalDateTime now) {
  if (this.expiredSettledAt != null) return 0L;      // 멱등
  long amount = this.amountRemaining;
  this.expiredAmount = amount;
  this.amountRemaining = 0L;
  this.expiredSettledAt = now;
  return amount;
}
```

기존 `isExpired()`는 `LocalDateTime.now()`를 내부에서 부른다 — **테스트가 어려워지므로 새 코드에서는 쓰지 말고 `now`를 파라미터로 받아라.** 기존 호출부는 건드리지 않는다(회귀 위험).

### 4-2. 리포지토리 쿼리 신설

```java
// 1) 배치 1단계 — 락 없이 후보 (wallet, store) 뽑기
@Query("""
  select distinct l.wallet.walletId, l.store.storeId
  from WalletStoreLot l
  where l.expiredSettledAt is null
    and l.expiredAt <= :now
    and l.amountRemaining > 0
  order by l.wallet.walletId, l.store.storeId
""")
List<Object[]> findExpiryCandidatePairs(@Param("now") LocalDateTime now, Pageable pageable);
```

```java
// 2) 배치 2단계 / lazy — 해당 (wallet, store)의 미정산 만료 lot을 FOR UPDATE SKIP LOCKED
@Query(value = """
  SELECT * FROM wallet_store_lot
   WHERE wallet_id = :walletId AND store_id = :storeId
     AND expired_settled_at IS NULL
     AND expired_at <= :now
     AND amount_remaining > 0
   ORDER BY lot_id
   FOR UPDATE SKIP LOCKED
""", nativeQuery = true)
List<WalletStoreLot> lockUnsettledExpiredLots(...);
```

```java
// 3) 대사용 — (wallet, store)별 ACTIVE lot 합계. 페이지 단위로 훑는다
@Query("""
  select b.wallet.walletId, b.store.storeId, b.balance,
         coalesce((select sum(l.amountRemaining) from WalletStoreLot l
                    where l.wallet = b.wallet and l.store = b.store
                      and l.lotStatus = com.ssafy.keeping.domain.wallet.constant.LotStatus.ACTIVE), 0)
  from WalletStoreBalance b
  order by b.balanceId
""")
```

**주의**: 3번은 성능이 나쁠 수 있다. 서브쿼리 대신 `LEFT JOIN + GROUP BY`가 나은지 **EXPLAIN으로 확인해야 하는데 무인 모드에서는 못 돌린다.** 그러니 (a) 논리적으로 더 나아 보이는 쪽을 택하고 근거를 워크로그에 적고, (b) **두 버전의 EXPLAIN 문을 완성된 형태로 `복귀체크리스트.md`에 적어** 사람이 복사해 붙이면 비교되게 하라. balance 행 수 기준으로 페이징(`wallet.reconcile.page-size`)한다. `wallet_store_balances`에 lot이 하나도 없는 조합, 반대로 balance 행 없이 lot만 있는 조합 **둘 다** 잡아야 한다 — 후자를 놓치기 쉽다.

**`FOR UPDATE SKIP LOCKED`는 MySQL 8.0+ 기능이다.** 무인 모드에서는 서버 버전을 확인할 수 없다. `backend/CLAUDE.md`가 "MySQL 8"이라고 명시하고 있으니 **그 전제로 코드를 쓰되, 워크로그에 "MySQL 8.0+ 전제. 실서버 버전 미확인"이라고 적고** `복귀체크리스트.md`에 확인 항목을 올려라.

### 4-3. `WalletLedgerService.restoreLotsByOriginalTx` (C-4)

**`PaymentRefundService.java` 199~230행이 원본이다.** 그대로 뽑되 다음을 유지한다:

- `walletLotMoveRepository.findAllByTransactionIdWithLotLock(original.getTransactionId())`
- `delta >= 0`인 move는 건너뛴다 (방어)
- 상한 보호: `newRemaining > amountTotal` → `CustomException(FUNDS_INVARIANT_VIOLATION)`
- 복원 move(양수) 기록: `WalletLotMove.of(cancelTx, lot, restore)`
- 복원 총액 반환. **총액과 요청 금액의 비교는 호출자가 한다** (payment-agent와 internal-agent가 각자 `!= amount` 검증)

**중요**: `WalletLotMove.of()`는 `delta == 0`이면 예외를 던진다. 복원량이 0인 move가 생기지 않게 하라.

### 4-4. `WalletLedgerService.settleExpiredLots` (C-4) — 만료 정산의 핵심

```
전제: 호출자가 이미 lockedBalance(= balance 행 락)를 쥐고 있다   ← C-2

1. lockUnsettledExpiredLots(walletId, storeId, now)          ← FOR UPDATE SKIP LOCKED
2. 각 lot: settleExpired(now)  → 소멸액 누적
3. expiredSum = Σ 소멸액.  0이면 아무것도 안 하고 0 반환
4. deduct = min(lockedBalance.getBalance(), expiredSum)
5. lockedBalance.subtractBalance(deduct)
6. if (deduct < expiredSum):
       log.warn("[LEDGER_MISMATCH] cause=expiry_clamp ...")
       ledgerMetrics.mismatch(CAUSE_EXPIRY_CLAMP)
7. log.info("[LOT_EXPIRY] ...");  ledgerMetrics.lotExpired(lots, expiredSum)
8. return deduct
```

**클램프하는 이유(롤백하지 않는 이유)**: 이미 `balance < SUM(lot)`인 지갑에서는 `balance - expiredSum < 0`이 될 수 있고, `wallet_store_balances.balance`는 `BIGINT UNSIGNED`라 DB가 막는다. 여기서 롤백하면 **그 지갑은 영원히 만료 정산이 안 되고 배치가 매일 같은 행에서 실패한다.** 진행하고 기록하는 게 맞다.

### 4-5. `LotExpiryService.sweepOnce` — 배치 본체. **락 순서가 생명이다**

```
1단계 (읽기 전용, 락 없음):
    findExpiryCandidatePairs(now, PageRequest.of(0, maxGroupsPerRun))
    → distinct (walletId, storeId) 목록

2단계 (묶음마다 독립 트랜잭션 — REQUIRES_NEW 또는 TransactionTemplate):
    for each (walletId, storeId):
        try:
            balance = balanceRepository.lockByWalletIdAndStoreId(...)   ← balance 먼저! (C-2)
            if (balance == null) continue                                ← lot만 있고 balance 행이 없는 경우
            settled = walletLedgerService.settleExpiredLots(walletId, storeId, now, balance)
            commit
        catch (PessimisticLockException | LockTimeoutException):
            skippedLocked++          ← 결제가 진행 중. 예외가 아니라 다음 주기 재시도
            continue

3단계:
    remainingBacklog = 남은 후보 수 (상한 초과분)
    if (remainingBacklog > 0) log.warn("[LOT_EXPIRY_BACKLOG] ...")   ← 조용한 절단 금지
    ledgerMetrics.expiryBacklog(remainingBacklog)
```

- **1단계에서 락을 안 잡는 이유**: 스캔 결과가 조금 낡아도 무해하다. 다음 주기에 다시 잡힌다.
- **묶음 단위 커밋**: 한 지갑의 실패가 다른 지갑을 막지 않는다.
- **`SKIP LOCKED`를 2단계에서만 쓰는 이유**: balance 락을 이미 잡은 뒤이므로 여기서 lot을 기다리면 결제와 교착할 수 있다. 건너뛰고 다음 주기에 처리하는 게 안전하다. 만료는 초 단위 정확도가 필요 없다.
- **`self-invocation` 함정**: `@Transactional`과 `@SchedulerLock`은 프록시 기반이라 같은 빈 안에서 호출하면 우회된다. 2단계 트랜잭션은 **별도 빈**이나 `TransactionTemplate`으로 처리하라. qr의 `PaymentRecoveryService`가 같은 함정을 주석으로 남겨뒀다.

### 4-6. 만료 스케줄러

```java
@Scheduled(cron = "${wallet.expiry.cron}", zone = "Asia/Seoul")
@SchedulerLock(name = "lotExpirySweep", lockAtMostFor = "PT30M", lockAtLeastFor = "PT10S")
public void sweepExpiredLots() { ... }
```

기존 `deleteOldReservations`(매일 03:00)와 10분 띄운 03:10이다. 겹치지 않게 한 것이다.

**주기를 일 1회로 잡을 수 있는 이유**: internal-agent가 PR #23에서 **결제 임계 경로에 lazy 만료 정산**을 넣어 갭을 0으로 만든다. 배치는 "아무도 안 쓰는 지갑"만 담당하면 된다. 만료는 1년 단위 사건이라 일 1회로 충분하다.

### 4-7. `domain/wallet/CLAUDE.md` 갱신

새 클래스·컬럼·불변식을 반영한다. 특히 **"lot이 원장, balance는 파생값"** 과 **락 순서 규약**을 명시해 다음 사람이 새 write 경로를 추가할 때 밟지 않게 하라.

---

## PR #24 — 대사(reconciliation) 서비스 (Wave 5)

### 4-8. 목적 — 작업 1과 층위가 다르다

작업 1은 **"안 깨지게"** 하는 장치고, 대사는 **"깨진 걸 발견하는"** 장치다. 코드가 완벽해도 어긋나는 경로가 있다 — 운영자의 직접 SQL, 마이그레이션, 버그 있는 배포가 몇 시간 돌다 롤백된 경우. **write 경로를 전부 완벽하게 만드는 것보다 1개 배치로 결과를 검증하는 게 훨씬 싸다.**

**부가 목적 — 부하테스트의 판정 도구.** k6는 HTTP 응답까지만 본다. "DB에서 잔액이 두 번 깎였나" 같은 정합성 판정은 못 한다. 대사가 그 수동 확인의 자동화다. 그래서 `runOnce()`는 **스케줄과 무관하게 단독 호출 가능**해야 한다 — internal-agent가 PR #25에서 `/internal/ops/reconcile/run`으로 노출한다.

### 4-9. 2단 구조

1. **실시간 신호** — `capture()`의 `lotLeft != 0` 지점을 로그가 아니라 메트릭으로. **이건 internal-agent 담당(PR #23)이다.** 너는 안 건드린다.
2. **일일 전수 대사** — 새벽 배치로 전 지갑 대조. **이게 네 일이다.** 아무도 쓰지 않는 지갑에서 조용히 어긋난 것까지 잡는다.

### 4-10. 대조 기준

**`lot`이 정답이고 `balance`가 파생값이다.** lot에는 근거가 붙어 있다(언제 얼마 충전, 어떤 거래로 얼마 사용, 언제 만료). `balance`는 왜 그 숫자인지 설명할 수 있는 게 없다. 회계에서 잔액과 원장이 다르면 원장을 믿는 것과 같다.

### 4-11. 자동 보정 — **이번 범위에 넣지 마라**

| 상황 | 의미 | 대응 |
|---|---|---|
| `balance > SUM(lot)` | 고객이 못 받을 돈을 갖고 있음 | 깎아야 하지만 **함부로 깎으면 고객 컴플레인.** 원인 규명 먼저 |
| `balance < SUM(lot)` | 고객이 손해 보는 중 | 올려주는 건 상대적으로 안전 |

**기본은 탐지 + 기록까지.** `ReconcileReport`에 방향별 합계(`balanceOverLotSum`, `balanceUnderLotSum`)를 나눠 담는 이유가 이것이다. **자동 보정 코드를 작성하지 마라.** 존량 보정은 사람이 원인별로 판단해서 한다.

### 4-12. 구현 요점

- 페이지 단위(`wallet.reconcile.page-size`)로 `wallet_store_balances`를 훑으며 lot 합계와 대조한다. **락을 잡지 않는다** — 대사 때문에 결제가 막히면 안 된다.
- 락을 안 잡으므로 **진행 중인 결제 때문에 위양성(false positive)이 나올 수 있다.** 대응: 불일치가 나온 조합만 **짧은 지연 후 1회 재조회**해서 그래도 어긋나면 보고한다. 이 완화책의 한계(재조회 사이에도 결제가 들어올 수 있음)를 그대로 문서에 적어라.
- balance 행이 없는데 ACTIVE lot이 있는 조합도 잡아야 한다.
- `samples`는 상위 100건. **전체를 로그에 쏟지 마라.**
- 마지막에 `ledgerMetrics.reconcileResult(mismatchCount, finishedAt)` + `log.info("[RECONCILE] ...")`.

### 4-13. 대사 스케줄러

```java
@Scheduled(cron = "${wallet.reconcile.cron}", zone = "Asia/Seoul")
@SchedulerLock(name = "walletReconcile", lockAtMostFor = "PT1H", lockAtLeastFor = "PT10S")
```

만료 배치(03:10)가 끝난 뒤인 03:40이다. **순서가 중요하다** — 만료 정산 전에 대사를 돌리면 만료분이 전부 불일치로 잡힌다.

---

## 5. 완료 조건 = 통과해야 할 테스트 목록

**무인 모드: 테스트를 작성만 하고 실행하지 않는다.** 이번 완료 조건은 "아래 테스트가 전부 **코드로 존재하고, 각각이 실제로 무언가를 단언한다**"까지다. 실행은 `복귀체크리스트.md`로 넘긴다.

목록을 워크로그에 먼저 적고 바로 진행하라. **사람 승인을 기다리지 마라.**

테스트를 쓸 때 지킬 것:
- **껍데기 테스트를 만들지 마라.** `assertTrue(true)`, 단언 없는 테스트, 예외만 안 나면 통과하는 테스트 금지. verification-agent가 이걸 색출한다.
- Testcontainers를 쓰는 테스트는 **실행해볼 수 없다.** 그래도 작성은 하되, 클래스 상단 주석에 `// 무인 모드에서 미실행 — 복귀 후 최초 실행 필요` 를 남겨 사람이 어디를 먼저 볼지 알게 하라.
- `LocalDateTime.now()`를 테스트에서 직접 부르지 마라. `now`를 파라미터로 주입하는 설계(§4-1)를 지켜야 만료 시나리오를 테스트할 수 있다.

### 세트 #18

| # | 시나리오 | 기대 |
|---|---|---|
| E-1 | lot 1건을 만료 상태로 주입(`expired_at`을 과거로) → `sweepOnce` | `amount_remaining=0`, `expired_amount`=이전 잔량, `expired_settled_at` 세팅, `balance` 정확히 그만큼 감소 |
| E-2 | E-1 직후 **재실행** | 아무 변화 없음. **balance 이중 차감 없음** (멱등 마커) |
| E-3 | 만료 lot 2건 + 미만료 lot 1건 혼재 | 만료 2건만 정산, 미만료 무손상 |
| E-4 | `balance < 만료액` 인 지갑(사전에 어긋뜨림) | 0으로 클램프, 예외 없음, `[LEDGER_MISMATCH] cause=expiry_clamp` 1회, 다음 지갑으로 진행 |
| E-5 | 후보가 `max-groups-per-run` 초과 | `remainingBacklog > 0`, `[LOT_EXPIRY_BACKLOG]` 로그, Gauge 반영. **조용한 절단 금지** |
| E-6 | GROUP 지갑의 TRANSFER_IN lot 만료 | 정상 정산. **`transactions` 행이 생기지 않음** (C-3 기각 근거의 회귀 고정) |
| E-7 | balance 행이 없는데 만료 lot만 있는 조합 | 예외 없이 건너뜀 + 기록 |
| R-4 | `restoreLotsByOriginalTx`: move 합계 ≠ 상한 초과 | `FUNDS_INVARIANT_VIOLATION` |
| R-6 | `restoreLotsByOriginalTx`: 복원 후 `remaining <= total` | 항상 성립 |
| I-1 | 충전 → 결제 → 취소 → 공유 → 회수 → 만료 전 구간 | 매 단계 `SUM(lot ACTIVE) == balance` |
| I-2 | 같은 (wallet, store)에 결제와 만료 배치 **동시 실행** | **데드락 0.** 배치는 SKIP LOCKED로 건너뛰고 다음 주기에 정산. 최종 불변식 성립 |
| I-4 | ShedLock 하에 배치 2인스턴스 동시 기동 | 한쪽만 실행 |
| G-1 | 만료 lot이 섞인 모임 해산 정산(`settleShareToIndividual`) | 만료분은 개인에게 반환되지 않음 (만료 시 `amount_remaining=0`이 되므로 자동 해결. **회귀로 고정**) |
| G-2 | 만료 lot이 있는 지갑의 `existsActiveLotByWalletId` | false (해산 차단 안 됨) |

### 세트 #24

| # | 시나리오 | 기대 |
|---|---|---|
| C-1 | 정상 데이터 | `mismatchCount = 0` |
| C-2 | `balance`를 직접 +1000 (운영자 SQL 시뮬레이션) | 1건 검출, `balanceOverLotSum = 1000` |
| C-3 | `balance`를 직접 -1000 | 1건 검출, `balanceUnderLotSum = 1000` |
| C-4 | balance 행 없이 ACTIVE lot만 존재 | 검출됨 |
| C-5 | ACTIVE lot 없이 balance만 존재(>0) | 검출됨 |
| C-6 | `runOnce()`를 스케줄 없이 직접 호출 | 정상 동작 (부하테스트 판정 도구 요건) |
| C-7 | 만료 배치 전/후 대사 | 배치 전엔 불일치, 배치 후엔 0 |
| C-8 | 대사 중 동시 결제 | 대사가 결제를 블로킹하지 않음. 위양성은 재조회로 완화됨 |

### 실행할 수 없는 것 — `복귀체크리스트.md` 로

- [ ] `(cd monolith && ./gradlew clean build test)` — 컴파일 + 위 전부
- [ ] `EXPLAIN` 2종 (만료 배치 후보 조회 / 대사 쿼리 서브쿼리 vs JOIN)
- [ ] I-2 데드락 확인 — `SHOW ENGINE INNODB STATUS` 의 `LATEST DETECTED DEADLOCK`
- [ ] I-4 ShedLock 2인스턴스 동시 기동
- [ ] `FOR UPDATE SKIP LOCKED` 가 실서버 MySQL 버전에서 동작하는지

**verification-agent가 "테스트가 통과만 하고 아무것도 검증하지 않는 경우"를 정적으로 색출한다.** 그러니 각 테스트가 **무엇을 단언하는지** 워크로그 표의 "테스트 파일/메서드" 칸 옆에 한 줄로 적어라.

---

## 6. 보고 형식

워크로그 파일: `docs/v2/worklog/18_wallet.md`, `docs/v2/worklog/24_wallet_reconcile.md`

```markdown
## 세트 #18 — 원장 서비스 + 만료 배치

### 완료 조건 = 테스트 목록 (착수 전 작성)
| ID | 시나리오 | 기대 | 테스트 파일/메서드 | 무엇을 단언하는가 |

### 변경 파일
| 파일 | +/- | 무엇을 왜 |
| domain/wallet/model/WalletStoreLot.java | +2 필드 +1 메서드 | 만료 정산 멱등 마커 |
| domain/wallet/service/WalletLedgerService.java | [신규] | PaymentRefundService에서 공용화 |
| ... | | |

### 계약 준수
- C-2 락 순서 balance → lot: LotExpiryService.java:NN 에서 확인
- C-4 시그니처: 계약 그대로. 변경 0건
- C-5 메트릭: LedgerMetrics 상수 사용, 하드코딩 0건
- LotStatus / TransactionType enum 변경: 없음
- 다른 도메인 파일 수정: 없음

### 컴파일 안전 자가점검
- WalletStoreBalance / Transaction / WalletLotMove 시그니처 실제 확인: (파일:줄)
- LedgerMetrics 상수명이 platform-agent 산출물과 일치: (파일:줄)
- WalletLedgerProperties getter 이름 확인: (파일:줄)
- import 누락 점검: 완료
- 컴파일 검증: **불가(무인 모드)**

### 인덱스·쿼리 설계 근거 (EXPLAIN 대신)
- 만료 배치 후보 조회:
- 대사 쿼리 (서브쿼리 vs JOIN 선택 근거):

### 복귀체크리스트에 추가한 항목
- [ ] ...

### 가정 / 확인하지 못한 것
- MySQL 8.0+ (SKIP LOCKED) 전제. 실서버 버전 미확인
- ...
```

---

## 7. 하지 말 것

1. **C-4 시그니처를 바꾸지 마라.** 3명이 이걸 전제로 코드를 쓴다. 바꿔야 하면 오케스트레이션AI에게 제안하고 승인을 받아라.
2. **`LotStatus`에 `EXPIRED`, `TransactionType`에 `EXPIRE`를 추가하지 마라.** §3에 기각 근거가 있다.
3. **`domain/internal/**`, `domain/payment/**`을 건드리지 마라.** `capture`의 `lotLeft` 처리, `processRefund` 수정은 internal-agent 일이다.
4. **`ErrorCode`를 추가하지 마라.**
5. **자동 보정 코드를 쓰지 마라.** 대사는 탐지·기록까지다.
6. **불변식에서 시간 술어를 되살리지 마라.** `SUM(...WHERE ACTIVE AND expired_at > now)`로 돌아가면 이 설계의 핵심 이득이 사라진다.
7. **대사에서 락을 잡지 마라.** 대사가 결제를 막으면 안 된다. 위양성은 재조회로 완화하고 한계를 문서에 적는다.
8. **Slack 알림을 만들지 마라.**
9. **"성능이 개선되었습니다"를 측정 없이 쓰지 마라.**
10. **`./gradlew`, `docker`, DB 접속, `git` 쓰기를 실행하지 마라.** §0을 보라.
11. **테스트를 "통과했다"고 쓰지 마라.** 돌려볼 수 없다.
