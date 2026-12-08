---
title: QR 서버 분리 → ACL 패턴 → PUSH 캐싱 전략 도입 → k6로 응답속도 개선 측정
tags: [아카이브, 학습]
created: 2026-12-04
updated: 2026-12-06
---

# QR 서버 분리 → ACL 패턴 → PUSH 캐싱 전략 도입 → k6로 응답속도 개선 측정

> **학습 대상**: Keeping 백엔드 (monolith + qr-service)
> **연관 소스**: `docs/architecture/overview.md`, `docs/patterns/acl-pattern.md`, `docs/patterns/caching.md`, `docs/architecture/ADR-001-push-based-caching.md`, `docs/portfolio/loadtest-results.md`, `k6/performance-comparison/`, `k6/aws-loadtest/`
> **최종 수치 기준**: `docs/portfolio/loadtest-results.md` (2026-02-21 AWS 3-서버 실측)

---

## 0. 개요 — 왜 이 주제인가 (학습 목표)

Keeping은 선불 포인트 기반 QR 결제 플랫폼이다. 초기에는 회원·매장·메뉴·지갑·선결제·QR 결제가 전부 하나의 Spring Boot 프로세스(`monolith`) 안에 있었다. 점심시간 QR 결제 트래픽이 평상시의 약 10배로 튀면서 **같은 JVM의 회원·매장 API까지 영향**을 받았고, 혼합 부하에서 QR 응답 p95가 평상시 대비 **4.2배 저하**되는 현상이 실측됐다 (`docs/portfolio/tech-highlights.md`).

이 학습 자료는 그 다음에 이어진 네 가지 결정과 그 결과를 처음부터 끝까지 따라간다.

1. **QR 서버를 별도 프로세스(`qr-service`)로 분리**한 결정 — 왜 분리했고, 어떤 대안을 탈락시켰는가.
2. **ACL(Anti-Corruption Layer) 패턴**으로 두 서비스의 경계를 지킨 구현 — 중복 DTO를 감수한 이유.
3. **PUSH 기반 캐싱 전략**으로 monolith 부하를 덜어낸 구조 — NONE/PULL/PUSH 세 모드를 전부 구현한 이유.
4. **k6 부하테스트**로 개선을 수치로 증명한 방법 — p95/p99를 어떻게 측정했고 무엇을 확인했는가.

학습 목표는 단순한 "개념 이해"가 아니라 **의사결정 재현 가능성**이다. 각 섹션은 "이유 / 대안 / 트레이드오프" 3종 세트를 빠뜨리지 않는다.

---

## 1. QR 서버 분리 (Monolith → MSA)

### 1-1. 분리 전 상태

분리 전 백엔드는 하나의 `KeepingApplication`이 15개 도메인(`auth`, `charge`, `wallet`, `store`, `menu`, `payment`, `notification` ...)을 전부 들고 있었다. QR 결제 경로는 다음과 같이 동일 JVM 안에서 끝났다.

```
Client → Nginx → monolith (QR 토큰 + Intent + PIN 검증 + 잔액 차감 + 알림)
                     ↓ (같은 스레드풀/같은 HikariCP/같은 Redis 커넥션풀)
                 MySQL keeping
```

문제는 네 가지였다.

1. **스레드풀/커넥션풀 공유로 인한 간섭**. 회원·매장 조회가 HikariCP 대기열을 점유하면 결제 요청이 **커넥션 획득 단계에서 대기**하고, DB 전체 부하 상승으로 결제 쿼리 자체도 느려졌다. `docs/portfolio/technical-review.md`에 기록된 것처럼 `hikaricp_connections_pending > 0` 상태가 평균적으로 관측됐다. (`PESSIMISTIC_WRITE + 3초 타임아웃`은 동시성 사고 방어 장치이며 실제 row lock 경합은 드물다 — 병목의 주원인은 커넥션 풀 포화와 DB 압박이다.)
2. **배포가 결합**. 매장 API를 고치려고 해도 결제가 포함된 전체를 재기동해야 했다. 결제 중 재기동은 멱등성·UNCERTAIN 처리가 완벽하지 않으면 위험하다.
3. **장애 전파**. 한 도메인의 예외가 공유 스레드풀을 점유하면 결제까지 같이 느려졌다.
4. **확장 단위가 커서 비효율**. 낮 시간대 결제 트래픽에만 맞춰 전체 모놀리스를 수평 확장해야 했다.

### 1-2. 왜 분리했나 (동기)

- **결제 경로 격리**: "돈을 다루는 경로"만 따로 떼어 자원·배포·장애 경계를 긋고자 했다.
- **서킷브레이커 적용 범위 축소**: 서킷은 "신뢰할 수 없는 경계"에만 의미가 있다. 모놀리스 내부 메서드 호출에 서킷을 적용하는 것은 과하지만, 두 프로세스 사이의 HTTP 호출이라면 Resilience4j CB로 명확한 fail-fast를 얻을 수 있다.
- **독립 배포**: qr-service는 결제 임계경로만 바뀌므로 자주 재기동되지 않고, monolith는 신규 도메인 추가로 자주 배포된다. 배포 주기가 다른 둘을 분리하면 서로의 리스크를 피할 수 있다.
- **장애 전파 차단**: monolith가 죽어도 QR 토큰 발급·Intent 생성은 qr-service + Redis + 캐시만으로 가능하게 설계(`docs/portfolio/loadtest-results.md` Test 3 참고 — Circuit Breaker OPEN 중에도 QR Create 100%, Intent 100% 정상).

### 1-3. 대안들

| 대안 | 요지 | 장점 | 단점 | 탈락 이유 |
|---|---|---|---|---|
| (a) **모놀리식 유지 + 내부 모듈화만** | 패키지 분리 + @Qualifier 로 묶음 | 가장 저렴. 배포 한 벌 | 스레드풀·커넥션풀 공유는 그대로. 자원 격리 실패 | 실측에서 "단일 EC2 MSA"도 3.6× 저하가 났음. 동일 JVM이면 더 심함 |
| (b) **Kafka로 비동기 분리** | QR 이벤트를 Kafka로 던지고 Consumer가 처리 | 처리량 극대화. 자연스러운 격리 | 결제는 **동기 응답(PIN 입력 → 즉시 승인 결과)**이 필수. 운영할 카프카 클러스터 비용/팀 역량 부담 | 결제의 사용자 인터랙션이 동기이므로 비동기로 덮을 이유가 없음 |
| (c) **DB까지 완전 물리 분리** | MySQL 인스턴스 자체를 두 개 | 완벽한 격리 | 백업·DR·모니터링 2배. 현재 트래픽 규모에 과함 | 논리 DB(`keeping`/`payment_service`)로도 스키마 격리 충분. 추후 물리 분리 여지 남김 |
| (d) **API Gateway 수준 라우팅만** | 같은 앱 두 인스턴스를 띄우고 Gateway가 경로별 분배 | 아주 저렴 | JVM·DB·도메인 경계가 없으므로 "분리"라 부를 수 없음 | 근본 문제(자원 공유)가 해결 안 됨 |

### 1-4. 선택: **Nginx Gateway + 동기 REST + /internal + 공유 MySQL(논리 분리)**

