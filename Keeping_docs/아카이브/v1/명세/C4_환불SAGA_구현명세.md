---
title: C4 환불 Saga 구현 명세 (코딩 에이전트용)
tags: [아카이브, 명세]
created: 2026-12-06
updated: 2026-12-06
---

# C4 환불 Saga 구현 명세 (코딩 에이전트용)

> 이 문서는 IDE 코딩 에이전트(Cursor / Claude Code / Copilot 등)가 그대로 실행하도록 작성한 구현 명세다.
> 설계 의사결정은 이미 끝났다. 에이전트는 이 명세대로 **구현 + 컴파일 + 테스트**만 하면 된다.

---

## 0. 목적 (한 줄)

`CancelService`가 **외부 환불(토스)을 DB 반영보다 먼저** 호출해서, DB 실패 시 "돈은 환불됐는데 포인트 회수 안 됨 = 플랫폼 손실"이 나는 버그(C4)를 **saga(보상)** 로 수정한다.

---

## 1. 현재 버그 (수정 대상)

**파일:** `monolith/src/main/java/com/ssafy/keeping/domain/charge/service/CancelService.java`

- `cancelPayment()` (≈61–94): `@Transactional`, 순서가 **validate → 토스 환불(≈81) → DB 반영(`saveCancelAndRefundPoints`, ≈93)**
- `saveCancelAndRefundPoints()` (≈148–197): cancel Transaction 저장 → lot 취소 → `balance.subtractBalance(lot.getAmountTotal())` (≈181)
  - `balance`는 `findByWalletAndStore`로 **락 없이** 조회 (≈177)
  - `WalletStoreBalance.subtractBalance()`는 잔액 부족 시 `IllegalArgumentException` throw

**버그 메커니즘:**
1. 토스 환불(외부·비가역)이 DB 쓰기보다 먼저 실행됨
2. `subtractBalance`가 잔액 부족으로 예외 → `@Transactional` 전체 롤백
3. 그러나 토스 환불은 이미 나가서 **롤백 불가** → 돈만 나감
4. 부가: balance 락 없음(lost update), 트랜잭션 안에서 HTTP 호출(커넥션/락을 네트워크 내내 점유)

**엔드포인트:** `POST /api/v1/customers/payments/cancel` (`CancelController`), body `CancelRequestDto{paymentKey | transactionUniqueNo, cancelReason, cancelAmount?}`

---

## 2. 목표 설계 (saga, forward recovery)

### Phase A — 로컬 회수 먼저 (트랜잭션, 외부 호출 0)

1. `validateCancellation` (기존 로직 유지: lot `findByOriginChargeTransactionWithLock` 비관락 + "전액 미사용" 확인)
2. `balance`를 **PESSIMISTIC_WRITE 비관락**으로 조회 (락 finder 사용/추가)
3. balance 원자적 차감 — **잔액 부족하면 여기서 `CustomException`으로 거절** (아직 토스 호출 전이라 손실 0)
4. lot 취소, cancel Transaction 저장, refund 상태 = `REFUND_PENDING`
5. 커밋  ← 여기까지 외부 호출 없음

### Phase B — 토스 환불 후행 (트랜잭션 밖, 멱등 재시도)

1. `tossPaymentClient.cancelPayment(paymentKey, req)` 호출
   - **멱등키**: `RealTossPaymentClient.cancelPayment` 내부에서 `Idempotency-Key: cancel:{paymentKey}` 헤더 추가 (재시도 간 **동일**해야 함 → paymentKey 기반 결정적)
2. **에러 분류:**
   - 영구 실패(4xx, 예: 이미 취소됨/환불 불가) → 재시도 X, 상태 반영 후 종료
   - 일시/불확실(타임아웃, 5xx, 네트워크) → **같은 멱등키로 N회 재시도**(짧은 backoff)
3. 성공 → refund 상태 = `REFUND_DONE`
4. N회 다 실패 → **롤백 금지.** `REFUND_PENDING` 유지 + ERROR 로그/알림. (선택) `@Scheduled` 복구 잡이 주기적으로 재시도(forward recovery)

> **왜 롤백 안 하나:** 타임아웃이면 환불 성공 여부가 불확실 → 롤백(재청구)하면 실제로 환불된 경우 고객 이중 손실. 멱등키가 있으니 재시도가 안전 → forward가 정답.

---

## 3. 구현 항목 (파일별)

### 3-1. `RealTossPaymentClient.java` — 멱등키 헤더 추가

`cancelPayment(paymentKey, request)`의 토스 호출에 헤더 추가:

```
.header("Idempotency-Key", "cancel:" + paymentKey)
```

(호출부 시그니처 변경 없음 — 클라이언트 내부에서 paymentKey로 결정적 생성. confirm에도 원하면 `confirm:{orderId}` 추가 가능.)

### 3-2. refund 상태 저장

최소: cancel `Transaction`(또는 별도 refund 기록)에 refund 상태(`REFUND_PENDING`/`REFUND_DONE`/`REFUND_PERMANENT_FAILED`) 필드 추가. 풀스케일이 부담되면 **우선 로그로** 대체하고 TODO 표기. (ddl-auto=update라 필드 추가 시 스키마 자동 반영)

