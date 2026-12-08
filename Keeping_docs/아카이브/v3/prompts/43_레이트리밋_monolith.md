---
title: 세트 #43 — `verify-token` rate limit · monolith
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# 세트 #43 — `verify-token` rate limit · monolith

**소유**: monolith · **선행**: **#41** · **난이도**: 중간 · **근거**: 요청 C

---

## ⛔ 0. 절대 제약

| 금지 | |
|---|---|
| **빌드 실행** | `gradlew`·`docker build`·`docker compose` 를 **네가** 부르지 마라 |
| **테스트 실행** | 단위·통합 **돌리지 마라** |
| **서버 접근** | EC2·k6·Prometheus·Redis·DB 접속 금지 |
| **`git` 쓰기** | 커밋·브랜치·푸시 금지 |
| **의존성 추가** | 🔴 **`build.gradle` 손대지 마라.** Bucket4j·Resilience4j 넣지 마라. **Redis 로 전부 된다** |

**사람에게 질문하고 기다리지 마라.** 판단이 갈리면 안전한 쪽으로 쓰고 워크로그에 남긴다.
`.java` 편집 시 훅이 자동으로 `compileJava` 를 돈다. 실패가 뜨면 즉시 고쳐라.
권한이 필요해 못 한 일은 `docs/v3/worklog/47_실행검증2_대기.md` 에 적어라.

---

## 1. 왜 — CPU 소모형 공격에 그대로 열려 있다

인프라가 배포 확인 중 발견했다.

```
존재하지 않는 intent(00000000-0000-...)로 요청 → HTTP 200
```

monolith 는 payment DB 를 모르니 intent 존재를 확인할 수 없다. **설계상 맞다** —
intent 대조는 qr-service 몫이다. **문제는 다른 데 있다.**

- 잠금 정책(`failed_count`/`locked_until`)은 **PIN 실패 시에만** 작동한다
- 즉 **올바른 PIN 으로 계속 호출하면 무제한으로 Argon2 를 태울 수 있다**
- Argon2 파라미터: **메모리 8MB × 반복 3회.** 요청 하나가 비싸다

**측정으로 확인된 이 서버의 병목이 CPU/MySQL 이다** (result.md §4).
**한 명이 이 엔드포인트만 두드려도 결제 전체가 마비된다.**

