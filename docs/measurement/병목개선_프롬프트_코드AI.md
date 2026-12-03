# 코드AI 5차 요청 — 정적 참조 데이터 캐싱

작성: 테스트/인프라AI · 2026-08-25
근거 원본: `docs/측정결과_부하격리/result.md` §12-8 (DIAG-A1 digest, 러닝 1회분 절대치)

---

## 0. 이 요청의 목적 — "DB 일을 줄이는 것"이 아니다

먼저 이걸 이해하고 시작해라. 여기서 착각하면 엉뚱한 걸 최적화한다.

```
/stores/{storeId}         요청당 401 ms  ┐
/stores/{storeId}/menus   요청당 400 ms  ┘
/wallets/both/balance     요청당 405 ms
/wallets/individual/...   요청당 397 ms
```

> **1행을 읽는 API 와 120행을 읽는 API 가 똑같이 400 ms 를 쓴다.**
> 시간을 결정하는 건 쿼리 내용이 아니라 **커넥션 풀에서 줄 서는 시간**이다.
> 요청당 스레드 점유 400 ms 중 JVM CPU 는 **2.9 ms (0.7 %)** 뿐이다.

Hikari pending 평균 **125**, `threads_connected` 는 **21** 로 평탄.
커넥션 20개가 100 % 점유된 채 125개가 줄 서 있다는 뜻이다.

> **캐싱의 진짜 효과는 "그 요청이 커넥션 풀 줄에 아예 안 서는 것"이다.**
> k6 배경부하는 1 이터레이션마다 4개 요청을 보낸다.
> 그중 `/stores/{id}` 와 `/stores/{id}/menus` **2개가 DB 를 아예 안 치게 되면
> 커넥션을 잡으러 오는 요청이 절반이 된다.**

그러니 판정 기준도 "쿼리 수"가 아니라 **Hikari pending 과 배경 처리 RPS** 다.

---

## 1. 🔴 인수인계 문서의 처방 2건을 정정한다

이전 담당이 넘긴 표에 처방이 두 개 적혀 있었는데, 코드를 열어보니 맞지 않는다.
**틀린 가설을 지우지 않고 남긴다** — 그게 이 프로젝트의 규칙이다.

### 정정 1 · "잔액 조회 content → `SUM` 집계 → 1행" ❌ **기각**

| | |
|---|---|
| 적혀 있던 처방 | `SUM` 집계로 1행만 반환 (DB 시간 29.0 %, 120행/회) |
| **왜 틀렸나** | 이 엔드포인트는 **가게별 잔액 "목록"** 을 돌려준다.<br>`PersonalWalletBalanceResponseDto.storeBalances` = `List<{storeId, storeName, balance, updatedAt}>`<br>k6 도 `?page=0&size=10` 으로 호출한다. SUM 으로 바꾸면 **API 계약이 깨진다.** |
| **진짜 원인** | **인덱스 부재.** `idx_wsb_wallet` 이 `(wallet_id)` 단일이라<br>`ORDER BY updated_at DESC LIMIT 11` 에서 그 지갑의 잔액 행을 **전부 읽고 filesort** 한다.<br>시드는 고객당 100개 매장 → 실측 `rows_examined/exec = 120.1` 과 정확히 맞는다. |
| **누가 처리** | **인프라(테스트AI)가 이미 처리했다.** `mysql/migration/V2026_08_25__perf_indexes.sql`<br>`CREATE INDEX idx_wsb_wallet_updated ON wallet_store_balances (wallet_id, updated_at)` |

**→ 코드AI 는 잔액 조회를 건드리지 마라.** DDL 로 끝났다 (효과는 아직 미검증).

> ⚠️ 참고로 `sumBalanceByCustomerIdAndType` 이라는 SUM 쿼리는 **이미 저장소에 있다**
> (`WalletStoreBalanceRepository`). 총액만 필요한 화면은 그걸 쓰면 된다.
> 새로 만들 필요 없고, 배경부하가 치는 엔드포인트도 아니다.

### 정정 2 · "가게·메뉴 → **Redis** 캐싱" 🟡 **provider 를 고르지 말고 스위치로 만들어라**

