---
title: 캐싱 전략
tags: [기술패턴]
created: 2026-12-06
updated: 2026-12-06
---

# 캐싱 전략

## 1. 배경

qr-service는 결제 처리 도중 **매장(Store)**과 **메뉴(Menu)** 정보를 자주 조회한다. 매 요청마다 monolith의 `/internal/stores/*`, `/internal/menus/*`를 호출하면:

- **모놀리식 병목**: 조회 트래픽이 결제 트래픽과 함께 monolith에 몰림.
- **응답 지연 누적**: 네트워크 hop이 결제 임계경로에 포함됨.
- **장애 전파**: monolith 장애 시 qr-service도 같이 마비.

반대로 TTL만 긴 캐시를 두면 **점주가 메뉴를 바꿔도 고객 화면에는 몇 분 동안 옛 정보가 보이는** 정합성 문제가 생긴다. 이 둘을 절충하기 위해 **PUSH 기반 캐시**를 택했다.

## 2. 세 가지 모드

`CACHE_MODE` 환경변수로 런타임에 선택할 수 있다.

| 모드 | 동작 | 정합성 | 가용성 | 사용처 |
|---|---|---|---|---|
| **NONE** | 항상 monolith로 직접 호출 | 최고 | 낮음 | 개발·디버깅 |
| **PULL** | Cache-Aside. 미스 시 monolith + TTL 저장 | TTL 동안 stale 가능 | 중간 | 모놀리식 호환 모드 |
| **PUSH** (기본) | 조회는 캐시 우선, **변경은 webhook으로 즉시 갱신** | 최고(수 초 내) | 높음 | 프로덕션 |

CAP 관점에서 PUSH는 CP를 선택한다 — 네트워크 분할 시에도 캐시가 있으면 조회 가용성을 유지하면서 변경은 webhook으로 전파.

## 3. PUSH 흐름

### 3.1 변경 발생 (monolith)

Store/Menu의 **생성·수정·삭제 모두**가 `QrServiceWebhookPublisher`를 호출한다.

```
점주: PATCH /owners/stores/{id}
   └─ StoreService.editStore(...)
        ├─ storeRepository.save(store)                  @Transactional
        └─ qrServiceWebhookPublisher.publishStoreUpdate(store)
              └─ @Async + @Retryable(500/1s/2s, 3회)
                   POST {qr-service.url}/internal/cache/stores/{id}
                   (body: StoreDto)
        ← 점주에게 즉시 응답 (webhook 응답 대기 안 함)

점주: DELETE /owners/stores/{id}
   └─ StoreService.deleteStore(...)
        └─ qrServiceWebhookPublisher.publishStoreDelete(storeId)
              → POST /internal/cache/stores/{id} (body 비움 → qr-service가 DEL 수행)

Menu도 동일한 구조 — createMenu/editMenu/deleteMenu 모두 webhook 발행.
```

### 3.2 캐시 갱신 (qr-service)

```
POST /internal/cache/stores/{storeId}
   └─ CacheWebhookController
        ├─ X-Internal-Auth 검증
        ├─ body == null   → storeCacheRepository.evict(storeId)  (DEL)
        └─ body 존재      → storeCacheRepository.save(storeId, store)  (SET)
```

Menu도 같은 방식. webhook은 **fire-and-forget**이라 최종 실패 시 로그만 남고 예외를 삼킨다. 자세한 회복탄력성 설계는 [[resilience]].

### 3.3 조회

```
qr-service 내부 결제 흐름
   └─ storeClient.getStore(storeId)
        ├─ cache HIT  → 즉시 반환 (monolith 호출 없음)
        └─ cache MISS → monolith /internal/stores/{id} + cache SET
```

## 4. 캐시 워밍 (Cold Start 제거)

qr-service가 기동될 때 `CacheWarmingService`가 전체 Store/Menu를 한 번에 로드해 Redis에 적재한다. 기동 직후의 첫 결제에서도 Cache Hit로 응답할 수 있다.

