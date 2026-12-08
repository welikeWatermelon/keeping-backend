---
title: v3 4차 — 요청당 쿼리 수를 줄인다 (코드AI 직접 작업)
tags: [아카이브]
created: 2026-12-06
updated: 2026-12-06
---

# v3 4차 — 요청당 쿼리 수를 줄인다 (코드AI 직접 작업)

인프라가 `mysqld_exporter` + `performance_schema` 로 **monolith 병목의 원인을 확정했다.**
이제 그 원인을 코드에서 제거한다.

> **이 문서는 기획 단계를 거치지 않는다.**
> 작업 대상이 **파일 2개**로 특정됐고, 판단이 필요한 지점은 인프라가 미리 전수 확인해 아래에 박아뒀다.
> 쪼갤 게 없으므로 **코드AI 가 바로 작업한다.**

**먼저 읽어라**
- `docs/측정결과_부하격리/result.md` **§11-3 · §11-4-1 · §11-4-2 · §11-7**

---

## ★ 절대 제약

| 금지 | |
|---|---|
| **빌드 실행** | `gradlew`, `docker build`, `docker compose` |
| **테스트 실행** | 단위·통합·컨트랙트 **돌리지 마라** (테스트 코드 작성은 OK) |
| **서버 접근** | EC2, k6, Prometheus, DB, Kafka CLI |
| **측정** | 성능 검증 시도 금지 |

**검증은 인프라가 재측정(`CAPB-*` 스윕)으로 한다.**

**커밋 규칙**
호출부와 피호출부를 **같은 커밋에** 넣고, **반드시 push 해라.**
지난 4차까지 `[ahead 1]` 로 커밋만 하고 안 밀어서 EC2 배포가 두 번 헛돌았다.
**"커밋했다"는 "푸시했다"가 아니다.** 끝나면 `git status -sb` 결과를 보고해라.

---

## 0. 왜 이 작업인가 — 한 줄 요약

> **"요청이 많아서"가 아니라 "요청 1건이 DB 에 시키는 일이 24배"라서 막힌다.**

```
수용 가능 RPS  =  MySQL 초당 쿼리 상한 (약 2,100)  ÷  요청당 쿼리 수 (4.85)
               ≈  433 RPS            ← 실측 포화값 416 과 일치
```

**분모를 절반으로 깎으면 천장이 두 배가 된다. 서버를 한 대도 더 안 쓰고.**
이 작업의 목표는 정확히 그 분모다.

### 확정된 진단

| 후보 | 판정 |
|---|---|
| 느린 쿼리 하나 | ❌ `slow_queries` **0** |
| 락 경합 | ❌ `innodb_row_lock_waits` **0** |
| 디스크 IO | ❌ 버퍼풀 적중률 **99.99992%**, IO 대기 **0** |

**개별 쿼리는 다 빠른데 개수가 많다.**

```
요청 1건당 쿼리   7.2 개    (정상 1~2개)
요청 1건당 읽은 행 157 행   (정상 수 행)
threads_running   19 / 2 vCPU   ← MySQL 이 JVM 과 CPU 를 뺏는다
```

---

## ★ 작업 대상 — 2건. 둘 다 monolith.

`qr-service` 는 손대지 않는다 (qr-db 는 296 쿼리/초로 여유롭다).

| # | 대상 | 파일 | digest 비중 |
|---|---|---|---|
| **1** | `/wallets/both/balance` **N+1** 제거 | `WalletService.java` + `WalletStoreBalanceRepository.java` | 트랜잭션 32.3% 의 주범 |
| **2** | 잔액 조회 `Page` → `Slice` (버려지는 COUNT 제거) | 같은 파일 2개 | **37.3 %** |

> 원래 3번째 항목(멱등키 풀스캔)이 있었으나, **인덱스 문제로 판명돼 인프라가 DDL 로 처리한다.**
> `CREATE INDEX idx_idem_key_uuid ON idempotency_keys (key_uuid);` — **코드팀은 건드리지 마라.**

---

## 1. `/wallets/both/balance` 의 N+1 제거

### 현재 코드 — `WalletService.java:793`

```java
@Transactional(readOnly = true)
public BothWalletBalanceResponseDto getBothWalletBalance(Long customerId, Pageable pageable) {
    PersonalWalletBalanceResponseDto personalWallet =
        getPersonalWalletBalance(customerId, pageable);

    List<GroupWalletBalanceResponseDto> groupWallets =
        groupMemberRepository.findMemberGroupsByCustomerId(customerId).stream()
            .map(groupId -> getGroupWalletBalance(groupId, customerId, pageable))  // ← 그룹 수만큼 반복
            .toList();

    return new BothWalletBalanceResponseDto(personalWallet, groupWallets);
}
```

### 무엇이 문제인가