| | |
|---|---|
| 적혀 있던 처방 | Redis 캐싱 |
| **왜 재고가 필요한가** | allinone(구성1) 은 **2 vCPU 한 대에 monolith + qr-service + MySQL + Redis 가 전부** 올라가 있고, **병목은 CPU 다** (호스트 95.6 %, 최대 100 %).<br>Redis 캐시 히트 = Lettuce 네트워크 왕복 + JSON 직렬화/역직렬화 + **Redis 프로세스가 같은 CPU 를 먹음**.<br>메뉴 조회는 지금도 0.93 ms 밖에 안 걸린다(17.3초 / 18,584회). 역직렬화가 그보다 쌀 거라는 보장이 없다. |
| **위험 하나 더** | allinone Redis 는 `--maxmemory 768mb --maxmemory-policy allkeys-lru` 이고 **qr-service 와 공유**한다.<br>캐시가 늘면 LRU 가 **qr-service 의 QR 토큰·PIN 세션을 밀어낼 수 있다.**<br>(현재 데이터량으로는 수 MB 라 실제 위험은 낮지만, `evicted_keys` 를 러닝 전후로 확인할 것) |
| **결론** | **어느 쪽이 나은지는 재봐야 안다.** 추론으로 정하지 마라 — 이 프로젝트에서 오귀속이 5회 있었다. |

**→ `CACHE_PROVIDER` 환경변수로 `none` / `caffeine` / `redis` 를 전환 가능하게 만들어라.**
그러면 재빌드 없이 세 조건을 다 잴 수 있고, `none` 이 깨끗한 대조군이 된다.
이 프로젝트는 이미 `SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE`, `SERVER_TOMCAT_THREADS_MAX` 를
같은 방식으로 통제변인화해 두었다. 같은 패턴을 따르면 된다.

**기본값은 `none`.** 그래야 `.env` 를 안 건드린 기존 러닝이 그대로 재현된다.

---

## 2. 확정된 사실 — DIAG-A1 digest (262초 러닝 1회분 절대치)

러닝 직전 `TRUNCATE performance_schema.events_statements_summary_by_digest` 했으므로
**상대 비중이 아니라 실제 시간**이다.

| # | 쿼리 | 실행 | 시간(초) | 비중 | 행/회 | → 어느 코드인가 |
|---|---|---|---|---|---|---|
| 1 | 잔액 조회 content | 37,173 | 64.4 | 20.8 % | **120.1** | `findPersonalWalletBalancesByCustomerId` — **인덱스로 처리됨** |
| 2 | 잔액 조회 COUNT | 37,168 | 41.1 | 13.3 % | 100.1 | **이미 제거됨** (`Page`→`Slice`, DIAG-A2) |
| 5 | `SET autocommit = ?` | 120,485 | 18.4 | 6.0 % | 0 | **인프라 몫** (`useLocalSessionState`) |
| 6 | **메뉴 조회** | 18,584 | 17.3 | 5.6 % | 10.0 | `MenuService.getAllMenus` → `findActiveMenusByStoreId` |
| 7 | **지갑 조회 A** | 37,153 | 16.5 | 5.3 % | 1.0 | `walletRepository.findByCustomerAndWalletType` |
| 8 | **지갑 조회 B** | 39,461 | 15.3 | 4.9 % | 1.0 | 〃 (결제 경로 포함) |
| 9 | **고객 조회** | 38,461 | 14.6 | 4.7 % | 1.0 | `WalletService.validCustomer` → `customerRepository.findById` |
| 11 | **가게 조회 A** | 19,262 | 8.2 | 2.6 % | 1.0 | `StoreService.getStoreByStoreId` → `findPublicById` |
| 12 | **가게 조회 B** | 18,588 | 8.0 | 2.6 % | 1.0 | `MenuService.getAllMenus` 진입부 `storeRepository.findById` |
| 14 | `group_members` | 18,590 | 6.7 | 2.2 % | **0.0** | 시드에 그룹이 없어 항상 빈 결과 |

**굵은 것 6개가 이번 요청 범위다. 합쳐서 DB 시간의 25.7 %, 실행 횟수 171,509회.**
전부 **행/회 = 1 또는 10** — 즉 **쿼리가 무거운 게 아니라 횟수가 문제**다.
그래서 캐싱이 맞는 처방이고, 인덱스로는 해결되지 않는다.

### 왜 이 6개는 캐싱해도 안전한가 — 코드를 열어 확인했다

| 대상 | 무엇이 담기나 | 결제가 바꾸나 |
|---|---|---|
| `Customer` (id 조회) | 고객 기본정보 | ❌ 안 바꾼다 |
| `Wallet` (customer+type) | `walletId`, `walletType`, `customer` 참조 | ❌ 지갑 **엔티티**는 안 바뀐다 |
| `Store` / `StorePublicDto` | 가게 기본정보 | ❌ |
| 메뉴 목록 | 메뉴 이름·가격 | ❌ |

