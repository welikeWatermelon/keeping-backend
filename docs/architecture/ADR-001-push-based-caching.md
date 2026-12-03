# ADR-001: Push 기반 Redis 캐싱 아키텍처

## 질문 배경

이 ADR은 아래 질문에 대한 아키텍처 의사결정을 기록한 문서입니다:

> **"모놀리스와 QR 서비스 분리 시 캐싱 전략은 어떻게 해야 하는가?"**
>
> - Pull 기반(TTL) vs Push 기반(Webhook) 캐싱의 트레이드오프
> - 포인트 결제 시스템에서 정합성과 가용성 중 무엇을 우선해야 하는가?
> - 조회와 결제 트래픽을 어떻게 분리할 것인가?

이 질문에 대해 **Push 기반 캐싱**을 선택했으며, 이후 [ADR-002](./ADR-002-payment-stability-enhancement.md)에서 발견된 문제점들을 보완했습니다.

---

## 상태
Accepted (ADR-002로 보완됨)

## 컨텍스트
QR 결제 서비스의 조회 트래픽이 모놀리스에 집중되어 병목이 발생하고 있습니다. 동시에 포인트 결제 시스템의 특성상 데이터 정합성이 매우 중요합니다.

### 문제점
1. **조회 트래픽 집중**: 매장/메뉴 조회 요청이 모놀리스로 직접 전달되어 부하 증가
2. **캐시 무효화 지연**: Pull 기반 캐싱은 TTL 만료까지 stale 데이터 노출 가능
3. **정합성 요구사항**: 포인트 결제는 금전 거래이므로 잔액 불일치 불허

### Pull vs Push 캐싱 비교

```
[Pull 기반 - TTL 만료까지 Stale 데이터 노출]

12:00  매장 조회 → 캐시 저장 (TTL 5분)
12:02  점주가 매장 이름 변경 (DB 반영)
12:02~12:05  고객 조회 → 캐시에서 이전 이름 반환 (stale!)
12:05  TTL 만료 → 캐시 삭제
12:06  고객 조회 → Cache Miss → DB에서 새 이름 반환

→ 최대 TTL 시간만큼 잘못된 데이터 노출
```

```
[Push 기반 - 즉시 캐시 갱신]

12:00  매장 조회 → 캐시 저장 (TTL 24시간)
12:02  점주가 매장 이름 변경 → Webhook Push → 캐시 즉시 갱신
12:02  고객 조회 → 캐시에서 새 이름 반환 (정확!)

→ 변경 즉시 반영
```

---

## 결정

### CAP 정리 관점: CP (Consistency + Partition Tolerance) 선택

```
┌─────────────────────────────────────────────────────────────┐
│                    CAP Theorem Trade-off                     │
├─────────────────────────────────────────────────────────────┤
│  Consistency (C)  ◄──────────────►  Availability (A)        │
│       ████████████                      ░░░░░░░░░░          │
│                                                              │
│  [결정] CP (Consistency + Partition Tolerance) 선택         │
└─────────────────────────────────────────────────────────────┘
```

| 구분 | 설명 |
|------|------|
| **시스템 특성** | 포인트 결제 시스템은 "돈"을 다룸. 잔액 불일치는 금전적 손실 또는 분쟁 발생 |
| **장애 시나리오** | 모놀리스 장애 시 "과거 잔액"으로 결제 허용 → 초과 결제(Over-spending) 위험 |
| **사용자 기대** | 결제 실패는 재시도 가능하지만, 잔액 오류는 신뢰도 붕괴 |
| **결론** | **일시적 서비스 불가(Unavailability) < 데이터 오류(Inconsistency)** |

### Read/Write 분리 전략

```
[조회 트래픽 - Eventually Consistent]
┌────────┐      ┌────────────┐      ┌───────────────┐
│ Client │─────▶│ QR Service │─────▶│ Local Redis   │ (Primary)
└────────┘      └────────────┘      └───────────────┘
                       │                    │
                       │ Cache Miss         │ Push (Webhook)
                       ▼                    │
                ┌────────────┐              │
                │  Monolith  │◄─────────────┘
                └────────────┘

[결제 트래픽 - Strong Consistent]
┌────────┐      ┌────────────┐      ┌────────────┐
│ Client │─────▶│ QR Service │─────▶│  Monolith  │ (Pessimistic Lock)
└────────┘      └────────────┘      └────────────┘
                       │                    │
                       │ Circuit Open       │ 장애
                       ▼                    ▼
                ┌─────────────────────────────────┐
                │   Immediate Error Response      │
                │   (Fast Fail, No Retry Queue)   │
                └─────────────────────────────────┘
```

