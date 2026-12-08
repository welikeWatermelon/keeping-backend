---
title: 세트 #41 — PIN 세션 토큰 발급 · monolith
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# 세트 #41 — PIN 세션 토큰 발급 · monolith

**소유**: monolith · **선행**: 없음 · **난이도**: 중간 · **근거**: 요청 A

---

## ⛔ 0. 절대 제약

| 금지 | |
|---|---|
| **빌드 실행** | `gradlew`·`docker build`·`docker compose` 를 **네가** 부르지 마라 |
| **테스트 실행** | 단위·통합 **돌리지 마라.** Testcontainers 가 Docker 를 깨운다 |
| **서버 접근** | EC2·k6·Prometheus·DB 금지 |
| **`git` 쓰기** | 커밋·브랜치·푸시 금지 |
| **의존성 추가** | `build.gradle` 손대지 마라. **jjwt·Redis 둘 다 이미 있다** |
| **DB 스키마 변경** | 마이그레이션 파일을 만들지 마라. **이 세트는 테이블을 건드리지 않는다** |

읽기 전용은 허용: `grep` `find` `cat` `sed` `git --no-pager log/blame/diff`
**사람에게 질문하고 기다리지 마라.** 판단이 갈리면 안전한 쪽으로 쓰고 워크로그에 남긴다.

`.java` 편집 시 **훅이 자동으로 `compileJava` 를 돈다.** 실패가 뜨면 즉시 고쳐라.
권한이 필요해 못 한 일은 `docs/v3/worklog/47_실행검증2_대기.md` 에 적어라.

---

## 1. 왜 — 지금 토큰은 개선이 아니라 이동이다

```
approve p95        6,958 → 3,818 ms   (−45%)
3.5단계 PIN토큰 발급             2,573 ms   ← 새로 생김
                              ─────────
합계               6,958 → 6,391 ms   (−8%)
```

무부하 수용량은 **떨어졌다**: 20.74 → 19.58 건/초 (−5.6%).

**원인: 토큰이 `intentPublicId` 에 바인딩돼 있다.**
결제 1건 = intent 1개 = 토큰 1개 = **Argon2 1회.** 횟수가 그대로다.
`approve()` 안에서 하던 걸 클라이언트가 미리 하는 것으로 **위치만 바뀌었다.**

**→ 토큰 하나로 여러 결제를 처리할 수 있어야 Argon2 호출이 실제로 준다.**

설계 근거 전문: [`docs/v3/설계_PIN토큰_세션화.md`](../설계_PIN토큰_세션화.md) — **먼저 읽어라.**

---

## 2. 계약 (오케스트레이션2 §4 발췌 — 세트 #42 와 여기서 만난다)

### V2-1. 설정 키 (monolith)

```yaml
payment:
  pin:
    token-ttl-seconds: 60            # intent 토큰 (기존 — 값을 바꾸지 마라)
    session-token:
      enabled: false                 # 세션 토큰 발급 허용 (기본 꺼짐)
      ttl-seconds: 180
      max-uses: 5
      max-amount-per-use: 100000
      max-amount-total: 300000
    rate-limit:                      # ← 세트 #43 이 채운다. 자리만 비워둬라
      enabled: true
      per-minute: 10
```

**새 `@ConfigurationProperties(prefix = "payment.pin")` 클래스 `PinTokenProperties` 를 만든다.**
`PinTokenService` 의 `@Value("${payment.pin.token-ttl-seconds:60}")` 를 **여기로 흡수**해라.
`@Value` 를 흩뿌리지 마라.

### V2-2. 토큰 클레임 계약

| claim | intent 토큰 (기존) | **세션 토큰 (신규)** |
|---|---|---|
| `iss` | `keeping-pin-token` | **동일 — 바꾸지 마라** |
| `sub` | customerId | customerId |
| `jti` | UUID | UUID |
| `iat` / `exp` | +`token-ttl-seconds`(60) | +`session-token.ttl-seconds`(180) |
| `intentPublicId` | 있음 | **없음** |
| `mu` | **없음** | `max-uses` (Integer) |
| `amax` | 없음 | `max-amount-per-use` (Long, 원) |
| `atot` | 없음 | `max-amount-total` (Long, 원) |

