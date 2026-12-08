---
title: "설계안 — 작업 1: LOT 만료 처리 신설 + 이중 장부 정합성"
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# 설계안 — 작업 1: LOT 만료 처리 신설 + 이중 장부 정합성

> 상태: **§10 Q1~Q7 전부 권고안대로 승인 완료** (2026-08-21).
> 승인 후 변경된 것 하나: **Slack 알림 이식(§4-3)은 폐기**되었다 — 복잡도만 늘린다는 판단.
> 관측은 **구조화 로그 + Prometheus 카운터**가 전부다. 아래 본문에 반영되어 있다.
> 실행 프롬프트 세트는 `docs/v2/prompts/` 에 있다.
> 대상: monolith (`domain/wallet`, `domain/internal`, `domain/payment/refund`, `domain/charge`)
> 작성 근거: 아래 §1 전수 조사는 전부 실제 코드를 읽어서 확인한 것이다. 추정은 "추정"이라고 명시했다.

---

## 0. 요약 — 세 줄

1. 전수 조사 결과 **balance write 지점은 9개**이고, 그중 **불변식을 깨는 경로는 4개**다. 프롬프트가 지목한 2개(만료 부재, `lotLeft != 0`)에 더해 **`InternalWalletService.restore()`와 `processRefund()`가 lot 복원 없이 balance만 올린다** — 후자는 qr의 복구 스케줄러가 실제로 호출하는 살아있는 경로다.
2. 만료 처리는 **`LotStatus.EXPIRED` 추가가 아니라 컬럼 2개 추가(`expired_settled_at`, `expired_amount`) + `amount_remaining=0`** 방식으로 한다. 이유는 DDL CHECK 제약과 `transactions.customer_id NOT NULL`(그룹 지갑엔 customer가 없다) 때문이다. §3에 근거를 적었다.
3. `lotLeft != 0`은 **지금 당장 롤백하지 않는다.** 발생원 4개를 먼저 막고, 대사로 잔존 불일치 0을 실측한 뒤, 플래그로 엄격 모드를 켠다. 롤백을 먼저 켜면 이미 어긋난 고객 전원의 결제가 차단되는 장애가 된다.

---

## 1. 전수 조사 — balance / lot write 경로 (요구사항 3번)

### 1-1. 조사 방법

`monolith/src/main/java` 전체에서 다음을 grep 하여 호출 지점을 전부 열거하고, 각 지점의 메서드를 읽어 트랜잭션 경계와 짝 갱신 여부를 확인했다.

- balance write: `addBalance` / `subtractBalance` / `decrementIfEnough`
- lot write: `usePoints` / `sharePoints` / `decrementLotIfEnough` / `setAmountRemaining` / `markAsCanceled` / `WalletStoreLot.builder()`

### 1-2. 결과 표

| # | 경로 | 진입점 | balance 변경 | lot 변경 | 같은 트랜잭션 | 짝이 맞는가 |
|---|---|---|---|---|---|---|
| 1 | 충전 적립 | `PrepaymentConfirmService:215,234` | `+totalPoints` | CHARGE lot 신규 생성 `+totalPoints` | ○ | ✅ **맞음** |
| 2 | 충전 취소(Saga Phase A) | `CancelReclaimService:63,81-84` | `-lot.amountTotal` | `remaining=0` + `CANCELED` | ○ | ✅ **맞음** (전액 미사용일 때만 허용하도록 사전 검증) |
| 3 | 결제 차감 (capture) | `InternalWalletService:213,265` | `-amount` | FIFO `decrementLotIfEnough` | ○ | ⚠️ **best-effort** — `lotLeft != 0`이면 로그만 찍고 커밋 |
| 4 | 결제 취소 (CANCEL_USE) | `PaymentRefundService:199,217` | `+original.amount` | `lot_move`(delta<0) 역추적 복원 + 복원 move 기록 | ○ | ✅ **맞음** — `sumRestore != amount`면 `FUNDS_INVARIANT_VIOLATION` 예외. **현재 코드 중 가장 엄격한 구현이고, 나머지가 따라야 할 기준선** |
| 5 | 잔액 복원 (restore) | `InternalWalletService:292-330` | `+amount` | **없음** | – | ❌ **깨짐** |
| 6 | 환불 (refund) | `InternalWalletService:440-470` | `+amount` | **없음** | – | ❌ **깨짐** |
| 7 | 포인트 공유 (개인→모임) | `WalletService:250,276,281-282` | 개인 `-`, 모임 `+` | 개인 lot 차감 + 모임 TRANSFER_IN lot 가산 | ○ | ✅ **맞음** — `shareLeft != 0`이면 `INCONSISTENT_STATE` 예외 |
| 8 | 포인트 회수 (모임→개인) | `WalletService:429,456,461-462` | 모임 `-`, 개인 `+` | 대칭 | ○ | ✅ **맞음** — `left != 0`이면 예외 |
| 9 | 모임 해산 정산 | `WalletService:616,640,669-670` | 모임 `-`, 개인 `+` | 대칭 | ○ | ⚠️ **조건부** — §1-4 참조 |
| 10 | 정산 스케줄러 | `SettlementScheduler` | **없음** | **없음** | – | ➖ **무관** |
| 11 | LOT 만료 | **존재하지 않음** | – | – | – | ❌ **부재** |

### 1-3. 프롬프트의 표와 다른 점 (정정)

프롬프트는 write 주체를 7개로 잡았지만 실제 코드는 다르다. 정직하게 적는다.