---

## 동기/비동기 설계 결정

### Push(Webhook)가 비동기인 이유

```
모놀리스 StoreService.createStore()
    │
    ├── 1. DB 저장 (동기) ─────────────── 비즈니스 핵심, 반드시 완료 필요
    │
    └── 2. Webhook Push (비동기) ──────── 부가 기능, 실패해도 OK
              │
              ├── QR Service 다운? → 무시 (Fire-and-forget)
              └── 다음 조회 시 Cache Miss → Fallback으로 복구
```

**이유:**
1. **성능**: 매장 저장이 Webhook 응답을 기다리지 않음
2. **결합도 감소**: QR Service 장애가 모놀리스에 영향 없음
3. **복구 가능**: Webhook 실패해도 Cache Miss로 자동 복구

### Cache Miss가 동기인 이유

```
사용자: "매장 ID 123 정보 줘"
    │
    ├── Redis 조회 → MISS
    │
    └── 모놀리스 호출 (동기) ─────────── 응답 데이터가 필요!
              │
              └── 비동기로 하면? → 사용자에게 반환할 데이터 없음
```

**이유:**
- 사용자 요청에 응답하려면 데이터를 기다려야 함
- 비동기로 처리하면 응답 불가능

---

## 데이터 흐름 (논리 순서)

### 1. 애플리케이션 시작 시: Cache Warming

```
QR Service 부팅
    │
    ▼
┌─────────────────────────────────────────────────────────────┐
│ CacheWarmingService.warmCacheOnStartup()                    │
│ (qr-service/.../acl/warming/CacheWarmingService.java)
├─────────────────────────────────────────────────────────────┤
│ @Async @EventListener(ApplicationReadyEvent.class)          │
│                                                              │
│ 1. GET /internal/stores/all (모놀리스)                       │
│    └── InternalStoreController.getAllStores()               │
│        (monolith/src/.../internal/controller/InternalStoreController.java)
│        └── StoreRepository.findAllActiveStores()            │
│            (monolith/src/.../store/repository/StoreRepository.java)  │
│                                                              │
│ 2. StoreCacheRepository.saveAll(stores)                     │
│    (qr-service/.../acl/cache/StoreCacheRepository.java)
│    └── Redis SET qr:stores:{id} (TTL 24h)                   │
│                                                              │
│ 3. GET /internal/menus/all (모놀리스)                        │
│    └── InternalMenuController.getAllMenus()                 │
│        (monolith/src/.../internal/controller/InternalMenuController.java)
│        └── MenuRepository.findAllActiveMenus()              │
│            (monolith/src/.../menu/repository/MenuRepository.java)    │
│                                                              │
│ 4. MenuCacheRepository.saveAll(menus)                       │
│    (qr-service/.../acl/cache/MenuCacheRepository.java)
│    └── Redis SET qr:menus:{id} (TTL 24h)                    │
│    └── Redis SADD qr:menus:store:{storeId} (인덱스)         │
└─────────────────────────────────────────────────────────────┘
```

### 2. 조회 요청: Cache Hit

```
Client → QR Service: GET /api/stores/123
    │
    ▼
┌─────────────────────────────────────────────────────────────┐
│ StoreClient.getStore(123)                                   │
│ (qr-service/.../acl/StoreClient.java)              │
├─────────────────────────────────────────────────────────────┤
│ 1. StoreCacheRepository.findById(123)                       │
│    (qr-service/.../acl/cache/StoreCacheRepository.java)
│    └── Redis GET qr:stores:123                              │
│                                                              │
│ 2. 캐시 HIT → Optional.of(store) 반환                       │
│                                                              │
│ 3. 모놀리스 호출 없이 즉시 응답                              │
└─────────────────────────────────────────────────────────────┘
    │
    ▼
Client ← 응답 (빠름!)
```

### 3. 조회 요청: Cache Miss → Fallback