**절대 규칙**
1. `mu`·`amax`·`atot` 는 **서버 설정값**에서 넣는다. **요청 바디로 받지 마라.**
   클라이언트가 상한을 정할 수 있으면 그건 상한이 아니다
2. `mu` 가 없으면 검증측이 **1로 취급**한다 → 기존 intent 토큰이 그대로 동작한다
3. `iss` 를 바꾸면 배포 순서에 따라 전부 거부된다. **바꾸지 마라**

### V2-4. 새 ErrorCode — 이 세트는 **0개**

`INTENT_PUBLIC_ID_REQUIRED` 는 남기되 **세션 토큰 경로에서는 던지지 않는다** (§3-2).
`PIN_TOKEN_RATE_LIMITED` 는 **세트 #43 이** 추가한다. 네가 하지 마라.

### V2-6. 되돌리면 안 되는 것

**Argon2 알고리즘·파라미터를 건드리지 마라.** OWASP 1순위이고 선택은 옳다.
문제는 **호출 위치**였고 그걸 지금 고치는 중이다.
**PIN 잠금 정책(`failed_count`/`locked_until`)도 그대로 둔다.** PIN 은 6자리라
경우의 수가 10⁶ 뿐이고, 실질 1차 방어선은 해시가 아니라 잠금이다.


### V2-7. ⚠️ 이 저장소에서 **실제로 터진** 함정 (오케스트레이션2 §4 원본)

| # | 함정 |
|---|---|
| T-1 | **Jackson 직렬화 비대칭** — 응답 DTO 에 `isXxx()`·계산 게터를 넣으면 JSON 프로퍼티로 나가고 역직렬화측 `FAIL_ON_UNKNOWN_PROPERTIES` 에 걸려 **500**. (v2 `QrToken.isExpired()` → scan 500) |
| T-2 | **`@SpringBootTest` + `@EnableConfigurationProperties` 이중 등록** → `NoUniqueBeanDefinitionException`. 프로퍼티 단위 테스트는 `@ExtendWith(SpringExtension.class)` 로. (v2 `WalletLedgerPropertiesTest` 4개 파손) |
| T-4 | **시그니처 변경 후 호출부 누락** — `compileTestJava` 가 깨진다. **훅은 `compileJava` 만 돌아서 안 잡힌다.** 바꿨으면 `grep -rn "<메서드명>(" <서비스>/src` 로 **테스트까지** 전부 세어라 |
| T-5 | **DB ENUM·스키마 변경** — `ddl-auto=update` 는 기존 컬럼 타입을 안 바꾸고 운영은 `validate`. **이번 작업은 스키마를 안 건드린다.** 마이그레이션이 필요해지면 **멈추고 워크로그에 적어라** |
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

### 3-1. `PinTokenProperties` 신설

```java
@Getter @Setter
@ConfigurationProperties(prefix = "payment.pin")
public class PinTokenProperties {
  private long tokenTtlSeconds = 60;
  private SessionToken sessionToken = new SessionToken();

  @Getter @Setter
  public static class SessionToken {
    private boolean enabled = false;
    private long ttlSeconds = 180;
    private int maxUses = 5;
    private long maxAmountPerUse = 100_000L;
    private long maxAmountTotal = 300_000L;
  }
}
```

등록 방식은 **저장소의 기존 관례를 따라라** — `@EnableConfigurationProperties` 가 어디에
어떻게 걸려 있는지 먼저 `grep` 해서 확인하고 같은 방식으로 붙여라.

> ⚠️ **`@SpringBootTest` + `@EnableConfigurationProperties` 를 같은 테스트에 겹쳐 쓰지 마라.**
> v2 에서 `WalletLedgerPropertiesTest` 가 `NoUniqueBeanDefinitionException` 으로 4개 깨졌다.
> 프로퍼티 단위 테스트는 `@ExtendWith(SpringExtension.class)` 로 가볍게 써라.

### 3-2. `PinTokenService.verifyAndIssueToken` 을 두 모드로

```java
public PinTokenResponse verifyAndIssueToken(Long customerId, String rawPin, String intentPublicId)
```

시그니처는 **유지**한다. 분기는 안에서:

| 조건 | 동작 |
|---|---|
| `intentPublicId` 가 **있다** | **기존 그대로.** intent 토큰 발급 (TTL 60초, `mu`/`amax`/`atot` 없음) |
| `intentPublicId` 가 **없고** `session-token.enabled=true` | **세션 토큰** 발급 (TTL 180초, `mu`/`amax`/`atot` 포함) |
| `intentPublicId` 가 **없고** `session-token.enabled=false` | 기존대로 `INTENT_PUBLIC_ID_REQUIRED` |

**PIN 검증(`pinAuthService.verify`)은 두 경로 모두 그대로 거친다.** 건너뛰지 마라.

`intentPublicId` **없음**의 판정은 `null || isBlank()` 로 통일해라 — 빈 문자열이 세션 토큰으로
새어 들어가면 안 된다... **아니, 새어 들어가는 게 맞다.** 빈 문자열도 "intent 없음"이다.
`null` 과 `""` 을 다르게 취급하면 클라이언트가 둘을 구분해 보내야 한다. **같게 취급해라.**

### 3-3. `buildPinToken` 을 두 갈래로

```java
private String buildIntentToken(Long customerId, String intentPublicId)   // 기존 그대로
private String buildSessionToken(Long customerId)                          // 신규
```

세션 토큰:

```java
Instant now = Instant.now();
var st = pinTokenProperties.getSessionToken();

return Jwts.builder()
    .issuer(PIN_TOKEN_ISSUER)                       // 동일한 issuer
    .subject(String.valueOf(customerId))
    .claim("mu",   st.getMaxUses())
    .claim("amax", st.getMaxAmountPerUse())
    .claim("atot", st.getMaxAmountTotal())
    .id(UUID.randomUUID().toString())
    .issuedAt(Date.from(now))
    .expiration(Date.from(now.plusSeconds(st.getTtlSeconds())))
    .signWith(key)
    .compact();
```