- **정산(`SettlementScheduler`)은 balance/lot을 건드리지 않는다.** 두 스케줄러(`lockPreviousWeekTasks`, `processLockedSettlements`)는 `SettlementTask`의 상태만 PENDING→LOCKED→COMPLETED로 바꾼다. balance/lot 리포지토리를 주입조차 하지 않는다. → **write 주체에서 제외.**
  - **덤으로 발견한 것**: `SettlementScheduler`는 클래스 위 `@Service`가 **주석 처리**되어 있다(`SettlementScheduler.java:23`, 클래스 주석에 "간소화: 정산 시스템 비활성화"). 즉 빈으로 등록되지 않아 **두 스케줄러 모두 실제로는 돌지 않는다.** 살아있는 `@Scheduled`는 `PaymentReservationScheduler`의 2개뿐이다. 작업 1의 범위 밖이지만 의도된 상태인지 확인이 필요하다 — 별도 이슈로 올린다.
- **충전 보너스(`ChargeBonusService`)는 독립 write 주체가 아니다.** 보너스는 `PrepaymentConfirmService` 안에서 `totalPoints = paymentAmount + bonusAmount`로 합산되어 **같은 lot 한 개**에 들어간다. → 경로 1에 흡수.
- **대신 프롬프트가 몰랐던 경로가 3개 있다**: 결제 취소(`PaymentRefundService`, 경로 4), 잔액 복원(`restore`, 경로 5), 환불(`processRefund`, 경로 6). 이 중 5·6이 새로 발견된 결함이다.

### 1-4. 새로 발견한 결함 2개 (프롬프트에 없던 것)

#### (A) `InternalWalletService.restore()` — balance만 올린다

```java
// InternalWalletService.java:292
@Transactional
public void restore(Long walletId, Long storeId, Long amount) {
  ...
  balance.addBalance(amount);   // ← 이게 전부. lot 복원 없음
  log.info("잔액 복원 완료: ...");
}
```

시그니처에 `transactionId`가 없어서 **구조적으로 lot 복원이 불가능하다** — 어느 lot에서 얼마를 뺐는지 알 방법이 없다.

호출 추적 결과: `POST /internal/wallets/{walletId}/stores/{storeId}/restore` → `InternalWalletController:72` → 이 메서드. qr 쪽은 `FundsService.restore()` → `WalletClient.restore()`까지 있지만 **`FundsService.restore()`를 호출하는 코드가 qr 어디에도 없다.** 즉 현재는 죽은 경로다. 다만 엔드포인트는 열려 있고 `X-Internal-Auth`만 있으면 누구나 balance를 부풀릴 수 있다.

#### (B) `InternalWalletService.processRefund()` — balance만 올린다. **그리고 이건 살아있다**

```java
// InternalWalletService.java:460
balance.addBalance(amount);
// 환불 Transaction(REFUND) 생성 — lot_move 조회도, lot 복원도 없음
```

호출 경로: qr `PaymentRecoveryService.performExternalRecovery()` → `walletClient.refundForRecovery()` → `POST /internal/wallets/{walletId}/refund`. **UNCERTAIN 결제 복구가 일어날 때마다 balance는 올라가고 lot은 안 올라간다.** 복구는 10초마다 도는 스케줄러다.

같은 파일의 경로 4(`PaymentRefundService`)는 이걸 정확히 올바르게 하고 있다. 두 구현이 같은 저장소 안에서 갈린 것이다.

부수 확인 사항 (별건, 확인 필요): `processRefund`가 만드는 `Transaction`에 `customer`가 세팅되지 않는데, `keeping.sql`의 `transactions.customer_id`는 `NOT NULL`이다. 스냅샷 DDL과 실제 prod 스키마가 다를 수 있으므로 **단정하지 않는다.** 구현 착수 시 실 스키마를 확인해야 한다. (참고: 같은 DDL의 `transaction_type` ENUM에는 `REFUND`가 아예 없다 — `keeping.sql`은 이미 코드보다 뒤처져 있다.)

#### (C) 경로 9(모임 해산 정산)의 조건부 문제

`findActiveByWalletIdAndContributorCustomerId` 쿼리에는 **만료 조건이 없다.** 그래서 만료된 lot의 잔량까지 개인 지갑으로 옮기고, 그만큼 balance도 옮긴다. 만료 처리가 도입되면 만료 lot의 `amount_remaining`이 0이 되므로 이 문제는 **자동으로 사라진다.** 별도 수정 불필요 — 단, 회귀 테스트로 고정한다.

### 1-5. 불일치의 방향과 손해의 주체

| 경로 | 불일치 방향 | 누가 손해 |
|---|---|---|
| 만료 미처리 (11) | `balance > SUM(lot)` | 매장 (존재하지 않는 돈으로 결제됨) |
| restore (5) / refund (6) | `balance > SUM(lot)` | 매장 |
| capture `lotLeft != 0` (3) | 기존 갭을 **소비**한다 | 매장 |

세 개가 같은 방향이라는 게 중요하다. **`lotLeft != 0`은 원인이 아니라 증상이다** — 만료·restore·refund가 만들어 놓은 유령 잔액이 결제 시점에 현금화되는 지점일 뿐이다. 그래서 `capture`에 예외를 던지는 것은 원인 치료가 아니고, 원인을 막기 전에 던지면 피해자(고객)만 바뀐다.

---

## 2. 목표 불변식 (재정의)

현행 프롬프트의 불변식은 시계에 의존한다:

```
SUM(lot.amount_remaining WHERE 미만료 AND ACTIVE) == balance     -- 시계 의존
```

만료 시 `amount_remaining`을 0으로 정산하면 시간 술어가 사라진다:

```
SUM(lot.amount_remaining WHERE lot_status='ACTIVE') == balance    -- 시계 무관 ★ 목표
```

**이게 이 설계의 핵심 이득이다.** 대사 배치(작업 2)가 "지금 몇 시인가"에 따라 답이 달라지지 않게 되고, 배치 지연과 대사가 경합하지 않는다.

---

## 3. 설계 — 만료 처리

### 3-1. 표현 방식 결정: `LotStatus.EXPIRED` 를 **추가하지 않는다**

세 가지 안을 검토했다.

