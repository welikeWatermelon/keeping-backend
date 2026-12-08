---
title: 세트 #48 — markExpired 롤백 버그 수정 + #46 판정 정정
tags: [아카이브, worklog]
created: 2026-12-06
updated: 2026-12-06
---

# 세트 #48 — markExpired 롤백 버그 수정 + #46 판정 정정

작성: 2026-08-23

---

## 0. #46 정적검증 판정 정정 (O-2)

**#46 워크로그(`46_정적검증2.md` §관찰 사항 O-2)의 판정을 정정한다.**

| | 내용 |
|---|---|
| 원래 판정 | 등급 **낮음** · 위치 `PaymentIntentService.java approveLegacy ~380` · 제안 "레거시 경로가 폴백용이므로 **우선순위 낮음**" |
| 정정 후 판정 | 등급 **중간(운영 경로 영향)** · 위치 **2곳** — `PaymentIntentService.approveLegacy` **와** `ApproveTransactionHelper.prepareApproval` |

### 정정 근거

원래 판정은 이 버그가 **레거시(폴백) 경로에만** 있다고 봤다. 사실이 아니다.

1. **같은 패턴이 분리 경로(TX-A)에도 있었다.**
   `ApproveTransactionHelper.prepareApproval()` 안에서도
   `intent.markExpired(now)` + `intentRepository.save(intent)` 직후
   `throw new CustomException(PAYMENT_INTENT_EXPIRED)` 를 하고 있었다.
   `prepareApproval` 은 `@Transactional(propagation = REQUIRES_NEW)` 이므로
   예외가 나가면 **그 트랜잭션이 통째로 롤백**되고 EXPIRED 전이는 사라진다.
   #46 은 `approveLegacy` 만 지목했고 이 두 번째 발생 지점을 놓쳤다.

2. **분리 경로가 기본값이다 (= 운영 경로다).**
   `payment.approve.split-transaction` 의 기본값은 **`true`** 이고
   `PaymentIntentService.approve()` 는 이 값이 true 면 `approveSplit()` →
   `approveHelper.prepareApproval()` 로 간다.
   즉 이 버그는 "폴백에만 있는 문제"가 아니라 **평상시 운영 경로에서 그대로 발생**한다.

3. **결과적 영향**: 만료된 intent 로 승인을 시도하면 호출자는 `PAYMENT_INTENT_EXPIRED` 를
   받지만 DB 의 intent 는 **PENDING 그대로 남는다.** 그리고 PENDING + `expires_at < now` 는
   `PaymentIntentRepository.findRecoveryTargets` 의 복구 대상 조건이라,
   만료 건이 복구 스케줄러(10초 주기)에 **계속 재진입**해 `retry_count` 를 올리고
   monolith 로 결제 조회 호출을 반복한다. 부하 상황에서 이 낭비가 누적된다.

4. 참고로 #45 는 같은 패턴의 `markDeclined` 를 이미 "고친다"로 판정해
   `finalizeDeclined` 를 도입했다. **동일 구조의 결함을 상태값만 다르다고
   다르게 등급 매긴 것**이 이번 오판의 실질적 원인이다.

> 재발 방지: "폴백 경로라서 우선순위 낮음" 판정을 내리기 전에
> **해당 플래그의 기본값을 먼저 확인할 것.** `split-transaction` 처럼
> 기본이 켜져 있으면 그 경로가 곧 운영 경로다.

---

## 1. markExpired 롤백 버그 수정 (판정: 고친다)

### 실제로 한 것

`ApproveTransactionHelper` 에 `finalizeExpired(Long intentId, Long idemSlotId)` 를 추가했다.
`finalizeDeclined` 와 **같은 구조**다 — `@Transactional(propagation = REQUIRES_NEW)`,
PENDING 이 아니면 스킵(중복 처리 방지), 상태 전이만 하고 **예외는 던지지 않는다.**
예외는 커밋 이후 호출자가 던진다.

적용한 곳은 **두 경로 모두**다.

**(1) 레거시 경로 — `PaymentIntentService.approveLegacy()`**

```
intent.markExpired(now); intentRepository.save(intent); throw ...
→ approveHelper.finalizeExpired(intent.getIntentId(), slot.getId()); throw ...
```

