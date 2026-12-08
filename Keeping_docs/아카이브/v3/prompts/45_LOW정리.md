---
title: 세트 #45 — LOW 정리 4건 · qr-service + monolith
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# 세트 #45 — LOW 정리 4건 · qr-service + monolith

**소유**: 양쪽 · **선행**: #42, #43 · **난이도**: 낮음 · **근거**: 요청서 §4

---

## ⛔ 0. 절대 제약

| 금지 | |
|---|---|
| **빌드 실행** | `gradlew`·`docker build`·`docker compose` 를 **네가** 부르지 마라 |
| **테스트 실행** | 단위·통합 **돌리지 마라** |
| **서버 접근** | EC2·k6·Prometheus·DB 금지 |
| **`git` 쓰기** | 커밋·브랜치·푸시 금지 |
| **의존성 추가** | `build.gradle` 손대지 마라 |
| **DB 스키마 변경** | 🔴 마이그레이션 파일을 **만들지 마라** (§3-3 참조) |

**사람에게 질문하고 기다리지 마라.** 판단이 갈리면 안전한 쪽으로 쓰고 워크로그에 남긴다.
`.java` 편집 시 훅이 자동으로 `compileJava` 를 돈다. 실패가 뜨면 즉시 고쳐라.
권한이 필요해 못 한 일은 `docs/v3/worklog/47_실행검증2_대기.md` 에 적어라.

---

## 1. 네 건, 판정은 이미 내려져 있다

코드기획AI 가 코드를 직접 읽고 판정했다 (오케스트레이션2 §7).
**판정을 뒤집지 마라.** 뒤집을 근거를 찾으면 **고치지 말고 워크로그에 적어라.**

| # | 항목 | 판정 |
|---|---|---|
| 1 | `approveLegacy()` `markDeclined` 롤백 버그 | **고친다** |
| 2 | `FundsService.paymentIntentRepository` 죽은 의존성 | **삭제한다** |
| 3 | `customer_pin_auth.lastVerifyAt` | **유지한다 + 주석만** |
| 4 | qr 클라이언트측 지표가 URI 템플릿이 아니다 | **고친다** |

---

## 2. §3-1 — `approveLegacy()` 의 `markDeclined` 롤백

### 문제

`approveLegacy()`(=`split-transaction=false` 폴백 경로)에서:

```java
if (!pinOk) {
  intent.markDeclined(now);
  intentRepository.save(intent);
  throw new CustomException(ErrorCode.PIN_INVALID);   // ← 같은 @Transactional 안
}
```

`CustomException` 이 `RuntimeException` 이므로 **`@Transactional` 기본 롤백 정책에 걸려
`markDeclined` 가 되돌아간다.** intent 는 `PENDING` 으로 남고 멱등 슬롯도 `IN_PROGRESS` 로 남는다.

### 고치는 법 — **새 인프라를 만들지 마라**

`ApproveTransactionHelper.finalizeDeclined(intentId, idemSlotId)` 가 **이미 `REQUIRES_NEW` 로 존재한다.**
세트 #31 이 만들었고 `approveSplit()` 이 쓰고 있다. **그걸 재사용해라.**

```java
if (!pinOk) {
  approveHelper.finalizeDeclined(intent.getIntentId(), slotId);   // 별도 TX 에서 커밋
  throw new CustomException(ErrorCode.PIN_INVALID);
}
```

주의:
- `approveHelper` 가 `approveLegacy` 가 있는 클래스에 **이미 주입돼 있는지** 확인해라. 있으면 그대로 쓴다
- **`@Transactional(noRollbackFor = ...)` 로 풀지 마라.** 그러면 그 트랜잭션의 **다른 변경까지** 커밋된다
- 토큰 검증 실패 경로에도 같은 문제가 있으면 같이 고쳐라
- **`approveSplit()` 은 건드리지 마라.** 이미 옳다

### 왜 폴백 경로를 고치나

`split-transaction=false` 는 **운영 폴백으로 남는다** (인프라 인계 §7-3).
**고장 난 폴백은 폴백이 아니다.** 장애 상황에서 켰을 때 DECLINED 가 사라지면 그게 2차 장애다.