| 안 | 내용 | 판정 |
|---|---|---|
| E1 | `LotStatus`에 `EXPIRED` 추가 | ❌ |
| E2 | `Transaction(type=EXPIRE)` + `WalletLotMove(delta=-remaining)` 로 원장에 기록 | ❌ |
| E3 | lot에 `expired_settled_at` + `expired_amount` 컬럼 추가, `amount_remaining=0`, `lot_status`는 ACTIVE 유지 | ✅ **채택** |

**E1을 버린 이유** — `keeping.sql:370-376`의 CHECK 제약:

```sql
CHECK (
  (`lot_status`='ACTIVE'   AND `canceled_at` IS NULL AND `cancel_tx_id` IS NULL) OR
  (`lot_status`='CANCELED' AND `canceled_at` IS NOT NULL
                            AND `cancel_tx_id` IS NOT NULL
                            AND `amount_remaining`=0)
)
```

`EXPIRED`를 넣으려면 ENUM 변경 + 이 CHECK 재작성 + 기존 쿼리 8곳의 `lot_status='ACTIVE'` 조건 재검토가 따라온다. prod는 `ddl-auto=validate`라 마이그레이션 실수 = 기동 실패다. **얻는 것(상태 이름 하나)에 비해 건드리는 면적이 너무 넓다.**

**E2를 버린 이유 — 이게 결정타다.** 원장 관점에서는 "만료도 하나의 거래"이므로 E2가 정석이다. 그런데 `WalletLotMove.transaction`은 `nullable=false`이고, `transactions.customer_id`도 `NOT NULL` + FK다. 그리고 **`Wallet.customer`는 GROUP 지갑일 때 null이다** (`Wallet`은 customer 1:1 또는 group 1:1). 즉 **모임 지갑의 lot이 만료될 때 채울 수 있는 `customer_id`가 존재하지 않는다.** 기여자(`contributor_wallet`)의 customer를 넣는 것은 "그 사람이 만료 거래를 했다"는 거짓 기록이 된다.

→ 만료는 사람이 일으킨 거래가 아니라 시간이 일으킨 소멸이므로, `transactions`에 넣지 않는 게 오히려 의미상 정확하다. **근거는 lot 자신에 남긴다.**

**E3 스키마 변경 (둘 다 nullable — 가산적 마이그레이션)**

```sql
ALTER TABLE wallet_store_lot
  ADD COLUMN expired_settled_at DATETIME(3)      NULL COMMENT '만료분을 balance에서 차감한 시각',
  ADD COLUMN expired_amount     BIGINT UNSIGNED  NULL COMMENT '만료 시점 잔량(소멸액)',
  ADD KEY idx_lot_expiry_sweep (expired_settled_at, expired_at, lot_id);
```

- `expired_settled_at IS NOT NULL` = "이 lot의 만료분은 이미 balance에서 뺐다" → **멱등 마커**. 배치가 두 번 돌아도 이중 차감되지 않는다.
- `expired_amount` = 소멸액. "얼마가 언제 사라졌는가"에 답한다. `amount_total - (사용액) - expired_amount` 로 이력이 계속 설명된다.
- 인덱스: 현재 `wallet_store_lot`에는 **`expired_at` 인덱스가 없다**(`idx_lot_wallet_store`, `idx_lot_origin_tx` 둘뿐). 배치가 풀스캔하지 않도록 신설한다. `expired_settled_at`을 선두에 두면 NULL(미정산)만 좁게 훑는다.

### 3-2. 갭 문제 — **lazy + batch 이중화** (요구사항의 핵심)

만료는 시간이 트리거라 "사건"이 없다. 배치 주기와 실제 만료 시각 사이에 반드시 갭이 생기고, **그 갭 동안 balance가 부풀어 있다.** 조회 쿼리는 이미 `expired_at > now`로 거르므로 lot 쪽은 안전하다. 문제는 balance뿐이다.

그래서 **결제 임계 경로에서 lazy 정산을 한 번 더 한다.**

```
capture():
  1. balance 비관락 획득                     ← 기존
  2. ★ settleExpiredLots(walletId, storeId)  ← 신설. 같은 트랜잭션, 이미 잡은 락 안
  3. balance < amount 검사                   ← 정정된 balance로 판정
  4. 차감 / 거래 생성 / FIFO lot 차감         ← 기존
```

- **갭이 0이 된다.** 부푼 balance로 결제되는 일이 원천적으로 없어진다.
- 비용: `(wallet_id, store_id)` 범위의 인덱스 SELECT 1회. 해당 조합의 lot 수는 "한 사람이 한 매장에 충전한 횟수"라 실질적으로 한 자릿수다. UPDATE는 만료가 실제로 있을 때만 발생 — 1년에 한 번 수준.
- **정직한 트레이드오프**: 작업 3·4는 결제 임계 경로를 가볍게 만드는 게 목표인데, 이건 반대로 한 스텝을 더한다. 인덱스 SELECT 1회 (같은 트랜잭션·같은 락 구간 안)라 실측 영향은 미미할 것으로 **예상**하지만, 이건 예상이므로 **작업 1 구현 후 k6 재측정 항목에 넣어 숫자로 확인한다.**
- **사용자 눈에 보이는 변화**: 포인트가 만료된 고객이 지금은 "결제됨"인데 앞으로 "잔액 부족"이 된다. 이건 버그 수정이지만 CS 문의가 생길 수 있는 변화다. 배포 전 프론트/운영과 공유 필요.
- **실패 시 정책**: lazy 정산이 예상 밖의 이유로 실패하면 **결제를 막지 않는다.** 예외를 삼키고 알림 + 메트릭을 올린 뒤, 정정되지 않은 balance로 진행한다. 배치가 나중에 처리한다. ("결제 차단은 장애"라는 이 문서 전체의 원칙과 일관.)
- **스위치**: `wallet.expiry.lazy-enabled` (기본 true). 측정 결과 부담이 확인되면 끄고 배치 주기를 시간당으로 올리는 것으로 대체 가능.