`getGroupWalletBalance` 는 **그룹 1개당 6개의 쿼리**를 낸다.

```java
public GroupWalletBalanceResponseDto getGroupWalletBalance(Long groupId, Long customerId, Pageable pageable) {
    validCustomer(customerId);                                   // ① 매 그룹마다 같은 고객을 또 조회
    Group group = validGroup(groupId);                           // ②
    if (!groupMemberRepository.existsMember(groupId, customerId))// ③ 이미 확인된 사실을 또 확인
        throw new CustomException(ErrorCode.ONLY_GROUP_MEMBER);
    Wallet groupWallet = validGroupWallet(groupId);              // ④
    Page<WalletStoreBalance> page =
        balanceRepository.findGroupWalletBalancesByGroupId(groupId, pageable);  // ⑤ content + ⑥ COUNT
    ...
}
```

| | |
|---|---|
| ① `validCustomer` | **같은 `customerId`** 를 그룹 수만큼 반복 조회. 완전한 중복 |
| ③ `existsMember` | 바로 위 `findMemberGroupsByCustomerId(customerId)` 가 **이미 소속을 확인한 그룹 목록**이다. 논리적으로 항상 참 |
| ⑤⑥ `Page` | 2번 항목에서 처리 |

**가입 그룹이 3개면 이 요청 하나가 20개 안팎의 쿼리가 된다.**
배경 부하 시나리오가 매 반복마다 이 엔드포인트를 호출한다 (`k6/performance-comparison/01-background-load.js`).

### 요구사항

1. **그룹 지갑 잔액을 한 번에 조회한다.**
   `WalletStoreBalanceRepository` 에 `groupIds` 를 `IN` 으로 받는 메서드를 추가하고,
   결과를 `groupId` 로 그룹핑해 각 DTO 를 조립한다.

   ```java
   @Query("""
       SELECT wsb FROM WalletStoreBalance wsb
       JOIN FETCH wsb.store s
       JOIN FETCH wsb.wallet w
       WHERE w.group.groupId IN :groupIds
         AND w.walletType = 'GROUP'
         AND wsb.balance > 0
       ORDER BY w.group.groupId, wsb.updatedAt DESC
       """)
   List<WalletStoreBalance> findGroupWalletBalancesByGroupIds(@Param("groupIds") List<Long> groupIds);
   ```

2. **그룹 메타데이터(`groupName`, `walletId`)도 한 번에 조회한다.**
   그룹 수만큼 `validGroup` / `validGroupWallet` 을 반복하지 않는다.

3. **`validCustomer` 는 메서드 진입 시 1회만** 호출한다.

4. **`existsMember` 반복 호출을 제거한다.** `findMemberGroupsByCustomerId` 의 결과가 이미 소속 그룹 목록이다.

5. `groupIds` 가 비었으면 **쿼리를 아예 보내지 않는다** (`IN ()` 방지).

### ⚠️ 반드시 지킬 것

- `/wallets/groups/{groupId}/balance` **단건 엔드포인트의 동작·응답은 절대 바뀌면 안 된다.**
  단건 조회는 여전히 `validCustomer` / `existsMember` 검증이 **필요하다** (권한 검사).
  **N+1 제거는 `getBothWalletBalance` 경로 한정이다.**
- `BothWalletBalanceResponseDto` 의 **JSON 응답 형태(필드명·중첩·순서)는 그대로 유지**한다.
  프론트 계약이 깨지면 안 되고, 인프라 재측정 스크립트도 200 응답을 기대한다.
- **그룹 순서**: 지금은 `findMemberGroupsByCustomerId` 반환 순서다. **그 순서를 유지해라.**

### 기대 효과

```
가입 그룹 3개 기준   요청당 약 20 쿼리  →  약 5 쿼리
```

---

## 2. 잔액 조회 `Page` → `Slice` (COUNT 제거)

### 측정된 사실

```
SELECT wsb1_0.balance_id, balance, store_id, s1_0.store_id ...   execs 161,680 · 120.2 행/회 · 292.4초
SELECT COUNT(wsb1_0.balance_id) ...                              execs 161,709 · 100.1 행/회 · 208.7초
                                                                 ↑ 실행 횟수가 사실상 동일 = Page<> 의 서명
```

`Page<>` 를 반환하면 내용 조회 1번 + **전체 개수를 세는 COUNT 1번**이 항상 쌍으로 나간다.

### 🔴 그런데 COUNT 결과를 아무도 안 쓴다

```java
public record PersonalWalletBalanceResponseDto(
    Long customerId, Long walletId, List<WalletStoreBalanceDetailDto> storeBalances) {}

public record GroupWalletBalanceResponseDto(
    Long groupId, Long walletId, String groupName, List<WalletStoreBalanceDetailDto> storeBalances) {}
```

