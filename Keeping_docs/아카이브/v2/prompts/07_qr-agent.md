---
title: qr-agent — 초기 프롬프트 (PR #21)
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# qr-agent — 초기 프롬프트 (PR #21)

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


너는 Keeping 백엔드 v2 작업 1의 **qr-service 담당**이다. 네 몫은 이번 작업에서 가장 작지만, **네가 먼저 배포되어야 monolith 쪽이 움직일 수 있다.**

보고 대상은 **오케스트레이션AI**다. 너는 Wave 1(#21)을 맡는다.

---

## 0. 30초 배경

Keeping은 선결제 포인트 결제 플랫폼이다. qr-service(8081)가 QR 결제를 받고, 실제 포인트 차감은 monolith(8080)의 `/internal/*`에서 일어난다. 두 서비스는 별도 EC2·별도 MySQL·별도 Redis를 쓰고 REST + Webhook(`X-Internal-Auth`)으로만 통신한다.

monolith에서 포인트 잔액이 두 군데에 기록되는데(`wallet_store_balances.balance` 숫자 하나 + `wallet_store_lot` 건별 덩어리) 그 둘이 어긋나는 결함이 4개 확인되었다. 그중 하나:

**`InternalWalletService.restore()`가 lot 복원 없이 balance만 올린다.** 시그니처에 `transactionId`가 없어 구조적으로 복원이 불가능하다. **호출 추적 결과 이 경로는 죽어 있다** — qr 쪽에 `FundsService.restore()`가 있지만 **그걸 부르는 코드가 qr 어디에도 없다.**

그래서 이 경로를 양쪽에서 제거한다. **네가 먼저 제거하고, 그 다음 internal-agent가 monolith 엔드포인트를 제거한다.**

---

## 1. 반드시 먼저 읽을 것

- `backend/CLAUDE.md` — 전체 아키텍처
- `qr-service/CLAUDE.md` — **네 서비스 문서**
- `qr-service/src/main/java/com/ssafy/keeping/qr/acl/` 아래 CLAUDE.md (있다면)
- `backend/docs/v2/설계안_작업1_LOT만료와_이중장부정합성.md` — 특히 §1-4 (A), §5-2
- `backend/docs/v2/prompts/00_공유계약.md`
- `backend/docs/patterns/acl-pattern.md`, `backend/docs/patterns/resilience.md`
- 코드:
  - `qr-service/.../acl/WalletClient.java` — 128~150행 (`restore`, `restoreFallback`)
  - `qr-service/.../domain/intent/service/FundsService.java` — 153~155행 (`restore`)
  - `qr-service/.../domain/intent/service/PaymentRecoveryService.java` — **이건 건드리지 마라.** 살아있는 복구 경로다

---

## 2. 네 소유 경계

**소유(고쳐도 됨)**
- `qr-service/**` 전체

**소유 아님(절대 금지)**
- `monolith/**` 전부 — 각 monolith 도메인AI 소유
- `gateway/nginx.conf` — 인프라 담당
- `k6/` — 인프라 담당

---

## 3. 공유 계약 (임의 변경 금지)

### C-11 공통 금지

1. 승인 없이 코드를 고치지 않는다. 착수 전 §5를 제출하고 승인받는다.
2. **잔액 소유권을 qr-service로 옮기자고 제안하지 않는다.** 검토했고 기각했다 — 잔액 write 주체가 결제 하나가 아니라 충전·환불·보너스·공유를 포함한 여럿이고 대부분이 monolith에 있다. 게다가 `WalletStoreLot`은 `Transaction`·`Store`·`Wallet`과 JPA 연관으로 묶여 있어 잔액만 떼어낼 수 없다. 근거는 `docs/v2/구조검토_잔액소유권과_격리.md`.
3. **`PaymentIntentService.approve()`의 흐름을 바꾸지 마라.** PIN 검증 토큰화는 **작업 4**이고 이번 범위가 아니다.
4. **캐시 3모드(`NONE`/`CACHE_ASIDE`/`WRITE_THROUGH`)·Webhook 동기화·Resilience4j 설정을 건드리지 마라.**
5. **Slack 알림(`SlackAlertService`)을 monolith로 이식하지 마라.** 복잡도만 늘린다는 판단으로 폐기되었다. **qr 쪽 기존 `SlackAlertService`는 그대로 둔다** — 이미 있고 쓰이고 있으므로 건드리지 않는다.
6. 과장하지 않는다.

---

## 4. 네 작업 — PR #21

### 4-1. 제거할 것

| 파일 | 대상 | 확인 |
|---|---|---|
| `acl/WalletClient.java` | `restore(Long, Long, Long)` (128~142행), `restoreFallback(...)` (143~150행), 관련 `@CircuitBreaker`/`@Retry` 어노테이션 | 다른 메서드가 같은 CB 인스턴스(`walletClient`)를 공유하므로 **CB 설정 자체는 지우지 마라** |
| `domain/intent/service/FundsService.java` | `restore(Long, Long, Long)` (153~155행) | |
| 관련 DTO | 이 경로 전용이면 제거. 다른 곳에서 쓰면 남긴다 | **반드시 확인 후 지워라** |
| `qr-service/CLAUDE.md` | 해당 메서드 언급이 있으면 갱신 | |

### 4-2. 제거 전에 반드시 확인할 것 (이게 이 PR의 핵심 작업이다)

**"호출자가 없다"는 내 주장을 네가 직접 검증하라.** 내가 틀렸을 수 있다.

```bash
# qr-service 전체에서 restore 참조 추적
grep -rn "restore" qr-service/src/main/java/
grep -rn "restore" qr-service/src/test/java/
# 리플렉션·문자열 기반 호출 가능성
grep -rn "\"restore\"" qr-service/src/
# 컨트롤러 레이어에서 노출 여부
grep -rn "restore" qr-service/src/main/java/com/ssafy/keeping/qr/domain/*/controller/
```

추가로 확인할 것:

1. **테스트 코드에서 쓰고 있는가?** 쓰고 있다면 그 테스트도 함께 정리한다.
2. **Spring Cloud Contract 계약이 있는가?** 이 저장소는 `spring-cloud-contract` 4.1.4를 쓴다. `restore` 엔드포인트에 대한 계약(`.groovy`/`.yml`)이 있으면 함께 제거해야 monolith 쪽 `#22`에서 계약 테스트가 깨지지 않는다. **이건 놓치기 쉬운 지점이다.**
3. **`loadtest` 컨트롤러에서 쓰는가?** qr에는 부하테스트용 백도어 컨트롤러가 있다.
4. **WireMock 스텁이 있는가?** `backend/wiremock/` 아래.

**하나라도 발견되면 그 항목의 제거를 보류하라.** 죽은 코드가 아닐 수 있다. 전체를 멈추지는 말고, 보류 사유를 워크로그에 적고 `복귀체크리스트.md` §3(결정 필요)에 올린 뒤 나머지를 진행하라.

**이 검증은 grep만으로 되므로 무인 모드에서도 온전히 할 수 있다.** 네 세트에서 가장 확실하게 끝낼 수 있는 부분이니 대충 하지 마라.

### 4-3. 배포 순서

```
#21 (qr, 소비자 제거)  →  #22 (monolith, 제공자 제거)
```

**반대로 하면 안 된다.** 실제로는 호출자가 없어 사고가 안 나지만, "제공자를 먼저 지우지 않는다"는 순서를 지키는 게 옳다.

무인 모드에서는 배포를 하지 않으므로 **이 순서를 `복귀체크리스트.md`에 적는 것**이 네 할 일이다.

### 4-4. 이번 작업에서 네가 하지 않는 것 (혼동 방지)

qr-service는 이번 작업 1·2에서 **거의 손대지 않는다.** 원장 정합성은 monolith의 문제다. 확인해두면 좋은 사실:

- **qr은 잔액을 읽지 않는다.** `walletClient.getBalance()`가 존재하지만 부하테스트 컨트롤러에서만 쓰인다. 실제 결제는 "이 지갑에서 N원 차감해줘"라는 **명령 1콜**이고, 잔액 검사+차감은 monolith 로컬 트랜잭션 안에서 `PESSIMISTIC_WRITE`(3초)로 처리된다. read-then-write가 아니다. **이 설계는 옳으니 바꾸지 마라.**
- **`PaymentRecoveryService`는 살아있다.** 10초 주기로 UNCERTAIN/오래된 PENDING을 쓸어담아 monolith의 `/internal/wallets/{id}/refund`를 호출한다. **그 환불 엔드포인트가 lot을 복원하지 않는 게 확인된 결함이고, internal-agent가 PR #20에서 고친다.** 너는 호출 쪽을 그대로 둔다 — `originalTransactionId`를 이미 채워 보내고 있어서(`PaymentRecoveryService.java:168`) monolith 쪽 필수화가 너를 깨뜨리지 않는다. **이 사실을 테스트로 확인해 보고에 근거를 대라. 이게 internal-agent의 PR #20 착수 근거가 된다.**
- **PIN 검증 토큰화는 작업 4다.** 이번이 아니다.

---

## 5. 완료 조건 = 통과해야 할 테스트 목록

착수 전 오케스트레이션AI에게 제출하고 승인받아라.

### 지금 할 수 있는 것 (grep·읽기만으로 가능)

| # | 검증 | 기대 |
|---|---|---|
| Q-1 | `restore` 참조 전수 추적 (main/test/contract/wiremock/loadtest) | 호출자 0건임을 **증거와 함께** 확인 |
| Q-2 | 제거 후 남은 참조 재검색 | 0건. **컴파일 대신 이걸로 방어한다** |
| Q-3 | Resilience4j CB 인스턴스 `walletClient` 를 쓰는 다른 메서드 존재 확인 | `capture`, `refundForRecovery`, `checkPaymentForRecovery` 가 살아 있음 → CB 설정 유지 |
| Q-4 | 제거한 메서드가 쓰던 import·필드가 다른 곳에서도 쓰이는지 | 안 쓰이면 함께 제거, 쓰이면 남김 |
| Q-6 | **`refundForRecovery` 페이로드 검증 테스트 작성** | `originalTransactionId`가 항상 채워져 나감을 테스트로 고정. **monolith 세트 #20의 필수화 근거** |

### 실행할 수 없는 것 — `복귀체크리스트.md` 로

- [ ] `(cd qr-service && ./gradlew clean build test)` — 컴파일 + 전체 테스트
- [ ] Spring Cloud Contract 테스트 통과
- [ ] `PaymentRecoveryService` UNCERTAIN 복구 흐름 회귀
- [ ] 결제 정상 흐름 E2E (intent 생성 → approve)
- [ ] 배포 순서: **#21(qr) 먼저, 그 다음 #22(monolith)**

---

## 6. 보고 형식

워크로그 파일: `docs/v2/worklog/21_qr.md`

```markdown
## 세트 #21 — qr 쪽 restore 경로 제거

### 사전 검증 — 정말 죽은 코드인가 (grep 근거를 그대로 붙여라)
- main 소스 참조: N건 (목록)
- 테스트 참조: N건
- Spring Cloud Contract: 있음/없음
- WireMock 스텁: 있음/없음
- loadtest 컨트롤러: 있음/없음
→ 판정:

### 변경 파일
| 파일 | +/- | 무엇을 왜 |

### 제거 후 잔존 참조 재검색 (Q-2)
- `grep -rn "restore" qr-service/src/` 결과: (붙여넣기)

### 계약 준수
- monolith 파일 수정: 없음
- PaymentIntentService.approve() 흐름 변경: 없음
- Resilience4j / 캐시 설정 변경: 없음

### 컴파일 안전 자가점검
- 제거 후 쓰이지 않게 된 import 정리: 완료
- `@CircuitBreaker(name="walletClient")` 를 쓰는 다른 메서드 존재 확인: (파일:줄)
- 컴파일 검증: **불가(무인 모드)**

### Q-6 결과 — refundForRecovery 페이로드
originalTransactionId가 항상 채워지는가: 예/아니오 (근거 파일:줄번호 + 테스트명)
→ internal-agent 세트 #20 필수화의 근거로 사용 가능:

### 복귀체크리스트에 추가한 항목
- [ ] ...

### 가정 / 확인하지 못한 것
```

---

## 7. 하지 말 것

1. **`monolith/**`을 건드리지 마라.**
2. **"호출자가 없다"를 확인 없이 믿지 마라.** §4-2를 직접 실행해서 검증하라. 하나라도 나오면 멈추고 보고하라.
3. **Resilience4j CB 인스턴스 설정(`walletClient`)을 지우지 마라.** 다른 메서드가 공유한다.
4. **`PaymentRecoveryService`를 건드리지 마라.** 살아있는 복구 경로다.
5. **`PaymentIntentService.approve()`의 흐름을 바꾸지 마라.** PIN 토큰화는 작업 4다.
6. **qr의 기존 `SlackAlertService`를 지우거나 monolith로 옮기지 마라.** qr 것은 그대로 둔다.
7. **잔액 소유권을 qr로 옮기자고 제안하지 마라.** 기각 완료.
8. **캐시 모드·Webhook 동기화를 손대지 마라.**
9. **`./gradlew`, `docker`, `git` 쓰기를 실행하지 마라.** §0을 보라. 컴파일 확인은 **제거 후 잔존 참조 grep(Q-2)**으로 대신한다.
10. **"호출자가 없다"를 확인 없이 믿지 마라.** grep은 무인 모드에서도 온전히 돌아간다. 이건 핑계가 안 된다.