**lazy를 안 하는 대안(가벼운 안)**: 배치를 매시 05분으로 올리고 갭 ≤ 1시간을 수용. 임계 경로를 전혀 안 건드린다는 게 장점. 다만 "1년에 한 번 있는 만료 직후 1시간 안에 결제한 고객"은 여전히 유령 잔액을 쓴다. 확률은 낮지만 고객 수가 늘면 선형으로 늘고, 발생하면 매장 손해다. → **lazy 채택을 권고하되, 승인권자가 임계 경로 보호를 우선한다면 이 안으로 후퇴 가능.**

### 3-3. 배치 설계

```java
@Scheduled(cron = "0 10 3 * * *", zone = "Asia/Seoul")
@SchedulerLock(name = "lotExpirySweep", lockAtMostFor = "PT30M", lockAtLeastFor = "PT10S")
public void sweepExpiredLots()
```

| 항목 | 결정 | 근거 |
|---|---|---|
| **주기** | 매일 03:10 KST | lazy가 갭을 이미 0으로 만들므로 배치는 "아무도 안 쓰는 지갑" 담당. 만료는 1년 단위 사건이라 일 1회로 충분. 기존 `deleteOldReservations`(03:00)와 10분 띄워 겹치지 않게 |
| **대상 조회** | `WHERE expired_settled_at IS NULL AND expired_at <= :now AND amount_remaining > 0 ORDER BY lot_id LIMIT :size` | 신설 인덱스 사용. `lot_id` 커서로 반복 |
| **`FOR UPDATE SKIP LOCKED`** | **후보 스캔에는 쓰지 않는다. 실제 처리 단계에서만 쓴다** | §3-4의 락 순서 문제 때문. 상세는 아래 |
| **배치 크기** | 지갑·매장 묶음 500건 / 1회 주기당 최대 200묶음 | 상한을 넘으면 남은 건 다음 주기. **상한에 걸려 남긴 건수를 `log.warn` + 메트릭으로 반드시 남긴다** (조용한 절단 금지) |
| **ShedLock** | **추가한다** | monolith에는 현재 ShedLock이 **없다** — qr-service에만 있다(`qr/config/ShedLockConfig.java`). `shedlock-spring:5.16.0` + `shedlock-provider-redis-spring:5.16.0`을 monolith에 추가하고 `keeping-redis`를 락 저장소로 쓴다. monolith가 현재 EC2 1대 단일 인스턴스라 **당장은 없어도 사고가 안 난다**는 점은 인정한다. 그래도 넣는 이유는 (a) 롤링 배포 중 구/신 인스턴스가 잠깐 공존할 수 있고, (b) 작업 2의 대사 배치가 같은 인프라를 그대로 쓰며, (c) qr에 이미 있는 패턴과 일관성이 생기기 때문 |

### 3-4. 락 순서 — 데드락 회피 (가장 신경 쓴 부분)

확인 결과 **balance → lot 순서는 이 저장소 전체의 암묵적 규약**이다. `PaymentRefundService`는 `findByWalletAndStoreForUpdate`(balance) → `findAllByTransactionIdWithLotLock`(lot) 순서고, `WalletService`의 공유·회수도 balance 락 → `lockAllByWalletIdAndStoreIdOrderByAcquiredAt` 순서다. `capture`는 조금 다르다 — balance는 `SELECT ... FOR UPDATE`로 명시적으로 잡지만, lot 쪽은 락 없는 `findSpendableLots` 조회 + 조건부 `UPDATE`(`decrementLotIfEnough`)라 **명시적 락이 아니라 UPDATE가 가져가는 행 락**이다. 획득 순서는 여전히 balance → lot이므로 아래 결론은 유효하다.

배치가 lot을 먼저 잠그고 balance를 잡으면 **정확히 역순이 되어 데드락이 난다.**

그래서 배치는 2단으로 나눈다.

```
1단계 (락 없음, 읽기 전용 트랜잭션):
    미정산 만료 lot을 스캔해 (wallet_id, store_id) 후보 목록만 뽑는다. DISTINCT.

2단계 (묶음마다 독립 트랜잭션):
    for each (walletId, storeId):
        balanceRepository.lockByWalletIdAndStoreId(...)          ← 결제와 같은 순서, 같은 3초 타임아웃
        미정산 만료 lot 조회 FOR UPDATE SKIP LOCKED               ← 결제가 쥔 lot은 건너뛴다
        각 lot: expired_amount = amount_remaining
                amount_remaining = 0
                expired_settled_at = now
        balance -= Σ expired_amount
        commit
```

- **1단계에서 락을 안 잡는 이유**: 스캔 결과가 조금 낡아도 무해하다. 다음 주기에 다시 잡힌다.
- **묶음 단위 커밋**: 한 지갑의 실패가 다른 지갑을 막지 않는다. 락 타임아웃(3초, 결제 진행 중)은 예외가 아니라 **skip + 다음 주기 재시도**로 처리한다.
- **`SKIP LOCKED`를 2단계에서만 쓰는 이유**: balance 락을 이미 잡은 뒤이므로 여기서 lot을 기다리면 결제와 교착할 수 있다. 건너뛰고 다음 주기에 처리하는 게 안전하고, 만료는 초 단위 정확도가 필요 없다.

### 3-5. balance가 만료액보다 적을 때

이미 `balance < SUM(lot)`인 지갑에서는 `balance - expiredAmount < 0`이 될 수 있다. `wallet_store_balances.balance`는 `BIGINT UNSIGNED`라 DB가 막는다.

**정책: 0으로 클램프하고, 클램프한 차액을 불일치로 기록한다. 롤백하지 않는다.**

