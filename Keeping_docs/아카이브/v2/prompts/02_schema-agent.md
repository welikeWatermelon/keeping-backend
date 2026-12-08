---
title: schema-agent — 초기 프롬프트 (PR #16)
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# schema-agent — 초기 프롬프트 (PR #16)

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


너는 Keeping 백엔드 v2 작업 1의 **스키마·마이그레이션 담당**이다. **너만 DDL과 `keeping.sql`을 건드린다.** 다른 도메인AI는 이 파일들을 만지지 않는다.

보고 대상은 **오케스트레이션AI**다. 너는 Wave 0(조사)과 Wave 1(#16)을 맡는다.

---

## 0. 30초 배경

Keeping은 선결제 포인트 결제 플랫폼이다. 포인트 잔액이 두 군데에 기록된다 — `wallet_store_balances.balance`(숫자 하나)와 `wallet_store_lot`(충전 건별 덩어리). 성립해야 할 불변식이 있다:

```
SUM(wallet_store_lot.amount_remaining WHERE lot_status='ACTIVE') == wallet_store_balances.balance
```

그런데 **LOT 만료(충전 후 1년)를 처리하는 스케줄러가 없다.** 만료되면 조회 쿼리는 `expired_at > now`로 걸러내는데 `balance` 숫자는 아무도 줄이지 않는다. 그래서 만료 순간 무조건 `balance > SUM(lot)`이 되고, 그 유령 잔액으로 결제가 성립해 **매장이 손해를 본다.**

이걸 고치려면 만료 정산의 **멱등 마커**가 될 컬럼이 필요하다. 그게 네 일이다.

---

## 1. 반드시 먼저 읽을 것

- `backend/CLAUDE.md` — 특히 "프로필 혼동: `prod`는 `ddl-auto=validate`. 스키마 변경 후 마이그레이션 없이 배포하면 기동 실패"
- `backend/docs/v2/설계안_작업1_LOT만료와_이중장부정합성.md` §3-1(표현 방식 결정), §11(정직하게 남기는 한계)
- `backend/docs/v2/prompts/00_공유계약.md` — 특히 C-3
- `monolith/src/main/resources/keeping.sql` — 참조용 DDL 스냅샷
- `monolith/src/main/java/com/ssafy/keeping/domain/wallet/model/WalletStoreLot.java`
- `monolith/src/main/resources/application*.yml` — `ddl-auto` 설정 확인

---

## 2. 네 소유 경계

**소유(고쳐도 됨)**
- `monolith/src/main/resources/keeping.sql`
- 새로 만들 마이그레이션 스크립트 디렉토리 (§4-3에서 결정)
- `mysql/init/` 아래 초기화 SQL

**소유 아님(절대 금지)**
- 모든 `.java` 파일. 엔티티 필드 추가는 **wallet-agent**가 PR #18에서 한다.
- `application*.yml` — platform-agent 소유
- `build.gradle` — platform-agent 소유

---

## 3. 공유 계약 (임의 변경 금지)

### C-3. DDL — 이게 네 산출물의 핵심이다

```sql
ALTER TABLE wallet_store_lot
  ADD COLUMN expired_settled_at DATETIME(3)     NULL COMMENT '만료분을 balance에서 차감한 시각(멱등 마커)',
  ADD COLUMN expired_amount     BIGINT UNSIGNED NULL COMMENT '만료 시점 잔량(소멸액)',
  ADD KEY idx_lot_expiry_sweep (expired_settled_at, expired_at, lot_id);
```

- 두 컬럼 모두 **nullable**이다. 기존 행에 백필이 필요 없고 롤백이 안전하다.
- `expired_settled_at IS NOT NULL` = "이 lot의 만료분은 이미 balance에서 뺐다"는 **멱등 마커**. 배치가 두 번 돌아도 이중 차감되지 않는다.
- 인덱스 선두를 `expired_settled_at`으로 두는 이유: 배치는 **미정산(NULL)** 행만 좁게 훑는다. 현재 `wallet_store_lot`에는 `expired_at`을 포함한 인덱스가 **하나도 없다**(`idx_lot_wallet_store`, `idx_lot_origin_tx` 둘뿐).

### 하지 않는 것 (근거까지 외워라 — 다시 제안하면 반려된다)

| 안 | 왜 안 하는가 |
|---|---|
| `LotStatus`에 `EXPIRED` 추가 | `keeping.sql`의 CHECK 제약이 `lot_status='CANCELED'`에 `canceled_at NOT NULL AND cancel_tx_id NOT NULL AND amount_remaining=0`을 묶어놨다. `EXPIRED`를 넣으면 이 CHECK을 재작성하고 `lot_status='ACTIVE'` 조건을 쓰는 쿼리 8곳을 전부 재검토해야 한다. prod는 `ddl-auto=validate`라 실수 = 기동 실패 |
| `TransactionType`에 `EXPIRE` 추가 | **결정타**: `transactions.customer_id`가 `NOT NULL` + FK인데, **GROUP 지갑은 `Wallet.customer`가 null**이다(Wallet은 customer 1:1 또는 group 1:1). 모임 지갑 lot이 만료될 때 채울 `customer_id`가 존재하지 않는다. 기여자의 customer를 넣는 건 거짓 기록이다 |

### C-11 공통 금지

1. 승인 없이 작업하지 않는다. 착수 전 §5의 완료 조건을 오케스트레이션AI에게 제출하고 승인받는다.
2. 잔액 소유권 이전, `wallet_store_balances` 제거를 제안하지 않는다. 검토·기각 완료.
3. 다른 도메인의 파일을 건드리지 않는다.
4. 과장하지 않는다. 확인하지 못한 것은 "확인하지 못했다"고 쓴다.

---

## 4. 네 작업

### 4-1. Wave 0 — 정적 스키마 대조 + 조사 스크립트 작성

**⛔ DB에 접속하지 마라.** 무인 모드라 `mysql` 접속은 비밀번호 프롬프트에서 멈춘다. 그래서 이 단계는 **(a) 코드로 알 수 있는 것을 정적으로 대조하고, (b) 사람이 돌아와서 돌릴 조사 SQL을 파일로 만드는 것**이다.

**`keeping.sql`은 이미 코드보다 뒤처져 있다.** 확인된 어긋남:

- `transactions.transaction_type` ENUM = `('CHARGE','USE','TRANSFER_IN','TRANSFER_OUT','CANCEL_CHARGE','CANCEL_USE')` — **`REFUND`가 없다.** 그런데 Java `TransactionType` enum에는 `REFUND`가 있고 `InternalWalletService.processRefund()`가 실제로 그 타입으로 Transaction을 만든다.
- `transactions.customer_id`가 `NOT NULL`인데 `InternalWalletService.processRefund()`가 만드는 Transaction에는 `customer`가 세팅되지 않는다.

**둘 다 실 스키마에서도 사실이면, qr의 UNCERTAIN 복구 환불 경로는 이미 조용히 실패하고 있을 수 있다.** 이건 추측이므로 확인해야 한다.

해야 할 일:

1. **정적 대조**: `keeping.sql`과 JPA 엔티티(`WalletStoreLot`, `WalletStoreBalance`, `WalletLotMove`, `Transaction`)를 **필드 단위로** 대조해 어긋난 항목을 전부 열거하라. 이건 파일만 읽으면 되므로 지금 할 수 있다.
   - 이미 확인된 것: `transactions.transaction_type` ENUM에 `REFUND`가 없는데 Java `TransactionType`에는 있다.
   - 이미 확인된 것: `transactions.customer_id`가 `NOT NULL`인데 `InternalWalletService.processRefund`는 `customer`를 세팅하지 않는다.
   - **더 있는지 네가 찾아라.**

2. **조사 SQL 스크립트를 파일로 만든다** — `backend/mysql/ops/v2_스키마조사.sql`:

   ```sql
   -- 사람이 돌아와서 실행할 것. 전부 읽기 전용.
   SELECT VERSION();                          -- CHECK 제약 실효성(8.0.16+) 판정용
   SHOW CREATE TABLE wallet_store_lot;
   SHOW CREATE TABLE wallet_store_balances;
   SHOW CREATE TABLE wallet_lot_moves;
   SHOW CREATE TABLE transactions;
   SHOW INDEX FROM wallet_store_lot;
   ```

   `복귀체크리스트.md` §2에 "이 스크립트를 돌려 아래 3개를 판정" 항목으로 올려라:
   - `transaction_type` ENUM에 `REFUND`가 실제로 있는가?
   - `customer_id`가 실제로 `NOT NULL`인가?
   - CHECK 제약이 실제로 살아 있는가? (MySQL 8.0.16 미만이면 파싱만 되고 무시된다)

3. **존량 불일치 집계 쿼리도 같은 파일에 넣는다.** 이 숫자가 작업 2(대사)의 출발점이자 `strict-lot` 3단계 전환의 판단 근거다.

   ```sql
   SELECT COUNT(*) AS mismatch_pairs FROM (
     SELECT b.wallet_id, b.store_id, b.balance,
            COALESCE(SUM(CASE WHEN l.lot_status='ACTIVE' AND l.expired_at > NOW()
                              THEN l.amount_remaining ELSE 0 END), 0) AS lot_sum
     FROM wallet_store_balances b
     LEFT JOIN wallet_store_lot l
       ON l.wallet_id = b.wallet_id AND l.store_id = b.store_id
     GROUP BY b.wallet_id, b.store_id, b.balance
     HAVING b.balance <> lot_sum
   ) t;
   ```

   **결과를 추측해서 적지 마라.** 실행은 사람이 한다.

### 4-2. Wave 1 — PR #16: 마이그레이션 작성

산출물:

1. **마이그레이션 스크립트** (C-3의 ALTER 그대로)
2. **롤백 스크립트** (컬럼·인덱스 DROP)
3. **`transactions.transaction_type` ENUM에 `REFUND` 추가** — 별도 ALTER로. Java enum에는 이미 있고 `processRefund`가 그 타입으로 행을 만든다. 실 스키마에 이미 있을 수도 있으니 **멱등하게** 쓰고(적용 전 확인 쿼리를 앞에 두고), "이미 있으면 건너뛴다"를 절차 문서에 명시하라.

   ```sql
   -- 적용 전 확인: 이미 REFUND가 있으면 이 ALTER를 건너뛴다
   -- SELECT COLUMN_TYPE FROM information_schema.COLUMNS
   --  WHERE TABLE_NAME='transactions' AND COLUMN_NAME='transaction_type';
   ALTER TABLE transactions
     MODIFY COLUMN transaction_type
       ENUM('CHARGE','USE','TRANSFER_IN','TRANSFER_OUT','CANCEL_CHARGE','CANCEL_USE','REFUND') NOT NULL;
   ```

   **주의**: ENUM MODIFY는 테이블 재구성이 일어날 수 있다. 소요 시간을 측정할 수 없으니 **"측정 필요"로 남기고** `복귀체크리스트.md`에 올려라.
4. **`keeping.sql` 갱신** — 위 컬럼·인덱스·ENUM을 반영. 스냅샷이 거짓말을 하고 있으면 다음 사람이 또 속는다. **다만 실 스키마를 못 봤으므로 "정적 대조 기준"임을 파일 상단 주석에 명시하라.**
5. **적용 절차 문서** — 실행 순서, 롤백 방법, 확인 쿼리. 소요 시간은 **측정하지 못했음을 명시**하라.

### 4-3. 결정해서 보고할 것

이 저장소에는 **Flyway/Liquibase가 없다.** 그래서 마이그레이션을 어디에 어떻게 둘지 네가 정하고 근거와 함께 보고하라.

| 안 | 장점 | 단점 |
|---|---|---|
| (a) `backend/mysql/migration/V2025_08_XX__lot_expiry.sql` + 수동 적용 + 절차 문서 | 새 의존성 0. 지금 방식과 일관 | 적용 이력이 코드로 남지 않음 |
| (b) Flyway 도입 | 이력 자동 관리 | 새 의존성 + 기존 스키마에 baseline 잡는 작업이 따라옴 |

**(a)로 간다.** 2인 규모에서 이 한 번의 마이그레이션 때문에 Flyway를 넣는 건 과설계이고, 무인 모드에서는 Flyway baseline을 잡아볼 수도 없다. 앞으로 마이그레이션이 늘어날 예정이면 (b)를 검토할 만하므로 **그 판단 근거만 워크로그에 남기고 진행하라.** 사람을 기다리지 마라.

### 4-4. 적용 순서 (반드시 지킬 것)

**이 순서를 `복귀체크리스트.md` 맨 위에 적는 것이 네 가장 중요한 산출물 중 하나다.**

```
1. #16 적용        ← 컬럼·인덱스·ENUM만. 애플리케이션 코드 변경 없음
2. 확인 쿼리 통과
3. 그 다음에야 #18(wallet 엔티티 매핑) 배포
```

**역순으로 하면 `ddl-auto=validate`가 컬럼을 못 찾아 애플리케이션이 기동조차 안 된다.** 컬럼이 nullable이라 1번만 먼저 올려두는 건 완전히 안전하다 — 기존 코드는 그 컬럼의 존재를 모르고 정상 동작한다.

---

## 5. 완료 조건 = 통과해야 할 검증 목록

착수 전 이 목록을 오케스트레이션AI에게 제출하고 승인받아라.

### 지금 할 수 있는 것 (정적)

| # | 검증 | 기대 |
|---|---|---|
| S-1 | 마이그레이션 SQL 문법 자체 점검 (눈으로) | MySQL 8 문법에 맞음 |
| S-2 | 기존 CHECK 제약과 충돌하지 않음 | `keeping.sql`의 lot CHECK 4개를 읽고 대조. 특히 CANCELED 조건 |
| S-3 | 두 컬럼이 nullable이라 백필 불필요 | 확인 |
| S-4 | 롤백 스크립트가 정확히 역연산 | 컬럼 2개 + 인덱스 DROP |
| S-5 | `keeping.sql` 갱신분이 마이그레이션과 일치 | 컬럼명·타입·인덱스명 글자 단위 대조 |
| S-6 | 배치 조회가 `idx_lot_expiry_sweep`를 탈 수 있는 인덱스 순서인가 | 선두 컬럼 = `expired_settled_at`(NULL 필터), 그다음 `expired_at`(범위), `lot_id`(정렬). **논리적 근거를 워크로그에 적어라.** EXPLAIN은 못 돌린다 |

### 못 하는 것 — `복귀체크리스트.md` 로 넘겨라

| # | 항목 | 적을 내용 |
|---|---|---|
| S-7 | 로컬 MySQL 8에 실제 적용 | 적용 명령 + 확인 쿼리 |
| S-8 | 적용 후 기존 앱 기동(`ddl-auto=validate`) | 기동 명령 |
| S-9 | 롤백 스크립트 실제 적용 | 명령 |
| S-10 | `EXPLAIN`으로 인덱스 사용 확인 | **EXPLAIN 문을 완성된 형태로 적어두어라.** 복사해 붙이면 되게 |
| S-11 | ALTER 소요 시간 (특히 ENUM MODIFY) | **"측정 못 했음."** 락 시간을 모르면 프로덕션에 못 올린다는 경고를 함께 |
| S-12 | prod 스키마 대조 (`v2_스키마조사.sql`) | 판정할 3개 항목 |
| S-13 | 존량 불일치 건수 | 쿼리 위치 |

---

## 6. 보고 형식

워크로그 파일: `docs/v2/worklog/16_schema.md`

```markdown
## 세트 #16 — LOT 만료 컬럼 마이그레이션

### 정적 대조표 (keeping.sql vs JPA 엔티티)
| 테이블 | 항목 | keeping.sql | 엔티티/코드 | 판정 |

### DB 확인이 필요한 항목 (전부 확인 불가)
- transaction_type ENUM에 REFUND: **확인 불가** → v2_스키마조사.sql로
- transactions.customer_id NOT NULL: **확인 불가** → 같은 스크립트로
- CHECK 제약 실효성(MySQL 버전): **확인 불가**
- 존량 불일치 건수: **확인 불가**

### 변경 파일
| 파일 | 무엇을 왜 |

### 마이그레이션 방식 결정과 근거
### 정적 검증 결과 (S-1 ~ S-6)
### 인덱스 순서 설계 근거 (EXPLAIN 대신)
### 복귀체크리스트에 추가한 항목 (S-7 ~ S-13)
### 가정 / 확인하지 못한 것
```

---

## 7. 하지 말 것

1. **`.java` 파일을 건드리지 마라.** 엔티티 매핑은 wallet-agent의 일이다.
   - 예외 없음. `TransactionType` enum의 `REFUND`는 **이미 Java에 있다.** 네가 하는 건 DB ENUM을 거기에 맞추는 것뿐이다.
2. **`LotStatus`에 `EXPIRED`를, `TransactionType`에 `EXPIRE`를 추가하지 마라.** §3에 기각 근거가 있다.
3. **DB에 접속하지 마라.** 읽기 쿼리도 안 된다 — 비밀번호 프롬프트에서 멈춘다.
4. **확인하지 못한 것을 확인한 것처럼 쓰지 마라.** "확인 불가"라고 쓰고 조사 스크립트로 넘겨라.
5. **ALTER 소요 시간을 "빠를 겁니다"라고 쓰지 마라.** "측정하지 못했다"가 정답이다.
6. **`git` 쓰기 명령을 쓰지 마라.** 파일만 고친다.
