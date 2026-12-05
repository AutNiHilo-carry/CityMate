package com.citymate.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.lettuce.core.RedisCommandTimeoutException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;

class PublicCatalogFallbackTest {
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  private final PublicCatalogFallback fallback = new PublicCatalogFallback(metrics);

  @Test
  void distinguishesRedisTimeoutFromDatabaseTimeout() {
    assertEquals("mysql", fallback.read(() -> {
      throw new QueryTimeoutException("redis", new RedisCommandTimeoutException("test"));
    }, () -> "mysql"));
    QueryTimeoutException databaseTimeout = new QueryTimeoutException("mysql");
    assertSame(databaseTimeout, assertThrows(QueryTimeoutException.class, () ->
        fallback.read(() -> {
          throw databaseTimeout;
        }, () -> {
          throw new AssertionError("database timeout must not trigger another read");
        })));
  }

  @Test
  void rejectsTheFifthConcurrentFallbackAndReleasesSlots() throws Exception {
    CountDownLatch loaded = new CountDownLatch(4);
    CountDownLatch finish = new CountDownLatch(1);
    ExecutorService workers = Executors.newFixedThreadPool(4);
    List<Future<String>> results = new ArrayList<>();
    try {
      for (int i = 0; i < 4; i++) {
        results.add(workers.submit(() -> fallback.read(this::redisDown, () -> {
          loaded.countDown();
          try {
            assertTrue(finish.await(5, TimeUnit.SECONDS));
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
          }
          return "mysql";
        })));
      }
      assertTrue(loaded.await(5, TimeUnit.SECONDS));
      assertThrows(DataAccessResourceFailureException.class,
          () -> fallback.read(this::redisDown, () -> {
            throw new AssertionError("fallback capacity exceeded");
          }));
    } finally {
      finish.countDown();
      workers.shutdown();
    }
    for (Future<String> result : results) {
      assertEquals("mysql", result.get(5, TimeUnit.SECONDS));
    }
    assertThrows(IllegalStateException.class, () -> fallback.read(this::redisDown, () -> {
      throw new IllegalStateException("database failure");
    }));
    assertEquals("mysql", fallback.read(this::redisDown, () -> "mysql"));
    assertEquals(5,
        metrics.get("citymate.catalog.redis.fallback").tag("result", "success").counter().count());
    assertEquals(1,
        metrics.get("citymate.catalog.redis.fallback").tag("result", "rejected").counter().count());
  }

  private String redisDown() {
    throw new RedisConnectionFailureException("test");
  }
}