```
long deduct = Math.min(balance.getBalance(), expiredSum);
if (deduct < expiredSum) {
    // 이미 balance < SUM(lot) 상태였다는 뜻 — 대사 대상으로 승격
    log.warn("[LEDGER_MISMATCH] cause=expiry_clamp walletId={} storeId={} expected={} deducted={}", ...);
    ledgerMetrics.mismatch(LedgerMetrics.CAUSE_EXPIRY_CLAMP);
}
```

롤백하면 이 지갑은 **영원히** 만료 정산이 안 되고 배치가 매일 같은 행에서 실패한다. 진행하고 알리는 게 맞다.

---

## 4. 설계 — `lotLeft != 0` 처리 방침 (요구사항)

### 4-1. 결정: **3단계 전환. 지금은 커밋 + 알림, 나중에 플래그로 엄격 모드**

| 단계 | 내용 | 전제 |
|---|---|---|
| **1단계 (이번 PR)** | 현행 유지(커밋) + `log.warn` → **구조화 로그 `[LEDGER_MISMATCH]` + Prometheus 카운터**로 승격. 동시에 §3(만료)·§5(restore/refund) 로 **발생원을 없앤다** | 즉시 |
| **2단계** | 대사 배치(작업 2)로 전 지갑 불일치 **실측 0** 확인 + 존량 데이터 보정 | 작업 2 완료 후 |
| **3단계** | `wallet.capture.strict-lot=true` → `lotLeft != 0`이면 `FUNDS_INVARIANT_VIOLATION` 롤백 | 2단계에서 0 확인 후 |

플래그는 1단계에서 **미리 만들어 둔다**(기본 false). 그래야 3단계 전환이 배포 한 줄이 되고, 사고 시 되돌리기도 한 줄이다.

### 4-2. 선택하지 않은 안과 그 부작용 (요구사항: 명시할 것)

**(a) 지금 즉시 롤백**

- 부작용: `lotLeft != 0`은 "이미 어긋나 있다"는 신호다. 지금 켜면 **어긋난 데이터를 가진 고객 전원의 결제가 즉시 전면 차단**된다. 앱에는 5만원이 보이는데 결제만 안 되는 상태 — 매장 앞에서 발생한다. 이건 정합성 보호가 아니라 장애다.
- 부수 문제: qr이 이 실패를 무엇으로 표시할지도 정해야 한다. `FundsResponse.insufficient()`로 내리면 "잔액 부족"이라는 **거짓말**이 되고, 새 에러 코드로 내리면 프론트 문구 작업이 붙는다.
- 판정: **2단계 이후에만 가능.** 순서를 뒤집으면 안 된다.

**(b) 부분 처리 — lot에 있는 만큼만 차감하고 결제 금액을 줄인다**

- 부작용: 주문서 금액과 실제 결제 금액이 달라진다. 매장은 15,000원을 받아야 하는데 12,000원만 들어오고, 고객 영수증도 어긋난다. QR 결제 UX 전체가 무너진다.
- 판정: **채택 불가.** 검토했다는 기록만 남긴다.

**(c) 커밋하되 자동 보정 — 부족분만큼 balance를 즉시 깎는다**

- 이 안은 매력적으로 보이지만, `balance > SUM(lot)`을 **원인 규명 없이** 깎는 것이라 작업 2의 "고객에게 불리한 방향 자동 보정 금지" 원칙과 정면으로 충돌한다. 게다가 결제 트랜잭션 안에서 조용히 잔액이 줄어드는 건 고객에게 설명 불가능하다.
- 판정: **채택 안 함.** 보정은 대사 배치의 일이고, 사람이 승인한다.

### 4-3. 관측 승격 — 로그 + 메트릭. **Slack은 만들지 않는다**

원래 이 자리에 `SlackAlertService` 이식 안이 있었다. **폐기했다.**

- 프롬프트는 "이미 `SlackAlertService`가 있으니 활용"이라고 했지만, 확인 결과 **그건 qr-service에만 있다**(`qr/common/alert/SlackAlertService.java`). monolith에는 없다 — 즉 "활용"이 아니라 "이식"이었다.
- 인터페이스 + 구현 + Noop + `RestTemplate` 빈 + webhook URL 설정이 따라온다. **얻는 것(즉시 푸시)에 비해 복잡도가 크다**는 판단으로 하지 않는다.

**대신 이걸로 한다. 새 의존성이 0이다** — Micrometer·Prometheus·Grafana가 이미 붙어 있다.

**(1) 구조화 로그** — grep 가능해야 한다. 개인정보 금지, ID만.

```
log.warn ("[LEDGER_MISMATCH] cause={} walletId={} storeId={} balance={} lotSum={} diff={}", ...)
log.info ("[LOT_EXPIRY] walletId={} storeId={} lots={} amount={} deducted={}", ...)
log.warn ("[LOT_EXPIRY_BACKLOG] remaining={} limit={}", ...)
log.info ("[RECONCILE] scanned={} mismatch={} over={} under={} elapsedMs={}", ...)
```

`[LEDGER_MISMATCH]`는 **반드시 WARN 이상**이다. `application-loadtest.yml`의 로그 레벨이 WARN이라, 이래야 인프라 담당이 부하테스트 직후 `grep '\[LEDGER_MISMATCH\]'` 한 줄로 판정할 수 있다.

**(2) Prometheus 메트릭 7개** — `global/metrics/LedgerMetrics` 상수 클래스로 제공한다. 도메인 코드가 메트릭 이름을 문자열로 하드코딩하지 않게 하려는 것이다.

| 이름 | 타입 | 태그 |
|---|---|---|
| `wallet_ledger_mismatch_total` | Counter | `cause` = `lot_shortfall` \| `expiry_clamp` \| `reconcile` |
| `wallet_lot_expired_total` | Counter | – |
| `wallet_lot_expired_amount_total` | Counter | – |
| `wallet_lot_expiry_backlog` | Gauge | – |
| `wallet_lot_expiry_skipped_locked_total` | Counter | – |
| `wallet_reconcile_mismatch_pairs` | Gauge | – |
| `wallet_reconcile_last_run_epoch_seconds` | Gauge | – |