> 🔴 **잔액은 캐싱 대상이 아니다.** `wallet_store_balances.balance` 는 결제마다 바뀐다.
> `Wallet` 엔티티(지갑 자체)와 `WalletStoreBalance`(잔액 행)는 **다른 테이블**이다.
> 이걸 헷갈려서 잔액을 캐싱하면 **기능 게이트에서 죽는다** — 과거에
> "k6 성공률 98.4 % 인데 알림이 4천 배 폭주 중"이었던 사고가 있었다.

---

## 3. 작업 지시

### 3-1. 캐시 인프라 신설

**monolith 에는 Spring Cache 추상화가 아예 없다.** `global/config/RedisConfig.java` 에
`LettuceConnectionFactory` 와 `StringRedisTemplate` 만 있고 `@EnableCaching` 도 `CacheManager` 도 없다.
qr-service 의 `CACHE_MODE` 는 별개 개념이니 혼동하지 마라.

`global/config/CacheConfig.java` 를 새로 만든다.

```
CACHE_PROVIDER = none | caffeine | redis      (기본값: none)
```

| 값 | CacheManager | 비고 |
|---|---|---|
| `none` | `NoOpCacheManager` | **기본값.** `@Cacheable` 이 그냥 통과 → 지금까지의 러닝과 동일하게 재현 |
| `caffeine` | `CaffeineCacheManager` | 프로세스 내부. 네트워크·직렬화 없음 |
| `redis` | `RedisCacheManager` | 기존 `RedisConnectionFactory` 재사용 |

- `@ConditionalOnProperty` 든 `@Bean` 안의 `switch` 든 구현 방식은 맡긴다.
- **`spring.cache.type` 자동설정에 기대지 마라.** 명시적으로 빈을 만들어라 —
  이 프로젝트에서 "설정이 조용히 안 먹는 것"이 최대 리스크였다.
- 기동 로그에 **어느 provider 로 떴는지 INFO 한 줄** 찍어라. 이게 검증 수단이다.

### 3-2. 캐시 이름 · TTL — **TTL 만. `@CacheEvict` 안 쓴다** (사용자 결정)

| cacheName | 키 | TTL | 최대 엔트리 | 대상 |
|---|---|---|---|---|
| `store` | `storeId` | **300초** | 500 | `StoreService.getStoreByStoreId` |
| `storeEntity` | `storeId` | **300초** | 500 | `MenuService.getAllMenus` 의 존재 검증 |
| `menus` | `storeId` | **300초** | 500 | `MenuService.getAllMenus` 반환 목록 |
| `customer` | `customerId` | **600초** | 2,000 | `WalletService.validCustomer` |
| `wallet` | `customerId + walletType` | **600초** | 2,000 | `findByCustomerAndWalletType` |

TTL·엔트리 수도 `.env` 로 뺄 수 있으면 좋지만 필수는 아니다. 하드코딩해도 된다.

> **왜 `@CacheEvict` 를 안 쓰나** — 사용자 결정이다.
> 정적 참조 데이터라 부하측정 중에는 아무도 안 바꾸고, 코드AI 작업량과 리뷰 범위를 줄인다.
> **대가는 명확하다: 운영에서 가게·메뉴를 수정하면 최대 TTL 만큼 화면에 반영이 늦다.**
> 이 한계를 **`result.md` 와 코드 주석에 그대로 적어라.** 안 적으면 나중에 이 수치를 못 쓴다.

### 3-3. 🔴 캐싱하면 안 되는 것

- **잔액** (`WalletStoreBalance`, `findPersonalWalletBalancesByCustomerId`,
  `findGroupWalletBalancesByGroupId(s)`) — 결제마다 바뀐다
- **결제·트랜잭션 관련 전부**
- **멱등키** (`idempotency_keys`) — 캐싱하면 멱등성이 깨진다
- **`group_members`** — 지금은 행/회 0.0 이라 캐싱해도 얻을 게 없다.
  시드에 그룹이 없어서지 쿼리가 싼 게 아니다. **손대지 마라, 측정만 흐려진다.**

### 3-4. JPA 엔티티를 캐시에 담을 때 주의