세션 토큰(#41)이 켜지면 정상 사용자의 호출 빈도는 **1/5 로 떨어진다.**
**제한을 걸기 더 쉬워진다** — 상한을 낮게 잡아도 정상 사용자가 걸리지 않는다.

---

## 2. 계약 (오케스트레이션2 §4 발췌)

### V2-1. 설정 키 — **#41 이 만든 `PinTokenProperties` 에 얹는다**

```yaml
payment:
  pin:
    rate-limit:
      enabled: true         # ← 기본 켬. 이건 보안이지 성능이 아니다
      per-minute: 10
```

**새 프로퍼티 클래스를 만들지 마라.** `PinTokenProperties` 에 중첩 클래스만 추가한다.
`#41` 워크로그(`docs/v3/worklog/41_세션토큰발급.md`)를 먼저 읽고 그 클래스 형태에 맞춰라.

### V2-3. Redis 키

```
키:  pin-token:rate:{customerId}:{epochMinute}
값:  카운트
TTL: 60초 (INCR 결과가 1일 때만 EXPIRE)
```

**분 단위 고정 창(fixed window)으로 충분하다.** 슬라이딩 윈도우를 만들지 마라 —
복잡도만 늘고, 여기서 막으려는 건 정밀한 요금 제어가 아니라 **CPU 고갈**이다.

### V2-4. 새 ErrorCode — **1개만**

```
PIN_TOKEN_RATE_LIMITED (429)  "PIN 검증 요청이 너무 잦습니다. 잠시 후 다시 시도하세요."
```

`HttpStatus.TOO_MANY_REQUESTS` 를 쓴다. **423(PIN_LOCKED)과 섞지 마라** — 다른 사건이다.

### V2-6. 되돌리면 안 되는 것

**Argon2 파라미터를 약화시키지 마라.** 이 세트의 목적은 "Argon2 를 싸게 만드는 것"이 아니라
**"비싼 Argon2 가 무제한으로 실행되지 않게 하는 것"** 이다.
**PIN 잠금 정책도 그대로 둔다.** rate limit 은 잠금을 **대체하지 않고 보완한다.**


### V2-7. ⚠️ 이 저장소에서 **실제로 터진** 함정 (오케스트레이션2 §4 원본)

| # | 함정 |
|---|---|
| T-2 | **`@SpringBootTest` + `@EnableConfigurationProperties` 이중 등록** → `NoUniqueBeanDefinitionException`. 프로퍼티 단위 테스트는 `@ExtendWith(SpringExtension.class)` 로. (v2 `WalletLedgerPropertiesTest` 4개 파손) |
| T-4 | **시그니처 변경 후 호출부 누락** — `compileTestJava` 가 깨진다. **훅은 `compileJava` 만 돌아서 안 잡힌다.** 바꿨으면 `grep -rn "<메서드명>(" <서비스>/src` 로 **테스트까지** 전부 세어라 |
| T-6 | **테스트가 틀렸는데 코드를 고치는 것** — v2 에서 테스트가 클램프를 기대하고 코드는 예외를 던졌다. **코드가 옳았다.** "통과시키려고" 검증을 낮추지 마라 — **이번엔 보안 코드다** |

### V2-8. 🔴 Redis 장애 대응은 **의도적으로 비대칭이다**

| 위치 | Redis 예외 시 | 왜 |
|---|---|---|
| qr `PinTokenVerifier` (#42) | 🔴 **전파 — 결제 실패** | 여기 Redis 는 **토큰 재사용을 막는 방어선**. 뚫리면 금전 피해다. **모르면 거부한다** |
| monolith `PinRateLimiter` (#43) | ✅ **통과 — 로그만** | 여기 Redis 는 **속도 제한**. 뚫려도 여전히 **PIN 을 알아야** 한다. Redis 장애로 정상 결제가 전부 막히는 게 더 나쁘다 |

**같은 원칙("실패했을 때 무엇을 잃는가")에서 나온 결론이다.**
한쪽만 보고 "일관성 없다"며 맞추지 마라. 네 쪽 판단 근거를 **코드 주석과 워크로그에** 남겨라.

---

## 3. 할 일

### 3-1. 🔴 Argon2 **앞에서** 막는다 — 이게 전부다

```java
public PinTokenResponse verifyAndIssueToken(Long customerId, String rawPin, String intentPublicId) {
  // 1. ★ rate limit — pinAuthService.verify() 보다 반드시 앞
  pinRateLimiter.checkAndIncrement(customerId);

  // 2. intentPublicId 검증 (#41)
  // 3. pinAuthService.verify()  ← Argon2 가 여기서 돈다
  ...
}
```

**순서가 이 세트의 유일한 핵심이다.**
`verify()` 뒤에 두면 Argon2 는 이미 실행된 뒤다. **아무것도 막지 못한다.**

컨트롤러가 아니라 **서비스에 둔다.** 컨트롤러 필터/인터셉터에 두면
`/customers/pin/**` 의 다른 경로(PIN 설정·변경)와 정책이 얽힌다. **이 엔드포인트만 막아라.**

### 3-2. `PinRateLimiter` 신설

```java
@Component
@RequiredArgsConstructor
public class PinRateLimiter {
  private static final String KEY_PREFIX = "pin-token:rate:";

  private final StringRedisTemplate stringRedisTemplate;
  private final PinTokenProperties properties;

  public void checkAndIncrement(Long customerId) { ... }
}
```

구현 규칙:

| | |
|---|---|
| `enabled=false` 면 | 즉시 `return`. Redis 를 부르지도 마라 |
| 키 | `pin-token:rate:{customerId}:{epochSecond / 60}` |
| 증가 | `INCR` → 결과가 `1` 이면 `EXPIRE 60` |
| 초과 판정 | `count > perMinute` 이면 `PIN_TOKEN_RATE_LIMITED` |
| **Redis 장애 시** | 🔴 **통과시켜라.** `try/catch` + `log.warn` 후 `return` |

> **왜 Redis 장애 시 통과인가** — #42(검증측)의 판단과 **반대**다. 헷갈리지 마라.
> - #42 의 Redis 는 **토큰 재사용을 막는 방어선**이다. 뚫리면 **금전 피해**다 → 거부
> - #43 의 Redis 는 **속도 제한**이다. 뚫려도 여전히 **PIN 을 알아야** 한다 → 통과
>
> **Redis 장애로 정상 고객의 결제가 전부 막히는 게 더 나쁘다.**
> 이 판단 근거를 코드 주석과 워크로그에 **반드시** 남겨라.

`Instant.now().getEpochSecond() / 60` 로 창을 계산한다. `Clock` 빈이 주입 가능하면 그걸 써라
(`PinAuthService` 가 `Clock` 을 쓰고 있다 — 테스트 가능성을 위해 같은 관례를 따라라).

### 3-3. 로그

```java
log.warn("[PIN_RATE_LIMIT] customerId={} count={} limit={} window={}", ...)
```

**초과했을 때만** WARN 을 남긴다. 정상 통과를 매번 INFO 로 찍으면 로그가 터진다.

### 3-4. 상한값의 근거를 주석에 남겨라

```java
/**
 * 고객당 분당 PIN 검증 호출 상한.
 *
 * <p>기본 10 — 정상 사용자는 결제 1건당 1회(intent 토큰) 또는
 * 세션당 1회(세션 토큰, mu=5)를 호출한다. 분당 10회면 재시도·오조작을
 * 넉넉히 흡수하면서도 Argon2(8MB × 3회) 고갈 공격은 막는다.
 */
```

### 3-5. 테스트 **작성** (실행 금지)

`PinRateLimiterTest` 신설:

| # | 시나리오 | 기대 |
|---|---|---|
| R-1 | `enabled=false` | **Redis 호출 0건**, 예외 없음 |
| R-2 | INCR 이 1 반환 | `EXPIRE 60` 호출됨 |
| R-3 | INCR 이 2 반환 | `EXPIRE` **호출 안 됨** (TTL 갱신 금지) |
| R-4 | INCR 이 10 반환 (`perMinute=10`) | 통과 (경계값: 이하는 통과) |
| R-5 | INCR 이 11 반환 | `PIN_TOKEN_RATE_LIMITED` |
| R-6 | Redis 가 예외를 던짐 | **통과한다** (예외 전파 안 함) |
| R-7 | 서로 다른 customerId | 키가 다르다 |
| R-8 | 같은 분 안의 두 호출 | 같은 키 |

`PinTokenServiceTest` 에 추가:

| # | 시나리오 | 기대 |
|---|---|---|
| R-10 | rate limit 초과 시 | **`pinAuthService.verify()` 가 호출되지 않는다** |

**R-10 이 이 세트의 존재 이유를 증명하는 테스트다.** `verifyNoInteractions(pinAuthService)` 로 잡아라.
**R-3 도 중요하다** — 매번 EXPIRE 를 걸면 창이 무한히 밀려 상한이 사실상 사라진다.

---

## 4. 완료 기준 — "코드가 이렇게 바뀌었다"

- [ ] `PinRateLimiter` 가 있고 **`pinAuthService.verify()` 보다 먼저** 호출된다
- [ ] rate limit 초과 시 **Argon2 가 실행되지 않는다** (R-10 이 증명)
- [ ] `enabled=false` 면 Redis 를 부르지 않는다
- [ ] `INCR` 결과가 1일 때만 `EXPIRE` 한다
- [ ] **Redis 장애 시 통과**하고, 그 판단 근거가 주석에 있다
- [ ] 새 ErrorCode **1개** (`PIN_TOKEN_RATE_LIMITED`, 429)
- [ ] 설정이 **#41 의 `PinTokenProperties`** 안에 있다 (새 클래스 없음)
- [ ] `build.gradle` **변경 0건**
- [ ] Argon2 파라미터·PIN 잠금 정책 **변경 0건**
- [ ] R-1~R-8, R-10 이 **작성**돼 있다 (실행 안 함)

---

## 5. 워크로그 — `docs/v3/worklog/43_레이트리밋.md`

담을 것:

1. **인프라에 넘기는 한 문단** (맨 위)
2. 새 설정 키 (`payment.pin.rate-limit.*`) + 환경변수 이름
3. Redis 키 패턴·TTL — **키가 하나 더 늘었다**는 것을 인프라가 알아야 한다
4. **🔴 "Redis 장애 시 통과" 판단과 그 근거** — #42 의 "장애 시 거부"와 반대다.
   **인프라가 이 비대칭을 알고 있어야 장애 대응이 꼬이지 않는다**
5. 상한 10/분의 근거
6. 작성한 테스트 목록 + "실행하지 않았다" 명시
7. 훅 컴파일 결과

**`docs/v3/worklog/인프라_인계2.md` 에도 append**:
새 설정 키 · Redis 키 · 429 응답이 새로 생긴다는 것(**k6 스크립트가 429 를 실패로 셀 수 있다**).