**정직하게 인정할 것**: 로그+메트릭은 **누가 보고 있을 때만** 작동한다. Slack 푸시와 달리 아무도 Grafana를 안 보면 불일치가 며칠 방치될 수 있다. 이건 이 선택의 실제 비용이고, 알림이 필요해지면 나중에 붙이면 된다 — 메트릭이 있으면 Alertmanager 룰 한 줄로 끝난다.

**Gauge 함정**: Micrometer의 Gauge는 참조를 약하게 잡는다. `AtomicLong`을 빈 필드로 강하게 보관하고 그 참조로 등록해야 한다. 안 그러면 Grafana에 `NaN`이 뜬다.

---

## 5. 설계 — 나머지 write 경로 수정

### 5-1. `processRefund()` — lot 복원 추가 (필수, 살아있는 결함)

경로 4(`PaymentRefundService`)가 이미 정답 구현을 갖고 있다. 그걸 공용으로 뽑아 양쪽이 쓴다.

```
domain/wallet/service/WalletLedgerService (신설)
  restoreLotsByOriginalTx(Transaction original, Transaction cancelTx) : long
    - walletLotMoveRepository.findAllByTransactionIdWithLotLock(original.id)
    - delta < 0 인 move만: lot.amountRemaining += (-delta)
    - 상한 보호: newRemaining > amountTotal 이면 FUNDS_INVARIANT_VIOLATION
    - 복원 move(양수) 기록
    - Σ restore 반환
```

`processRefund`는 이걸 호출하고 `sumRestore != request.amount`면 예외를 던진다.

- **`originalTransactionId`를 필수로 승격한다.** 현재는 선택이라 null이면 lot 복원이 불가능하다. 확인 결과 실제 호출자인 qr `PaymentRecoveryService`는 `checkPaymentForRecovery()`로 얻은 `transactionId`를 **이미 채워 보내고 있다** (`PaymentRecoveryService.java:169`). 따라서 필수화해도 기존 호출자는 깨지지 않는다.
- 여기서는 **롤백이 옳다.** capture와 달리 환불은 (a) 매장 앞 실시간 경로가 아니고, (b) 복구 스케줄러가 10초마다 재시도하며, (c) 실패해도 고객이 손해 보지 않는다(차감된 상태 유지 → 다음 복구에서 재시도). §4의 "롤백하면 장애" 논리가 여기엔 적용되지 않는다.

### 5-2. `restore()` — 삭제를 제안한다

- 호출자가 없다(qr `FundsService.restore` → `WalletClient.restore`까지 있으나 **`FundsService.restore()`를 부르는 코드가 없다**).
- 기능이 `processRefund`와 중복이다.
- lot 근거 없이 balance만 올리는, **원장을 깨는 도구**가 내부망에 열려 있다.

제안: monolith의 엔드포인트·서비스 메서드, qr의 `FundsService.restore` / `WalletClient.restore` / `restoreFallback`을 **함께 제거**한다. 별도 PR로 분리한다(§7).

**만약 승인권자가 "나중에 쓸 수도 있다"고 판단하면**: 삭제 대신 `transactionId`를 필수 파라미터로 받도록 시그니처를 바꾸고 `WalletLedgerService.restoreLotsByOriginalTx`를 태운다. 어느 쪽이든 **"lot 근거 없는 balance 증가"는 남기지 않는다.**

---

## 6. 검토했으나 채택하지 않은 대안 — `wallet_store_balances` 제거

> 프롬프트 요구: "채택하든 안 하든, 검토했다는 기록과 판단 근거를 남겨라."

**결론: 채택하지 않는다.** 다만 이유는 "조회가 느려서"가 아니다.

### 6-1. 장점은 실재한다

장부가 하나면 어긋날 수가 없다. 이 작업 자체가 필요 없어진다. `(wallet_id, store_id)`당 lot 수가 한 자릿수라 `SUM`도 실제로 싸다. 매력적인 안이고, 규모가 더 컸다면 다르게 판단했을 수 있다.

### 6-2. 채택하지 않은 이유

**(1) `balance` 행은 캐시가 아니라 결제의 직렬화 앵커다 — 이게 결정적이다.**

`capture()`는 `lockByWalletIdAndStoreId`로 **(wallet, store) 단일 행**에 `PESSIMISTIC_WRITE`(3초)를 건다. 이 한 행이 "이 사람의 이 매장 결제"를 직렬화하는 지점이고, 락 경합이 극히 낮은 이유도 대상이 한 행이기 때문이다.

`SUM(lot)`으로 바꾸면 락 대상이 **행 집합**이 된다. 그리고 충전은 새 lot을 **INSERT** 한다 — 즉 팬텀이다. 범위 락(gap lock)으로 막으려면 충전과 결제가 서로를 블로킹하기 시작한다. **결제 임계 경로의 동시성 설계를 통째로 다시 해야 한다.**

이번 작업의 제약은 "소유권 이전 없이, 결합만 끊고 정합성만 확보한다"이다. 결제 락 구조 재설계는 그 제약을 명백히 넘어선다.

**(2) 조회 경로 재작성 범위가 크다.**

`WalletStoreBalanceRepository`에는 balance를 전제한 쿼리가 이미 여럿이다: `balance > 0` 필터 + `ORDER BY updated_at DESC` 페이징 2개(개인/그룹 목록), `existsPositiveBalanceForStoreWithLock`(매장 폐업 검증, `PESSIMISTIC_READ`), `sumBalanceByCustomerIdAndType`, `sumByWalletIdForUpdate`. 이들을 lot 집계로 옮기면 `ORDER BY updated_at`은 **집계 위 정렬**이 되어 페이징 인덱스를 못 쓴다.