채택한 구조는 다음과 같다 (`docs/architecture/overview.md`).

```
Client → Nginx :80 ─┬─ /api/qr, /cpqr/*, /payments/*/approve → qr-service :8082
                    └─ 그 외                                  → monolith   :8080
                                   ↕ 동기 REST(/internal/*)
                                 X-Internal-Auth 헤더 이중 검증
                                   ↕ PUSH Webhook
                     monolith ─ /internal/cache/stores|menus/* ─ qr-service
```

근거:

- **동기 REST**는 결제의 사용자 시나리오(PIN 입력 → 즉시 결과)에 맞는다. 비동기 이벤트 큐는 사용자 요청-응답 모델과 맞지 않음.
- **Nginx는 얇게**. JWT·내부 토큰 검증을 Gateway에서 하지 않고 **각 애플리케이션에서 한다**. 이유는 두 가지. (1) JWT 공유 체계가 이미 있으므로 Gateway가 별도 검증을 추가할 필요가 없고, (2) `/internal/*`는 Nginx에서 **외부 요청은 403**으로 끊고 앱 컨트롤러에서 한 번 더 토큰을 검증해 이중 방어(defense in depth).
- **공유 MySQL의 논리 DB 분리**. 컨테이너 한 대에 `keeping`(monolith 사용)과 `payment_service`(qr-service 사용) 두 논리 DB. 스키마는 분리되고, 조인 불가능한 경계가 생긴다. 물리적으로는 한 대라 백업·DR 비용은 유지.

트레이드오프:

- (+) 배포 1벌 늘어남(중간 비용). 자원 격리는 JVM/스레드풀 단위로 확보.
- (+) 장애 전파 범위가 서비스 경계에 막힘.
- (−) 서비스 간 **네트워크 hop 1회 추가**. ACL + CB + 캐시로 보완.
- (−) 두 JWT 검증, 두 OpenAPI, 두 빌드. Spring Cloud Contract로 계약 드리프트를 방지.

### 1-5. 경계 결정 — 무엇을 qr-service로 옮겼나

qr-service로 옮긴 것:

- **QR 토큰 발급/스캔/소비**: 결제 임계경로의 첫 단계. Redis TTL 10초.
- **Payment Intent 생성·승인**: 결제 상태 머신(`PENDING → APPROVED/DECLINED/CANCELED/EXPIRED/UNCERTAIN → ROLLED_BACK`)과 낙관락(`@Version`).
- **Idempotency Key**: 결제·환불의 중복 차단. monolith에도 같은 이름의 도메인이 있지만 **두 서비스 모두 독립 복제**.
- **Payment Recovery Scheduler**: UNCERTAIN Intent 자동 복구(10초 주기).

monolith에 남긴 것:

- Customer/Owner 원본, Store/Menu 원본, Wallet/잔액/Lot 원본.
- OAuth + JWT 발급, PIN 검증 로직.
- 선결제(Toss), 거래 원장, 환불, 알림 전송(FCM/SSE).

기준은 한 가지. **"결제 임계경로에서만 쓰는 상태 + 멱등성 + 타임라인"은 qr-service, 다른 도메인도 공유하는 원본 데이터는 monolith**. 예를 들어 Wallet은 선결제·모임·통계도 함께 쓰므로 qr-service로 옮기면 결합이 오히려 더 생긴다.

### 1-6. DB 분리 수준

| 수준 | 채택 여부 | 이유 |
|---|---|---|
| 논리 DB 분리 (`keeping` / `payment_service`) | ✅ | 스키마·테이블 경계 확립. FK는 사라지고 조인은 **불가능**. |
| 물리 인스턴스 분리 | ❌ | 현재 트래픽 규모에서 운영·백업 비용이 이득 대비 과함. 필요 시 언제든 이전 가능. |
| 샤딩 | ❌ | 시기상조. |

위험: 같은 MySQL 인스턴스를 공유하므로 **connection storm**이 나면 두 서비스가 같이 영향받는다. 완화로 HikariCP pool size를 분리 서비스마다 다르게 튜닝. Redis도 같은 인스턴스지만 키 prefix(`qr:stores:*`, `auth:refresh:active:*`)로 경합 가능성 낮춤.

### 1-7. 인증 공유 — JWT_SECRET 같은 값 두 곳에서 검증

- 두 서비스 모두 **동일 `JWT_SECRET`(HS256) + 동일 issuer(`kakao-oauth2-jwt`)**로 JWT를 각자 검증.
- Nginx는 JWT를 **건드리지 않음**. `Authorization` 헤더를 그대로 전달.
- Refresh는 Redis 싱글 세션 (`auth:refresh:active:{role}:{userId}`). 발급은 monolith가 담당.

**Gateway에서 JWT 검증을 안 한 이유**:
1. 단일 책임 — Nginx는 경로 라우팅과 `/internal` 외부 차단만.
2. qr-service가 monolith DB를 조회해야 하는 의존성이 사라짐. 토큰 클레임만으로 userId/role 확인 완료.
3. 로컬 개발 시 Gateway 없이도 개별 서비스 테스트 가능.

주의: `JWT_SECRET`이 두 서비스에서 달라지는 순간 즉시 **전체 인증 실패**. 배포 시 환경변수 관리 필수.

---

## 2. ACL (Anti-Corruption Layer) 패턴

### 2-1. 정의와 DDD에서의 위치

DDD의 Anti-Corruption Layer는 두 **Bounded Context**가 만날 때 **한쪽의 모델이 다른 쪽을 오염시키지 않도록 경계를 두는 계층**이다. MSA에서는 이 경계가 네트워크를 가로지르므로 ACL은 추가로 타임아웃·서킷브레이커·캐시·정규화 같은 **장애 격리 장치**도 함께 담는다(`docs/patterns/acl-pattern.md` §1).

qr-service에서 monolith를 부르는 모든 통신은 `qr-service/src/main/java/com/ssafy/keeping/qr/acl/` 패키지를 반드시 거친다. 결제 도메인 모델이 monolith의 DTO 구조에 직접 묶이지 않고, 통신 실패의 파편도 도메인 계층까지 올라오지 않는다.

### 2-2. 왜 필요했나

qr-service가 monolith의 엔티티/DTO를 **직접 import** 했다고 가정해보자. 세 가지가 무너진다.

1. **배포 결합**. monolith의 `MenuResponse` 필드 하나만 바뀌어도 qr-service를 재컴파일·재배포해야 한다. 분리한 의미가 없어짐.
2. **모델 오염**. monolith의 `Menu` 엔티티에는 점주용 상태 필드(비활성/품절 사유/OCR 메타)가 섞여 있다. qr-service는 결제에 필요한 최소 정보만 알아야 한다.
3. **우발적 쓰기**. monolith Entity는 @ManyToOne 관계를 갖고 있다. qr-service가 이걸 받으면 JPA 영속성 컨텍스트에 진입할 수 있고, 실수로 관계 그래프를 따라 쓰기가 발생할 수 있다.

### 2-3. Keeping의 ACL 구현

#### 디렉토리 구조

