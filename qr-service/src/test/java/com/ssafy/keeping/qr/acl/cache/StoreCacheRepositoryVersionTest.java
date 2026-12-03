package com.ssafy.keeping.qr.acl.cache;

import static org.assertj.core.api.Assertions.assertThat;

import com.ssafy.keeping.qr.acl.dto.MenuResponse;
import com.ssafy.keeping.qr.acl.dto.StoreResponse;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.GenericJackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;

/**
 * Store/Menu 캐시의 버전 비교 저장(Lua) 테스트.
 *
 * <p>비교와 저장이 Redis 안에서 한 번에 일어나는지가 핵심이라 mock 이 아니라 실제 Redis 로 확인한다. localhost:6379 에 Redis 가
 * 없으면 건너뛴다. 테스트 데이터는 DB 15번을 쓰고 매 테스트마다 비운다.
 *
 * <p>실행: (로컬 PowerShell) {@code docker run -d -p 6379:6379 redis:7} 후 {@code ./gradlew test --tests
 * '*StoreCacheRepositoryVersionTest'}
 */
class StoreCacheRepositoryVersionTest {

  private static LettuceConnectionFactory connectionFactory;
  private static RedisTemplate<String, Object> redisTemplate;
  private static StringRedisTemplate stringRedisTemplate;

  private StoreCacheRepository storeRepository;
  private MenuCacheRepository menuRepository;

  @BeforeAll
  static void connect() {
    RedisStandaloneConfiguration config = new RedisStandaloneConfiguration("localhost", 6379);
    config.setDatabase(15);
    connectionFactory = new LettuceConnectionFactory(config);
    connectionFactory.afterPropertiesSet();
    try {
      connectionFactory.getConnection().ping();
    } catch (Exception e) {
      Assumptions.abort("localhost:6379 Redis 없음 — 건너뜀");
    }

    // CacheConfig.redisTemplate 과 같은 직렬화 설정
    redisTemplate = new RedisTemplate<>();
    redisTemplate.setConnectionFactory(connectionFactory);
    redisTemplate.setKeySerializer(new StringRedisSerializer());
    redisTemplate.setValueSerializer(new GenericJackson2JsonRedisSerializer());
    redisTemplate.afterPropertiesSet();

    stringRedisTemplate = new StringRedisTemplate(connectionFactory);
  }

  @AfterAll
  static void close() {
    if (connectionFactory != null) {
      connectionFactory.destroy();
    }
  }

  @BeforeEach
  void setUp() {
    connectionFactory.getConnection().serverCommands().flushDb();
    storeRepository = new StoreCacheRepository(redisTemplate);
    menuRepository = new MenuCacheRepository(redisTemplate, stringRedisTemplate);
  }

  @Test
  @DisplayName("저장된 버전보다 작거나 같은 버전은 버린다 — 늦게 온 옛 웹훅이 최신 값을 덮어쓰지 않음")
  void staleOrSameVersion_ignored() {
    assertThat(storeRepository.saveIfNewer(1L, store(1L, "v5"), 5L)).isTrue();

    assertThat(storeRepository.saveIfNewer(1L, store(1L, "v4"), 4L)).isFalse();
    assertThat(storeRepository.saveIfNewer(1L, store(1L, "v5-dup"), 5L)).isFalse();

    assertThat(storeRepository.findById(1L)).get().extracting(StoreResponse::getStoreName).isEqualTo("v5");
  }

  @Test
  @DisplayName("더 큰 버전은 저장하고, 일반 GET 으로 그대로 읽힌다 (직렬화 형식 일치)")
  void newerVersion_saved_andReadable() {
    storeRepository.saveIfNewer(1L, store(1L, "v1"), 1L);

    assertThat(storeRepository.saveIfNewer(1L, store(1L, "v2"), 2L)).isTrue();
    assertThat(storeRepository.findById(1L)).get().extracting(StoreResponse::getStoreName).isEqualTo("v2");
  }

  @Test
  @DisplayName("삭제 후 tombstone 이 남아, 삭제보다 옛 수정이 늦게 와도 되살아나지 않는다")
  void tombstone_blocksStaleRevive() {
    storeRepository.saveIfNewer(1L, store(1L, "v1"), 1L);
    assertThat(storeRepository.evictIfNewer(1L, 3L)).isTrue();

    assertThat(storeRepository.saveIfNewer(1L, store(1L, "v2-late"), 2L)).isFalse();
    assertThat(storeRepository.findById(1L)).isEmpty();
  }