### 3-3. `CancelService.java` — saga 리팩터

- `public cancelPayment(...)`: **비-트랜잭션**으로. 내부에서 Phase A 빈 호출 → Phase B 재시도 루프.
- **Phase A는 별도 빈으로 분리** (예: `CancelReclaimService` `@Transactional`). 같은 클래스 내부 메서드로 두고 self-call하면 `@Transactional`이 **안 걸린다**(프록시 우회). 반드시 별도 빈 또는 self-injection.
- balance 조회를 **비관락 finder**로 교체.

### 3-4. `WalletStoreBalanceRepository` — 비관락 finder 확인/추가

`WalletService`가 쓰는 `lockByWalletIdAndStoreId`류 PESSIMISTIC_WRITE finder가 있으면 재사용. 없으면 추가:

```java
@Lock(LockModeType.PESSIMISTIC_WRITE)
@QueryHints(@QueryHint(name="jakarta.persistence.lock.timeout", value="3000"))
Optional<WalletStoreBalance> findWithLockByWalletAndStore(Wallet wallet, Store store);
```

### 3-5. `StubTossPaymentClient.java` — 실패 주입 토글 (테스트용)

토스 cancel을 일부러 실패시키는 스위치 추가. 예:
- 프로퍼티 `payment.toss.stub.fail-cancel=true` 면 cancel이 실패 응답 반환, 또는
- `cancelReason`에 특정 마커(예: `"FORCE_FAIL"`) 들어오면 실패 반환
(saga의 Phase B 실패 경로를 검증하기 위함)

### 3-6. (선택) `@Scheduled` 환불 재시도 잡

`REFUND_PENDING` 상태 건을 주기적으로 멱등키로 재시도. 다중 인스턴스면 ShedLock 필요(Phase 1과 연계). 포폴 1차에선 생략 가능, TODO 표기.

---

## 4. 주의사항 (반드시 지킬 함정)

1. **@Transactional 자가호출 무효** — Phase A는 별도 빈으로. (3-3 참고)
2. **재시도는 토스(Phase B)만.** DB(Phase A)는 1회만 실행. 재시도 루프가 Phase A를 다시 호출하면 안 됨.
3. **멱등키는 재시도 간 동일** — paymentKey 기반 결정적. 매 시도 새 키 생성 금지(이중환불).
4. **에러 분류** — 영구(재시도 X) vs 일시/타임아웃(재시도 O) 정확히 구분.
5. **balance 차감은 비관락 + 부족 시 즉시 거절** — 토스 호출 전에.

---

## 5. 테스트 계획 (코딩 에이전트가 작성/실행)

**전제:** 토스 stub 모드(`TOSS_MODE=stub`)로 충전 1건 완료시켜 취소 대상(거래+lot) 확보. (stub confirm은 항상 성공이라 충전 셋업 쉬움)

- **케이스 1 (정상취소):** cancel → balance 회수 + 토스 환불 성공 → refund 상태 DONE. DB로 balance/거래 확인.
- **케이스 2 (DB 부족):** balance 부족 상황 유도 → Phase A에서 거절(예외) → **토스 cancel이 호출 안 됨** 확인(로그). 돈 손실 0.
- **케이스 3 (토스 실패):** failable stub로 cancel 실패 → Phase A는 커밋(포인트 회수됨) → Phase B 재시도 → 최종 실패 시 **REFUND_PENDING 유지, 롤백 안 됨** 확인. 재시도 멱등키 동일 확인.
- (회귀) 동일 cancel 중복 요청 → 이중 회수/이중 환불 0 확인.

---

## 6. 인수 기준 (Definition of Done)

- [ ] "외부 환불 성공 + DB 실패로 돈만 나가는" 경로가 구조적으로 불가능
- [ ] balance 차감에 PESSIMISTIC_WRITE 비관락 적용
- [ ] 토스 호출이 `@Transactional` 밖에서 실행
- [ ] 토스 cancel에 결정적 `Idempotency-Key`(cancel:{paymentKey}) 적용, 재시도 간 동일
- [ ] 토스 환불 실패 시 롤백하지 않고 forward(재시도/대기)
- [ ] 위 테스트 3케이스 통과
- [ ] 컴파일 + 기존 결제/취소 흐름 회귀 통과

---

## 7. 참고 — 이력서 문장 (구현 완료 후)

> 외부 PG(토스)와 로컬 DB 사이의 분산 트랜잭션을 보상(Saga) 패턴으로 재설계 — 외부 환불을 로컬 상태 확정 이후로 옮기고, 타임아웃 모호성에 대응해 결정적 멱등키 기반 forward recovery(at-most-once 환불)로 구현. 실패 주입 테스트로 돈 손실·이중환불 0건 검증.

## 관련 문서

- [[C3_충전보상SAGA_구현명세]] — 충전과 환불 SAGA의 쌍 (동일 패턴, 반대 흐름)
