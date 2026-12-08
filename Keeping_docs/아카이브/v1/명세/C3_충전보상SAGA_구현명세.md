---
title: C3 충전 보상 Saga 구현 명세 (코딩 에이전트용)
tags: [아카이브, 명세]
created: 2026-12-06
updated: 2026-12-06
---

# C3 충전 보상 Saga 구현 명세 (코딩 에이전트용)

> C4와 동일한 워크플로: 이 명세대로 **구현 + 컴파일 + 테스트**. 설계 결정은 끝났다.
> **C4(환불)와 방향이 반대다 — C3는 backward recovery(취소해서 되돌림).**

---

## 0. 목적

`PrepaymentService.confirmPayment`의 "토스 결제 성공 후 DB 적립 실패 시, 보상(`markAsFailed`)이 `@Transactional` 롤백에 먹혀 예약이 PENDING으로 stuck + 카드는 청구됐는데 포인트 없음" 버그(C3)를 **보상(Saga) 패턴**으로 수정.

## 1. 현재 버그

**파일:** `monolith/src/main/java/com/ssafy/keeping/domain/charge/service/PrepaymentService.java` (클래스 레벨 `@Transactional`)

`confirmPayment` 흐름:
- 예약 비관락 조회(`findByOrderIdWithLock`) → 검증(소유권/금액/만료) → 멱등성(COMPLETED→replay) → `findOrCreateIndividualWallet`
- (step 8) 토스 confirm — 실패 시 `markAsFailed` + throw
- (step 9, try) `savePaymentAndPoints`(Transaction+Lot 적립) → `markAsCompleted` → save → return
- (step 9, catch) `compensatePayment`(토스 cancel) + `reservation.markAsFailed()` + save → **throw `PAYMENT_CONFIRM_FAILED`**

**버그 메커니즘:**
1. 메서드가 `@Transactional`이고 catch에서 re-throw → 트랜잭션 **rollback-only** → catch의 `markAsFailed()` save가 **롤백** → 예약이 PENDING으로 stuck
2. 보상(토스 cancel)이 롤백되는 트랜잭션 안에서 호출됨 + **예약 비관락을 토스 네트워크 호출 내내 점유**
3. 결과: 카드 청구됨 + 포인트 없음 + 예약 PENDING(실패 기록조차 안 남음). compensate 실패 시 swallow.

## 2. 방향 — C4와 반대 (backward recovery)

- 환불(C4): **forward** (재시도해서 완료) — 고객이 받을 돈이라 abort 불가
- 충전(C3): **backward** (취소해서 되돌림) — 미완성 충전은 없던 일로. **적립 실패 → 토스 결제 취소(환불) + 예약 FAILED**

## 3. 목표 설계 (orchestrator + phase 분리, C4 미러)

`confirmPayment` = **saga 오케스트레이터 (NOT @Transactional)**. 토스 호출을 락/트랜잭션 밖으로 빼고, 보상을 독립 커밋시킨다.

- **Phase A** (`@Transactional` 별도 빈): 예약 비관락 조회 + 검증 + 멱등성(COMPLETED면 replay 반환) + `findOrCreateIndividualWallet`. 커밋(**락 해제**). → 토스 호출 전에 락을 푼다.
- **토스 confirm** (트랜잭션 밖, 외부): paymentKey 기반이라 토스가 중복 confirm을 막음. 비성공/예외 → 예약 FAILED(별도 tx) + `PAYMENT_CONFIRM_FAILED` throw.
- **Phase B** (`@Transactional` 별도 빈): 예약 **재-비관락 + COMPLETED 재확인(멱등)** → 적립(Transaction+Lot+balance) + `markAsCompleted`. 커밋.
- **Phase B(적립) 실패 시 → 보상** (`@Transactional(REQUIRES_NEW)` 별도 빈): **토스 cancel(멱등키 `cancel:{paymentKey}` — C4에서 이미 적용됨) + 예약 `markAsFailed`**. **독립 커밋(롤백 안 먹힘).** ← C3 핵심 수정.

## 4. 구현 항목 (파일별)