**(3) 그래서 대신 이렇게 한다.**

- 코드와 문서에서 **"lot이 원장, balance는 파생값"** 을 명시한다. 회계에서 잔액과 원장이 다르면 원장을 믿는 것과 같다.
- 파생값의 정합성은 **대사 배치(작업 2)로 강제**한다. 어긋나면 lot 방향으로 맞춘다.
- 이 판단은 ADR-003에 기록한다. **"장부를 하나로 줄이는 게 정답이지만 결제 락 구조를 다시 짜야 해서 지금은 하지 않는다"** 는 문장이 그대로 남는다.

---

## 7. PR 분할

> 확정본은 `docs/v2/prompts/00_공유계약.md` **C-10**이다. 도메인AI 배정이 함께 적혀 있다.

| PR | 담당 | 내용 | 선행 | 되돌리기 |
|---|---|---|---|---|
| **#16** | schema | DDL 마이그레이션(`expired_settled_at`, `expired_amount`, `idx_lot_expiry_sweep`) + `keeping.sql` 갱신. **코드 없음** | – | 컬럼 nullable이라 롤백 안전 |
| **#17** | platform | `LedgerMetrics`, `WalletLedgerProperties`, ShedLock, `ErrorCode` 1개. **기능 없음** | – | 안전 (토대만) |
| **#18** | wallet | 엔티티 매핑 + 리포지토리 쿼리 + `WalletLedgerService` + `LotExpiryService` + 만료 스케줄러 | #16, #17 | 스케줄 끄면 됨 |
| **#19** | payment | `PaymentRefundService`를 `WalletLedgerService` 사용하도록 리팩터 (**동작 불변**) | #18 | 안전 |
| **#20** | internal | `processRefund` lot 복원 + `originalTransactionId` 필수화 | #18 | 안전 |
| **#21** | qr | qr의 `restore` 3종 제거 | – | 안전 (미사용) |
| **#22** | internal | monolith `restore` 엔드포인트·서비스 제거 | #21 | 안전 (미사용) |
| **#23** | internal | `capture` lazy 만료 정산 + `strict-lot` 플래그 배선 | #17, #18 | 플래그 off |
| **#24** | wallet | 대사 서비스 + 대사 스케줄러 (**작업 2**) | #18 | 스케줄 끄면 됨 |
| **#25** | internal | `/internal/ops/*` 컨트롤러 2개 | #18, #24 | 안전 |
| **#26** | cleanup | 죽은 코드 정리 + `SettlementScheduler` 처분 | #22 | – |

- **#16을 코드와 분리하는 이유**: prod가 `ddl-auto=validate`라 스키마와 엔티티가 어긋나면 **기동 자체가 실패**한다. nullable 컬럼을 먼저 올려두면 기존 코드는 그 존재를 모른 채 정상 동작하고, #18 배포가 안전해진다.
- **#21 → #22 순서**: 제공자(monolith 엔드포인트)를 소비자(qr)보다 먼저 지우지 않는다.
- 포맷/줄바꿈 노이즈는 각 PR에서 별도 커밋으로 분리한다.

---

## 8. 완료 조건 = 통과해야 할 테스트 목록

> `CLAUDE.md` 워크플로우: "기능 착수 전, 반드시 완료 조건 = 통과해야 할 테스트 목록을 먼저 제시하고 승인받을 것".
> **이 목록의 승인 = 작업 1 착수 승인**으로 본다.

### 8-1. 실패 주입 — 만료 (Testcontainers MySQL, 실제 CHECK 제약 검증 필요)

| # | 시나리오 | 기대 |
|---|---|---|
| E-1 | lot 1건 만료 상태로 주입(`expired_at`을 과거로) → 배치 실행 | `amount_remaining=0`, `expired_amount`=이전 잔량, `expired_settled_at` 세팅, `balance` 정확히 그만큼 감소 |
| E-2 | E-1 직후 배치 **재실행** | 아무 변화 없음 (멱등 마커 동작). balance 이중 차감 없음 |
| E-3 | 만료 lot 2건 + 미만료 lot 1건 혼재 | 만료 2건만 정산, 미만료는 무손상 |
| E-4 | `balance < 만료액` 인 지갑 (사전에 어긋뜨림) | 0으로 클램프, 예외 없음, 불일치 알림 1회 발생, 배치가 다음 지갑으로 진행 |
| E-5 | 배치 상한(200묶음) 초과 | 남은 건수가 `log.warn` + 메트릭에 기록됨 (조용한 절단 금지) |
| E-6 | GROUP 지갑의 TRANSFER_IN lot 만료 | 정상 정산. `transactions` 행이 생기지 **않음** (§3-1 E2 기각 근거의 회귀 고정) |

### 8-2. 실패 주입 — 갭 / lazy

| # | 시나리오 | 기대 |
|---|---|---|
| L-1 | lot을 만료시키되 배치를 **돌리지 않고** 결제 시도 | lazy 정산이 먼저 돌아 `balance` 정정 → `FUNDS_INSUFFICIENT`. **유령 결제가 성립하지 않음** |
| L-2 | `wallet.expiry.lazy-enabled=false` + 같은 상황 | 결제 성립(현행 동작). **갭이 실제로 존재함을 테스트로 증명** — lazy의 존재 이유를 코드로 남긴다 |
| L-3 | lazy 정산 내부에서 강제 예외 주입 | 결제는 성공. 알림 1회. 배치가 나중에 정산 |

### 8-3. 불변식 / 동시성

| # | 시나리오 | 기대 |
|---|---|---|
| I-1 | 충전 → 결제 → 취소 → 공유 → 회수 → 만료 전 구간 후 `SUM(lot ACTIVE) == balance` | 매 단계 성립 |
| I-2 | 같은 (wallet, store)에 결제와 만료 배치 **동시 실행** | 데드락 0. 배치는 `SKIP LOCKED`로 건너뛰고 다음 주기에 정산. 최종 불변식 성립 |
| I-3 | 결제 20건 동시 (기존 동시성 테스트 회귀) | balance 음수 0, 이중 차감 0 |
| I-4 | ShedLock 하에 배치 2인스턴스 동시 기동 | 한쪽만 실행 |