```java
@Async
@EventListener(ApplicationReadyEvent.class)
public void warmOnStartup() {
    if (!cacheWarmingEnabled) return;
    storeClient.warmAll();                 // GET /internal/stores/all → Redis SET
    menuClient.warmAll();                  // GET /internal/menus/all  → Redis SET
}
```

토글: `CACHE_WARMING_ENABLED` (기본 true).

## 5. TTL 정책

캐시는 두 층으로 저장된다.

| 레이어 | 대상 | TTL | 설명 |
|---|---|---|---|
| Spring `@Cacheable` (CacheManager) | `"stores"` | **5분** | 일반 서비스 메서드 캐시 |
| Spring `@Cacheable` (CacheManager) | `"menus"` | **2분** | 변경이 잦은 메뉴 |
| `RedisTemplate` 직접 저장 | Push/워밍으로 적재된 원본 DTO | `CacheConfig`/`StoreCacheRepository`/`MenuCacheRepository`에서 명시 설정 없음 — **실질적으로 무한**. webhook으로 실시간 갱신되므로 권위 사본 역할 |

TTL이 길어도 **변경 즉시 webhook으로 갱신되므로 stale 기간이 짧다**. Cache Miss가 나면 monolith를 동기 호출해서 Redis에 채운다.

구현 위치:
- `qr-service/.../config/CacheConfig.java` — CacheManager TTL
- `qr-service/.../acl/cache/StoreCacheRepository.java`, `MenuCacheRepository.java` — RedisTemplate 직접 저장
- `qr-service/.../acl/warming/CacheWarmingService.java`
- `qr-service/.../acl/webhook/CacheWebhookController.java`

## 6. 장애 시 폴백

### 시나리오 A: webhook 전송 실패

```
monolith가 publishStoreUpdate 3회 재시도 모두 실패
   → 예외 삼킴, 로그만 남김
   → qr-service 캐시는 이전 상태
       ├─ 후속 조회: Cache HIT (stale)
       └─ 다음 CUD에서 webhook 성공 → 일관성 복원
```

Eventually consistent. 캐시 정합성 모니터링이 필요하다면 webhook 실패 메트릭(예: `qr_webhook_recover_total`) 감시.

### 시나리오 B: Redis 장애

```
StoreCacheRepository 예외 → Cache Miss 간주
   → monolith /internal/stores/{id} 로 폴백
   → 모놀리식 부하 증가 (Circuit Breaker가 차단 가능)
```

### 시나리오 C: monolith 장애

```
Cache Miss 시 monolith 호출 → 타임아웃 / CB OPEN
   → 조회는 기존 캐시로 가용
   → 새로운 Store/Menu는 CB 복구까지 대기
```

## 7. 설정 요약

```yaml
# qr-service/src/main/resources/application.yml
cache:
  mode: ${CACHE_MODE:PUSH}          # NONE | PULL | PUSH
  warming:
    enabled: ${CACHE_WARMING_ENABLED:true}

# monolith/src/main/resources/application.yml (독립 Gradle 프로젝트)
qr-service:
  url: ${QR_SERVICE_URL:http://qr-service:8081}
  webhook:
    enabled: ${QR_WEBHOOK_ENABLED:true}
internal:
  auth-token: ${INTERNAL_AUTH_TOKEN}
```

두 서비스의 `INTERNAL_AUTH_TOKEN`은 같은 값이어야 한다.

## 8. 관련 문서

- [[ADR-001-push-based-caching]] — PUSH 선택 배경
- [[ADR-002-payment-stability-enhancement]] — webhook 재시도·멱등성 보강
- [[resilience]] — Circuit Breaker + fire-and-forget 설계
- [[service-communication]]
- [[acl-pattern]] — ACL 계층의 캐시 전략 (PUSH 기반 동기화)
- [[overview]] — overview의 Redis 아키텍처를 캐싱 전략이 상세 설명
- [[01-qr-service-separation-and-caching]] — QR 분리 시 캐싱 학습이 캐싱 전략 문서로 발전
