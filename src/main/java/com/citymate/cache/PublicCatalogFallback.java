package com.citymate.cache;

import io.lettuce.core.RedisCommandTimeoutException;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.stereotype.Component;

/** Limits extra MySQL reads while the Redis-backed public catalogue is unavailable. */
@Component
public class PublicCatalogFallback {
  private final Semaphore databaseSlots = new Semaphore(4);
  private final MeterRegistry metrics;

  public PublicCatalogFallback(MeterRegistry metrics) {
    this.metrics = metrics;
  }

  public <T> T read(Supplier<T> cached, Supplier<T> database) {
    try {
      return cached.get();
    } catch (RedisConnectionFailureException unavailable) {
      return readDatabase(database);
    } catch (QueryTimeoutException timeout) {
      if (!(timeout.getMostSpecificCause() instanceof RedisCommandTimeoutException)) {
        throw timeout;
      }
      return readDatabase(database);
    }
  }

  private <T> T readDatabase(Supplier<T> database) {
    if (!databaseSlots.tryAcquire()) {
      metrics.counter("citymate.catalog.redis.fallback", "result", "rejected").increment();
      throw new DataAccessResourceFailureException("Public catalogue fallback is busy");
    }
    try {
      T result = database.get();
      metrics.counter("citymate.catalog.redis.fallback", "result", "success").increment();
      return result;
    } finally {
      databaseSlots.release();
    }
  }
}