```
qr-service/src/main/java/com/ssafy/keeping/qr/acl/
├── WalletClient.java         /internal/wallets/*    [strict CB]
├── CustomerClient.java       /internal/customers/*  [default CB]
├── StoreClient.java          /internal/stores/*     [default CB + cache]
├── MenuClient.java           /internal/menus/*      [default CB + cache]
├── NotificationClient.java   /internal/notifications/send  [lenient CB]
├── cache/
│   ├── StoreCacheRepository.java
│   └── MenuCacheRepository.java
├── warming/
│   └── CacheWarmingService.java
└── webhook/
    └── CacheWebhookController.java
```

#### Client의 역할

| Client | 책임 | CB 프로필 | RestTemplate |
|---|---|---|---|
| `WalletClient` | `getBalance`, `capture(idempotencyKey)`, `restore`, `refund`, `checkPaymentForRecovery`, `refundForRecovery` | **strict** (40% 실패율) | read / write / recovery 3종 분리 |
| `CustomerClient` | `verifyPin`, `getCustomer` | default (50%) | read |
| `StoreClient` | `getStore` (cache-first), `warmAll` | default (50%) | read |
| `MenuClient` | `getMenu`, `batch`, `warmAll` | default (50%) | read |
| `NotificationClient` | `sendToCustomer`, `sendToOwner` | lenient (70%, 실패 허용) | read |

WalletClient는 "돈을 움직이는" 유일한 Client이므로 CB 임계가 가장 엄격하다(40%). NotificationClient는 "실패해도 비즈니스 계속"이므로 가장 느슨하다(70%).

#### DTO 이중 보유 — 의도적 중복

같은 이름의 `WalletBalanceResponse`, `PinVerifyResponse`, `FundsCaptureRequest`, `FundsResponse`, `StoreResponse`, `MenuResponse` DTO가 **monolith와 qr-service 양쪽에 독립적으로 존재**한다. 이것은 실수가 아니라 의도다.

- monolith의 `domain/internal/dto/*.java` — **생산자 쪽 계약**.
- qr-service의 `acl/dto/*.java` — **소비자 쪽 계약**.

이렇게 하면 monolith가 필드를 추가·삭제해도 qr-service 코드는 "자기가 아는 필드"만 역직렬화한다. JSON의 유연성을 이용해 "하위 호환은 추가만, 삭제 전에는 Deprecate 기간" 같은 정책을 돌릴 수 있다.

#### 예시 흐름: 결제 승인 시 ACL 경유

```java
// qr-service — FundsService.capture (도메인 서비스)
FundsCaptureRequest request = FundsCaptureRequest.builder()
    .walletId(intent.getWalletId())
    .storeId(intent.getStoreId())
    .customerId(intent.getCustomerId())
    .amount(intent.getAmount())
    .items(snapshots)  // PaymentIntentItem → ItemSnapshot 변환
    .build();

FundsResponse response = walletClient.capture(request);  // ACL 경유

return FundsResult.builder()                             // ACL DTO → 도메인 모델
    .sufficient(response.isSufficient())
    .policyOk(response.isPolicyOk())
    .transactionId(response.getTransactionId())
    .errorCode(response.getErrorCode())
    .build();
```

핵심은 **도메인 계층(`PaymentIntent`, `FundsResult`)은 `FundsResponse`를 모른다**는 것. 변환은 서비스 계층에서만 일어난다.

### 2-4. 대안

| 대안 | 장점 | 단점 | 탈락 이유 |
|---|---|---|---|
| (a) **공통 라이브러리(jar 공유)** | DTO 중복 제거 | 공통 라이브러리 버전이 곧 **배포 결합**. 버전 bump 시 두 서비스 모두 재배포 | MSA의 "독립 배포" 목적 상실 |
| (b) **gRPC + protobuf 공유 스키마** | 타입 안전, 성능 좋음 | 브라우저 호환성 불필요하지만 운영·디버깅 도구 체인 신규 도입. Spring 생태계와 거리가 있음 | 현재 2-서비스 규모에 과함 |
| (c) **GraphQL Federation** | 클라이언트 관점에서 강력 | 서버 간 호출에는 불필요. 런타임 오버헤드 | 문제가 "서비스 간 통신 프로토콜"이 아님 |
| (d) **ACL + DTO 이중 보유 (채택)** | 배포 독립, 버전 격리 | DTO 코드 중복 | 중복을 감수하고 얻는 독립성이 크다 |

### 2-5. 트레이드오프와 Contract Testing

- (−) DTO 정의가 양쪽에 존재 → 필드 오타/누락 가능.
- (+) 대신 **Spring Cloud Contract 4.1.4**로 계약 테스트. monolith는 producer 쪽 계약을 YAML/Groovy로 명세하고, 빌드 시 Stub Jar를 생성. qr-service는 그 Stub으로 소비자 테스트를 돌린다. 계약 드리프트가 나면 CI에서 실패.
- 결과: "중복은 있지만, 중복이 어긋나면 빌드가 빨간불".

### 2-6. X-Internal-Auth 이중 방어

`/internal/*`는 서비스 간 호출 전용이다. 두 겹으로 막는다.

1. **Nginx**: 외부에서 들어오는 `/internal/*` 요청을 **403**으로 끊는다(`gateway/nginx.conf`).
2. **앱**: 컨트롤러에서 `@RequestHeader("X-Internal-Auth")` 값을 `internal.auth-token` 설정값과 비교. 불일치면 `InternalApiAuthException(401)`.

왜 이중인가?
- Nginx 설정이 변경·누락될 위험.
- 내부망 환경이 바뀌어도 앱 레벨 방어가 남아 있음.
- 토큰 값은 환경변수(`INTERNAL_AUTH_TOKEN`)로 주입. 두 서비스가 같은 값이어야 한다. 기본값은 하드코딩(`internal-service-token-12345`)이지만 프로덕션에선 반드시 오버라이드.

---

## 3. PUSH 기반 캐싱 전략

### 3-1. 문제

qr-service의 결제 임계경로에서 Store·Menu 조회는 **매 결제마다** 일어난다.

```
POST /cpqr/{sessionToken}/initiate
  → PaymentIntentService.initiate
     ├─ storeClient.getStore(storeId)         ← 매번
     ├─ menuClient.batch(List<menuId>)        ← 매번
     ├─ 유효성 검증 (동일 매장, 활성, 재고)
     └─ payment_intent INSERT
```

NONE 모드(캐시 없음)에서 이 두 호출은 **monolith HTTP 왕복 2번 + DB select 2번**이다. 배경 부하가 있는 상태(회원·매장 API로 monolith가 바쁜 상태)에서 이 왕복은 서버 내부 쿼리 대비 **수백 ms 단위**로 늘어난다.

실측(`loadtest-results.md` Test 2, NONE 모드): Intent p95 **1084 ms**, Approve p95 **1123 ms**. 거의 전적으로 **monolith 조회 호출이 지연된 결과**.

### 3-2. 3-mode 토글 설계 (`CACHE_MODE=NONE|PULL|PUSH`)

환경변수 `CACHE_MODE`로 런타임에 선택(`qr-service/.../config/CacheModeConfig.java`).