**`intentPublicId` 클레임을 넣지 마라.** 빈 문자열로도 넣지 마라 — 검증측이
"클레임 존재 = intent 토큰" 으로 판정한다 (#42 계약).

**서명 키는 기존과 동일**: `jwtProperties.secret()` 의 UTF-8 바이트, HMAC-SHA256.
**키를 분리하지 마라.** 두 서비스가 공유하는 값이고 분리하면 배포가 꼬인다.

### 3-4. 응답에 만료 정보를 실어준다

클라이언트가 언제 재발급할지 알아야 세션 토큰이 의미가 있다.
`PinTokenResponse` 에 필드를 **추가**한다 (기존 `pinToken` 은 그대로):

```java
private String pinToken;
private Long   expiresAtEpochSec;   // 신규
private Integer maxUses;            // 신규 — intent 토큰이면 null
```

> ⚠️ **기존 `of(String)` 정적 팩토리를 지우지 마라.** 부르는 곳이 있을 수 있다.
> `grep -rn "PinTokenResponse.of" monolith/src` 로 확인하고, 오버로드를 추가해라.
>
> ⚠️ **Jackson 직렬화 비대칭 주의.** 이 저장소는 v2 에서 `QrToken.isExpired()` 파생 게터가
> JSON 프로퍼티로 나가 `FAIL_ON_UNKNOWN_PROPERTIES` 에 걸려 500 이 난 전례가 있다.
> **파생 게터(`isXxx()`/계산 게터)를 이 DTO 에 추가하지 마라.** 순수 필드만.

### 3-5. 폐기 경로 기록 — PIN 변경 시

`PinAuthService.setOrUpdatePin()` 이 성공하면 Redis 에 폐기 시각을 남긴다.

```
키:  pin-token:revoke:{customerId}
값:  현재 epoch 초 (문자열)
TTL: session-token.ttl-seconds + 30
```

**구현 주의**
- `StringRedisTemplate` 을 주입해라. 새 설정 클래스를 만들지 마라
- **`@Transactional` 안에서 Redis 를 쓰는 것 자체는 괜찮지만**, Redis 실패가 PIN 변경을
  롤백시키면 안 된다. **`try/catch` 로 감싸고 `log.warn` 만 남겨라.**
  PIN 변경이 Redis 때문에 실패하는 게 더 나쁘다
- 로그: `log.warn("[PIN_TOKEN] revoke 기록 실패 customerId={} error={}", ...)`

> 🔴 **전제: monolith 와 qr-service 가 같은 Redis 를 본다.**
> monolith 는 `SPRING_DATA_REDIS_HOST`, qr 은 `REDIS_HOST` — **다른 환경변수**이고
> 같은 값인지 **확인되지 않았다.** 검증측(#42)은 이 검사를 기본 꺼둔다.
> **너는 기록만 해라.** 확인은 인프라 몫이고, 그 사실을 워크로그에 반드시 적어라.

### 3-6. 테스트 **작성** (실행 금지)

`PinTokenServiceTest` 에 추가:

| # | 시나리오 | 기대 |
|---|---|---|
| T-10 | `intentPublicId` 있음 | intent 토큰. `intentPublicId` 클레임 있음, `mu` **없음**, exp = iat+60 |
| T-11 | `intentPublicId` null + `enabled=true` | 세션 토큰. `intentPublicId` 클레임 **없음**, `mu`=5, `amax`=100000, `atot`=300000, exp = iat+180 |
| T-12 | `intentPublicId` **빈 문자열** + `enabled=true` | T-11 과 동일 (같게 취급) |
| T-13 | `intentPublicId` null + `enabled=false` | `INTENT_PUBLIC_ID_REQUIRED` |
| T-14 | PIN 불일치 (세션 모드) | `PIN_INVALID` — **토큰이 발급되지 않는다** |
| T-15 | 두 모드 모두 `iss`·`sub`·서명 키가 동일 | 통과 |

`PinAuthServiceUpdateOptTest` 에 추가:

| # | 시나리오 | 기대 |
|---|---|---|
| T-16 | `setOrUpdatePin` 성공 시 | `pin-token:revoke:{id}` 에 SET 호출 |
| T-17 | Redis 가 예외를 던져도 | **PIN 변경은 성공한다** (롤백 없음) |

**T-17 이 중요하다.** Redis 장애가 PIN 변경을 막으면 그건 우리가 만든 새 장애다.

---

## 4. 완료 기준 — "코드가 이렇게 바뀌었다"

- [ ] `PinTokenProperties`(prefix `payment.pin`) 가 있고 `@Value` 가 흡수됐다
- [ ] `intentPublicId` **없이도** 토큰이 발급된다 (`session-token.enabled=true` 일 때)
- [ ] 세션 토큰에 `mu`·`amax`·`atot` 가 **서버 설정값**으로 들어간다. 요청 바디로 받지 않는다
- [ ] 세션 토큰에 `intentPublicId` 클레임이 **없다** (빈 문자열로도 없다)
- [ ] `iss`·서명 키·`sub` 가 기존과 동일하다
- [ ] `session-token.enabled=false` 면 **기존 동작 그대로** (intent 필수, 60초)
- [ ] `PinTokenResponse` 에 `expiresAtEpochSec`·`maxUses` 가 추가되고 **파생 게터가 없다**
- [ ] `setOrUpdatePin` 이 `pin-token:revoke:{customerId}` 를 기록하되 **실패해도 롤백하지 않는다**
- [ ] `application.yml` 에 `session-token.*` 블록이 있고 **`enabled: false`**
- [ ] Argon2 파라미터·PIN 잠금 정책 **변경 0건**
- [ ] T-10~T-17 이 **작성**돼 있다 (실행 안 함)

---

## 5. 워크로그 — `docs/v3/worklog/41_세션토큰발급.md`

담을 것:

1. **인프라에 넘기는 한 문단** (맨 위)
2. 새 설정 키 표 (키 / 기본값 / 환경변수 이름)
3. **🔴 Redis 공유 전제** — monolith `SPRING_DATA_REDIS_HOST` vs qr `REDIS_HOST` 가
   같은 인스턴스인지 **인프라가 확인해야 한다**는 것을 눈에 띄게
4. 토큰 클레임 표 (intent / 세션 비교) — **#42 가 이걸 보고 검증을 쓴다**
5. 작성한 테스트 목록 + "실행하지 않았다" 명시
6. 훅 컴파일 결과
7. 판단이 갈려 안전한 쪽으로 간 지점

**`docs/v3/worklog/인프라_인계2.md` 에도 append** 해라 (없으면 새로 만든다):
새 설정 키 · Redis 공유 전제 · 배포 순서(monolith 먼저).
