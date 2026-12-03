package com.ssafy.keeping.qr.acl.cache;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.data.redis.serializer.GenericToStringSerializer;
import org.springframework.data.redis.serializer.RedisSerializer;

/**
 * 버전 비교 캐시 저장을 Redis 안에서 한 번에 하는 Lua 스크립트 모음.
 *
 * <p>예전에는 GET(저장된 버전) → 비교 → SET 을 따로 보내서, 웹훅 두 개가 동시에 오면 둘 다 옛 버전을 보고 통과해 늦게 SET 한
 * 쪽이 덮어쓸 수 있었다(TOCTOU). Redis 는 스크립트를 실행하는 동안 다른 명령을 끼워 넣지 않으므로 비교와 저장 사이에 틈이 없다.
 *
 * <p>버전 키 값은 사람이 읽을 수 있는 10진수 문자열로 저장한다(Lua tonumber 로 비교).
 */
final class VersionedCacheScripts {

  private VersionedCacheScripts() {}

  /**
   * KEYS[1]=데이터 키, KEYS[2]=버전 키, KEYS[3]=(선택) 매장별 메뉴 목록 Set
   *
   * <p>ARGV[1]=버전, ARGV[2]=직렬화된 값, ARGV[3]=TTL(초), ARGV[4]=(선택) Set 에 넣을 ID
   *
   * <p>반환: 1 = 저장, 0 = 저장된 버전보다 크지 않아 버림
   *
   * <p>목록 Set 은 이미 있을 때만 추가한다. 없으면 다음 조회 때 원본에서 매장 메뉴 전체를 다시 읽어 만든다 — 일부만 들어 있는 목록이
   * 생기지 않게 하려는 것이다.
   */
  private static final String SAVE_IF_NEWER_LUA =
      """
      local cur = redis.call('GET', KEYS[2])
      if cur and tonumber(ARGV[1]) <= tonumber(cur) then
        return 0
      end
      redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
      redis.call('SET', KEYS[2], ARGV[1], 'EX', ARGV[3])
      if #KEYS >= 3 and redis.call('EXISTS', KEYS[3]) == 1 then
        redis.call('SADD', KEYS[3], ARGV[4])
      end
      return 1
      """;

  /**
   * KEYS[1]=데이터 키, KEYS[2]=버전 키, KEYS[3]=(선택) 매장별 메뉴 목록 Set
   *
   * <p>ARGV[1]=버전, ARGV[2]=tombstone TTL(초), ARGV[3]=(선택) Set 에서 뺄 ID
   *
   * <p>데이터는 지우고 버전 키(tombstone)는 남겨서, 삭제보다 늦게 도착한 옛 수정 웹훅이 다시 살아나지 못하게 한다.
   */
  private static final String EVICT_IF_NEWER_LUA =
      """
      local cur = redis.call('GET', KEYS[2])
      if cur and tonumber(ARGV[1]) <= tonumber(cur) then
        return 0
      end
      redis.call('DEL', KEYS[1])
      redis.call('SET', KEYS[2], ARGV[1], 'EX', ARGV[2])
      if #KEYS >= 3 then
        redis.call('SREM', KEYS[3], ARGV[3])
      end
      return 1
      """;

  static final RedisScript<Long> SAVE_IF_NEWER =
      new DefaultRedisScript<>(SAVE_IF_NEWER_LUA, Long.class);

  static final RedisScript<Long> EVICT_IF_NEWER =
      new DefaultRedisScript<>(EVICT_IF_NEWER_LUA, Long.class);

  /**
   * 스크립트 인자 직렬화: byte[] 는 그대로(이미 RedisTemplate 값 직렬화기로 만든 JSON), 나머지는 문자열로. 버전·TTL 을 JSON 으로
   * 직렬화하면 Lua tonumber 가 읽지 못할 수 있어서 따로 둔다.
   */
  static final RedisSerializer<Object> ARGS =
      new RedisSerializer<>() {
        @Override
        public byte[] serialize(Object value) {
          if (value == null) {
            return new byte[0];
          }
          if (value instanceof byte[] bytes) {
            return bytes;
          }
          return String.valueOf(value).getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public Object deserialize(byte[] bytes) {
          return bytes;
        }
      };

  static final RedisSerializer<Long> RESULT = new GenericToStringSerializer<>(Long.class);

  /** 반환값 1 이면 true */
  static boolean run(
      RedisTemplate<String, Object> redisTemplate,
      RedisScript<Long> script,
      List<String> keys,
      Object... args) {
    Long result = redisTemplate.execute(script, ARGS, RESULT, keys, args);
    return result != null && result == 1L;
  }

  /** RedisTemplate 의 값 직렬화기로 직렬화해, 일반 GET(opsForValue().get)으로 읽을 때와 같은 형식을 만든다. */
  @SuppressWarnings("unchecked")
  static byte[] serializeValue(RedisTemplate<String, Object> redisTemplate, Object value) {
    RedisSerializer<Object> serializer =
        (RedisSerializer<Object>) redisTemplate.getValueSerializer();
    return serializer.serialize(value);
  }
}