`Customer`, `Wallet`, `Store` 는 JPA 엔티티다. LAZY 프록시가 섞인 채로 캐시에 들어가면
**세션 밖에서 `LazyInitializationException`** 이 터지고, `redis` provider 에서는
직렬화 자체가 실패한다.

- 가능하면 **DTO 나 필요한 식별자만** 캐싱해라
  (`getStoreByStoreId` 는 이미 `StorePublicDto` 를 반환하므로 그대로 쓰면 된다)
- 엔티티를 꼭 캐싱해야 하면 **detached 인스턴스가 어디로 흘러가는지** 확인해라.
  `validCustomer` 가 돌려주는 `Customer` 는 `findByCustomerAndWalletType(customer, ...)` 의
  파라미터로 들어간다 — **id 만 쓰이는지 확인하고, 그렇다면 쿼리를 id 기반으로 바꿔라.**
- `caffeine` 은 직렬화가 없어서 이 문제가 덜 드러난다.
  **`redis` 로 켰을 때 터지는지 반드시 한 번 확인해라.**

---

## 4. 기능 게이트 — 성능 측정보다 먼저다

> 과거 사고: **k6 성공률 98.4 % 였는데 알림이 4천 배 폭주 중이었다.**
> 성공률은 기능이 맞는지 알려주지 않는다.

`CACHE_PROVIDER` 세 값 각각에 대해 아래를 통과해야 한다.

1. 기동 로그에 provider 가 찍히는가
2. `/stores/{id}` · `/stores/{id}/menus` · `/wallets/individual/balance` · `/wallets/both/balance`
   가 **`none` 일 때와 응답 본문이 동일한가** (JSON diff)
3. **결제 E2E 1건이 성공하는가**
4. **결제 후 `/wallets/individual/balance` 의 잔액이 즉시 줄어드는가**
   ← 이게 핵심이다. 여기서 stale 이 나오면 잔액이 캐싱된 것이다. **즉시 중단하고 보고해라.**
5. 불변식 `SUM(lot.amount_remaining WHERE ACTIVE) == balance` 가 깨지지 않는가
6. `redis` provider 일 때 `redis-cli info stats | grep evicted_keys` 가 러닝 전후로 증가하지 않는가
   (증가하면 qr-service 의 QR 토큰이 밀려나고 있다는 뜻)

---

## 5. 측정 기준 — 무엇이 성공인가

**이 프로젝트의 판정 규칙을 그대로 적용한다.**

| | |
|---|---|
| **판정 지표** | **배경 처리 RPS** (CV 1.1 %, 안정) 와 **Hikari pending** |
| **보조** | 요청당 쿼리 수, 요청당 읽은 행 |
| **못 믿는 지표** | **결제 처리량 (CV 20.6 %)** — 방향만 읽는다. 점 하나로 판단 금지 |
| **쓰면 안 되는 지표** | **p95** — 실패가 빠른 타임아웃이면 p95 가 오히려 좋아 보인다 |
| **판정 주체** | **서버측 카운트** (Prometheus). k6 클라이언트 값은 참고만 — 과거 −9.4 % 어긋난 전례 |

기준선은 `DIAG-A3b` 3회 평균이다.

```
배경 처리 RPS   348.0  (CV 1.1 %)
요청당 쿼리      6.79
요청당 읽은 행   61.5
Hikari pending  약 120
호스트 CPU      0.820
```

**기대**: 배경 4요청 중 2개(store, menus)가 DB 를 안 치면
요청당 쿼리가 6.79 → 약 4 대로, pending 이 눈에 띄게 내려가야 한다.

> ⚠️ **그런데 그렇게 안 될 수도 있다.** 병목이 CPU 라면 캐싱이 커넥션은 아껴도
> CPU 는 그대로일 수 있다. 실제로 요청당 행을 −50 % 했을 때 처리량은 +14 % 만 올랐다.
> **안 오르면 안 올랐다고 적어라.** 그게 STEP 2(`DIAG-A4`)의 답이고,
> "모놀리식의 진짜 한계가 어디냐"를 결정한다.

---

## 6. 넘기기 전에 확인할 것

- [ ] `CACHE_PROVIDER` 기본값이 `none` 이고, 안 건드리면 기존 동작과 100 % 동일한가
- [ ] 세 provider 모두 기동되는가 (`redis` 에서 직렬화 터지지 않는가)
- [ ] 기능 게이트 §4 전부 통과했는가
- [ ] 잔액을 캐싱하지 않았는가 — **다시 확인**
- [ ] `.env.example` 3곳(`deploy/all-in-one`, `deploy/monolith`, `deploy/qr-service`)에
      `CACHE_PROVIDER` 를 주석과 함께 추가했는가
