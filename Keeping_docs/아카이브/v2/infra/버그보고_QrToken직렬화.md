---
title: 버그 보고 — QR 스캔이 100% 실패한다 (QrToken 직렬화 비대칭)
tags: [아카이브, infra]
created: 2026-12-06
updated: 2026-12-06
---

# 버그 보고 — QR 스캔이 100% 실패한다 (QrToken 직렬화 비대칭)

> 발견: 인프라 담당, 2026-08-22 · 배포 후 스모크 테스트 중
> 심각도: **차단(Blocker)** — QR 결제 플로우가 성립하지 않는다
> 담당: 코드 기획 AI (인프라 범위 밖)

---

## 1. 증상

EC2에 배포하고 결제 플로우를 수동으로 태우자 **2단계에서 500**이 났다.

```
1) POST /api/qr                      → 201 OK   {"tokenId":"9a99afe7-..."}
2) POST /api/qr/{tokenId}/scan       → 500      {"success":false,"message":"서버 내부 오류가 발생했습니다."}
```

1단계는 성공하므로 인증(백도어)·Redis 연결·DB는 정상이다.

---

## 2. 원인

```
keeping-qr-service | Caused by: com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException:
  Unrecognized field "expired" (class com.ssafy.keeping.qr.domain.qr.model.QrToken),
  not marked as ignorable
  (7 known properties: "tokenId", "expiresAt", "customerId", "createdAt", "ttl", "bindStoreId", "walletId")
  at com.ssafy.keeping.qr.domain.qr.repository.QrTokenRedisRepository.consumeToken(...:51)
```

**직렬화와 역직렬화가 비대칭이다.**

```java
// domain/qr/model/QrToken.java
@Getter @Builder @NoArgsConstructor @AllArgsConstructor
public class QrToken {
  private String tokenId;
  private Long walletId;
  private Long customerId;
  private Long bindStoreId;
  private LocalDateTime createdAt;
  private LocalDateTime expiresAt;
  private Long ttl;

  public boolean isExpired() {                       // ← 여기
    return LocalDateTime.now().isAfter(expiresAt);
  }
}
```

Jackson은 `isXxx()` 를 **프로퍼티 getter로 인식**한다. 그래서 `save()` 가 쓰는 JSON에
필드에는 없는 **`"expired": false`** 가 함께 들어간다.

```java
// domain/qr/repository/QrTokenRedisRepository.java
public void save(QrToken token) {
  String json = objectMapper.writeValueAsString(token);   // "expired" 가 섞여 들어감
  redisTemplate.opsForValue().set(key, json, Duration.ofSeconds(10));
}

public Optional<QrToken> consumeToken(String tokenId) {
  String json = redisTemplate.opsForValue().getAndDelete(key);
  QrToken token = objectMapper.readValue(json, QrToken.class);   // ← 여기서 터진다
  ...
}
```

그리고 주입되는 ObjectMapper 가 기본 설정이다:

```java
// config/ObjectMapperConfig.java
@Bean @Primary
public ObjectMapper objectMapper() {
  ObjectMapper mapper = new ObjectMapper();      // FAIL_ON_UNKNOWN_PROPERTIES 가 기본 true
  mapper.registerModule(new JavaTimeModule());
  mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  return mapper;
}
```

**쓸 때 넣은 필드를 읽을 때 모른다고 거부한다.**

영향 범위는 `consumeToken()` 뿐 아니라 `findByTokenId()` 등 **같은 매퍼로 QrToken 을 읽는 모든 경로**다.

---

## 3. 왜 지금까지 안 걸렸나

v1 측정 결과(`k6/performance-comparison/results/matrix-result.md`)의 지표는 셋뿐이다:

| 조합 | QR p95 | Intent p95 | Approve p95 |
|---|---|---|---|

**scan 이 없다.** 반면 현재 `k6/performance-comparison/02-qr-payment-flow.js` 는 4단계다
(QR 생성 → **scan** → initiate → approve).