| 모드 | 동작 | 정합성 | 가용성 | 용도 |
|---|---|---|---|---|
| **NONE** | 항상 monolith 호출 | 최고(실시간) | 낮음(monolith 의존) | 개발·디버깅, 캐시 문제 격리 시 |
| **PULL** | Cache-Aside. 미스 시 monolith + TTL 저장 | TTL 동안 stale 가능 | 중간 | 모놀리식 호환 모드, PUSH 장애 시 폴백 |
| **PUSH**(기본) | 조회는 캐시 우선, 변경은 webhook 즉시 갱신 | 최고(수 초 내) | 높음 | 프로덕션 |

**세 모드를 전부 구현한 이유**

1. **장애 폴백**. PUSH webhook 인프라 자체에 문제가 생겼을 때 즉시 PULL로 내려 "monolith 직결 + TTL"로 운영 연속성 확보.
2. **A/B 비교 측정**. 동일 환경/동일 스크립트에서 캐시 전략을 바꿔 수치를 비교하려면 런타임 스위치가 필요했다. `loadtest-results.md` Test 2가 그 결과.
3. **점진 전환**. 프로덕션을 PUSH로 처음부터 몰고 가기보다 NONE → PULL → PUSH 순으로 검증.

### 3-3. 선택: PUSH 기본

**이유**: 결제 경로는 cache miss의 지연 비용이 매우 크다. 또한 점주가 메뉴 가격을 수정했는데 고객 화면에 **몇 분간 옛 가격**이 보이면 정합성 사고로 직결된다(영수증 클레임, 부당이득 의심).

PUSH는 두 가지 요소를 조합한다.

#### (A) 시작 시 Cache Warming

```java
// qr-service/.../acl/warming/CacheWarmingService.java
@Async
@EventListener(ApplicationReadyEvent.class)
public void warmOnStartup() {
    if (!cacheWarmingEnabled) return;
    storeClient.warmAll();    // GET /internal/stores/all → Redis SET qr:stores:{id}
    menuClient.warmAll();     // GET /internal/menus/all  → Redis SET qr:menus:{id}
}
```

기동 직후 첫 결제에서도 **Cache Hit**를 보장. Cold Start 지연을 없앤다.

#### (B) 변경 시 Webhook Push

```
monolith: StoreService.editStore(id, dto)
  └─ @Transactional
       ├─ storeRepository.save(store)
       └─ TxUtils.afterCommit(() -> ...)  ← 트랜잭션 성공 후 실행 예약
            └─ QrServiceWebhookPublisher.publishStoreUpdate(store)
                 └─ @Async("webhookExecutor")
                      @Retryable(500ms → 1s → 2s, 3회)
                      POST {qr-service.url}/internal/cache/stores/{id}
                      @Recover → 로그만 (fire-and-forget)
```

```
qr-service: CacheWebhookController.updateStoreCache(id, body)
  ├─ X-Internal-Auth 검증
  ├─ body == null  → Redis DEL qr:stores:{id}   (삭제)
  └─ body 존재     → Redis SET qr:stores:{id}   (갱신)
```

포인트:

- **afterCommit**. "DB 반영된 사실"만 webhook으로 전파. 롤백된 변경을 캐시로 넘기지 않음.
- **@Async + @Retryable(500ms → 1s → 2s)**. 호출자(점주 API 응답)는 webhook 완료를 기다리지 않음 — fire-and-forget.
- **@Recover**는 최종 실패 시 **로그만** 남기고 예외 삼킴. monolith 본 비즈니스에 영향 없음.
- 일관성은 **eventual**. 실패해도 다음 CUD에서 복구되거나, 조회 시 Cache Miss로 monolith fallback.

### 3-4. 대안 비교

| 대안 | 핵심 | 단점 | 탈락 이유 |
|---|---|---|---|
| (a) **Local in-memory (Caffeine)** | JVM 힙에 캐시 | 인스턴스마다 다른 상태. qr-service 수평 확장 시 불일치 | Redis 공유 캐시가 MSA에 더 자연스럽다 |
| (b) **Write-through (monolith가 Redis 직접 씀)** | monolith가 자기 DB 저장 직후 Redis에 같이 씀 | monolith가 qr-service의 캐시 키 스키마·TTL·직렬화 포맷을 알아야 함. **서비스 경계 위반** | ACL 경계 철학 파괴 |
| (c) **Redis Pub/Sub** | monolith가 publish, qr-service가 subscribe | 이벤트 순서 보장·중복 제거 부담. 장애 시 메시지 유실 | 규모 대비 운영 복잡 |
| (d) **Outbox + CDC (Debezium)** | DB binlog → Kafka → qr-service consumer | 매우 강한 보증 | 인프라(카프카 클러스터 + 디비지움 + 스키마 레지스트리) 과함 | 현재 트래픽과 팀 역량에 과투자 |
| (e) **Webhook + Spring Retry (채택)** | HTTP POST + @Async + @Retryable | 네트워크 의존. 최종 실패 가능 | 규모에 맞고, Cache Miss로 자동 보정되므로 충분 |

### 3-5. 실패 처리

| 시나리오 | 동작 | 최종 일관성 |
|---|---|---|
| webhook 전송 3회 재시도 모두 실패 | @Recover가 로그 + 메트릭(`qr_webhook_recover_total`) | 다음 CUD 또는 Cache Miss 조회 시 자동 복구 |
| Redis 다운 | `StoreCacheRepository` 예외 → Cache Miss 간주 → monolith fallback | 모놀리스 부하 증가. CB가 뒤따라 차단 가능 |
| monolith 다운 | Cache Miss 시 호출 → 타임아웃/CB OPEN | 기존 캐시로 조회는 생존(Test 3에서 Intent 100% 성공 확인) |

운영 가이드:

- webhook 실패 메트릭이 임계를 넘으면 경보.
- `CACHE_MODE`를 **런타임**(환경변수 재주입 + 롤링 재기동)으로 `PULL`로 내리는 게 1차 대응. `NONE`은 최후 수단.

### 3-6. TTL 설계

캐시가 두 층으로 존재한다 (`docs/patterns/caching.md` §5).

| 레이어 | 대상 | TTL | 설명 |
|---|---|---|---|
| Spring `@Cacheable` CacheManager | `"stores"` | **5분** | 서비스 메서드 레벨 캐시 |
| Spring `@Cacheable` CacheManager | `"menus"` | **2분** | 변경이 잦은 메뉴 |
| RedisTemplate 직접 저장 | PUSH/워밍으로 적재된 원본 DTO | 명시 TTL **없음(실질 무한)** | webhook으로 실시간 갱신되므로 권위 사본 |

TTL이 길어도 **변경 즉시 webhook으로 갱신되므로 stale 기간이 짧다**. Cache Miss가 나면 monolith 동기 호출 후 Redis에 채움.

### 3-7. 실제 코드 위치

