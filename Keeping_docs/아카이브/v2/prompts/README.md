---
title: docs/v2/prompts/ — 작업 1·2 실행 프롬프트 세트
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# docs/v2/prompts/ — 작업 1·2 실행 프롬프트 세트

v2 작업 1(LOT 만료 + 이중 장부 정합성)과 작업 2(대사 배치)를 **오케스트레이션AI 1명 + 도메인AI 8명**으로 나눠 실행하기 위한 초기 프롬프트 모음.

> ## ⛔ 실행 모드: 무인 (사람 없이 돌린다)
>
> 모든 에이전트는 **코드 파일만 수정하고 아무것도 실행하지 않는다.**
> `./gradlew`(build/test/bootRun) · `docker` · DB 접속 · `git` 쓰기 · `gh` · `curl` · 패키지 설치 · 서버 실행 **전부 금지**.
> 이유: `--dangerously-skip-permissions`로도 뚫리지 않는 프롬프트(자격증명, `y/N`, `.git/` 수정, 에디터·페이저)에서 세션이 멈추기 때문.
>
> - **커밋·브랜치·PR을 만들지 않는다.** 문서의 "PR #NN"은 **변경세트 번호**로 읽는다
> - **테스트는 작성만** 한다. 실행은 사람이 돌아와서
> - **사람에게 질문하고 기다리지 않는다.** 판단이 갈리면 가장 안전한 쪽으로 코드를 쓰고 가정을 문서에 남긴다
> - 산출물: 코드 수정 + `docs/v2/worklog/<세트>_<에이전트>.md` + `docs/v2/worklog/복귀체크리스트.md`
>
> 상세는 각 프롬프트의 **§0 실행 제약**에 있다. §0은 다른 모든 지시보다 우선한다.

근거 문서: [`../설계안_작업1_LOT만료와_이중장부정합성.md`](../설계안_작업1_LOT만료와_이중장부정합성.md) (승인 완료)

---

## 쓰는 법

각 파일을 **새 대화창에 전체 붙여넣기** 한다. 파일 하나 = AI 한 명.

```
01_오케스트레이션AI.md   ← 여기부터. 이 AI가 나머지를 조율한다
```

| 파일 | 역할 | 소유 경로 | PR |
|---|---|---|---|
| [`00_공유계약.md`](./00_공유계약.md) | **계약 원본.** 프롬프트가 아니라 참조 문서 | – | – |
| [`01_오케스트레이션AI.md`](./01_오케스트레이션AI.md) | 총괄. 코드를 쓰지 않는다 | – | – |
| [`02_schema-agent.md`](./02_schema-agent.md) | DDL·마이그레이션 | `keeping.sql`, 마이그레이션 | #16 |
| [`03_platform-agent.md`](./03_platform-agent.md) | 메트릭·설정·ShedLock·ErrorCode | `global/`, `build.gradle`, `application*.yml` | #17 |
| [`04_wallet-agent.md`](./04_wallet-agent.md) | 원장 서비스·만료 배치·대사 | `domain/wallet/` | #18, #24 |
| [`05_payment-agent.md`](./05_payment-agent.md) | lot 복원 로직 공용화 (동작 불변 리팩터) | `domain/payment/` | #19 |
| [`06_internal-agent.md`](./06_internal-agent.md) | 결제 임계 경로·환불·운영 엔드포인트 | `domain/internal/` | #20, #22, #23, #25 |
| [`07_qr-agent.md`](./07_qr-agent.md) | qr 쪽 죽은 경로 제거 | `qr-service/` | #21 |
| [`08_cleanup-agent.md`](./08_cleanup-agent.md) | 죽은 코드 정리 (스캔 → 승인 → 삭제) | 전역 (승인 목록만) | #26 |
| [`09_verification-agent.md`](./09_verification-agent.md) | 적대적 검증. **코드 수정 권한 없음** | – | – |

---

## 실행 순서

**웨이브는 "배포 순서"가 아니라 "파일을 고치는 순서"다.** 배포는 사람이 돌아와서 한다.