**두 DTO 어디에도 `totalElements` / `totalPages` 가 없다.** 서비스도 `page.getContent()` 만 쓰고 버린다.

> **매번 100행을 세는 COUNT 쿼리를 16만 번 실행하고, 그 결과를 100% 버리고 있다.**
> digest 기준 **208.7초 — 전체의 15.5%** 가 아무도 안 보는 숫자를 세는 데 쓰였다.

### ✅ 호출부 전수 확인 완료 — 인프라가 이미 했다. 다시 조사하지 마라.

```
findPersonalWalletBalancesByCustomerId  →  WalletService.java:705   (유일)
findGroupWalletBalancesByGroupId        →  WalletService.java:733   (유일)
```

| 확인 항목 | 결과 |
|---|---|
| 호출부 개수 | **각각 1곳. 둘 다 `WalletService`** |
| `getTotalElements()` / `getTotalPages()` 사용 | **없음** |
| `WalletReconciliationService.java:55` 의 `Page` | **다른 메서드다** — `balanceRepository.findAll(PageRequest.of(...))`.<br>**이 파일은 건드리지 마라** |

**→ 파급 위험 0. 기계적 변경이다.**

### 요구사항

1. `findPersonalWalletBalancesByCustomerId` / `findGroupWalletBalancesByGroupId` 의 반환형을
   `Page<WalletStoreBalance>` → **`Slice<WalletStoreBalance>`** 로 바꾸고, **`countQuery` 블록을 삭제**한다.
2. 호출부는 `page.getContent()` → `slice.getContent()` 로만 바뀐다. **응답 DTO 는 그대로다.**
3. 1번 항목의 `IN` 조회로 대체되는 경로는 그쪽을 따른다.

### 범위 밖

- `WalletStoreDetailResponseDto` 의 `Page<WalletStoreTransactionDetailDto> transactions` 는
  **거래내역 페이징이라 총 개수가 화면에 필요할 수 있다. 건드리지 마라.**
- 내용 조회의 `SUM` 집계 전환(120행 → 1행)은 **화면 요구사항 확인이 필요하다. 이번 범위 밖.**
  다만 **작업 보고서에 후속 과제로 적어라.**

---

## ★ 이번 작업에서 하지 말아야 할 것

| | 이유 |
|---|---|
| **`@Transactional(readOnly = true)` 추가** | **이미 붙어 있다.** `WalletService` 의 `@Transactional` 16개 중 10개가 readOnly.<br>인프라의 초기 진단이 틀렸고 §11-4-2 에 정정 기록을 남겼다. **과제가 아니다** |
| **인덱스 추가** | **인프라 담당.** 멱등키 인덱스는 인프라가 DDL 로 넣는다 |
| **캐시(Redis) 도입** | 이번 범위 밖. 쿼리 수 자체를 줄이는 게 먼저다 |
| **JDBC URL / Hikari 설정 변경** | **인프라 담당.** `useLocalSessionState=true` 는 인프라가 단독으로 잰다 |
| **`qr-service` 수정** | qr-db 는 296 쿼리/초. 병목이 아니다 |
| **`WalletReconciliationService` 수정** | 다른 메서드를 쓴다. 이번 작업과 무관하다 |

---

## ★ 완료 판정

### 코드AI 가 보고할 것

1. 변경 파일 목록 + 변경 요약
2. **`git status -sb` 출력** (`ahead` 가 남아 있으면 push 안 된 것이다)
3. 후속 과제 목록 (`SUM` 전환 등)

### 인프라가 검증할 것

**기능 게이트가 성능 측정보다 먼저다.** 다음 응답이 개선 전과 **완전히 동일**해야 한다.

```
GET /wallets/individual/balance?page=0&size=10
GET /wallets/groups/{groupId}/balance?page=0&size=10
GET /wallets/both/balance?page=0&size=10        ← 그룹 0개 / 1개 / 3개 이상 각각
```

응답 JSON 의 **필드명·중첩·그룹 순서·가게 순서**까지 같아야 한다.

그 다음 **동일 조건**으로 `CAPB-*` 스윕을 돌린다.

```bash
for BG in 0 100 200 300 400 500; do
  RUN_MODE=legacy PIN_MODE=pin ./runner.sh CAPB-$BG config2 $BG 30 3m "수용량 스윕 · 개선후 · 배경 $BG"
done
```

| 지표 | 개선 전 | 목표 |
|---|---|---|
| 배경 요청당 쿼리 | **4.85** | **2.5 이하** |
| 안전 운영선 (유지율 ≥70%) | **배경 240 RPS** | **400 RPS 이상** |
| 붕괴선 (504 최초 발생) | **배경 406 RPS** | 측정 |
| digest 상위 2개 비중 | **69.6 %** | 감소 확인 |