| 역할 | 경로 |
|---|---|
| 캐시 저장소(Store) | `qr-service/src/main/java/com/ssafy/keeping/qr/acl/cache/StoreCacheRepository.java` |
| 캐시 저장소(Menu) | `qr-service/src/main/java/com/ssafy/keeping/qr/acl/cache/MenuCacheRepository.java` |
| 캐시 워밍 | `qr-service/src/main/java/com/ssafy/keeping/qr/acl/warming/CacheWarmingService.java` |
| Webhook 수신 | `qr-service/src/main/java/com/ssafy/keeping/qr/acl/webhook/CacheWebhookController.java` |
| 캐시 모드 토글 | `qr-service/src/main/java/com/ssafy/keeping/qr/config/CacheModeConfig.java` |
| CacheManager TTL | `qr-service/src/main/java/com/ssafy/keeping/qr/config/CacheConfig.java` |
| Webhook 발행 | `monolith/src/main/java/com/ssafy/keeping/domain/internal/webhook/QrServiceWebhookPublisher.java` |
| 스레드풀(webhookExecutor) | `monolith/src/main/java/com/ssafy/keeping/global/config/AsyncConfig.java` |
| CUD 트리거 | `monolith/.../domain/store/service/StoreService.java`, `.../menu/service/MenuService.java` |
| Internal 제공 엔드포인트 | `monolith/.../domain/internal/controller/InternalStoreController.java`, `InternalMenuController.java` |

---

## 4. k6 부하테스트 — "얼마나, 어떻게 측정했나"

### 4-1. k6 세트 구성

`k6/` 하위에 3개 세트(`k6/README.md`).

| 세트 | 목적 |
|---|---|
| `k6/prepayment/` | 선결제(토스) API 단독 부하 — 예약/승인 경로, 동시성 |
| `k6/performance-comparison/` | **NONE/PULL/PUSH 3모드 비교** (이 학습의 핵심) |
| `k6/aws-loadtest/` | AWS 3-서버 실측 + Circuit Breaker 장애 주입 테스트 |

### 4-2. performance-comparison — 캐시 모드별 비교

구성(`k6/performance-comparison/README.md`):

- **동일 인프라, 동일 스크립트, CACHE_MODE만 변경**해서 NONE/PULL/PUSH 3회 실행.
- 두 스크립트를 **동시에** 돌린다.

```
터미널 1: 01-background-load.js   (모놀리스를 "바쁘게" 만드는 역할)
  scenarios.background_load:
    executor: 'constant-vus'
    vus: 50 (기본)
    duration: 5m (기본)
  반복 호출: GET /wallets/individual/balance,
             GET /wallets/both/balance,
             GET /stores/{id},
             GET /stores/{id}/menus
  sleep 0.3~0.5s

터미널 2: 02-qr-payment-flow.js   (QR 결제 3단계의 개별 시간 측정)
  scenarios.qr_payment:
    executor: 'ramping-vus', startVUs: 0
    stages: 30s→target/2  →  30s→target  →  30s→target(steady)  →  30s→0
  기본 target VU: 50
  측정 메트릭:
    qr_create_time  (POST /api/qr)
    intent_time     (POST /api/qr/cpqr/{tokenId}/initiate)
    approve_time    (POST /api/qr/payments/{intentId}/approve)
    total_flow_time
  Threshold:
    qr_create_time p95 < 500ms
    intent_time    p95 < 500ms
    approve_time   p95 < 1000ms
    http_req_failed      < 5%
```

- 각 모드 테스트 사이 **5분 쿨다운**(이전 테스트의 남은 영향 제거).
- PUSH 모드는 컨테이너 재기동 후 **30초 대기**(캐시 워밍).
- 테스트 데이터: Customer 100명, Store 20개, Menu 200개, Wallet 100개(Store마다 100,000원씩 충전), 모든 Customer PIN=`123456`.

### 4-3. prepayment — 선결제 집중 부하

- `prepayment_reserve_test.js`: 예약 단계만 breakpoint 테스트 (VU를 증가시키며 무너지는 지점 관찰).
- `prepayment_reserve_steady.js`: 예약 정상 부하.
- `prepayment_reserve_confirm_e2e.js`: 예약 → 승인 E2E.

주로 **비관적 락 + 원자적 UPDATE(`decrementLotIfEnough`) 경합**을 검증. 동시 결제로 잔액이 음수로 떨어지지 않는지, 멱등성 키로 중복 결제가 차단되는지 확인.

### 4-4. aws-loadtest — 원격 EC2 3서버 실측

인프라(`docs/portfolio/loadtest-results.md`):

| 서버 | IP | 역할 |
|---|---|---|
| Nginx Gateway | 43.203.181.93 | 리버스 프록시 |
| Monolith | 3.34.177.179 | Main API + MySQL + Redis |
| QR Service | 15.164.166.133 | QR + MySQL(payment_service) + Redis |

스크립트:
- `background-load.js`, `qr-payment.js`, `common.js` — k6 시나리오.
- `chaos-test.sh` — 장애 주입(예: `docker stop loadtest-monolith`).
- `monitor-cb.sh` — Resilience4j Circuit Breaker 상태 실시간 모니터링.
- `run-all-modes.sh` — NONE/PULL/PUSH 3모드 자동 실행 래퍼.

### 4-5. 측정 지표

- **Latency**: p50/p95/p99 (Trend 메트릭).
- **Throughput**: TPS (`http_reqs`).
- **Error rate**: `http_req_failed`, 커스텀 `payment_failures`.
- **Checks pass rate**: 각 단계별 status code·응답 필드 존재 여부.
- (서버 사이드) Micrometer → Prometheus → Grafana. 핵심 3종:
  - `hikaricp_connections_pending` — DB 커넥션 병목.
  - `jvm_gc_pause_seconds` — GC 지연.
  - Resilience4j `resilience4j_circuitbreaker_state{name=...}` — CB 상태.

### 4-6. 실제 수치 (loadtest-results.md, 2026-02-21)

#### Test 2: 배경 부하 50 VUs + QR 결제 (핵심 테스트)

| Mode | TPS | qr_create p95 | intent p95 | approve p95 | Error Rate |
|---|---|---|---|---|---|
| **NONE** | 8.82 | 1072 ms | 1084 ms | 1123 ms | 0.50% |
| **PULL** | 9.07 | 1071 ms | 638 ms | 785 ms | 0.36% |
| **PUSH** | **9.70** | 1071 ms | **262 ms** | **597 ms** | 0.43% |

| Metric | NONE → PUSH | 개선 |
|---|---|---|
| intent_time p95 | 1084 → 262 ms | **-76%** |
| approve_time p95 | 1123 → 597 ms | **-47%** |
| TPS | 8.82 → 9.70 | +10% |

#### Test 1: 배경 부하 없음

| Mode | TPS | qr_create p95 | intent p95 | approve p95 |
|---|---|---|---|---|
| PUSH | 8.68 | 70 ms | 1608 ms | 2426 ms |
| PULL | 9.94 | 40 ms | 1304 ms | 1993 ms |
| NONE | 9.78 | 40 ms | 1337 ms | 2063 ms |

배경 부하 없음 시 캐시 효과가 **사라진다**. intent/approve는 오히려 Test 2보다 높게 나왔는데, 이는 monolith가 놀고 있어서 캐시 Redis 네트워크 hop의 상대적 비중이 커졌기 때문(PUSH가 살짝 느린 결과). **캐시는 병목이 있을 때만 이득**이라는 것을 수치로 확인.

#### Test 3: Circuit Breaker 장애 격리

시나리오: 테스트 시작 후 30초에 monolith `docker stop`, 120초에 `docker start`.

