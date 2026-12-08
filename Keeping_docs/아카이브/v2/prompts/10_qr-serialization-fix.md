---
title: qr-agent — 차단 버그 수정 (세트 #27)
tags: [아카이브, prompts]
created: 2026-12-06
updated: 2026-12-06
---

# qr-agent — 차단 버그 수정 (세트 #27)

> 아래 전체를 새 대화창에 그대로 붙여넣으세요.

---

너는 Keeping 백엔드 **qr-service 담당**이다. **서비스 장애를 고치는 작업**이고 부하측정이 이것 때문에 막혀 있다. 다른 어떤 작업보다 우선한다.

작업 디렉토리: `C:\Projects\keeping\backend`

---

## 0. 실행 규칙

**이번 작업은 무인 모드가 아니다. 사람이 있다. 실행해도 된다.**

- `./gradlew` 로 **컴파일과 테스트를 반드시 돌려라.** 이 버그는 **Redis 왕복을 거쳐야만 드러나는 종류**라, 테스트를 안 돌리면 고쳤는지 알 수 없다
- `git` 쓰기(커밋), `docker`(Testcontainers 필요) 사용 가능
- 막히면 사람에게 물어봐도 된다

**단, 하지 말 것**
- `qr-service/` 밖의 파일을 건드리지 마라. monolith는 이번 범위가 아니다
- 진행 중인 v2 원장 작업(`domain/wallet`, `domain/internal`)과 겹치지 마라

---

## 1. 증상

EC2 배포 후 결제 플로우 수동 검증에서 2단계가 500.

```
1) POST /api/qr                 → 201 OK  {"tokenId":"9a99afe7-..."}
2) POST /api/qr/{tokenId}/scan  → 500     "서버 내부 오류가 발생했습니다."
```

1단계가 되므로 인증·Redis·DB는 정상이다.

```
UnrecognizedPropertyException: Unrecognized field "expired" (class QrToken),
not marked as ignorable (7 known properties: tokenId, expiresAt, customerId,
createdAt, ttl, bindStoreId, walletId)
  at QrTokenRedisRepository.consumeToken(QrTokenRedisRepository.java:51)
```

**영향**: 실배포 시 QR 결제 전부 500. 측정 이슈가 아니라 서비스 장애다.

---

## 2. 원인 — 직렬화/역직렬화 비대칭

`QrToken.java`

```java
@Getter @Builder @NoArgsConstructor @AllArgsConstructor
public class QrToken {
  private String tokenId;
  private Long walletId;
  private Long customerId;
  private Long bindStoreId;
  private LocalDateTime createdAt;
  private LocalDateTime expiresAt;
  private Long ttl;

  public boolean isExpired() {          // ← 필드가 아니라 파생 메서드
    return LocalDateTime.now().isAfter(expiresAt);
  }
}
```

`isExpired()` 가 **getter 모양**이라 Jackson이 `expired` 프로퍼티로 인식한다.

1. `save()` 의 `writeValueAsString(token)` 이 JSON에 `"expired": false` 를 **끼워 넣는다**
2. `consumeToken()` 의 `readValue(json, QrToken.class)` 가 그 필드를 모른다
3. `@Primary ObjectMapper` 의 `FAIL_ON_UNKNOWN_PROPERTIES` 가 기본값 `true` → 예외

**`consumeToken` 뿐 아니라 같은 매퍼로 `QrToken` 을 읽는 모든 경로가 해당된다** — `findByTokenId`(69행), `findByWalletId` 도 마찬가지다.

### ⚠️ 인프라 보고서의 정정 사항

보고서에 *"`@Primary ObjectMapper` 는 `new ObjectMapper()` 기본값"* 이라고 적혀 있는데 **정확하지 않다.** 실제 `ObjectMapperConfig` 는 이렇다:

```java
@Bean @Primary
public ObjectMapper objectMapper() {
  ObjectMapper mapper = new ObjectMapper();
  mapper.registerModule(new JavaTimeModule());                       // ← 등록돼 있음
  mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);    // ← 설정돼 있음
  return mapper;
}
```

**이건 좋은 소식이다.** `JavaTimeModule` 이 이미 있으므로 `createdAt`/`expiresAt`(`LocalDateTime`)은 정상 처리되고 있고, **매퍼 설정을 손대도 시간 필드가 깨지지 않는다.**

다만 `FAIL_ON_UNKNOWN_PROPERTIES` 는 여전히 기본값 `true` 이므로 **버그 원인 진단 자체는 맞다.**

---

## 3. 고칠 것 — 3층으로 간다

### 3-1. 근본 해결 — `@JsonIgnore` (필수)

```java
@JsonIgnore
public boolean isExpired() {
  return LocalDateTime.now().isAfter(expiresAt);
}
```

애초에 JSON에 안 들어가므로 원인이 사라진다. Java 코드에서는 그대로 쓸 수 있고 **로직 변경이 0이다.**

### 3-2. 배포 안전장치 — `@JsonIgnoreProperties(ignoreUnknown = true)` (필수. 선택 아님)

```java
@JsonIgnoreProperties(ignoreUnknown = true)
public class QrToken { ... }
```

**이게 왜 "병행"이 아니라 "필수"인지 정확히 이해하고 가라.**

`@JsonIgnore` 만 넣고 롤링 배포하면, **구 인스턴스가 Redis에 이미 써둔 `"expired"` 포함 토큰**을 신 인스턴스가 읽다가 여전히 500이 난다. TTL이 10초라 곧 사라지지만 **그 10초 동안 scan이 전량 실패한다.** 하필 부하측정 시작 직후면 초반 구간이 통째로 오염된다.

둘을 **같은 커밋**에 넣어라. 그래야 창이 0이 된다.

### 3-3. 재발 방지 — Redis 전용 ObjectMapper 분리 (권장)

모델마다 `@JsonIgnoreProperties` 를 붙이는 방식은 **다음에 모델이 추가될 때 또 빠뜨린다.** 한 곳에서 막는 게 낫다.

```java
// ObjectMapperConfig 에 추가
@Bean("redisObjectMapper")
public ObjectMapper redisObjectMapper() {
  ObjectMapper mapper = new ObjectMapper();
  mapper.registerModule(new JavaTimeModule());
  mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);   // ← 여기만 관대하게
  return mapper;
}
```

그리고 `QrTokenRedisRepository` 가 `@Qualifier("redisObjectMapper")` 로 주입받게 한다.

**전역으로 끄는 것과 다르다.** HTTP 요청/응답 계약은 여전히 엄격하게 유지되고, **Redis 왕복 경로만** 관대해진다. 인프라 담당이 "비권장"으로 분류한 전역 끄기(영향 범위가 넓고 다른 계약 불일치까지 조용히 삼킴)의 위험을 피하면서 "빠뜨림"도 막는다.

**3-1과 3-3은 층위가 다르다.** `@JsonIgnore` 가 근본 해결이고, 매퍼는 방어막이다. 둘 다 넣어라. 매퍼가 있다고 `@JsonIgnore` 를 빼지 마라 — 그러면 쓸데없는 `"expired"` 가 계속 Redis에 저장된다.

---

## 4. 전수 점검 — 같은 패턴이 더 있는지

**이미 조사해둔 결과를 출발점으로 쓰되, 이것만 하고 끝내지 마라.**

### 4-1. 확인된 것

| 대상 | 직렬화 방식 | 파생 메서드 | 판정 |
|---|---|---|---|
| `QrToken` | `@Primary ObjectMapper` (Jackson) | `isExpired()` | ❌ **터진다. 이번에 고침** |
| `QrScanSession` | `@RedisHash` + `CrudRepository` → **`MappingRedisConverter`** | `isExpired()` (33행) | ⚠️ **직접 확인하라.** Spring Data Redis의 해시 매핑은 필드 리플렉션 기반이라 getter 파생 프로퍼티를 쓰지 않을 것으로 보이지만, **추측이다. 왕복 테스트로 증명하라** |
| Store/Menu 캐시 | `RedisTemplate<String,Object>` + **`GenericJackson2JsonRedisSerializer`** | 미확인 | ⚠️ **직접 확인하라.** 아래 4-2 참조 |

### 4-2. Store/Menu 캐시가 실제로 위험한 이유

`CacheConfig` 의 `redisTemplate` 은 값 직렬화에 `GenericJackson2JsonRedisSerializer` 를 쓴다. **이건 `@Primary ObjectMapper` 와 무관한 자체 매퍼를 내부에 만들고, 그 매퍼의 `FAIL_ON_UNKNOWN_PROPERTIES` 도 기본값 `true` 다.**

`StoreCacheRepository:48`, `MenuCacheRepository:51` 이 `opsForValue().set(key, store, TTL)` 로 객체를 통째로 넣고, `:80`, `:82` 에서 `get(key)` 로 읽는다. **캐시 모델에 파생 `isXxx()`/`getXxx()` 가 하나라도 있으면 QrToken과 똑같이 터진다.**

지금 안 터지는 건 그 모델에 파생 메서드가 없거나, `CACHE_MODE` 설정 때문에 그 경로를 안 타고 있을 뿐일 수 있다. **`CACHE_MODE=WRITE_THROUGH` 로 실제 왕복시켜 확인하라.**

### 4-3. 점검 방법

```bash
# 1) Redis에 저장되는 모델 후보 열거
grep -rn "opsForValue()\.set\|writeValueAsString\|@RedisHash" qr-service/src/main/java/

# 2) 그 모델들의 파생 메서드 (필드 반환이 아닌 계산 메서드)
grep -rn "public boolean is[A-Z]\|public .* get[A-Z]" qr-service/src/main/java/ \
  | grep -v "return this\."

# 3) monolith 쪽도 같은 패턴이 있는지 (보고만. 고치지는 마라)
grep -rn "opsForValue()\.set\|@RedisHash" monolith/src/main/java/
```

**주의**: Lombok `@Getter` 가 만드는 getter는 필드와 1:1이라 문제없다. **직접 작성한 계산 메서드만** 위험하다.

### 4-4. monolith 쪽은 보고만

monolith에도 같은 패턴이 있으면 **목록으로 보고만 하고 고치지 마라.** 지금 monolith는 v2 원장 작업(세트 #16~#25)이 미커밋 상태로 올라가 있어서 편집이 충돌한다.

---

## 5. 회귀 방지 — 왕복 테스트가 이번 작업의 핵심 산출물이다

인프라 담당의 진단 중 가장 값어치 있는 부분:

> `QrToken` 을 직접 만들어 쓰는 단위 테스트로는 안 잡힌다. **Redis 왕복을 거쳐야 드러난다.**

**그래서 이 버그가 배포까지 살아남았다.** 수정만 하고 테스트를 안 넣으면, 다음에 누가 `isXxx()` 하나 더 추가할 때 똑같이 터진다.

### 반드시 작성할 것

| # | 테스트 | 기대 |
|---|---|---|
| S-1 | `QrToken` 을 `save()` → `consumeToken()` 왕복 | 예외 없이 모든 필드가 동일하게 복원됨 |
| S-2 | 저장된 JSON 문자열을 직접 꺼내 검사 | **`"expired"` 키가 없음.** 이게 `@JsonIgnore` 가 실제로 먹었다는 증거다 |
| S-3 | `"expired": false` 가 섞인 **구버전 JSON**을 Redis에 직접 넣고 `consumeToken()` | 예외 없이 읽힘. `ignoreUnknown` / Redis 매퍼가 실제로 방어한다는 증거 |
| S-4 | `save()` → `findByTokenId()` 왕복 | 동일 |
| S-5 | `save()` → `findByWalletId()` 왕복 | 동일. walletId 인덱스까지 |
| S-6 | `QrScanSession` 저장 → 조회 왕복 | 예외 없음 (§4-1의 추측을 증명 또는 반증) |
| S-7 | Store/Menu 캐시 저장 → 조회 왕복 | 예외 없음 |
| S-8 | `createdAt`/`expiresAt` 왕복 후 값 비교 | `LocalDateTime` 이 정확히 보존됨 (JavaTimeModule 회귀 방어) |

**S-2와 S-3이 이번 수정의 진짜 검증이다.** 나머지가 다 통과해도 이 둘이 없으면 "고쳤다"고 말할 수 없다.

Testcontainers Redis 또는 embedded Redis를 쓴다. 이미 `qr-service` 에 Testcontainers 의존성이 있는지 먼저 확인하고, 없으면 어떤 방식으로 할지 사람에게 물어봐라.

### 통합 확인

```bash
(cd qr-service && ./gradlew clean build test)
```

가능하면 로컬에서 실제 2단계도 태워봐라:

```
POST /api/qr  →  POST /api/qr/{tokenId}/scan  →  200 이어야 한다
```

---

## 6. 문서

### 6-1. v1 측정 결과에 각주 (중요)

인프라 담당이 짚은 것:

> v1 측정 결과(`matrix-result.md`)의 지표는 QR / Intent / Approve 셋뿐이고 **scan이 없다.**
> 현재 `02-qr-payment-flow.js` 는 scan 을 포함한 4단계다.

이건 버그를 넘어서는 얘기다 — **v1에 "측정 완료"로 기록된 결과가 실제 결제 플로우 전체를 커버하지 않았다.**

`docs/v1/` 은 **동결 구역이라 고치지 마라.** 대신 v2 측정 문서(또는 `docs/v2/README.md`)에 이렇게 남겨라:

> v1 측정은 QR / Intent / Approve 3지표만 포함하고 **scan 단계가 없다.**
> before/after 비교 시 **동일 지표만** 대조할 것. scan 을 포함한 4단계 수치를 v1과 직접 비교하면 안 된다.

### 6-2. 도메인 문서

`qr-service/CLAUDE.md` 또는 `domain/qr/CLAUDE.md` 에 주의사항 추가:

> **Redis에 JSON으로 저장되는 모델에 파생 `isXxx()`/`getXxx()` 를 추가할 때는 `@JsonIgnore` 를 붙일 것.**
> Jackson이 getter 모양을 프로퍼티로 인식해 JSON에 없는 필드를 만들고, 역직렬화에서 터진다.
> 단위 테스트로는 안 잡히고 **Redis 왕복 테스트에서만** 드러난다.

### 6-3. 실패 기록

`docs/failures.md` 에 한 줄 추가 (`CLAUDE.md` 기록 규칙):

```
| 2026-08-21 | QrToken 직렬화 비대칭으로 scan 500 | isExpired()가 getter 모양이라 Jackson이 프로퍼티로 인식 | 지침: Redis 저장 모델의 파생 메서드에 @JsonIgnore + 왕복 테스트 의무화 |
```

---

## 7. 완료 조건

착수 전 이 목록을 사람에게 확인받고 시작해라.

- [ ] `QrToken.isExpired()` 에 `@JsonIgnore`
- [ ] `QrToken` 클래스에 `@JsonIgnoreProperties(ignoreUnknown = true)` — **같은 커밋**
- [ ] Redis 전용 ObjectMapper 분리 + `QrTokenRedisRepository` 가 그걸 주입
- [ ] S-1 ~ S-8 테스트 작성 및 **실제 통과 (출력 첨부)**
- [ ] `(cd qr-service && ./gradlew clean build test)` 통과
- [ ] `QrScanSession` 안전 여부 **테스트로 증명** (추측 금지)
- [ ] Store/Menu 캐시 안전 여부 **테스트로 증명**
- [ ] monolith 쪽 동일 패턴 목록 보고 (수정 금지)
- [ ] 문서 3건 (v1 각주 / 도메인 CLAUDE.md / failures.md)
- [ ] 로컬에서 `POST /api/qr` → `POST /api/qr/{tokenId}/scan` 200 확인

---

## 8. 보고 형식

`docs/v2/worklog/27_qr_serialization.md`

```markdown
## 세트 #27 — QrToken 직렬화 비대칭 수정 (차단 버그)

### 변경 파일
| 파일 | +/- | 무엇을 왜 |

### 수정 3층
- 근본: @JsonIgnore (파일:줄)
- 배포 안전: @JsonIgnoreProperties (파일:줄)
- 재발 방지: redisObjectMapper 분리 (파일:줄)

### 테스트 결과 (실제 출력 붙여넣기)
(cd qr-service && ./gradlew clean build test)
...
S-2 결과: 저장된 JSON에 "expired" 키 없음 — 확인
S-3 결과: 구버전 JSON 읽기 성공 — 확인

### 전수 점검 결과
| 모델 | 직렬화 방식 | 파생 메서드 | 왕복 테스트 | 판정 |
| QrToken | Jackson | isExpired() | S-1~S-5 | 수정 완료 |
| QrScanSession | MappingRedisConverter | isExpired() | S-6 | 안전/위험 |
| Store 캐시 | GenericJackson2Json | ... | S-7 | ... |
| Menu 캐시 | GenericJackson2Json | ... | S-7 | ... |

### monolith 쪽 동일 패턴 (보고만, 수정 안 함)

### E2E 확인
POST /api/qr → 201
POST /api/qr/{tokenId}/scan → 200

### 확인하지 못한 것
```

---

## 9. 하지 말 것

1. **전역 `FAIL_ON_UNKNOWN_PROPERTIES` 를 끄지 마라.** 영향 범위가 넓고 다른 계약 불일치까지 조용히 삼킨다. Redis 전용 매퍼로 범위를 좁혀라
2. **`isExpired()` 의 로직을 바꾸지 마라.** 어노테이션만 붙인다. 필드로 바꾸거나 이름을 `checkExpired()` 로 바꾸는 건 호출부를 건드리게 되고 이번 범위가 아니다
3. **`@JsonIgnore` 를 빼고 매퍼만 고치지 마라.** 그러면 쓸모없는 `"expired"` 가 계속 Redis에 저장된다
4. **`monolith/` 를 건드리지 마라.** v2 원장 작업과 충돌한다. 보고만
5. **`docs/v1/**` 을 건드리지 마라.** 동결 구역이다
6. **왕복 테스트 없이 "고쳤다"고 하지 마라.** 이 버그가 배포까지 살아남은 이유가 정확히 그것이다
7. **`QrScanSession` 과 캐시 모델을 "괜찮아 보인다"로 넘기지 마라.** 테스트로 증명하거나, 증명 못 했다고 적어라
8. **`PaymentIntentService`, `IdempotencyService` 의 ObjectMapper 사용부를 함부로 바꾸지 마라.** 멱등성 스냅샷 재생에 쓰이는 경로라 계약이 걸려 있다. 읽어보고 **영향이 있으면 보고**하되 수정은 사람 확인 후
