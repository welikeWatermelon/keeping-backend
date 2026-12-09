<div align="center">

# Keeping

### 매장 포인트 선결제 + QR 결제 서비스 — 백엔드

손님이 자주 가는 매장에 포인트를 미리 충전해 두고, 매장에서 QR 하나로 결제하는 서비스입니다.<br>
이 저장소는 그중 **백엔드 두 서버(지갑 서버 `monolith`, 결제 서버 `qr-service`)** 를 담고 있습니다.

![Java](https://img.shields.io/badge/Java-21-007396?logo=openjdk&logoColor=white)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-3.5.5-6DB33F?logo=springboot&logoColor=white)
![MySQL](https://img.shields.io/badge/MySQL-8.0-4479A1?logo=mysql&logoColor=white)
![Redis](https://img.shields.io/badge/Redis-7-DC382D?logo=redis&logoColor=white)
![Caffeine](https://img.shields.io/badge/Caffeine-Cache-8A6D3B)
![Resilience4j](https://img.shields.io/badge/Resilience4j-2.2-E10098)
![Docker](https://img.shields.io/badge/Docker_Compose-2496ED?logo=docker&logoColor=white)
![k6](https://img.shields.io/badge/k6-Load_Test-7D64FF?logo=k6&logoColor=white)

`SSAFY 특화 프로젝트 (2025)` · `성능/정합성 개선 개인 진행 (2026)` · 백엔드 3 · 프론트 3<br>
**담당: 백엔드 — 결제 서버(qr-service), 지갑 서버의 결제·원장 경로**

</div>

---

## 목차

1. [한눈에 보기](#1-한눈에-보기)
2. [서비스 흐름 — 손님과 점주 입장에서](#2-서비스-흐름--손님과-점주-입장에서)
3. [시스템 구조](#3-시스템-구조)
4. [코드 구조](#4-코드-구조)
5. [핵심 데이터 모델](#5-핵심-데이터-모델)
6. [내가 구현한 것](#6-내가-구현한-것)
   - [6-1. 결제 정합성 — 응답이 끊겨도 돈이 맞는 결제/복구 흐름](#6-1-결제-정합성--응답이-끊겨도-돈이-맞는-결제복구-흐름)
   - [6-2. 성능 개선 — 서버 증설 없이 결제 성공률 74% → 100%](#6-2-성능-개선--서버-증설-없이-결제-성공률-74--100)
   - [6-3. 포인트 원장 — 충전 단위(Lot)로 만료·차감 관리](#6-3-포인트-원장--충전-단위lot로-만료차감-관리)
   - [6-4. 장애 격리 — 경로별 서킷브레이커와 타임아웃](#6-4-장애-격리--경로별-서킷브레이커와-타임아웃)
   - [6-5. 승인 트랜잭션 분리 — 외부 호출 중 DB 커넥션 놓기](#6-5-승인-트랜잭션-분리--외부-호출-중-db-커넥션-놓기)
7. [검증 — 장애 주입 테스트 결과](#7-검증--장애-주입-테스트-결과)
8. [실행 방법](#8-실행-방법)
9. [알려진 한계와 다음 작업](#9-알려진-한계와-다음-작업)
10. [문서 위치](#10-문서-위치)

---

## 1. 한눈에 보기

| 항목 | 내용 |
|---|---|
| 무엇을 하는 서비스인가 | 매장별 포인트를 선충전하고, QR로 결제·환불하는 서비스. 개인 지갑과 모임(그룹) 지갑을 지원 |
| 서버 구성 | **지갑 서버 `monolith`** (회원·매장·충전·지갑·원장·알림) + **결제 서버 `qr-service`** (QR·결제 요청·승인·복구). 서버마다 DB가 따로 있음 |
| 가장 어려웠던 문제 | 두 서버가 DB를 공유하지 않아 **한 트랜잭션으로 묶을 수 없음**. 지갑 서버는 돈을 뺐는데 응답이 늦게 오면 결제 서버는 결과를 모름 |
| 해결 방향 | 멱등키로 "같은 결제의 차감은 한 번만" 보장 → 결과를 모르면 `UNCERTAIN`으로 남기고 → 스케줄러가 **선점 INSERT** 로 확정 |
| 대표 성과 | 장애 주입 테스트에서 `UNCERTAIN` **21건 전부 자동 정리**, 잔액과 Lot 합계 **불일치 0건** · 조회 440 RPS 동시 부하에서 결제 성공률 **74% → 100%**, 승인 p95 **3.3초 → 0.85초** (t3.medium 1대, 증설 없음) |

---

## 2. 서비스 흐름 — 손님과 점주 입장에서

처음 보는 분을 위해, 코드보다 먼저 사용자가 겪는 흐름부터 정리했습니다.

```
① 충전   손님이 매장 A에 10,000원 충전 (토스페이먼츠)
         → 지갑 서버에 "매장 A 포인트 10,000원" 이 충전 1건(Lot)으로 쌓임

② 결제   손님이 매장 A에서 QR을 보여줌
         → 점주가 QR을 찍고 금액(메뉴) 입력 → 결제 요청(PaymentIntent) 생성
         → 손님 앱에 결제 요청이 뜨고, 손님이 PIN 입력으로 승인
         → 결제 서버가 지갑 서버에 "3,500원 차감" 요청 → 성공하면 APPROVED

③ 환불   점주 또는 시스템이 결제를 취소하면, 차감했던 충전분(Lot)에 그대로 되돌림

④ 만료   유효기간이 지난 충전분은 배치가 소멸 처리
```

손님 승인 흐름(CPQR: Customer-Presented QR)을 순서도로 그리면 이렇습니다.

```mermaid
sequenceDiagram
    autonumber
    participant C as 손님 앱
    participant O as 점주 앱
    participant Q as 결제 서버 (qr-service)
    participant W as 지갑 서버 (monolith)

    C->>Q: QR 토큰 발급 요청
    Q-->>C: QR 토큰 (Redis, 짧은 TTL)
    O->>Q: QR 스캔 + 메뉴/금액으로 결제 요청 생성 (Idempotency-Key)
    Q->>Q: PaymentIntent 생성 (PENDING)
    Q-->>C: 결제 요청 도착 (롱폴링 / 알림)
    C->>Q: PIN 입력 후 승인 (Idempotency-Key = 키 A)
    Q->>W: PIN 검증
    Q->>W: 잔액 차감 capture (Idempotency-Key = 키 B, capture:결제ID)
    W->>W: 잔액 행 락 → Lot FIFO 차감 → 거래 기록 (한 트랜잭션)
    W-->>Q: 차감 결과
    Q->>Q: PaymentIntent → APPROVED
    Q-->>C: 승인 완료
```

---

## 3. 시스템 구조

### 3-1. 서버와 저장소

```mermaid
flowchart LR
    FE["프론트 (Next.js, Vercel)"]

    subgraph QR["결제 서버 · qr-service :8081"]
        QA["QR 토큰 · 결제 요청 · 승인"]
        QR2["복구 스케줄러 (10초)"]
        QC["매장/메뉴 캐시 (Redis)"]
    end

    subgraph MONO["지갑 서버 · monolith :8080"]
        MA["회원 · 매장 · 메뉴 · 충전"]
        MW["지갑 · 잔액 · Lot 원장"]
        MB["만료 배치 · 대사 배치"]
        MN["알림 (SSE + FCM)"]
    end

    QDB[("MySQL payment_service")]
    MDB[("MySQL ssafy_fintech_db")]
    TOSS["토스페이먼츠"]

    FE -- "/api/qr/*" --> QR
    FE -- "/api/*" --> MONO
    QR -- "/internal/* (X-Internal-Auth)" --> MONO
    MONO -- "매장/메뉴 변경 webhook" --> QC
    QR --- QDB
    MONO --- MDB
    MONO -- "충전 결제/취소" --> TOSS
```

- **두 서버는 DB를 공유하지 않습니다.** 결제 서버는 `payment_service` DB에 결제 요청(`payment_intent`)과 멱등키만 갖고, 돈(잔액·Lot·거래)은 전부 지갑 서버 DB에 있습니다.
- 그래서 "결제 상태 변경"과 "잔액 차감"을 **하나의 DB 트랜잭션으로 묶을 수 없습니다.** 이 프로젝트의 정합성 설계는 전부 이 제약에서 출발합니다 → [6-1](#6-1-결제-정합성--응답이-끊겨도-돈이-맞는-결제복구-흐름)
- 서버 간 호출은 `/internal/*` 경로와 `X-Internal-Auth` 헤더로만 합니다. Nginx가 외부에서 들어오는 `/internal/*`를 막습니다.
- 매장/메뉴 정보는 결제 서버가 자주 읽기 때문에, 지갑 서버가 변경 시 webhook으로 밀어주고 결제 서버가 자기 Redis에 저장합니다. 늦게 도착한 옛 데이터가 최신을 덮지 않도록 버전(`X-Cache-Version`)을 비교해 저장합니다(`StoreCacheRepository`, `VersionedCacheScripts`).

### 3-2. 배포

| 구성 | 설명 | 워크플로 |
|---|---|---|
| All-in-One (현재 측정·검증 환경) | EC2 1대에 Nginx + monolith + qr-service + MySQL + Redis + Prometheus + Grafana | `.github/workflows/deploy-allinone.yml` |
| MSA (2대 분리) | 서버별 EC2, 서버별 MySQL/Redis | `.github/workflows/deploy-msa.yml` |

처음에는 2대로 나눠 운영했지만, 측정해 보니 서버 분리가 처리량에 준 효과가 +4.1%로 측정 오차 안이었고, 결제 승인이 지갑 서버를 동기 호출하는 구조라 장애 격리도 성립하지 않았습니다. 그래서 성능 개선 작업은 1대(All-in-One) 기준으로 진행했습니다. 코드상 두 서버의 분리(DB·호출 경계)는 그대로 유지합니다.

---

## 4. 코드 구조

```
keeping-backend/
├── monolith/                       지갑 서버 (Spring Boot, :8080)
│   └── src/main/java/com/ssafy/keeping/
│       ├── domain/
│       │   ├── auth, user           카카오 OAuth2 + JWT, 회원/PIN
│       │   ├── store, menu, menucategory, favorite
│       │   ├── charge               토스 충전 · 취소 · 환불 복구 스케줄러
│       │   ├── wallet               ★ 잔액 · Lot 원장 · 만료 배치 · 대사 배치
│       │   ├── group                모임 지갑 · 포인트 공유/회수
│       │   ├── payment              결제 내역 · 점주 환불
│       │   ├── idempotency          멱등키 저장소 (결제/충전/환불 공통)
│       │   ├── internal             ★ 결제 서버가 부르는 /internal/* (capture, refund, preempt)
│       │   ├── notification         SSE + FCM 알림
│       │   └── ocr                  사업자등록증·메뉴판 OCR
│       └── global/                  예외·응답 포맷, 캐시(Caffeine/Redis), 보안, 메트릭
│
├── qr-service/                     결제 서버 (Spring Boot, :8081)
│   └── src/main/java/com/ssafy/keeping/qr/
│       ├── domain/qr                QR 토큰 발급 · 스캔 세션 (Redis)
│       ├── domain/intent            ★ 결제 요청 생성 · 승인 · 복구
│       │   ├── service/PaymentIntentService     승인 흐름 (TX-A / NO-TX / TX-B 분리)
│       │   ├── service/ApproveTransactionHelper 짧은 트랜잭션 단위
│       │   ├── service/FundsService             capture 호출 · UNCERTAIN 판정
│       │   ├── service/IntentStatusUpdater      UNCERTAIN 별도 커밋 (REQUIRES_NEW)
│       │   └── service/PaymentRecoveryService   ★ 복구 스케줄러 (선점 후 행동)
│       ├── domain/idempotency       결제 서버용 멱등키
│       ├── acl/                     지갑 서버 호출 클라이언트 (서킷브레이커 · 재시도) + 캐시 webhook
│       └── config/                  RestTemplate 풀 · Resilience4j 알림 · ShedLock
│
├── k6/                             부하 테스트 스크립트 (열린 모델/닫힌 모델)
├── monitoring/                     Prometheus 설정 · 부하 시나리오
├── mysql/                          초기화 SQL · 마이그레이션
├── wiremock/                       외부/내부 API 장애 주입용 스텁
├── docs/                           결제 흐름 검증 계획 · 결과 보고서 · 원본 로그
└── Keeping_docs/                   설계 결정 · 측정 기록 · 아키텍처 문서
```

★ 표시가 이 README에서 주로 설명하는 부분입니다. 각 도메인 폴더에는 그 도메인의 규칙을 정리한 `CLAUDE.md`가 있습니다.

---

## 5. 핵심 데이터 모델

돈과 결제에 관련된 테이블만 추렸습니다.

**지갑 서버 (`ssafy_fintech_db`)**

| 테이블 | 역할 |
|---|---|
| `wallet_store_balances` | 지갑 + 매장별 잔액. **결제 직렬화의 기준이 되는 행** (비관적 락 대상) |
| `wallet_store_lot` | 충전 1건 = 1행. 충전 금액 · 남은 금액 · 충전 시각 · 만료 시각 · 상태 |
| `wallet_lot_moves` | 어느 거래가 어느 Lot에서 얼마를 빼고/넣었는지 (환불 복원의 근거) |
| `transactions` | 충전 · 사용 · 환불 · 만료 거래 기록 |
| `idempotency_keys` | 멱등키 · 요청 본문 해시 · 상태(`IN_PROGRESS`/`DONE`/`CANCELLED`) · 응답 스냅샷 |

**결제 서버 (`payment_service`)**

| 테이블 | 역할 |
|---|---|
| `payment_intent` | 결제 요청. 상태 · 금액 · `@Version`(낙관 락) · 복구 재시도 횟수 · 복구 메모 |
| `payment_intent_item` | 결제 시점의 메뉴명·단가 스냅샷 |
| `idempotency_keys` | 손님 승인 요청(키 A)의 멱등 처리 |

**결제 요청 상태**

```mermaid
stateDiagram-v2
    [*] --> PENDING: 점주가 결제 요청 생성
    PENDING --> APPROVED: 손님 승인 + 차감 성공
    PENDING --> DECLINED: PIN 오류 / 잔액 부족
    PENDING --> EXPIRED: 유효시간 경과
    PENDING --> CANCELED: 취소
    PENDING --> UNCERTAIN: 차감 응답 없음 (타임아웃 / 서킷 오픈)
    UNCERTAIN --> ROLLED_BACK: 복구 완료 (차감 전 취소 또는 환불)
    UNCERTAIN --> RECOVERY_FAILED: 10회 실패 → Slack 알림, 수동 확인
```

---

## 6. 내가 구현한 것

### 6-1. 결제 정합성 — 응답이 끊겨도 돈이 맞는 결제/복구 흐름

#### 문제

결제 서버가 지갑 서버에 "3,500원 차감"을 요청했는데 응답이 늦게 오면, 결제 서버는 세 가지 경우를 구분할 수 없습니다.

| 지갑 서버에서 실제로 일어난 일 | 결제 서버가 "실패"로 처리하면 | 결제 서버가 그냥 재시도하면 |
|---|---|---|
| 요청이 아직 도착 안 함 | 맞음 | 맞음 |
| 차감 처리 중 | **손님 돈만 빠짐** | 이중 차감 위험 |
| 차감 완료, 응답만 늦음 | **손님 돈만 빠짐** | **이중 차감** |

두 서버는 DB가 달라 하나의 트랜잭션으로 묶을 수 없습니다. 그래서 "응답이 없음"을 실패로 단정하지 않고, **실제로 차감됐는지 확인한 뒤** 취소 또는 환불하는 구조로 만들었습니다.

#### 해결 1 — 멱등키 두 개로 "같은 결제의 차감은 한 번만"

| 키 | 누가 만드나 | 무엇을 막나 |
|---|---|---|
| **키 A** (`Idempotency-Key` 헤더) | 손님 앱 | 손님이 승인 버튼을 두 번 눌렀을 때 결제 서버의 중복 처리 |
| **키 B** (`capture:{결제ID}` 기반 UUID) | 결제 서버 | 같은 결제에 대한 지갑 서버의 중복 차감 |

키 B는 결제 ID로부터 **항상 같은 값이 나오게** 만듭니다(`FundsService.generateIdempotencyKey`). 그래서 몇 번을 다시 보내도 지갑 서버 입장에서는 같은 요청입니다.

지갑 서버의 `InternalWalletService.captureIdempotent`는 하나의 `@Transactional` 안에서 다음을 합니다.

```
1. idempotency_keys 에 키 B 선점 (없으면 IN_PROGRESS 로 INSERT, 있으면 읽기)
2. 상태가 CANCELLED 이면 → 복구 스케줄러가 먼저 막아 둔 결제. 차감하지 않고 "preempted" 응답
3. 요청 본문 해시가 다르면 → 409 (같은 키로 다른 금액을 보낸 경우)
4. 상태가 DONE 이면 → 저장해 둔 응답 스냅샷을 그대로 돌려줌 (재차감 없음)
5. 그 외 → 잔액 행 락 → 잔액 확인 → Lot FIFO 차감 → 거래 기록 → 키 B 를 DONE 으로 완료
```

키 B 기록과 잔액 차감이 **같은 트랜잭션으로 커밋**되기 때문에 "차감은 됐는데 키는 없다" 또는 그 반대가 생기지 않습니다. 결제 요청 상태는 `@Version` 낙관 락으로, 잔액은 비관 락으로 보호합니다.

#### 해결 2 — 응답이 없으면 `UNCERTAIN`으로 남기고 빠르게 응답

- 차감 요청은 **3초 read-timeout, 재시도 없음**(`retry.strict.maxAttempts: 1`)입니다. 돈을 빼는 요청을 자동 재전송하지 않습니다.
- 타임아웃이나 서킷 오픈이면 `FundsService`가 결제를 `UNCERTAIN`(결과 미확정)으로 바꿉니다.
- 이 변경은 `IntentStatusUpdater`가 **`REQUIRES_NEW`로 별도 커밋**합니다. 바깥 흐름이 예외로 끝나더라도 `UNCERTAIN` 기록은 사라지지 않습니다.
- 손님에게는 바로 504를 돌려줍니다. 결과 확정은 복구 스케줄러의 몫입니다.

#### 해결 3 — 복구 스케줄러: 먼저 막고(선점) 나서 판단

`PaymentRecoveryService`가 10초마다 `UNCERTAIN` 결제를 처리합니다(ShedLock으로 여러 인스턴스 중 1개만 실행).

핵심은 "차감됐는지 조회"가 아니라 **키 B를 `CANCELLED` 상태로 먼저 INSERT 시도**하는 것입니다(`/internal/payments/preempt`).

```mermaid
flowchart TD
    S["UNCERTAIN 결제 발견"] --> P["지갑 서버에 키 B를 CANCELLED 로 INSERT 시도"]
    P -->|"INSERT 성공<br/>(차감 요청이 아직 도착 안 함)"| A["이후 늦게 도착하는 차감은<br/>2번 규칙으로 차단됨<br/>→ 결제 취소 (ROLLED_BACK)"]
    P -->|"키 중복 · 상태 DONE<br/>(이미 차감됨)"| B["환불 요청 (별도 멱등키)<br/>→ ROLLED_BACK"]
    P -->|"키 중복 · 상태 IN_PROGRESS<br/>(차감 처리 중)"| C["다음 주기에 다시 확인"]
    P -->|"지갑 서버 응답 없음"| D["retry_count 증가<br/>5회 경고 · 10회 초과 시 RECOVERY_FAILED + Slack 알림"]
```

**왜 조회가 아니라 선점인가?** "차감 내역이 있나?"를 조회하는 방식은 조회와 판단 사이에 늦은 차감 요청이 도착하면 틀립니다. 조회 결과 "없음"을 보고 결제를 취소했는데, 그 직후 늦게 온 차감이 성공하면 돈만 빠집니다. 선점 INSERT는 **같은 키 B를 두고 차감과 복구 중 먼저 기록한 쪽만 이기게** 만들어 이 틈을 없앱니다. 판단과 차단이 한 번의 INSERT로 끝납니다.

그 밖에 복구 쪽에서 신경 쓴 부분입니다.

- 복구는 외부 호출(Phase 1, 트랜잭션 없음)과 결과 저장(Phase 2, 짧은 트랜잭션)을 나눠 **외부 응답을 기다리는 동안 DB 커넥션을 잡지 않습니다.**
- 결과 저장 시 최신 상태를 다시 읽고, 이미 다른 경로로 처리된 결제는 건너뜁니다.
- 복구 전용 서킷브레이커(`walletClientRecovery`)가 열려 있으면 `retry_count`를 올리지 않습니다. 지갑 서버 재기동 시간(약 80초) 동안 재시도 예산이 소진되는 문제를 테스트에서 발견해 고친 부분입니다.

#### 성과

- 차감 응답 지연, 복구 중 지갑 서버 중단, DB 락 경합을 주입한 테스트에서 **`UNCERTAIN` 21건 전부 자동 정리** (환불 16, 차감 전 취소 5)
- 테스트 종료 시 잔액 = ACTIVE Lot 합계, **불일치 0건**. 남은 `UNCERTAIN` · `PENDING` · `RECOVERY_FAILED` 0건

관련 코드: `qr-service/.../intent/service/FundsService.java`, `PaymentRecoveryService.java`, `IntentStatusUpdater.java` · `monolith/.../internal/service/InternalWalletService.java`, `InternalPaymentService.java`

---

### 6-2. 성능 개선 — 서버 증설 없이 결제 성공률 74% → 100%

`t3.medium(2 vCPU) 1대 · 결제와 지갑 조회가 동시에 들어오는 부하(조회 440 RPS)`

#### 문제

손님이 지갑 잔액을 조회하는 요청이 몰리면 같은 시간대의 결제가 밀려 실패했습니다. 조회 440 RPS에서 결제 성공률 74%, 승인 p95 3.3초였습니다.

자원을 늘리는 방법부터 시도했지만 효과가 없었습니다.

| 시도 | 결과 |
|---|---|
| 커넥션 풀 20 → 60 | 처리량 −3.2% |
| 인덱스 추가 (읽는 행 −70%) | 처리량 −0.4% |
| 서버 2대로 분리 (자원 2배) | 처리량 +4.1% (측정 오차 범위) |

#### 원인 분석

- DB는 정상이었습니다. 슬로우 쿼리 0건, 락 대기 0건.
- **JFR 프로파일링** 결과 서버 CPU가 포화 상태였습니다. 그런데 CPU 시간 중 **앱 코드 비중은 0.4%** 였습니다.
- 나머지는 요청 1건이 DB를 **평균 6.9회 왕복**할 때마다 거치는 프레임워크 처리 비용(커넥션 획득, 트랜잭션 시작/종료, JDBC, 직렬화)이었습니다. 6.9회 중 실제 데이터 조회는 2.5회이고 나머지는 중복 조회와 트랜잭션 관리였습니다.
- 결론: **DB가 느린 게 아니라, 왕복 횟수가 CPU를 태우고 있었습니다.** 그래서 자원을 늘려도 소용이 없었습니다.

#### 해결

1. **자주 읽고 거의 안 바뀌는 데이터를 Caffeine 로컬 캐시로** — 매장 · 고객 · 메뉴 · 지갑 조회 (`global/cache/RefDataCacheService`, `global/config/CacheConfig`). 잔액은 캐시하지 않습니다. 요청당 DB 왕복 **6.9 → 3.7회**.
2. **잔액 조회 API의 왕복 3회를 1회로** — "고객 확인 → 지갑 조회 → 잔액 조회"를 잔액 조회에 지갑을 `JOIN FETCH`로 붙인 쿼리 하나로 합쳤습니다(`WalletStoreBalanceRepository`). 잔액 → 지갑은 N:1이라 행 수가 늘지 않습니다.

Redis 캐시와도 비교했습니다. 같은 조건에서 Redis는 쿼리를 더 줄였지만 처리량 향상은 Caffeine의 절반이었습니다. Redis는 DB 왕복을 Redis 왕복(소켓 + 직렬화)으로 바꿀 뿐이고, 이 서버의 병목은 왕복 자체였기 때문입니다. 서버 1대 구성에서는 Caffeine을 쓰고, 여러 대로 늘리면 캐시 일관성 때문에 Redis를 다시 검토할 계획입니다.

캐시는 환경변수 `CACHE_PROVIDER`(`none` / `caffeine` / `redis`, 기본 `none`)로 켭니다. 측정은 `caffeine`으로 했습니다.

#### 측정 방법 — 열린 모델로 전환

처음에는 k6를 VU(가상 사용자) 고정 방식(닫힌 모델)으로 쟀는데, 이 방식은 서버가 빨라지면 VU가 요청을 더 자주 보내 **투입량 자체가 바뀝니다.** 실제로 캐시 적용 후 조회가 447 → 692 RPS로 늘어나 "캐시가 결제에 효과 없음"이라는 잘못된 판정이 나왔습니다.

그래서 초당 요청 수를 고정하는 방식(열린 모델, `constant-arrival-rate`)으로 바꿔 **같은 투입량끼리** 비교했습니다. 같은 조건 반복 측정의 변동계수가 20.6%에서 0.15%로 줄었습니다.

#### 성과

| 지표 (조회 440 RPS 동시 부하) | 개선 전 | 개선 후 |
|---|---|---|
| 결제 성공률 | 74% | **100%** |
| 승인 p95 | 3.3초 | **0.85초** |
| 결제 타임아웃 (3분) | 409건 | **0건** |
| 요청당 DB 왕복 | 6.9회 | **3.7회** |
| 서버 | t3.medium 1대 | **그대로** |

CPU 사용률 자체는 개선 후에도 높습니다. 바뀐 건 요청 하나가 커넥션과 스레드를 붙잡는 시간이 짧아져 **결제가 조회 뒤에 줄 서지 않게 된 것**입니다.

측정 기록: `Keeping_docs/측정/`

---

### 6-3. 포인트 원장 — 충전 단위(Lot)로 만료·차감 관리

#### 문제

- 매장별 포인트는 **충전할 때마다 유효기간이 다릅니다.** 잔액을 숫자 하나로만 두면 어느 충전분이 먼저 만료되는지, 환불할 때 어느 충전분으로 되돌릴지 알 수 없습니다.
- 같은 지갑으로 동시에 결제가 들어오면 같은 잔액이 두 번 차감될 위험이 있습니다.

#### 해결

**충전 1건 = Lot 1행**으로 저장하고, 잔액은 결제 직렬화 기준이 되는 파생값으로 둡니다.

```
지갑 + 매장 A 잔액: 5,000원  (wallet_store_balances)
 ├─ Lot #1  2025-01 충전  남은 금액 2,000원  (wallet_store_lot)
 └─ Lot #2  2025-06 충전  남은 금액 3,000원

3,500원 결제
 1) 잔액 행 비관적 락 (같은 지갑·매장의 결제를 한 줄로 세움)
 2) 사용 가능한 Lot을 충전 시각 오름차순으로 조회 (FIFO)
 3) Lot #1 에서 2,000원 → 0원      wallet_lot_moves: -2,000
    Lot #2 에서 1,500원 → 1,500원  wallet_lot_moves: -1,500
 4) 잔액 5,000 → 1,500
```

각 Lot 차감은 조건부 단일 UPDATE로 합니다.

```sql
UPDATE wallet_store_lot
   SET amount_remaining = amount_remaining - :use
 WHERE lot_id = :lotId
   AND lot_status = 'ACTIVE'
   AND expired_at > :now
   AND amount_remaining >= :use
```

**왜 락과 조건부 UPDATE를 둘 다 쓰나?**
- 잔액 행 락은 **FIFO 순회 전체**를 한 결제씩 직렬화하는 바깥 장치입니다.
- 조건부 UPDATE는 **각 Lot의 마지막 방어선**입니다. 락을 거치지 않는 다른 경로(만료 배치 등)가 끼어들어도 남은 금액이 음수가 되거나 만료된 Lot에서 빠지는 일을 막습니다. 영향 행이 0이면 다음 Lot으로 넘어갑니다.

#### 환불 · 만료 · 대사

| 기능 | 동작 | 코드 |
|---|---|---|
| 환불 | `wallet_lot_moves`에 남긴 기록대로 **원래 차감한 Lot에 되돌림**. 이미 만료된 Lot은 되살리지 않음 | `WalletLedgerService` |
| 만료 배치 | 매일 03:10에 만료 시각이 지난 Lot을 `FOR UPDATE SKIP LOCKED`로 잡아 소멸 처리. 결제 직전에도 해당 지갑의 만료분을 먼저 정산(lazy) | `LotExpiryService`, `LotExpiryScheduler` |
| 대사 배치 | 매일 03:40에 모든 지갑·매장의 **잔액 = ACTIVE Lot 남은 금액 합계**인지 비교. 차이가 있으면 200ms 뒤 한 번 더 확인해 확정하고 로그·메트릭으로 알림 (자동 보정은 하지 않음) | `WalletReconciliationService`, `WalletReconciliationScheduler` |

락 순서는 `원거래 조회 → 잔액 락 → Lot 락`으로 통일했고, Lot 락 쿼리에는 `lot_id` 타이브레이커를 넣어 같은 충전 시각에서도 순서가 항상 같게 만들었습니다(데드락 방지).

#### 성과

- Lot 2개에 걸친 결제에서 오래된 Lot부터 차감 (2,000원 전액 → 다음 Lot 1,500원), 환불은 원래 Lot으로 복원
- 결제·환불 **56건 테스트 후 Lot 합계와 잔액 일치**

관련 코드: `monolith/.../wallet/` (`WalletStoreLotRepository`, `WalletLedgerService`, `LotExpiryService`, `WalletReconciliationService`)

---

### 6-4. 장애 격리 — 경로별 서킷브레이커와 타임아웃

지갑 서버가 느려지면 결제 서버의 스레드가 응답 대기로 묶이고, 결제 서버 전체가 멈출 수 있습니다. 그래서 **호출 성격별로 다른 정책**을 줬습니다(`qr-service/src/main/resources/application.yml`).

| 경로 | 서킷브레이커 | 타임아웃 | 재시도 | 이유 |
|---|---|---|---|---|
| 차감 · 환불 (`walletClient`) | `strict` — 최근 10건 중 30% 실패 또는 2초 넘는 느린 호출 50%면 차단, 40초 후 반개방 | read 3초 | **없음** | 돈이 움직이는 요청은 자동 재전송 금지. 느려짐을 타임아웃 전에 감지해 스레드가 묶이는 것 자체를 막음 |
| 복구 (`walletClientRecovery`) | `recovery` — 60% 실패 시 차단, 15초 후 반개방 | read 10초 | 3회 (2초 간격) | 복구는 급하지 않으니 여유 있게. 결제 쪽 차단기와 **분리**되어 결제가 막혀도 복구는 동작 |
| 알림 (`notificationClient`) | `lenient` — 70% 실패 시 차단 | - | 2회 | 알림 실패가 결제를 막지 않게 관대하게 |

각 서버에서 커넥션 풀도 용도별로 나눴습니다(조회용 / 쓰기용 / 복구용, `RestTemplateConfig`). 지갑 서버 DB 세션에는 `innodb_lock_wait_timeout = 2`를 걸어 락 경합 시 빨리 실패하고, 이 경우 결제 서버에 `PAYMENT_IN_PROGRESS`로 응답합니다.

서킷 상태 전이는 장애 주입 테스트로 확인했습니다. DB 행 락으로 차감만 느리게 만들었을 때 `CLOSED → OPEN(10/10 실패) → 40초 후 HALF_OPEN → 3건 성공 → CLOSED`로 돌아왔습니다.

---

### 6-5. 승인 트랜잭션 분리 — 외부 호출 중 DB 커넥션 놓기

처음 승인 로직은 하나의 트랜잭션 안에서 PIN 검증(HTTP)과 차감 요청(HTTP)까지 했습니다. 지갑 서버 응답을 기다리는 동안 결제 서버의 DB 커넥션을 계속 잡고 있어, 지갑 서버가 느려지면 결제 서버의 커넥션 풀이 먼저 바닥났습니다.

그래서 승인을 세 구간으로 나눴습니다(`PaymentIntentService.approveSplit`, 기본값 `split-transaction: true`).

```
[TX-A]  멱등 슬롯(키 A) 선점 · 결제 요청 검증 · 메뉴 스냅샷 → 커밋
[NO-TX] PIN 검증 (HTTP) · 차감 요청 (HTTP)      ← DB 커넥션 없음
[TX-B]  결제 요청 다시 읽기 · APPROVED 전이 · 멱등 완료 → 커밋
```

중간에 PIN 오류나 만료로 끝나는 경우에도 상태 변경(`DECLINED`, `EXPIRED`)은 `REQUIRES_NEW`로 먼저 커밋한 뒤 예외를 던집니다. 예외와 함께 롤백되어 상태 기록이 사라지는 일을 막기 위해서입니다.

---

## 7. 검증 — 장애 주입 테스트 결과

실제 EC2 환경(All-in-One)에서 장애를 직접 주입해 확인했습니다. 계획서 · 실행 명령 · 원본 로그는 `docs/`에 있습니다.

| 테스트 | 주입한 장애 | 결과 |
|---|---|---|
| Multi-Lot FIFO | Lot 2개에 걸친 결제 | PASS — 오래된 Lot 2,000 → 0, 다음 Lot 2,000 → 500, move 2건(−2,000 / −1,500) |
| 동시 승인 | 같은 결제를 동시에 두 번 승인 | PASS — 3회 모두 200 1건 + 409 1건, 잔액 1회만 차감 |
| UNCERTAIN 복구 (지갑 서버 정상) | 차감 read-timeout을 50ms로 줄여 강제 타임아웃 | PASS — 504 → UNCERTAIN → 선점 실패(DONE) → 환불 → ROLLED_BACK, 잔액 원복 |
| UNCERTAIN 복구 (복구 중 지갑 서버 중단) | UNCERTAIN 직후 지갑 서버 `docker stop` | PASS — 중단 동안 복구 CB OPEN, 재기동 2초 뒤 환불 → ROLLED_BACK |
| 서킷브레이커 전이 | MySQL 행 락으로 차감만 지연 | PASS — CLOSED → OPEN → HALF_OPEN → CLOSED |

테스트 종료 시점 정합성: **잔액 = ACTIVE Lot 합계**, 남은 `UNCERTAIN` · `PENDING` · `RECOVERY_FAILED` **0건**.

- 1차 보고서: [`docs/payment-flow-test-report.md`](docs/payment-flow-test-report.md)
- 2차 보고서: [`docs/payment-flow-test-report-2.md`](docs/payment-flow-test-report-2.md)
- 실행 과정: [`docs/payment-flow-test-procedure.md`](docs/payment-flow-test-procedure.md)

---

## 8. 실행 방법

각 서버는 독립된 Gradle 프로젝트입니다.

**로컬 (IDE, `local` 프로필)** — 로컬 MySQL(`localhost:3306`)과 Redis(`localhost:6379`)가 필요합니다.

```bash
# 저장소 루트에서
(cd monolith && ./gradlew bootRun)     # 지갑 서버 :8080
(cd qr-service && ./gradlew bootRun)   # 결제 서버 :8081
```

**Docker Compose (전체 구성)**

```bash
# 저장소 루트에서
cp .env.example .env      # JWT_SECRET, TOSS_SECRET_KEY, INTERNAL_AUTH_TOKEN 등 채우기
(cd monolith && ./gradlew clean bootJar -x test)
(cd qr-service && ./gradlew clean bootJar -x test)
docker compose up -d      # nginx, monolith, qr-service, mysql, redis, prometheus, grafana
```

- `JWT_SECRET`은 두 서버가 같은 값이어야 합니다(결제 서버가 지갑 서버 발급 토큰을 그대로 검증).
- `INTERNAL_AUTH_TOKEN`은 `.env.example`에 없으니 직접 추가해야 합니다.
- 주요 설정: 지갑 서버 캐시 `CACHE_PROVIDER`(none/caffeine/redis, 기본 none), 결제 서버 `payment.approve.split-transaction`(기본 true), `payment.notification.transport`(http/kafka, 기본 http), `payment.pin.token-enabled`(기본 false)

**테스트**

```bash
(cd monolith && ./gradlew test)
(cd qr-service && ./gradlew test)
```

**관측** — `/actuator/prometheus`, Grafana(:3000). 로그에 `traceId`, `spanId`가 남습니다.

---

## 9. 알려진 한계와 다음 작업

숨기지 않고 남겨 둡니다.

- **결제 자체가 느림.** 조회 부하가 없어도 결제 p95가 약 1초입니다. 결제 1건이 서버 경계를 여러 번 넘고, PIN 검증의 Argon2 해시가 CPU를 많이 씁니다. PIN 검증 횟수를 줄이는 토큰 방식(`PinTokenVerifier`)을 만들었지만 기능 결함이 있어 꺼 둔 상태입니다(`token-enabled: false`).
- **멱등키 선점이 select-then-insert.** 같은 키로 동시에 요청이 오면 이중 처리는 막히지만 한쪽이 500으로 끝날 수 있습니다.
- **복구 재시도 예산이 횟수 기준.** 서킷 오픈 중에는 횟수를 올리지 않도록 고쳤지만, 시간 기준(최초 UNCERTAIN 후 N분)이 더 정확합니다.
- **알림 Kafka 경로는 선택 사항.** Outbox 테이블 + Kafka 발행 경로를 만들어 두었지만 기본값은 HTTP입니다(`transport: http`).
- 시드 데이터가 "모든 손님이 모든 매장에 잔액이 있음"이라 캐시 적중률이 실제보다 높게 나올 수 있습니다. 실제에 가까운 시드로 다시 측정할 계획입니다.

---

## 10. 문서 위치

| 위치 | 내용 |
|---|---|
| `Keeping_docs/아키텍처/` | 시스템 구조 · 서버 간 통신 |
| `Keeping_docs/측정/` | 부하 측정 기록 (닫힌/열린 모델 비교, 캐시 대조, JFR) |
| `Keeping_docs/decisions.md` | 설계 결정 기록 (날짜 · 결정 · 이유) |
| `Keeping_docs/failures.md` | 반복된 실수와 재발 방지 |
| `docs/` | 결제 흐름 검증 계획 · 결과 보고서 · 원본 로그 |
| 각 도메인 `CLAUDE.md` | 도메인별 규칙 · 주의사항 (락 순서, 멱등 규칙 등) |