```
Client → QR Service: GET /api/stores/999
    │
    ▼
┌─────────────────────────────────────────────────────────────┐
│ StoreClient.getStore(999)                                   │
│ (qr-service/.../acl/StoreClient.java)              │
├─────────────────────────────────────────────────────────────┤
│ 1. StoreCacheRepository.findById(999)                       │
│    └── Redis GET qr:stores:999 → null (MISS)                │
│                                                              │
│ 2. fetchFromMonolithAndCache(999) [동기]                    │
│    ├── @CircuitBreaker, @Retry 적용                         │
│    │                                                         │
│    ├── GET /internal/stores/999 (모놀리스)                  │
│    │   └── InternalStoreController.getStore()               │
│    │       (monolith/src/.../internal/controller/InternalStoreController.java)
│    │                                                         │
│    └── StoreCacheRepository.save(999, store)                │
│        └── Redis SET qr:stores:999 (TTL 24h)                │
└─────────────────────────────────────────────────────────────┘
    │
    ▼
Client ← 응답 (모놀리스 왕복 시간 추가)
```

### 4. 데이터 변경: Push 캐시 갱신

```
Owner → Monolith: PATCH /owners/stores/123
    │
    ▼
┌─────────────────────────────────────────────────────────────┐
│ StoreService.editStore(123, ...)                            │
│ (monolith/src/.../store/service/StoreService.java)                   │
├─────────────────────────────────────────────────────────────┤
│ 1. DB 업데이트 [동기]                                        │
│    └── storeRepository.save(store)                          │
│                                                              │
│ 2. Webhook Push [비동기] ─────────────────────────────────  │
│    └── QrServiceWebhookPublisher.publishStoreUpdate(store)  │
│        (monolith/src/.../internal/webhook/QrServiceWebhookPublisher.java)
│        │                                                     │
│        └── @Async("webhookExecutor")                        │
│            POST /internal/cache/stores/123 (QR Service)     │
│            └── Fire-and-forget (실패해도 무시)              │
└─────────────────────────────────────────────────────────────┘
    │                           │
    ▼                           ▼ (비동기)
Owner ← 응답 (즉시)    ┌─────────────────────────────────────┐
                       │ CacheWebhookController              │
                       │ .updateStoreCache(123, store)       │
                       │ (qr-service/.../acl/webhook/
                       │  CacheWebhookController.java)       │
                       ├─────────────────────────────────────┤
                       │ StoreCacheRepository.save(123, store)
                       │ └── Redis SET qr:stores:123 (갱신)  │
                       └─────────────────────────────────────┘
```

### 5. 데이터 삭제: Push 캐시 무효화

```
Owner → Monolith: DELETE /owners/stores/123
    │
    ▼
┌─────────────────────────────────────────────────────────────┐
│ StoreService.deleteStore(123, ownerId)                      │
│ (monolith/src/.../store/service/StoreService.java)                   │
├─────────────────────────────────────────────────────────────┤
│ 1. DB 소프트 삭제 [동기]                                     │
│    └── store.deleteStore(status)                            │
│    └── storeRepository.save(store)                          │
│                                                              │
│ 2. Webhook Push [비동기]                                     │
│    └── QrServiceWebhookPublisher.publishStoreDelete(123)    │
│        └── POST /internal/cache/stores/123 (body 없음)      │
└─────────────────────────────────────────────────────────────┘
    │                           │
    ▼                           ▼ (비동기)
Owner ← 응답 (즉시)    ┌─────────────────────────────────────┐
                       │ CacheWebhookController              │
                       │ .updateStoreCache(123, null)        │
                       ├─────────────────────────────────────┤
                       │ body == null 이므로 삭제 처리        │
                       │ StoreCacheRepository.evict(123)     │
                       │ └── Redis DEL qr:stores:123         │
                       └─────────────────────────────────────┘
```

---

## 구현 파일 목록 (논리 순서)

### Phase 1: 캐시 저장소 (QR Service)

| 순서 | 파일 | 역할 |
|------|------|------|
| 1 | `qr-service/.../config/CacheConfig.java` | RedisTemplate Bean 설정 |
| 2 | `qr-service/.../acl/cache/StoreCacheRepository.java` | Store 캐시 CRUD |
| 3 | `qr-service/.../acl/cache/MenuCacheRepository.java` | Menu 캐시 CRUD + Store별 인덱싱 |