즉 **scan 단계는 v1 측정 이후에 추가됐고, 이 버그도 그때 함께 들어왔다.**
그 뒤로 이 경로를 실제로 태운 사람이 없었던 것으로 보인다.

> 단위 테스트로 잡히지 않는 유형이다. `QrToken` 을 직접 만들어 쓰는 테스트는 통과하고,
> **Redis 왕복(직렬화 → 역직렬화)** 을 거쳐야만 드러난다.

---

## 4. 제안하는 수정

### 안 1 (권장) — 파생 프로퍼티를 직렬화에서 제외

```java
import com.fasterxml.jackson.annotation.JsonIgnore;

@JsonIgnore
public boolean isExpired() {
  return LocalDateTime.now().isAfter(expiresAt);
}
```

- 애초에 JSON에 안 들어가므로 근본 해결이다
- `isExpired()` 는 Java 코드에서 그대로 쓸 수 있다
- 로직 변경이 없다

### 안 2 — 클래스에서 미지 필드 무시

```java
@JsonIgnoreProperties(ignoreUnknown = true)
public class QrToken { ... }
```

- 이미 Redis에 저장된 토큰(있다면)도 읽힌다는 장점
- 다만 `expired` 는 계속 저장된다(용량 낭비) — **증상만 가린다**

### 안 3 — ObjectMapper 전역 설정

```java
mapper.disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
```

- 영향 범위가 넓다. 다른 곳의 오타·계약 불일치까지 조용히 삼킨다
- **권장하지 않는다**

**인프라 의견: 안 1 + 안 2 병행.** 안 1이 근본 해결이고, 안 2는 배포 전환 시점에
이미 Redis에 남아 있는 옛 토큰(TTL 10초라 금방 사라지긴 한다)에 대한 안전장치다.

---

## 5. 같이 점검했으면 하는 것

**같은 유형의 버그가 다른 곳에도 있을 수 있다.** Redis/캐시에 JSON으로 저장되는 모델 중
`isXxx()` / `getXxx()` 형태의 **파생 메서드**를 가진 클래스를 전수 확인해 주면 좋겠다.

특히 `CACHE_MODE=WRITE_THROUGH` 로 qr-redis 에 저장되는 Store/Menu 캐시 모델이
같은 패턴이면 초기화 이후 조회에서 동일하게 터진다.

---

## 6. 검증 방법

수정 후 qr-service 재빌드·재기동하고, 아래를 순서대로 태우면 된다
(백도어 활성 상태, `keeping-allinone` 기준):

```bash
QR=http://localhost:8081
CH=(-H "Content-Type: application/json" -H "X-Test-User-Id: 1" -H "X-Test-User-Role: CUSTOMER" -H "X-Test-Role: CUSTOMER")
OH=(-H "Content-Type: application/json" -H "X-Test-User-Id: 1" -H "X-Test-User-Role: OWNER"    -H "X-Test-Role: OWNER")

# 1) QR 생성
TOKEN=$(curl -s -X POST "$QR/api/qr" "${CH[@]}" -d '{"walletId":1,"bindStoreId":1}' \
        | sed -n 's/.*"tokenId":"\([^"]*\)".*/\1/p')

# 2) 스캔  ← 여기가 지금 500
curl -s -X POST "$QR/api/qr/$TOKEN/scan" "${OH[@]}"
```

2단계가 200이고 `sessionToken` 이 나오면 해결된 것이다.

---

## 7. 영향

- **부하측정 착수 불가.** 결제 플로우 4단계 중 2단계에서 전량 실패한다
- **실배포하면 QR 결제가 전부 500.** 측정 이슈가 아니라 서비스 장애다

인프라 쪽은 이 수정이 반영되기 전까지 결제 경로 측정을 진행할 수 없다.
다른 준비 작업(k6 스크립트 파라미터화, 관측 스택 기동)은 병행한다.
