package com.citymate.reliability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(
    properties = {
      "citymate.reliability.scheduling-enabled=false",
      "hmdp.mq.enabled=false",
      "hmdp.cdc.enabled=false",
      "hmdp.analytics.enabled=false",
      "citymate.ai.enabled=false"
    })
@EnabledIfSystemProperty(named = "citymate.script-loading-test", matches = "true")
class RedisScriptLoadingIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired StringRedisTemplate redis;

  @Test
  void flushFallsBackToEvalAndPreservesRateLimitState() {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    String key = "phase6:script-loading:rate";
    DefaultRedisScript<Long> script = RedisScripts.number("rate-limit.lua");
    redis.delete(key);
    try {
      redis.execute(
          (RedisCallback<Object>)
              connection -> {
                connection.scriptFlush();
                return null;
              });
      assertFalse(cached(script));
      assertEquals(
          Long.valueOf(1), redis.execute(script, Collections.singletonList(key), "1", "60000"));
      assertTrue(cached(script));
      redis.execute(
          (RedisCallback<Object>)
              connection -> {
                connection.scriptFlush();
                return null;
              });
      assertFalse(cached(script));
      // SCRIPT FLUSH clears executable cache, not the counter: retry must still be denied.
      assertEquals(
          Long.valueOf(0), redis.execute(script, Collections.singletonList(key), "1", "60000"));
      assertTrue(cached(script));
      assertEquals("2", redis.opsForValue().get(key));
      assertTrue(redis.getExpire(key) > 0);
    } finally {
      redis.delete(key);
    }
  }

  @Test
  void atomicAcknowledgementDeletesOnlyProcessedRecordsInSingleGroup() {
    String key = "test:stream-retention:" + UUID.randomUUID();
    DefaultRedisScript<Long> ack = RedisScripts.number("seckill-ack-stream.lua");
    try {
      RecordId processed = redis.opsForStream().add(key, Collections.singletonMap("id", "1"));
      RecordId unread = redis.opsForStream().add(key, Collections.singletonMap("id", "2"));
      redis.opsForStream().createGroup(key, ReadOffset.from("0-0"), "g1");
      readStream(key, 1);
      assertEquals(Long.valueOf(0), ack(ack, key, unread));
      assertEquals(Long.valueOf(1), ack(ack, key, processed));
      assertEquals(Long.valueOf(0), ack(ack, key, processed));
      assertEquals(Long.valueOf(1), redis.opsForStream().size(key));

      redis.opsForStream().createGroup(key, ReadOffset.from("0-0"), "another");
      readStream(key, 1);
      assertEquals(Long.valueOf(1), ack(ack, key, unread));
      assertEquals(Long.valueOf(1), redis.opsForStream().size(key));
      assertEquals(
          Long.valueOf(0),
          redis.execute(
              RedisScripts.number("seckill-clean-stream.lua"),
              Collections.singletonList(key),
              "g1"));
      assertEquals(Long.valueOf(1), redis.opsForStream().size(key));
    } finally {
      redis.delete(key);
    }
  }

  @Test
  void groupWorkTracksUnreadPendingAndRetainedHistory() {
    String key = "test:stream-work:" + UUID.randomUUID();
    DefaultRedisScript<Long> work = RedisScripts.number("seckill-group-work.lua");
    DefaultRedisScript<Long> ack = RedisScripts.number("seckill-ack-stream.lua");
    try {
      assertEquals(Long.valueOf(-1), redis.execute(work, Collections.singletonList(key), "g1"));
      RecordId retained = redis.opsForStream().add(key, Collections.singletonMap("id", "1"));
      RecordId newest = redis.opsForStream().add(key, Collections.singletonMap("id", "2"));
      assertEquals(Long.valueOf(-1), redis.execute(work, Collections.singletonList(key), "g1"));
      redis.opsForStream().createGroup(key, ReadOffset.from("0-0"), "g1");
      readStream(key, 1);
      assertEquals(Long.valueOf(1), redis.opsForStream().acknowledge(key, "g1", retained));
      assertEquals(Long.valueOf(1), redis.execute(work, Collections.singletonList(key), "g1"));
      readStream(key, 1);
      assertEquals(Long.valueOf(1), redis.execute(work, Collections.singletonList(key), "g1"));
      assertEquals(Long.valueOf(1), ack(ack, key, newest));
      assertEquals(Long.valueOf(1), redis.opsForStream().size(key));
      assertEquals(Long.valueOf(0), redis.execute(work, Collections.singletonList(key), "g1"));
    } finally {
      redis.delete(key);
    }
  }

  @Test
  void legacyCleanupPreservesPendingAndUnreadRecords() {
    String key = "test:stream-retention:" + UUID.randomUUID();
    DefaultRedisScript<Long> clean = RedisScripts.number("seckill-clean-stream.lua");
    try {
      RecordId acknowledged =
          redis.opsForStream().add(key, Collections.singletonMap("id", "1"));
      RecordId pending = redis.opsForStream().add(key, Collections.singletonMap("id", "2"));
      redis.opsForStream().add(key, Collections.singletonMap("id", "3"));
      redis.opsForStream().createGroup(key, ReadOffset.from("0-0"), "g1");
      readStream(key, 2);
      assertEquals(Long.valueOf(1), redis.opsForStream().acknowledge(key, "g1", acknowledged));
      assertEquals(Long.valueOf(1), redis.execute(clean, Collections.singletonList(key), "g1"));
      assertEquals(Long.valueOf(2), redis.opsForStream().size(key));
      assertEquals(Long.valueOf(0), redis.execute(clean, Collections.singletonList(key), "g1"));
      assertEquals(Long.valueOf(1), redis.opsForStream().acknowledge(key, "g1", pending));
      assertEquals(Long.valueOf(1), redis.execute(clean, Collections.singletonList(key), "g1"));
      assertEquals(Long.valueOf(1), redis.opsForStream().size(key));
    } finally {
      redis.delete(key);
    }
  }

  private Long ack(DefaultRedisScript<Long> script, String key, RecordId id) {
    return redis.execute(script, Collections.singletonList(key), "g1", id.getValue());
  }

  private void readStream(String key, long count) {
    redis
        .opsForStream()
        .read(
            Consumer.from("g1", "worker"),
            StreamReadOptions.empty().count(count),
            StreamOffset.create(key, ReadOffset.lastConsumed()));
  }

  private boolean cached(DefaultRedisScript<Long> script) {
    return Boolean.TRUE.equals(
        redis.execute(
            (RedisCallback<Boolean>)
                connection -> connection.scriptExists(script.getSha1()).get(0)));
  }
}