### Phase 2: 캐시 조회 (QR Service)

| 순서 | 파일 | 역할 |
|------|------|------|
| 4 | `qr-service/.../acl/StoreClient.java` | Redis-first 조회 + Fallback |
| 5 | `qr-service/.../acl/MenuClient.java` | Redis-first 조회 + 부분 캐시 히트 |

### Phase 3: 캐시 워밍 (QR Service ↔ Monolith)

| 순서 | 파일 | 역할 |
|------|------|------|
| 6 | `qr-service/.../acl/warming/CacheWarmingService.java` | 부팅 시 전체 데이터 로드 |
| 7 | `monolith/src/.../internal/controller/InternalStoreController.java` | GET /all 엔드포인트 |
| 8 | `monolith/src/.../internal/controller/InternalMenuController.java` | GET /all 엔드포인트 |
| 9 | `monolith/src/.../store/repository/StoreRepository.java` | findAllActiveStores() |
| 10 | `monolith/src/.../menu/repository/MenuRepository.java` | findAllActiveMenus() |

### Phase 4: Push 캐시 갱신 (Monolith → QR Service)

| 순서 | 파일 | 역할 |
|------|------|------|
| 11 | `monolith/src/.../global/config/AsyncConfig.java` | webhookExecutor 스레드풀 |
| 12 | `monolith/src/.../internal/webhook/QrServiceWebhookPublisher.java` | 비동기 Webhook 전송 |
| 13 | `monolith/src/.../store/service/StoreService.java` | CUD 시 publishStoreUpdate/Delete 호출 |
| 14 | `monolith/src/.../menu/service/MenuService.java` | CUD 시 publishMenuUpdate/Delete 호출 |
| 15 | `qr-service/.../acl/webhook/CacheWebhookController.java` | Webhook 수신 및 캐시 갱신/삭제 |

### Phase 5: 설정

| 순서 | 파일 | 역할 |
|------|------|------|
| 16 | `qr-service/.../QrServiceApplication.java` | @EnableAsync 추가 |
| 17 | `qr-service/src/main/resources/application.yml` | cache.warming.enabled |
| 18 | `monolith/src/main/resources/application-prod.yml` | qr-service.url, webhook.enabled |

---

## Circuit Breaker 설정

```yaml
WalletClient (결제):
  - slidingWindowSize: 5
  - failureRateThreshold: 40%
  - waitDurationInOpenState: 60s
  - 재시도: 최대 2회 (쓰기 작업)

StoreClient / MenuClient (조회):
  - slidingWindowSize: 10
  - failureRateThreshold: 50%
  - waitDurationInOpenState: 30s
  - 재시도: 최대 3회
```

---

## 결과

### 장점
1. **조회 부하 분산**: 모놀리스 조회 트래픽 90% 이상 감소
2. **실시간 캐시 갱신**: TTL 기반 대비 즉각적인 데이터 반영
3. **정합성 보장**: 결제 트래픽은 동기 호출 유지
4. **장애 격리**: Circuit Breaker로 연쇄 장애 방지

### 단점
1. **복잡성 증가**: Webhook 인프라 관리 필요
2. **네트워크 의존성**: Webhook 전송 실패 시 임시 불일치 가능 (Cache Miss로 복구)
3. **운영 부담**: 캐시 워밍 모니터링 필요

---

## 후속 문서

- **[ADR-002: 결제 시스템 안정성 강화](./ADR-002-payment-stability-enhancement.md)** - 이 ADR의 한계점을 보완
  - Phase 1: QR → 모놀리스 capture API 멱등성 추가
  - Phase 2: Webhook 재시도 로직 (Spring Retry)
  - Phase 3: 내부 API 보안 강화 (Nginx 차단, 401 응답)

---

## 참고 자료
- [CAP Theorem](https://en.wikipedia.org/wiki/CAP_theorem)
- [Circuit Breaker Pattern](https://martinfowler.com/bliki/CircuitBreaker.html)
- [Cache-Aside vs Write-Through](https://docs.microsoft.com/en-us/azure/architecture/patterns/cache-aside)