| 단계 | 성공률 | 설명 |
|---|---|---|
| QR Create | **100%** (115/115) | Redis 직접 사용, monolith 불필요 |
| Intent | **100%** (115/115) | 캐시된 Store/Menu로 처리 |
| Approve | **67%** (78/115) | PIN/잔액은 monolith 필수 → CB OPEN 중 503 |

- Circuit Breaker OPEN 전환: 약 38초 (failureRateThreshold 50% 초과).
- OPEN 지속: 약 94초. 재기동 후 HALF_OPEN → CLOSED 복귀.
- 503 에러 메시지 "고객 서비스가 일시적으로 이용 불가합니다" (fast-fail, 타임아웃 대기 없음).

#### 서버 분리 효과 (tech-highlights.md 누적 결과)

| 환경 | QR 단독 p95 | 혼합 부하 p95 | 저하 |
|---|---|---|---|
| 모놀리식 단일 | 19.42 ms | 81.61 ms | 4.2× |
| MSA 단일 EC2 | 24.72 ms | 88.99 ms | 3.6× |
| **MSA 서버 분리** | 25 ms | **43.56 ms** | **1.74×** |

혼합 부하 p95 **88.99 ms → 43.56 ms (-51%)**. "코드상 MSA"만으로는 부족했고 **EC2 물리 분리까지 했을 때 비로소 진정한 격리**가 확보됐다는 교훈.

### 4-7. 결과 해석 — 왜 이런 차이가 났나

**NONE → PUSH에서 intent -76%가 의미하는 것**: Intent 단계의 병목은 "결제 로직"이 아니라 **monolith에 쌓인 조회 대기열**이었다. monolith가 회원·매장 API로 바쁠 때 `/internal/stores/{id}`·`/internal/menus/batch` 호출이 HikariCP queue에서 대기하면서 왕복이 1초가 넘어갔다. PUSH 모드에서 이 왕복이 **Redis 조회(수 ms)**로 대체되면서 p95가 4분의 1로 줄었다.

**Approve가 -47%에 그친 이유**: Approve는 PIN 검증 + 잔액 차감으로 구성되는데, 둘 다 **monolith 동기 호출이 필수**다(캐싱 불가 — PIN은 보안, 잔액은 정합성). 그래서 Approve의 감소폭은 "Store/Menu 조회는 생략됐지만 PIN·자금 쓰기 호출은 여전히 monolith로 감"에 해당.

**PULL이 NONE 대비 intent 41% 개선**: 첫 조회는 Miss로 monolith를 가지만, 이후 반복되는 store/menu 조합은 Cache Hit. 시간이 갈수록 Hit율이 올라가 p95가 내려간다. 다만 TTL(2–5분) 만료 구간에는 다시 Miss가 발생한다.

**TPS가 10%만 오른 이유**: 스크립트의 `sleep(0.3) + sleep(0.3) + sleep(1)`로 한 iteration이 최소 1.6초 고정. VU 50 기준 이론 상한 TPS는 ~31. 실측 9.7은 배경 부하의 간섭 때문. TPS 관점에서는 병목이 "레이턴시"가 아니라 "VU 모델" 자체.

### 4-8. 재현 방법

```bash
# 사전: Customer 100 + Store 20 + Menu 200 + Wallet 100 테스트 데이터 준비
# 서버는 LOADTEST_BACKDOOR_ENABLED=true + X-Test-User-Id/Role 헤더 방식으로 인증 우회.

# --- performance-comparison (로컬 또는 AWS) ---
# 상황1 (모놀리식 단일): Nginx가 /api/qr → monolith:8080, qr-service 중지
# 상황2 (MSA, 캐시 없음): CACHE_MODE=NONE 으로 qr-service 기동
# 상황3 (MSA, 캐시): CACHE_MODE=PUSH + 30초 대기(워밍)

# 터미널 1
k6 run -e BASE_URL=http://<NGINX_IP> k6/performance-comparison/01-background-load.js

# 터미널 2 (터미널1 시작 후 10초 뒤)
k6 run -e BASE_URL=http://<NGINX_IP> k6/performance-comparison/02-qr-payment-flow.js

# VU/시간 조절 예
k6 run -e BASE_URL=http://<IP> -e BG_VUS=100 -e BG_DURATION=10m k6/performance-comparison/01-background-load.js
k6 run -e BASE_URL=http://<IP> -e QR_VUS=100 -e QR_DURATION=5m  k6/performance-comparison/02-qr-payment-flow.js

# --- aws-loadtest (EC2 3서버 + 장애 주입) ---
bash k6/aws-loadtest/run-all-modes.sh       # 3모드 자동 실행
bash k6/aws-loadtest/chaos-test.sh          # monolith 일시 중단
bash k6/aws-loadtest/monitor-cb.sh          # CB 상태 실시간
```

결과 저장은 `--out json=results/xxx.json`. 결과 템플릿은 `k6/performance-comparison/result-template.md`.

---

## 5. 요약 — 배운 것

### 5-1. 서비스 분리 결정 시 체크리스트

1. **동일 JVM 안에서 자원 간섭이 실제로 관측되는가?** (HikariCP pending, GC spike, 스레드풀 포화)
2. **분리 대상의 배포 주기가 나머지와 다른가?** 같다면 모듈화만으로 충분.
3. **장애 경계가 의미 있는가?** 분리 후에도 분리된 서비스가 상대에 **동기 의존**한다면 장애는 그대로 전파된다. ACL + CB + 캐시가 반드시 함께.
4. **동기 응답이 필수인가?** 비동기로 덮을 수 없는 사용자 경험(결제 PIN 입력)이면 동기 REST가 맞다.
5. **DB 분리 수준**: 논리 DB → 물리 인스턴스 → 샤딩. 필요한 만큼만. 한 번에 다 하지 말 것.
6. **인증/인가**: Gateway 검증 vs 앱 검증. JWT 공유 전략이 정해져 있다면 앱 검증이 단순하다.

### 5-2. ACL vs 공유 모듈 선택 기준

| 상황 | 권장 |
|---|---|
| 두 서비스의 배포 주기가 정말 독립적이어야 함 | **ACL + DTO 이중 보유** |
| 조직이 하나, 리포지토리가 하나, 항상 같이 배포 | 공통 라이브러리(jar 공유) 또는 모노레포 빌드 |
| 스키마 드리프트 위험이 큼 | ACL + **Contract Test** (Spring Cloud Contract, Pact) |
| DTO가 거의 변하지 않음 | ACL 단독으로 충분 |

핵심: **"중복 코드를 줄이는 것"이 MSA의 목적이 아니다.** 독립 배포와 장애 경계가 목적. 중복을 감수하라.

### 5-3. 캐시 전략 선택 체크리스트

| 질문 | 기준 |
|---|---|
| 원본 데이터 변경 주기는? | 드물다 → TTL 길게, PUSH 가능. 자주 → Write-through 또는 no-cache |
| 쓰기 빈도 vs 읽기 빈도? | R >> W → 캐싱 효과 큼. R ≈ W → 효과 작거나 음 |
| Cache Miss의 비용은? | 크다(결제 임계경로) → Warming + PUSH. 작다 → PULL로 충분 |
| 일관성 요구 수준? | Strong → 캐시 안 쓰거나 Write-through. Eventual 허용 → PUSH + fire-and-forget |
| 캐시 장애 시 폴백? | 원본 직결 가능해야 함(CB로 보호). 폴백 없이 캐시만 믿으면 안 됨 |
| 분산 환경인가? | Yes → Redis/외부 캐시. No → Caffeine 가능 |