### V2-7. ⚠️ 이 저장소에서 **실제로 터진** 함정 (오케스트레이션2 §4 원본)

| # | 함정 |
|---|---|
| T-4 | **시그니처 변경 후 호출부 누락** — `compileTestJava` 가 깨진다. **훅은 `compileJava` 만 돌아서 안 잡힌다.** 바꿨으면 `grep -rn "<메서드명>(" <서비스>/src` 로 **테스트까지** 전부 세어라 |
| T-5 | **DB ENUM·스키마 변경** — `ddl-auto=update` 는 기존 컬럼 타입을 안 바꾸고 운영은 `validate`. **이번 작업은 스키마를 안 건드린다.** 마이그레이션이 필요해지면 **멈추고 워크로그에 적어라** |
| T-6 | **테스트가 틀렸는데 코드를 고치는 것** — v2 에서 테스트가 클램프를 기대하고 코드는 예외를 던졌다. **코드가 옳았다.** "통과시키려고" 검증을 낮추지 마라 — **이번엔 보안 코드다** |

---

## 3. §3-2 — `FundsService` 죽은 의존성 삭제

`qr-service/.../domain/intent/service/FundsService.java`

```java
import com.ssafy.keeping.qr.domain.intent.repository.PaymentIntentRepository;   // 29행 근처
private final PaymentIntentRepository paymentIntentRepository;
```

**선언·주입되지만 본문 사용 0건**이다 (코드기획AI 가 `grep` 으로 확인).

- 필드와 import 를 **둘 다** 지운다
- `@RequiredArgsConstructor` 면 생성자가 자동으로 줄어든다. **수동 생성자면 파라미터도 지워라**
- **테스트에서 이 생성자를 부르고 있으면 같이 고쳐라.** 안 그러면 `compileTestJava` 가 깨진다
  → `grep -rn "new FundsService" qr-service/src/test` 로 먼저 확인해라

**지우기 전에 다시 한 번 `grep -n "paymentIntentRepository" <파일>` 해라.**
"사용 0건"이 틀렸으면 컴파일이 깨지고, 그게 이 세트에서 유일하게 위험한 지점이다.

---

## 4. §3-3 — `lastVerifyAt` 는 **유지한다**

요청서는 "제거 여부"를 물었다. **답은 유지다.**

| | |
|---|---|
| 현재 상태 | `PinAuthService:45` 가 빌더에서 `null` 을 넣는 것 외에 **읽는 곳도 쓰는 곳도 없다** |
| 제거 시 비용 | **DB 컬럼 삭제 → 마이그레이션 → 배포 순서 제약.** 운영은 `ddl-auto=validate` 다 |
| 제거 시 이득 | 컬럼 1개, `UPDATE` 감소 **0** (이미 안 쓰고 있다) |

**얻는 것보다 잃는 것이 크다.** v2 에서 ENUM 하나 추가하느라 배포 순서로 고생한 전례가 있다.

### 할 일 — 주석만

`CustomerPinAuth.java`:

```java
/**
 * 마지막 성공 검증 시각.
 *
 * <p>현재 읽는 곳이 없다. 성능 측정(result.md §4-6)에서 성공 경로의 불필요한 UPDATE 를
 * 제거하면서 갱신을 중단했다. 컬럼과 필드는 감사 목적으로 남긴다 —
 * 삭제하면 마이그레이션이 따라오고 운영 프로필은 ddl-auto=validate 다.
 * 다시 쓰려면 갱신 비용(결제당 UPDATE 1건)을 측정하고 시작하라.
 */
@Column(name = "last_verify_at")
private LocalDateTime lastVerifyAt;
```

**엔티티 필드·DB 컬럼·마이그레이션 파일 전부 그대로 둔다.**

---

## 5. §3-4 — qr 클라이언트측 지표를 URI 템플릿으로

### 문제

Micrometer 의 `http.client.requests` 메트릭이 **실제 경로**를 `uri` 태그로 남긴다:

```
/internal/wallets/2/stores/3/capture
/internal/wallets/7/stores/11/capture
...
```

지갑 × 매장 조합만큼 시리즈가 생긴다. **최대 10만 시리즈.**
`sum by (uri)` 집계가 불가능해지고 Prometheus 메모리를 먹는다.