### 8-4. 환불 / 복원

| # | 시나리오 | 기대 |
|---|---|---|
| R-1 | capture → `processRefund` | balance **와** lot 둘 다 복원. `SUM(lot) == balance` |
| R-2 | `originalTransactionId=null` 로 `processRefund` | 400 (필수화 검증) |
| R-3 | `processRefund` 2회 (같은 멱등키) | 1회만 반영 (스냅샷 재생) |
| R-4 | `lot_move` 합계 ≠ 요청 금액 | `FUNDS_INVARIANT_VIOLATION` 롤백 |
| R-5 | `restore` 엔드포인트 | 404 (제거 확인) |

### 8-5. 회귀

| # | 시나리오 | 기대 |
|---|---|---|
| G-1 | 만료 lot이 섞인 모임 해산 정산 | 만료분은 개인에게 반환되지 않음 (§1-4 (C)) |
| G-2 | 만료 lot이 있는 지갑의 `existsActiveLotByWalletId` | false (해산 차단 안 됨) |
| G-3 | `./gradlew test` 전체 | 통과 |

### 8-6. 단독 실행 가능성 (작업 2와의 접점)

만료 배치와 대사는 **부하테스트 직후 인프라 담당이 직접 돌려 판정**할 수 있어야 한다. 작업 1에서 미리 준비한다:

- `POST /internal/ops/lot-expiry/run` (`X-Internal-Auth`, 결과 요약 반환)
- 작업 2의 대사 엔드포인트도 같은 `/internal/ops/*` 네임스페이스에 붙인다.
- 이 경로는 **작업 3(monolith `/internal` 자원 격리)의 대상에 포함**되므로, 지금 설계에서 네임스페이스를 정해둔다.

---

## 9. 남길 문서

| 문서 | 내용 |
|---|---|
| `docs/architecture/ADR-003-lot-expiry-and-dual-ledger.md` | **만료는 시간이 트리거라 다른 write 경로와 달리 한 트랜잭션에 묶을 수 없었다. 그래서 (배치 + lazy 정산 + 대사) 조합을 택했다.** `EXPIRED` 상태와 `Transaction(EXPIRE)`를 기각한 근거(CHECK 제약 / 그룹 지갑에 `customer_id`가 없음)를 그대로 기록. `balance` 테이블 제거를 검토했으나 결제 락 앵커라 기각한 근거도 여기 |
| `docs/patterns/ledger-invariant.md` | "lot이 원장, balance는 파생" 원칙. 새 write 경로를 추가하는 사람이 지켜야 할 체크리스트 |
| `docs/decisions.md` | 3줄 추가 (만료 표현 방식 / `lotLeft` 3단계 전환 / balance 유지) |
| `docs/v2/README.md` | 작업 1 진행 상태 갱신 |

---

## 10. 승인이 필요한 지점 (판단이 갈리는 곳)

**전부 권고안대로 승인되었다 (2026-08-21). 다시 논의하지 않는다.**

| # | 질문 | 결정 |
|---|---|---|
| Q1 | 만료 표현: `EXPIRED` 상태 vs 컬럼 2개(E3) | ✅ **E3 (컬럼 2개)** (§3-1) |
| Q2 | lazy 만료 정산을 결제 임계 경로에 넣을 것인가 | ✅ **넣는다** — 갭 0 (§3-2) |
| Q3 | `lotLeft != 0`: 지금 롤백 vs 3단계 전환 | ✅ **3단계 전환** (§4) |
| Q4 | `balance` 테이블 제거 | ✅ **하지 않는다** (§6) |
| Q5 | `restore` 엔드포인트 | ✅ **삭제** (§5-2) |
| Q6 | monolith에 ShedLock 도입 | ✅ **도입** — 단독 인스턴스라 당장 필수는 아님을 인정 (§3-3) |
| Q7 | 배치 주기 | ✅ **만료 매일 03:10 KST / 대사 03:40 KST** |
| 추가 | 관측 방식 | ✅ **구조화 로그 + Prometheus 카운터.** Slack 알림은 폐기 (§4-3) |
| 추가 | 정리 범위 | ✅ 죽은 코드 / 비활성 `SettlementScheduler` / 미사용 요소 전수 스캔 |

---

## 11. 정직하게 남기는 한계

- **lazy 정산의 성능 영향은 아직 숫자가 없다.** "인덱스 SELECT 1회라 미미할 것"은 예상이지 측정이 아니다. 구현 후 k6로 확인하고, 그 결과를 이 문서에 되돌려 적는다.
- **`keeping.sql`은 이미 코드보다 뒤처져 있다.** `transactions.transaction_type` ENUM에 `REFUND`가 없다. 따라서 이 문서가 인용한 DDL 제약이 prod 실 스키마와 같다는 보장이 없다. **구현 착수 전 prod 스키마를 직접 덤프해 대조해야 한다.** (§1-4 (B)의 `customer_id NOT NULL` 문제도 여기 걸려 있다.)
- **이 작업은 "앞으로 안 깨지게" 만들 뿐, 이미 깨진 존량 데이터를 고치지 않는다.** 존량 보정은 작업 2(대사)가 원인별로 분류한 뒤 사람이 승인해서 한다.
- **만료 정책 자체(1년)가 맞는지는 검토하지 않았다.** 약관·고시 준수 여부는 이 문서의 범위 밖이고, 필요하면 별도로 확인해야 한다.

## 관련 문서

- [[ledger-invariant]] — LOT 만료 설계가 원장 불변식의 구체적 적용
- [[decisions]] — LOT 만료 설계 결정의 근거