### 5-4. 부하테스트 설계 원칙

1. **배경 부하 + 측정 부하 분리**. 측정 대상 API만 때리면 현실적이지 않다. 병목은 "다른 API가 바쁠 때" 드러난다.
2. **VU 수·램프업·steady·램프다운**. 콜드스타트는 측정에서 제외(초기 30초).
3. **p95/p99에 집중**. 평균은 거짓말. p99는 사용자 만족도의 진짜 지표.
4. **Threshold를 코드에 박기**. 회귀 방지용. `k6`는 Threshold 미달 시 exit code ≠ 0.
5. **동일 조건으로 여러 모드를 비교**. A/B 테스트처럼 한 변수만 바꾼다(여기서는 `CACHE_MODE`).
6. **서버 사이드 메트릭 함께 본다**. 클라이언트 p95만 보면 원인 분석 불가. Prometheus + Grafana.
7. **장애 주입까지**. chaos 테스트로 CB 전환을 실제로 확인.

---

## 6. 면접/시험 대비 Q&A

### Q1. "왜 QR만 분리했나? 나머지 도메인은?"

**A.** 세 가지 기준을 모두 충족한 유일한 도메인이 QR 결제였다.
(1) **트래픽 패턴이 다르다** — 결제는 점심·저녁 피크가 뚜렷. 다른 도메인과 확장 단위를 같이 둘 이유가 없다.
(2) **자원 경합 관측됨** — HikariCP pending이 결제 시간에 집중.
(3) **장애 격리 가치가 크다** — "돈 경로"가 별도 프로세스면 다른 도메인 장애가 결제에 번지지 않는다.
Wallet·Store·Menu는 선결제·모임·통계 등 여러 도메인이 공유 — 분리하면 오히려 결합이 늘어남.

### Q2. "왜 Kafka 안 썼나? MSA = Kafka 아닌가?"

**A.** Kafka는 **비동기 이벤트 스트림**이 필요할 때 빛나는 도구다. 결제의 사용자 시나리오는 "PIN 입력 → 즉시 승인 결과" — **동기 응답**이 필수다. Kafka로 덮을 수 있는 건 후처리(정산·감사 로그)지 결제 임계경로가 아니다. 또한 현재 2-서비스 규모에 카프카 클러스터 운영(브로커 3대 + ZK/KRaft + Schema Registry + 모니터링)은 **운영 비용 과투자**. 필요해지면 도입하기로 보류.

### Q3. "캐시 PUSH vs PULL 차이?"

**A.** 업데이트 방향이 반대다.

- **PULL (Cache-Aside)**: 조회 시점에 캐시를 확인, miss면 원본 → 캐시 저장. 캐시는 **수동적**. 변경이 생겨도 캐시는 모르고 TTL 만료를 기다린다. → stale 기간 = TTL.
- **PUSH**: 원본이 변경될 때 **능동적으로** 캐시를 갱신/삭제. 조회는 캐시 우선. stale 기간 = webhook 전송 시간(수 초).

Keeping은 **가격이 틀리면 영수증 클레임**이 생기므로 stale 허용도가 낮아 PUSH 선택. TTL만으론 부족.

### Q4. "PUSH webhook 실패 시 데이터 불일치는 어떻게?"

**A.** 세 겹으로 방어한다.
(1) **@Retryable(500ms → 1s → 2s, 3회)** — 일시 장애 흡수.
(2) 최종 실패 시 **@Recover가 로그 + 메트릭만** 남기고 예외 삼킴(fire-and-forget). monolith 본 비즈니스엔 영향 없음.
(3) **다음 CUD의 webhook이 성공하면 자동 복구**. 또는 조회 시점의 **Cache Miss**가 monolith fallback을 타면서 최신화.
일관성은 **eventual**이다. 금전 직접 관련(잔액·PIN)은 캐시 안 쓰므로 불일치 위험 원천 차단. 메뉴 가격 같은 카탈로그는 수 초 stale을 허용 가능.

### Q5. "k6 p99가 의미하는 것은?"

**A.** 전체 요청의 **99%가 해당 시간 안에 응답**됐다는 뜻. 나머지 1%는 그보다 느렸다. 평균(mean)은 outlier에 약해 거짓말을 하지만 p99는 "실제로 느린 꼬리"를 드러낸다. 결제처럼 사용자가 대기하는 경로는 p99가 핵심 SLA 지표. p95 대비 p99가 급등하면 **꼬리 레이턴시(tail latency)** 원인(GC spike, lock contention, full GC) 조사가 필요.

### Q6. "왜 DB를 물리적으로 분리하지 않았나?"

**A.** 세 가지 이유. (1) 현재 트래픽에서 이득보다 **백업·DR·모니터링 비용이 크다**. (2) 논리 DB(`keeping`/`payment_service`)로 **스키마 경계·조인 불가능**을 확보해 코드 레벨 디커플링은 이미 달성. (3) 나중에 물리 분리가 필요하면 `payment_service` 스키마만 덤프-복원하면 되므로 **마이그레이션 경로가 열려 있다**. 지금은 "논리 분리 + 공유 인스턴스"가 스위트 스팟.

### Q7. "CACHE_MODE를 왜 3개 다 구현했나? PUSH만 있으면 되지 않나?"

**A.** 세 이유.
(1) **A/B 측정**: NONE/PULL/PUSH 개선 효과를 수치로 증명하려면 런타임 스위치가 필요했다(`loadtest-results.md` Test 2).
(2) **장애 폴백**: PUSH webhook 인프라에 문제가 생기면 즉시 PULL로 내려 운영 지속. NONE은 캐시 자체를 의심할 때.
(3) **점진 전환**: 프로덕션을 처음부터 PUSH로 밀지 말고 NONE → PULL → PUSH로 신뢰 쌓기.

### Q8. "Circuit Breaker는 왜 3 프로필(strict/default/lenient)로 나눴나?"

**A.** Client마다 **"실패가 허용되는 정도"가 다르다**.
- `WalletClient` = 돈 이동. 40%만 실패해도 차단. fail-fast가 안전.
- `StoreClient/MenuClient/CustomerClient` = 일반 읽기·검증. 50%.
- `NotificationClient` = 실패해도 결제 계속. 70%까지 참음.
한 프로필로 모든 Client를 덮으면 "안전한 쪽은 너무 빨리 차단되고, 중요한 쪽은 너무 늦게 차단된다".

### Q9. "ACL DTO를 두 서비스에 중복으로 두는 것이 나쁜 설계 아닌가?"

**A.** 중복 코드는 비용이지만 **독립 배포와 버전 격리를 얻는 대가**다. 공통 jar로 DTO를 공유하면 그 jar의 bump가 곧 두 서비스의 동시 재배포가 되어 MSA의 목적을 무너뜨린다. 대신 **Spring Cloud Contract**로 스키마 드리프트를 CI 단계에서 잡는다. "중복은 있지만, 어긋나면 빌드가 빨간불".

### Q10. "k6 대신 JMeter / Gatling 쓰면 안 되나?"