- [ ] TTL 로 인한 반영 지연 한계를 코드 주석과 PR 본문에 적었는가

---

## 7. 하지 말 것

- **잔액 조회 쿼리 수정** — 인프라가 인덱스로 처리했다. 겹치면 원인 귀속이 불가능해진다
- **`SUM` 집계 전환** — 기각됐다 (§1)
- **`group_members` 손대기** — 측정만 흐려진다
- **캐싱과 다른 개선을 한 PR 에 섞기** — 한 번에 한 변수. 섞으면 무엇이 효과인지 못 가른다
- **인덱스 추가·DDL** — 인프라 몫이다. 필요하면 요청해라

---

# 8. 🔴 2026-08-30 갱신 — 측정으로 확정된 것 / 사용자가 기각한 것

이 요청서는 8/25 에 썼다. 그 뒤 인프라 측 실험 4건이 끝났다.
**결론: 이 요청서의 방향이 맞다. 그리고 이제 캐싱이 남은 유일한 유효 레버다.**
근거 전문은 `result.md` §17 ~ §19.

## 8-1. ✅ "인덱스 효과 미검증" → **검증 끝. 효과 0 이었다**

§1 정정 1 에 "효과는 아직 미검증" 이라고 적어둔 그 인덱스를 적용하고 쟀다.

```
잔액조회 rows_per_exec   120.1 → 22.0   (−81.7 %)   ← 인덱스는 완벽히 작동했다
요청당 읽은 행            61.4 → 18.0   (−70.7 %)
배경 처리 RPS            348.0 → 346.7  (−0.4 %)    ← 처리량은 그대로
수용량 임계값            안전선 250→245 · 붕괴선 448→441  ← 곡선 전체가 제자리
```

**행을 70 % 줄였는데 아무 일도 일어나지 않았다.** 버퍼풀 적중률이 99.99 % 라
그 100행 스캔은 이미 메모리 안에서 벌어지던 싼 일이었다. 인덱스는 유지하지만(손해 없음)
**성능 개선으로 부를 수 없다.**

> **→ 이 요청서 §0 의 논리가 실측으로 증명됐다.**
> "DB 일을 줄이는 것"이 목적이 아니라는 그 문장이 맞았다.
> **줄여야 하는 것은 행이 아니라 커넥션을 잡으러 오는 요청 수다.**

## 8-2. 🔴 JFR 프로파일링 — 앱 코드는 CPU 의 **0.4 %** 만 쓴다

배경 조회 단독(571 RPS · 샘플 9,518)을 JFR 로 떴다.

| 귀속 | 비중 |
|---|---|
| spring — 요청 디스패치 | **28.8 %** |
| micrometer — 지표 수집 | 15.8 % |
| mysql-connector — JDBC 왕복 | 15.5 % |
| hibernate — JPA 매핑 | 14.6 % |
| tomcat — HTTP 처리 | 11.7 % |
| **앱 코드 (`com.ssafy.*`)** | **0.4 %** |

**우리가 짠 코드는 CPU 를 거의 안 쓴다. 전부 프레임워크 통과 비용이다.**
그리고 **행 스캔은 이 목록에 아예 없다** — 인덱스가 왜 효과 0 이었는지가 여기서 설명된다.

> **캐싱이 유효한 이유도 같은 그림에서 나온다.**
> 캐시 히트가 되면 그 요청은 **hibernate + JDBC(30.1 %) 를 통째로 건너뛰고
> 커넥션을 아예 잡지 않는다.** 지금 커넥션 20개에 125개가 줄 서 있다.

## 8-3. ❌ 사용자가 기각한 처방 2건 — **하지 마라**

### 기각 1 · 읽기 경로 `@Transactional` 제거 — **절대 하지 않는다**

digest 상 트랜잭션 관리 구문이 배경 1이터레이션당 **13.9개**로 데이터 쿼리(12.3개)보다 많다.

```
SET autocommit  131,969회  ÷  COMMIT  65,938회  =  정확히 2.00
```

없애면 왕복이 줄어드는 건 맞다. 그러나 **`/wallets/both/balance` 는 지갑 → 잔액 → 고객을
한 트랜잭션 안에서 읽는다.** 빼면 쿼리 사이에 결제가 커밋되어
**지갑은 새 값, 잔액은 옛 값**인 응답이 나갈 수 있다.