`transactionTemplate` 이 잡은 바깥 트랜잭션은 예외로 롤백되지만
`finalizeExpired` 는 REQUIRES_NEW 로 먼저 커밋되므로 EXPIRED 가 보존된다.
(#45 가 `finalizeDeclined` 에 쓴 것과 동일한 처리)

**(2) 분리 경로 — `ApproveTransactionHelper.prepareApproval()` + `approveSplit()`**

`prepareApproval` 은 같은 빈의 메서드를 자기 자신이 호출하면(self-invocation)
Spring AOP 프록시를 타지 않아 `REQUIRES_NEW` 가 적용되지 않는다.
따라서 **TX-A 안에서는 전이도 예외도 하지 않고**, `ApprovePhaseAResult` 에
`expired` 플래그만 세워 정상 커밋한다.
`approveSplit()` 이 `phaseA.isExpired()` 를 보고
`approveHelper.finalizeExpired(...)` (다른 빈 → 프록시 적용) 를 호출한 뒤
`PAYMENT_INTENT_EXPIRED` 를 던진다.

이는 "실패 상태 전이는 별도 TX 에서 커밋하고, 예외는 TX 밖에서 던진다" 는
`finalizeDeclined` 의 기존 규약과 정확히 같다.

### 변경 파일

| 파일 | 변경 |
|---|---|
| `qr-service/.../intent/service/ApproveTransactionHelper.java` | `finalizeExpired` 추가, `prepareApproval` 만료 분기를 플래그 반환으로 교체, 클래스 Javadoc 보강 |
| `qr-service/.../intent/dto/ApprovePhaseAResult.java` | `expired` 필드 추가 (기본 false) |
| `qr-service/.../intent/service/PaymentIntentService.java` | `approveLegacy` 만료 분기 → `finalizeExpired`, `approveSplit` 에 만료 처리 블록 추가 |
| `qr-service/src/test/.../ApproveSplitTransactionTest.java` | T-10(분리 경로) · T-11(레거시 경로) 추가 |

### 부수 효과 (의도한 것)

만료 확정 시 **멱등 슬롯은 `IN_PROGRESS` 로 남는다.**
- 이전: `prepareApproval` 이 예외를 던져 TX-A 가 롤백 → 슬롯 생성까지 취소됨
- 이후: TX-A 가 커밋되므로 슬롯이 남고, `cleanupStalledInProgress`(5분)가 정리한다

이는 `finalizeDeclined` 가 이미 채택한 동작과 동일하다(실패 응답은 스냅샷으로 저장하지 않는다).
같은 멱등키로 즉시 재시도하면 `202 + Retry-After` 를 받는다는 뜻이며,
DECLINED 경로에서 이미 받아들인 트레이드오프다.

### 안 한 것

- `PaymentIntent.markExpired()` 시그니처·본문 변경 0건
- `noRollbackFor` 사용 0건
- 복구 스케줄러(`PaymentRecoveryService`) 변경 0건
- `expirePendingIntents` 배치 연결 0건 (§2 참조)

### 검증

- 빌드·테스트 실행 **안 함** (이번 작업의 제약: gradle/docker 실행 금지).
  아래 테스트는 **작성만 했고 실행하지 않았다.**

| # | 시나리오 | 기대 |
|---|---|---|
| T-10 | split 경로, TX-A 가 만료 감지 | `finalizeExpired(INTENT_ID, IDEM_SLOT_ID)` 1회 호출 + `PAYMENT_INTENT_EXPIRED`, PIN·자금·TX-B 미호출 |
| T-11 | legacy 경로(`split-transaction=false`), 만료 intent | `finalizeExpired` 1회 호출 + `PAYMENT_INTENT_EXPIRED`, `intentRepository.save` 미호출 |

- 사람이 실행할 명령: `(cd qr-service && ./gradlew test --tests '*ApproveSplitTransactionTest')`

---

## 2. `expirePendingIntents` 죽은 코드 (판정: 손대지 않는다)

`PaymentIntentRepository.expirePendingIntents(now)` 는 정의만 있고 **호출부가 0건**이다.
스케줄러에 연결하지 **않았다.** 근거:

1. **복구 로직과 정면으로 충돌한다.**
   `findRecoveryTargets` 는 `status = PENDING AND expires_at < now` 를 복구 대상에 포함한다.
   `expirePendingIntents` 를 주기적으로 돌리면 이 조건에 걸리는 행이 EXPIRED 로 바뀌어
   **복구 대상 집합에서 사라진다.**
2. 그 행들이 복구 대상인 데는 이유가 있다. approve 도중 프로세스가 죽거나 응답이 유실되면
   monolith 쪽에서는 자금이 이미 캡처됐는데 qr 쪽 intent 는 PENDING 으로 남을 수 있다.
   복구 스케줄러는 monolith 에 실제 결제 여부를 물어보고(`checkPaymentForRecovery`)
   필요하면 환불한다. 배치로 먼저 EXPIRED 를 찍어버리면 **이 확인이 영영 일어나지 않는다.**
   즉 최악의 경우 "돈은 빠져나갔는데 만료 처리된 결제"가 조용히 남는다.
3. 따라서 이 메서드를 살리려면 "복구 확인이 끝난 건만 만료시킨다"는 조건이 추가로 필요하고,
   그건 스케줄러 한 줄 연결이 아니라 복구 설계 변경이다. **이번 범위 밖.**

**보고만 한다. 삭제도 하지 않았다** (삭제 금지 제약). 처리 방향은 사람이 결정할 사항:
(a) 그대로 둔다, (b) 복구 완료 조건을 추가한 뒤 스케줄러에 연결한다,
(c) 죽은 코드로 확정하고 제거한다.

---

## 3. `PinTokenRequest.intentPublicId` UUID 형식 검증 (판정: 필드 유지 + 형식만 검증)

#46 §"판단이 갈리는 것" 에서 보류됐던 건이다. **필드는 그대로 허용**하고
(세션 토큰 경로가 이 값의 부재로 분기하므로 제거하면 안 된다)
**값이 들어온 경우에만 UUID 형식을 강제**하도록 했다.

- `PinTokenRequest.intentPublicId` 에 `@Pattern` 추가.
  정규식은 빈 문자열/공백을 허용한다(`^\s*$|^<uuid>$`) — `null` 은 `@Pattern` 이 원래 통과시킨다.
  즉 **세션 토큰 경로(값 없음)는 기존 그대로 동작**한다.
- `PinTokenController.verifyAndIssueToken` 파라미터에 `@Valid` 추가.
  이 컨트롤러에는 `@Valid` 가 없어서 애노테이션만 달면 검증이 걸리지 않았다.
- 위반 시 `GlobalExceptionHandler` 의 `MethodArgumentNotValidException` 핸들러가
  `400` + `"intentPublicId: intentPublicId는 UUID 형식이어야 합니다."` 를 반환한다.
  프로젝트의 기존 검증 방식(`CustomerProfileUpdateRequest` 등)과 동일한 패턴이다.

**남는 것**: 형식이 맞아도 **실재하는 intent 인지는 여전히 검증하지 않는다.**
monolith 는 payment DB 를 모르므로 확인할 방법이 없다(#46 이 지적한 그대로).
현재 방어선은 qr-service 검증측의 `intentPublicId` 일치 검사와 `sub` 검사다.
이 부분은 판정 유지 — 사람 결정 사항으로 남긴다.

---

## 3.5 재검토에서 나왔지만 손대지 않은 것 (범위 밖 · 사람 판단)

빌드를 못 돌리는 대신 변경분을 정적으로 재검토했다. 컴파일을 깨는 문제는 없었다.
아래는 **발견했지만 이번 범위 밖이라 고치지 않은 것**들이다.

| # | 위치 | 내용 | 왜 안 고쳤나 |
|---|---|---|---|
| 1 | `approveLegacy` 만료 분기 | `REQUIRES_NEW` 호출이 `transactionTemplate` 트랜잭션 **안에서** 일어나 커넥션을 2개 잡는다. 풀 포화 시 self-deadlock 소지 | #45 가 도입한 `finalizeDeclined` 3개 호출부가 **이미 똑같은 구조**다. 여기만 바꾸면 비대칭이 생긴다. 레거시는 기본값이 아니다(`split-transaction=true`) |
| 2 | 만료 검사가 **소유자 검사보다 먼저** (`prepareApproval`, `approveLegacy` 양쪽) | 인증된 비소유자가 남의 만료 intent 를 EXPIRED 로 **확정시킬 수 있게 됐다**(이전엔 롤백돼서 안 남음). 응답도 403 이 아니라 410 | 이미 만료된 건의 EXPIRED 전이라 실질 피해가 없고(만료 intent 는 소유자도 승인 불가), 응답 코드 변경은 API 계약 변경이다. **순서를 바꿀지 사람이 결정할 것** |
| 3 | `PaymentIntent.markExpired(LocalDateTime now)` | 인자 `now` 를 쓰지 않아 만료 시각이 기록되지 않는다(`declinedAt`/`canceledAt` 과 비대칭) | 기존 결함. 다만 이번 수정으로 **전이가 실제로 남게 되었으므로** 이제 타임스탬프 부재가 의미를 갖는다. 컬럼 추가 = 스키마 변경(`ddl-auto=validate`)이라 별도 세트 |
| 4 | `finalizeExpired` 의 `idemSlotId` 파라미터 미사용 | `finalizeDeclined` 와 동일 (대칭성·로깅 목적) | 슬롯을 DONE 으로 닫으면 재시도가 만료 intent 를 **성공 응답으로 replay** 하게 된다(`replayFromSlot` → `rebuildFromResource`). 닫지 않는 것이 맞다 |
| 5 | 빌드 게이트 | 두 모듈 모두 spotless `googleJavaFormat()` 적용. `ApproveTransactionHelper` / `ApprovePhaseAResult` / `ApproveSplitTransactionTest` 는 **원래부터** 4-space 라 `./gradlew build` 의 `spotlessCheck` 가 걸릴 수 있다 | 기존 상태. 이번 변경은 각 파일의 기존 들여쓰기를 따랐다. 커밋 전 `./gradlew spotlessApply` 를 돌릴지 사람이 결정 |

---

## 4. 후속 처리 필요 (사람)

| # | 항목 | 상태 |
|---|---|---|
| 1 | `(cd qr-service && ./gradlew test)` 실행해 T-10/T-11 통과 확인 | 미실행 (제약) |
| 2 | `(cd monolith && ./gradlew test)` — `@Valid` 추가 영향 확인 | 미실행 (제약) |
| 3 | `47_실행검증2_대기.md` §6 의 결정 4번("markExpired 롤백 버그 — 미수정") 상태 갱신 | 이 워크로그로 대체됨 |
| 4 | `expirePendingIntents` 처리 방향 결정 | §2 참조 |