**A.** 도구 기본기는 비슷하다. k6를 택한 이유는 (1) **JS 스크립트가 가볍고 Git 친화적**. (2) `Trend`, `Counter`, `Rate` 커스텀 메트릭을 코드로 정의 → threshold에 바로 연결. (3) **xk6-prometheus-remote-write**로 Grafana 연동 자연스러움. JMeter GUI 기반 시나리오와 비교해 운영·CI에 올리기 쉽다.

### Q11. "Cache Warming을 기동 시 전량 로드하는데, Store/Menu가 10만 건이 되면?"

**A.** 현재 규모(Store 20, Menu 200)에선 무리 없음. 장기적으로는 (a) **인기 Store/Menu만 warming** (결제 통계 기반 top N), (b) **백그라운드 점진 warming**(기동 후 수 분에 걸쳐), (c) **warming 없이 PUSH만**(첫 요청만 miss 허용). 현재 선택은 (완전 warming)이지만 `CACHE_WARMING_ENABLED=false`로 끌 수 있다.

### Q12. "UNCERTAIN 복구는 왜 필요한가? 캐싱과 관련 있나?"

**A.** 캐시와 직접 관련은 없지만 **서비스 분리의 필연적 결과**다. qr-service가 monolith의 capture를 호출하는 도중 타임아웃/CB OPEN이 나면 "돈이 차감됐는지 아닌지 모른다". 이 상태가 **UNCERTAIN**. `PaymentRecoveryService`(10초 주기)가 `/internal/payments/check?idempotencyKey=`로 실제 결과를 확인하고 필요 시 환불. 캐시는 조회만 다루므로 UNCERTAIN 흐름엔 관여하지 않는다. 즉 **결제 정합성은 캐시가 아닌 멱등성 키 + UNCERTAIN 복구가 책임진다**.

### Q13. "ACL을 gRPC로 바꾸면 더 빨라지지 않나?"

**A.** 직렬화 비용은 줄 수 있지만 현재 병목은 **직렬화가 아니라 monolith의 DB 조회/락 대기**다. 수치상 intent 1084 ms 중 HTTP 직렬화 오버헤드는 수 ms 수준. gRPC로 얻을 개선폭보다 캐싱으로 얻는 -76%가 훨씬 크다. 캐싱이 잡을 수 없는 **쓰기 경로**가 병목이 된다면 그때 재검토.

### Q14. "Nginx에서 JWT 검증을 하면 뒤쪽 서비스가 더 가볍지 않나?"

**A.** 이론상 맞지만 두 가지 이유로 안 했다. (1) **상태 없는 Gateway 유지**: Nginx가 JWT 라이브러리·시크릿을 알아야 해서 설정이 무거워진다. (2) **각 서비스가 인증을 직접 책임지는 편이 로컬 개발·테스트가 단순**. JWT 검증은 HS256 기준 **< 1ms** 수준이라 중복 검증 비용은 무시 가능. 보안 관점(depth-in-defense)에서도 유리.

### Q15. "PUSH 모드에서 Store 삭제가 일어나면 진행 중인 결제는?"

**A.** webhook이 Store 삭제를 캐시에 반영하기 전/후 각각 다르다.
- 반영 전: 진행 중인 Intent는 이미 검증을 통과했으므로 그대로 승인됨(금액·메뉴는 snapshot 저장).
- 반영 후: 새 Intent 생성은 `storeClient.getStore`에서 Cache Miss → monolith에서 404 → 거부.
- 잔액 차감 시점에는 monolith가 원본을 확인하므로 **권위 있는 차단**은 monolith에서 걸림.
즉 **snapshot + monolith 원본 검증**의 2단 방어로 "캐시와 원본의 순간적 불일치"가 결제 사고로 이어지지 않도록 설계됨.

---

## 부록. 핵심 파일 맵

```
# 아키텍처 문서
docs/architecture/overview.md
docs/architecture/service-communication.md
docs/architecture/ADR-001-push-based-caching.md
docs/patterns/acl-pattern.md
docs/patterns/caching.md
docs/archive/migration/MSA_MIGRATION_ARCHITECTURE.md
docs/archive/migration/QR-SERVICE-MIGRATION.md
docs/portfolio/loadtest-results.md
docs/portfolio/tech-highlights.md
docs/portfolio/technical-review.md

# qr-service 핵심 코드
qr-service/src/main/java/com/ssafy/keeping/qr/
├── acl/
│   ├── WalletClient.java / CustomerClient.java
│   ├── StoreClient.java  / MenuClient.java
│   ├── NotificationClient.java
│   ├── cache/StoreCacheRepository.java
│   ├── cache/MenuCacheRepository.java
│   ├── warming/CacheWarmingService.java
│   └── webhook/CacheWebhookController.java
├── config/
│   ├── CacheModeConfig.java
│   ├── CacheConfig.java
│   └── RestTemplateConfig.java   (read/write/recovery 3종)
├── domain/intent/
│   ├── PaymentIntent.java (@Version 낙관락)
│   ├── PaymentIntentService.java
│   ├── FundsService.java
│   └── PaymentRecoveryService.java (@Scheduled(10s))
└── domain/idempotency/IdempotencyService.java

# monolith 핵심 코드 (분리 경계)
monolith/src/main/java/com/ssafy/keeping/
├── domain/internal/
│   ├── controller/InternalWalletController.java
│   ├── controller/InternalCustomerController.java
│   ├── controller/InternalStoreController.java
│   ├── controller/InternalMenuController.java
│   └── webhook/QrServiceWebhookPublisher.java
├── domain/store/service/StoreService.java  (publishStoreUpdate/Delete)
├── domain/menu/service/MenuService.java    (publishMenuUpdate/Delete)
└── global/config/AsyncConfig.java          (webhookExecutor)

# 게이트웨이 & 부하테스트
gateway/nginx.conf
k6/README.md
k6/performance-comparison/01-background-load.js
k6/performance-comparison/02-qr-payment-flow.js
k6/aws-loadtest/qr-payment.js
k6/aws-loadtest/background-load.js
k6/aws-loadtest/run-all-modes.sh
k6/aws-loadtest/chaos-test.sh
k6/aws-loadtest/monitor-cb.sh
```

---

**결론 한 문단.** Keeping의 QR 결제 플랫폼은 "모놀리식에서 결제 도메인을 분리하되, 서비스 간 경계를 ACL로 단단히 지키고, 성능 저하는 PUSH 기반 캐시로 되찾고, 모든 개선은 k6로 측정해 수치로 증명"하는 한 줄로 요약된다. NONE → PUSH에서 Intent p95가 1084 ms → 262 ms (-76%)로 떨어졌고, monolith 장애 중에도 QR Create/Intent는 100% 정상 처리됐다는 실측이 이 설계의 타당성을 뒷받침한다. 각 결정에는 채택된 대안 외에도 탈락한 대안이 있으며, 그 이유를 명확히 쓸 수 있어야 설계를 내 것으로 소화했다고 말할 수 있다.

## 관련 문서

- [[caching]] — QR 분리 시 캐싱 학습이 캐싱 전략 문서로 발전
- [[acl-pattern]] — QR 분리 학습에서 ACL 패턴 도출