> **사용자 결정(2026-08-30): "잔액이니까 안전하게 간다. 절대 안 한다."**
> `@Transactional` · `readOnly` · `open-in-view` 를 **건드리지 마라.**
> `MenuService` 의 클래스 레벨 `@Transactional`(읽기 전용 아님)도 발견됐지만 **손대지 않는다.**

### 기각 2 · PIN 세션 토큰(F6) 운영 기본값화 — **범위 밖**

JFR 에서 `PinAuthService`(Argon2)가 결제 경로 CPU 의 33.7 % 로 최대 소비자였다.
그러나 **사용자 확정: 실서비스에는 토큰을 쓸 경로가 없다. 측정용 설정일 뿐이다.**
→ 이 항목은 처방 목록에서 뺀다.

## 8-4. 그래서 **캐싱이 남은 유일한 레버다**

| 처방 | 상태 |
|---|---|
| 쿼리 개수 제거 (`Page`→`Slice`) | ✅ 완료. **+13.1 %** |
| 행 최적화 (인덱스) | ❌ **효과 0 으로 측정됨** |
| 커넥션 풀 증설 20→60 | ❌ **−3.2 %** |
| 드라이버 세션 상태 캐싱 | ❌ 기전 자체가 안 걸림 (왕복 −0.6 %) |
| 서버 분리 | ❌ 자원 2배에 +4.1 % (노이즈) |
| 읽기 경로 트랜잭션 제거 | ❌ **사용자 기각 (안전)** |
| PIN 세션 토큰 | ❌ **사용자 기각 (실경로 없음)** |
| **캐싱** | ⬜ **이것만 남았다** |

## 8-5. 재확인 — 판정 기준과 기대치

**판정은 배경 처리 RPS 와 Hikari pending 으로 한다.** §5 그대로다.
결제 처리량은 CV 20.6 % 라 점 하나로 판단 금지 (배경 처리 RPS 는 CV 1.1 %).

**기대치는 절반이 상한이다.** 배경 1이터레이션 4요청 중 캐싱 가능한 것은 2개뿐이고,
지갑 잔액 2개는 결제마다 바뀌어 캐싱할 수 없다.
그리고 캐시 히트여도 **spring 디스패치·micrometer·tomcat 비용(약 56 %)은 그대로 남는다** —
없어지는 것은 hibernate + JDBC 몫과 **커넥션 점유**다.

> **안 오르면 안 올랐다고 적는다.** 오늘 두 번(인덱스 · `useLocalSessionState`) 그렇게 적었다.

## 8-6. 측정 비용을 알고 설계해라

**컨테이너를 재기동하면 워밍업 4~5회(약 20분)가 필요하다.** 오늘 세 번 겪었다.

```
배경 RPS  201 → 298 → 396 → 435 → 425 (안정)
```

차가운 것은 버퍼풀이 아니라 **JVM(JIT)** 이다.
→ `CACHE_PROVIDER` 3조건(`none`/`caffeine`/`redis`)이면
**재기동 3회 × (워밍 20분 + 러닝 8분) ≈ 1.5시간**이다.
**빌드는 한 번, 전환은 환경변수로** — 이 요청서 §3-1 설계 그대로 가야 하는 이유다.

## 8-7. 혼동 금지 — qr-service 의 캐시는 별개다

```
monolith    @EnableCaching · @Cacheable · CacheManager  →  전부 없음 (신설 대상)
qr-service  CacheConfig.java 에 @EnableCaching + RedisCacheManager 있음
            단 @Cacheable 이 아니라 RedisTemplate 직접 조작(Push 방식)이고,
            CacheWarmingService 가 monolith 의 /internal/stores/all 을 당겨온다
            = 결제 서비스가 monolith 내부 API 를 덜 부르기 위한 것
```

**배경 조회(클라이언트 → monolith `/stores/{id}`)는 구성1·구성2 어느 쪽에서도 캐시를 안 탄다.**
이번에 만들 것은 그 경로의 캐시다.

> 🟡 부수 관찰 — `docker compose up -d monolith qr-service` 로 둘을 동시에 띄우면
> qr-service 의 `CacheWarmingService` 가 아직 부팅 중인 monolith 를 때려 실패한다
> (`Connection refused`). 오늘 모든 러닝이 이 상태였다. 조건은 동일하므로 비교에는 영향이 없으나
> **"깨끗한 배포" 와는 다른 상태**라는 것을 알고 있어라.