### 원인 — 설정이 아니라 **호출부**다

`RestTemplate` 은 `exchange(url, ...)` 에 **완성된 문자열**을 받으면 템플릿을 알 수 없다.
지금 코드가 그렇다:

```java
String url = monolithUrl + "/internal/wallets/" + walletId + "/stores/" + storeId + "/balance";
restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), WalletBalanceResponse.class);
```

**설정을 바꿔서 고칠 수 없다. 호출부를 바꿔야 한다.**

### 고치는 법

```java
String url = monolithUrl + "/internal/wallets/{walletId}/stores/{storeId}/balance";
restTemplate.exchange(
    url, HttpMethod.GET, new HttpEntity<>(headers),
    WalletBalanceResponse.class,
    walletId, storeId);          // ← uriVariables
```

**대상 파일** (`qr-service/src/main/java/com/ssafy/keeping/qr/acl/`):

| 파일 | 비고 |
|---|---|
| `WalletClient.java` | 가장 많다. `{walletId}`·`{storeId}` 조합 |
| `CustomerClient.java` | `{customerId}` |
| `StoreClient.java` | `{storeId}` |
| `MenuClient.java` | `{storeId}`·`{menuId}` |
| `NotificationClient.java` | 경로에 변수가 없으면 **건드리지 마라** |

**규칙**
1. **경로 변수만** 템플릿으로 바꾼다
2. **쿼리 파라미터도** 템플릿으로 넘겨라 — `?idempotencyKey={key}` + 변수.
   문자열 연결은 **URL 인코딩도 안 된다.** `WalletClient.checkPayment` 가 그렇다
3. `monolithUrl` 자체(호스트)는 그대로 문자열 연결한다. 그건 시리즈를 늘리지 않는다
4. **`@CircuitBreaker`/`@Retry` 의 `fallbackMethod` 시그니처를 건드리지 마라.**
   메서드 파라미터가 바뀌면 폴백이 조용히 안 잡힌다. **파라미터는 그대로 두고 URL 조립만 바꾼다**
5. 경로 변수가 **없는** 호출은 그대로 둔다

### 검증 (읽기로만)

```
grep -rn 'monolithUrl + "' qr-service/src/main/java/com/ssafy/keeping/qr/acl/
```

남은 것 중 **경로 변수를 문자열로 잇는 것이 0건**이어야 한다.

### 테스트

기존 클라이언트 테스트(`*ClientContractTest` 등)가 URL 문자열을 검증하고 있으면 **같이 고쳐라.**
`MockRestServiceServer` 는 **최종 확장된 URL** 로 매칭하므로 대부분 그대로 통과한다.
`grep -rn "ClientContractTest\|MockRestServiceServer" qr-service/src/test` 로 먼저 확인해라.

---

## 6. 완료 기준 — "코드가 이렇게 바뀌었다"

- [ ] `approveLegacy()` 의 PIN/토큰 실패 경로가 **`finalizeDeclined`(REQUIRES_NEW)** 를 쓴다
- [ ] `noRollbackFor` 를 쓰지 않았다. `approveSplit()` 은 변경 0건
- [ ] `FundsService` 에서 `PaymentIntentRepository` **필드·import·생성자 파라미터**가 사라졌다
- [ ] `lastVerifyAt` 는 **필드·컬럼 그대로**, 근거 주석만 추가됐다
- [ ] 마이그레이션 파일 **신규 0건**
- [ ] `acl/` 의 경로 변수가 **전부 `{var}` + uriVariables** 로 바뀌었다
- [ ] `fallbackMethod` 시그니처 **변경 0건**
- [ ] `build.gradle` 변경 0건

---

## 7. 워크로그 — `docs/v3/worklog/45_LOW정리.md`

담을 것:

1. 4건 각각: **판정 / 실제로 한 것 / 안 한 것과 그 이유**
2. §3-4 에서 **바꾼 호출 개수**와 `grep` 검증 결과
3. 테스트를 같이 고쳤다면 그 목록
4. 훅 컴파일 결과
5. **판정을 뒤집을 근거를 찾았다면** — 고치지 말고 여기에 적어라