```
Wave 0  (병렬)  schema 조사(prod 스키마 대조)  │ cleanup 스캔(조사만)
                        ↓
Wave 1  (병렬)  #16 schema  │  #17 platform  │  #21 qr
                        ↓  ← DDL·시그니처·메트릭이 확정돼야 wallet이 움직인다
Wave 2          #18 wallet (원장 서비스 + 만료 배치)          ← 단독
                        ↓
Wave 3  (병렬)  #19 payment  │  #20 internal(refund)  │  #22 internal(restore 제거)
                        ↓
Wave 4          #23 internal (lazy 만료 + strict-lot 플래그)
                        ↓
Wave 5          #24 wallet (대사)  →  #25 internal (/internal/ops)
                        ↓
Wave 6          #26 cleanup (승인된 목록만)
                        ↓
Wave 7          verification 전수 검증  →  사람이 최종 판정
```

**웨이브 사이에 게이트가 있다.** 앞 웨이브 전원이 "워크로그 제출"을 마치기 전에 다음을 시작하지 않는다. 특히 Wave 1→2 게이트 — DDL과 시그니처가 확정 안 된 채 wallet-agent를 풀면 나머지 전부가 어긋난다.

**배포 순서 제약은 코드가 아니라 `복귀체크리스트.md`에 적힌다:**

- **#16(DDL)을 단독으로 먼저 적용.** prod가 `ddl-auto=validate`라 컬럼 없이 #18 엔티티를 올리면 기동 자체가 실패한다. 컬럼이 nullable이라 스키마만 먼저 올리는 건 완전히 안전하다.
- **#21(qr) → #22(monolith) 순서.** 제공자를 먼저 지우지 않는다.

---

## 이미 확정되어 다시 논의하지 않는 것

| # | 결정 |
|---|---|
| Q1 | 만료 표현은 `LotStatus.EXPIRED`가 아니라 **컬럼 2개 + `amount_remaining=0`** |
| Q2 | **lazy 만료 정산을 결제 임계 경로에 넣는다** (갭 0) |
| Q3 | `lotLeft != 0`은 **3단계 전환** (커밋+관측 → 실측 0 → 플래그로 엄격) |
| Q4 | **`wallet_store_balances`를 유지한다** |
| Q5 | **`restore` 엔드포인트를 삭제한다** |
| Q6 | **monolith에 ShedLock을 도입한다** |
| Q7 | 만료 배치는 **매일 03:10 KST**, 대사는 **03:40 KST** |
| – | **Slack 알림을 만들지 않는다.** 관측은 구조화 로그 + Prometheus 카운터가 전부 |
| – | 정리 범위: 죽은 코드 / 비활성 `SettlementScheduler` / 미사용 요소 전수 스캔. 무인 모드라 **A등급(확실히 죽은 것)만 삭제**, B·C등급은 목록만 |

---

## 왜 이렇게 나눴나

한 AI가 전부 하면 컨텍스트가 넘치고, 나누면 **시그니처가 어긋난다.** 그래서 `00_공유계약.md`가 있다 —
클래스 시그니처, 메트릭 이름, 설정 키, ErrorCode, DDL 컬럼명, PR 번호를 **미리 못 박아** 8명이 병렬로 움직여도 병합이 가능하게 했다.

계약을 바꿔야 하면 도메인AI는 **작업을 멈추고** 오케스트레이션AI에게 올린다. 오케스트레이션AI가 승인하면 계약 문서를 갱신하고 **영향받는 전원에게 전파**한다. 이 전파를 빠뜨리는 게 이 구조의 실패 모드 하나다.

무인 모드에서는 실패 모드가 하나 더 있다: **컴파일을 못 돌린다.** 그래서 각 프롬프트 §0에 "컴파일 안전" 규칙(참조 타입을 실제 파일에서 확인, import 정확히, 시그니처 글자 그대로)을 넣었고, verification-agent가 §5-3에서 **사람 대신 컴파일러 노릇**을 한다 — 특히 `@Param` 바인딩 이름과 native query 컬럼명은 컴파일러도 못 잡고 런타임에 터지는 유형이라 거기서만 잡힌다.