  @Test
  @DisplayName("동시에 여러 버전이 도착해도 가장 큰 버전만 남는다 (GET→SET 틈 없음)")
  void concurrentUpdates_keepMaxVersion() throws Exception {
    int threads = 16;
    int perThread = 50;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    CountDownLatch start = new CountDownLatch(1);

    for (int t = 0; t < threads; t++) {
      int base = t;
      pool.submit(
          () -> {
            start.await();
            for (int i = 0; i < perThread; i++) {
              long version = (long) i * threads + base; // 0 ~ threads*perThread-1 이 한 번씩
              storeRepository.saveIfNewer(1L, store(1L, "v" + version), version);
            }
            return null;
          });
    }
    start.countDown();
    pool.shutdown();
    assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();

    long max = (long) threads * perThread - 1;
    assertThat(storeRepository.findById(1L)).get().extracting(StoreResponse::getStoreName).isEqualTo("v" + max);
    assertThat(stringRedisTemplate.opsForValue().get("qr:v2:stores:ver:1")).isEqualTo(String.valueOf(max));
  }

  @Test
  @DisplayName("매장 메뉴 목록은 이미 있을 때만 웹훅 저장으로 추가된다 — 일부만 든 목록을 만들지 않음")
  void storeMenuSet_addedOnlyWhenExists() {
    menuRepository.saveIfNewer(10L, menu(10L, 1L, 5000), 0L);
    assertThat(menuRepository.findMenuIdsByStore(1L)).isEmpty();

    menuRepository.replaceStoreMenus(1L, Set.of(10L));
    menuRepository.saveIfNewer(11L, menu(11L, 1L, 6000), 0L);

    assertThat(menuRepository.findMenuIdsByStore(1L)).get().isEqualTo(Set.of(10L, 11L));
  }

  @Test
  @DisplayName("메뉴 삭제 웹훅은 매장 메뉴 목록에서도 뺀다")
  void menuEvict_removesFromStoreSet() {
    menuRepository.replaceStoreMenus(1L, Set.of(10L, 11L));
    menuRepository.saveIfNewer(10L, menu(10L, 1L, 5000), 0L);

    assertThat(menuRepository.evictIfNewer(10L, 1L, 1L)).isTrue();

    assertThat(menuRepository.findById(10L)).isEmpty();
    assertThat(menuRepository.findMenuIdsByStore(1L)).get().isEqualTo(Set.of(11L));
  }

  @Test
  @DisplayName("목록 교체는 원본에서 사라진 메뉴 ID 를 돌려준다")
  void replaceStoreMenus_returnsRemoved() {
    menuRepository.replaceStoreMenus(1L, Set.of(10L, 11L, 12L));

    Set<Long> removed = menuRepository.replaceStoreMenus(1L, Set.of(10L, 13L));

    assertThat(removed).isEqualTo(Set.of(11L, 12L));
    assertThat(menuRepository.findMenuIdsByStore(1L)).get().isEqualTo(Set.of(10L, 13L));
  }

  @Test
  @DisplayName("원본에서 읽은 값은 캐시 버전보다 작을 수 없어서, 새로고침 저장이 거절되지 않는다")
  void refreshFromOrigin_notRejected() {
    menuRepository.saveIfNewer(10L, menu(10L, 1L, 5000), 3L); // 캐시: v3, 5000원 (v4 웹훅 유실)

    MenuResponse origin = menu(10L, 1L, 7000);
    origin.setVersion(4L); // 원본 DB: v4, 7000원
    assertThat(menuRepository.save(10L, origin)).isTrue();

    assertThat(menuRepository.findById(10L)).get().extracting(MenuResponse::getPrice).isEqualTo(7000);
  }

  private static StoreResponse store(Long id, String name) {
    StoreResponse s = new StoreResponse();
    s.setStoreId(id);
    s.setStoreName(name);
    return s;
  }

  private static MenuResponse menu(Long id, Long storeId, int price) {
    MenuResponse m = new MenuResponse();
    m.setMenuId(id);
    m.setStoreId(storeId);
    m.setMenuName("menu-" + id);
    m.setPrice(price);
    m.setActive(true);
    return m;
  }
}