1. `PrepaymentService.confirmPayment`: 오케스트레이터로 리팩터. 클래스 레벨 `@Transactional` 제거(또는 메서드별 재배치). 다른 메서드(reserve 등)에 필요한 `@Transactional`은 메서드 레벨로 유지.
2. 새 빈 `PrepaymentConfirmService` (또는 유사): `prepareConfirm(...)`(Phase A, `@Transactional`), `creditPoints(...)`(Phase B, `@Transactional`, 재-비관락+COMPLETED 재확인).
3. 새 빈 `PrepaymentCompensationService`: `@Transactional(propagation = REQUIRES_NEW)` `compensate(Long reservationId, String paymentKey, String reason)` — 토스 cancel + 예약 markAsFailed, 독립 커밋.
4. 토스 confirm 비성공/예외 처리: 예약 FAILED(별도 tx) + throw.
5. (필요시) `StubTossPaymentClient.confirmPayment`에도 실패 주입 토글 추가 (현재 cancel에만 FORCE_FAIL/FORCE_TIMEOUT 있음). 충전 confirm 실패 케이스 테스트용. 예: orderName/orderId에 마커는 부적절하니, 별도 프로퍼티나 confirm 요청에 마커 전달이 어려우면 **케이스 2/3은 Mockito 단위테스트로 대체** (tossClient.confirmPayment를 mock).

## 5. 주의사항 (함정)

1. **@Transactional 자가호출 무효** → Phase A / Phase B / 보상 **모두 별도 빈**.
2. **REQUIRES_NEW 데드락 회피** — 보상이 예약 행을 수정하는데, 오케스트레이터가 그 행에 비관락을 들고 있으면 REQUIRES_NEW와 데드락. **그래서 오케스트레이터는 non-@Transactional, 락은 각 Phase 안에서만 잡고 푼다.**
3. **동시성** — Phase A에서 락을 풀므로, Phase B에서 **예약 재-비관락 + COMPLETED 재확인** 필수(이미 처리됐으면 replay). 토스 confirm은 paymentKey로 토스가 중복 방지.
4. **보상 토스 cancel은 멱등키 필수** — C4의 `RealTossPaymentClient`가 `Idempotency-Key: cancel:{paymentKey}` 자동 적용함을 확인.
5. **부분 적립 정리** — Phase B 적립 실패 시 부분 저장(Transaction/Lot)은 Phase B 트랜잭션 롤백으로 정리됨. 보상(예약 FAILED)은 별도 tx라 살아남음.

## 6. 테스트 계획

- 셋업: `TOSS_MODE=stub`로 reserve → confirm.
- **케이스 1 (정상충전):** confirm → 적립(Transaction+Lot) + 예약 COMPLETED. DB 검증.
- **케이스 2 (토스 confirm 실패):** tossClient.confirmPayment가 실패 응답 → 예약 FAILED, 적립 안 됨, 포인트 0. (Mockito 단위테스트 권장)
- **케이스 3 (적립 실패 → 보상): C3 핵심.** Phase B의 적립(creditPoints)을 강제 실패(Mockito로 repo.save가 throw) → **보상 빈이 호출되어 토스 cancel + 예약 FAILED**가 **별도 tx로 커밋(롤백 안 됨)** 확인. 부분 적립 정리됨 확인.
- **(동시성)** 같은 orderId 동시 confirm → 적립 1회, 토스 confirm 1회, 이중 적립 0.

## 7. 인수 기준 (DoD)

- [ ] "카드 청구됐는데 포인트 없고 예약 PENDING으로 stuck" 경로 제거
- [ ] 적립 실패 시 보상(토스 cancel + 예약 FAILED)이 **별도 tx로 commit**(외부 롤백에 안 먹힘)
- [ ] 외부 토스 호출이 예약 비관락 **밖**에서 실행
- [ ] 보상 토스 cancel에 결정적 멱등키 적용 (`cancel:{paymentKey}`)
- [ ] backward recovery(적립 실패 → 충전 취소) 동작
- [ ] 테스트 케이스 통과 + 컴파일 + 기존 충전/취소 회귀 통과

## 8. 이력서 문장 (완료 후)

> 충전(결제) 흐름의 분산 트랜잭션을 보상(Saga)으로 재설계 — 외부 PG 결제 성공 후 적립 실패 시, 결제를 멱등 취소하고 예약을 실패 처리하는 backward recovery를 별도 트랜잭션으로 구현해 "카드 청구됐으나 포인트 미적립" stuck 상태를 제거. (환불 C4의 forward recovery와 대비되는 방향 설계)

## 관련 문서

- [[C4_환불SAGA_구현명세]] — 충전과 환불 SAGA의 쌍 (동일 패턴, 반대 흐름)
- [[14-saga-pattern-and-recovery]] — SAGA 구현 명세와 패턴 설계의 관계
