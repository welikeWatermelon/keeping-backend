---
title: 세트 #45 — LOW 정리 4건 워크로그
tags: [아카이브, worklog]
created: 2026-12-06
updated: 2026-12-06
---

# 세트 #45 — LOW 정리 4건 워크로그

## 1. `approveLegacy()` markDeclined 롤백 버그 (판정: 고친다)

**실제로 한 것:**

`PaymentIntentService.approveLegacy()` 내에서 `@Transactional` 안의 `markDeclined` + `save` + `throw RuntimeException` 으로 인해 DECLINED 가 롤백되던 버그를 수정했다. 세 곳 모두 `approveHelper.finalizeDeclined(intent.getIntentId(), slot.getId())` 로 교체:

1. PIN 토큰 검증 실패 경로 (line ~398): `intent.markDeclined` + `save` 제거 → `approveHelper.finalizeDeclined`
2. PIN HTTP 검증 실패 경로 (line ~406): 동일
3. 자금 부족(funds insufficient) 경로 (line ~423): 동일

`approveHelper.finalizeDeclined()` 는 `REQUIRES_NEW` 전파로 별도 TX 에서 커밋하므로 이후 예외가 발생해도 DECLINED 상태가 보존된다.

**안 한 것:**

- `approveSplit()` 변경 0건 (이미 올바르게 `finalizeDeclined` 사용 중)
- `noRollbackFor` 사용하지 않음
- policy violation 경로(`!funds.isPolicyOk()`)는 레거시에서 `markDeclined` 를 호출하지 않았으나 `approveSplit` 은 호출한다. 기존 비대칭이며 이번 판정 범위 밖이므로 건드리지 않았다.

## 2. `FundsService` 죽은 의존성 삭제 (판정: 삭제한다)

**실제로 한 것:**

`FundsService.java` 에서 사용되지 않는 `PaymentIntentRepository` 의 import (line 10)와 필드 선언 (line 29) 을 삭제했다. `@RequiredArgsConstructor` 이므로 생성자가 자동으로 줄어든다.

**검증:**

- `grep -rn "new FundsService" qr-service/src/test` → 0건 (테스트에서 직접 생성자 호출 없음)
- `grep -n "paymentIntentRepository" FundsService.java` → 삭제 후 0건

## 3. `lastVerifyAt` 유지 + 주석 (판정: 유지한다)

**실제로 한 것:**

`monolith/.../auth/pin/model/CustomerPinAuth.java` 의 `lastVerifyAt` 필드에 근거 주석(Javadoc)을 추가했다. 엔티티 필드, DB 컬럼 그대로 유지. 마이그레이션 파일 신규 0건.

**안 한 것:**

- 필드 삭제, 컬럼 삭제, 마이그레이션 파일 생성 일체 없음

## 4. qr 클라이언트측 지표 URI 템플릿 전환 (판정: 고친다)

**실제로 한 것:**

`qr-service/src/main/java/com/ssafy/keeping/qr/acl/` 하위 4개 파일에서 경로 변수를 문자열 연결하던 것을 URI 템플릿 + `uriVariables` 방식으로 전환. 총 **12개 호출** 수정:

| 파일 | 메서드 | 변경 |
|---|---|---|
| `WalletClient.java` | `getBalance` | `{walletId}`, `{storeId}` |
| `WalletClient.java` | `capture` | `{walletId}`, `{storeId}` |
| `WalletClient.java` | `checkPayment` | `{idempotencyKey}` (쿼리 파라미터) |
| `WalletClient.java` | `refund` | `{walletId}` |
| `WalletClient.java` | `checkPaymentForRecovery` | `{idempotencyKey}` (쿼리 파라미터) |
| `WalletClient.java` | `refundForRecovery` | `{walletId}` |
| `CustomerClient.java` | `getCustomer` | `{customerId}` |
| `CustomerClient.java` | `verifyPin` | `{customerId}` |
| `StoreClient.java` | `fetchFromMonolithDirect` | `{storeId}` |
| `StoreClient.java` | `fetchFromMonolithAndCache` | `{storeId}` |
| `MenuClient.java` | `fetchSingleFromMonolithDirect` | `{menuId}` |
| `MenuClient.java` | `fetchSingleFromMonolithAndCache` | `{menuId}` |

**건드리지 않은 호출 (경로 변수 없음):**

- `MenuClient`: `/internal/menus/batch` (POST, body 로 ID 전달) x2
- `NotificationClient`: `/internal/notifications/send`
- `CacheWarmingService`: `/internal/stores/all`, `/internal/menus/all`

**grep 검증 결과:**

`grep -rn 'monolithUrl + "' acl/` 에서 남은 것 중 경로 변수를 문자열로 잇는 것 **0건**. 남은 것은 전부 `{var}` 템플릿이거나 경로 변수가 없는 고정 경로.

**fallbackMethod 시그니처 변경 0건.** 메서드 파라미터는 그대로이고 URL 조립만 바꿨다.

**테스트:**

- `StoreClientContractTest` — WireMock `urlEqualTo("/internal/stores/1")` 로 확장된 URL 을 매칭하므로 변경 불필요.
- 그 외 `ClientContractTest`/`MockRestServiceServer` 사용 테스트 없음.

## 5. 판정 외 발견 사항

`approveLegacy()` line ~380 의 `markExpired` + `save` + `throw PAYMENT_INTENT_EXPIRED` 도 같은 롤백 버그 패턴이다. `transactionTemplate` 안에서 RuntimeException 을 던지므로 만료 표시가 롤백된다. `approveSplit` 에서는 `prepareApproval`(TX-A, `REQUIRES_NEW`) 안에서 처리되므로 커밋이 보장된다. 그러나 `finalizeExpired` 같은 헬퍼가 없고, 지시서가 "새 인프라를 만들지 마라"이므로 이번에 고치지 않았다. 후속 세트에서 `ApproveTransactionHelper` 에 `finalizeExpired` 를 추가하거나, 레거시 경로 자체를 제거하는 것을 권장한다.

## 6. 훅 컴파일 결과

빌드/테스트 실행 금지 제약으로 직접 확인 불가. `.java` 편집 시 훅이 자동으로 `compileJava` 를 돈다.

## 7. build.gradle 변경 0건, 마이그레이션 파일 신규 0건
