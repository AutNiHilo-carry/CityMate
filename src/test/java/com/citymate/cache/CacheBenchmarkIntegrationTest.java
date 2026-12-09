package com.citymate.cache;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citymate.IntegrationEvidence;
import com.citymate.utils.CacheClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citymate.reliability.scheduling-enabled=false",
      "hmdp.cdc.enabled=false",
      "logging.level.com.citymate=info"
    })
class CacheBenchmarkIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired CacheClient cache;
  @Autowired MemcacheStore shared;
  @Autowired TestRestTemplate http;
  @Autowired MeterRegistry metrics;
  private static final int REQUESTS = 10000;
  private static final int CONCURRENCY = 8;
  private static final int WARMUP = 200;
  private static final int ABLATION_REQUESTS = 300;
  private static final int ABLATION_WARMUP = 120;

  private double loads() {
    return cacheCount("mysql", "load");
  }

  private double cacheCount(String layer, String result) {
    Counter c =
        metrics.find("hmdp.cache.requests").tags("layer", layer, "result", result).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  void compareSameHttpEndpointWithCacheDisabledAndEnabled() throws Exception {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    Map<String, Object> report = new LinkedHashMap<>();
    try {
      report.put("generated_at", Instant.now().toString());
      report.put("endpoint", "GET /shop/1");
      report.put("requests_per_phase", REQUESTS);
      report.put("concurrency", CONCURRENCY);
      report.put("warmup_per_phase", WARMUP);
      report.put(
          "environment",
          System.getProperty("os.name")
              + " "
              + System.getProperty("os.arch")
              + ", Java "
              + System.getProperty("java.version"));
      report.put("cpu_available_to_jvm", Runtime.getRuntime().availableProcessors());
      report.put("jvm_max_heap_bytes", Runtime.getRuntime().maxMemory());
      report.put("database", jdbc.queryForObject("SELECT VERSION()", String.class));
      report.put("baseline", phase(false));
      report.put("optimized", phase(true));
      report.put(
          "scope",
          "Isolated Docker MySQL 8 / Redis 7 / Memcached 1.6. One Java instance; "
              + "warm hot-key HTTP test, not a production capacity claim.");
      Files.createDirectories(Paths.get("target/benchmarks"));
      new ObjectMapper()
          .writerWithDefaultPrettyPrinter()
          .writeValue(Paths.get("target/benchmarks/cache-benchmark.json").toFile(), report);
    } finally {
      ReflectionTestUtils.setField(cache, "enabled", true);
      cache.invalidate("cache:shop:1");
    }
  }

  @Test
  @EnabledIfSystemProperty(named = "citymate.cache.ablation", matches = "true")
  void compareMemcacheWithTheSameRedisAndLocalCache() throws Exception {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    boolean initialSetting = Boolean.TRUE.equals(ReflectionTestUtils.getField(shared, "enabled"));
    List<Map<String, Object>> rounds = new ArrayList<>();
    try {
      // Each configuration occupies each position once and follows each other configuration once.
      int[] balancedOrder = {0, 1, 3, 2};
      for (int batch = 0; batch < balancedOrder.length; batch++) {
        for (int position : balancedOrder) {
          int configuration = (batch + position) % balancedOrder.length;
          boolean enabled = configuration >= 2;
          boolean coldLocal = configuration % 2 == 1;
          ReflectionTestUtils.setField(shared, "enabled", enabled);
          rounds.add(sampleMemcache(enabled, coldLocal));
        }
      }
    } finally {
      ReflectionTestUtils.setField(shared, "enabled", initialSetting);
      cache.invalidate("cache:shop:1");
    }
    Map<String, Object> report = new LinkedHashMap<>();
    report.put("generatedAt", Instant.now().toString());
    report.put(
        "scope",
        "One JVM with loopback HTTP; sequential hot-shop latency, not capacity."
            + " Cold local mode advances the Caffeine generation before every measured request.");
    report.put("endpoint", "GET /shop/1");
    report.put("java", System.getProperty("java.version"));
    report.put("cpuAvailableToJvm", Runtime.getRuntime().availableProcessors());
    report.put("warmupPerRound", ABLATION_WARMUP);
    report.put("requestsPerRound", ABLATION_REQUESTS);
    report.put("rounds", rounds);
    new ObjectMapper()
        .writerWithDefaultPrettyPrinter()
        .writeValue(IntegrationEvidence.file("memcached-ablation.json").toFile(), report);
  }

  private Map<String, Object> sampleMemcache(boolean enabled, boolean coldLocal) {
    cache.invalidate("cache:shop:1");
    for (int i = 0; i < ABLATION_WARMUP; i++) {
      if (coldLocal) {
        cache.advanceLocalCacheGeneration();
      }
      request();
    }
    double mysql = loads();
    double local = cacheCount("jvm", "hit");
    double redis = cacheCount("redis", "hit");
    double memcache = cacheCount("memcache", "hit");
    List<Long> timings = new ArrayList<>(ABLATION_REQUESTS);
    for (int i = 0; i < ABLATION_REQUESTS; i++) {
      if (coldLocal) {
        cache.advanceLocalCacheGeneration();
      }
      long start = System.nanoTime();
      request();
      timings.add(System.nanoTime() - start);
    }
    mysql = loads() - mysql;
    local = cacheCount("jvm", "hit") - local;
    redis = cacheCount("redis", "hit") - redis;
    memcache = cacheCount("memcache", "hit") - memcache;
    assertEquals(0, mysql, "Only warm shared data belongs in the measurement");
    if (coldLocal) {
      assertEquals(0, local);
      assertEquals(ABLATION_REQUESTS, enabled ? memcache : redis, "Wrong backing cache path");
      assertEquals(0, enabled ? redis : memcache, "Unexpected shared cache hit");
    } else {
      assertEquals(ABLATION_REQUESTS, local, "The local cache did not stay warm");
      assertEquals(0, redis + memcache, "Warm local cache should avoid shared reads");
    }
    Collections.sort(timings);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("memcachedEnabled", enabled);
    row.put("localCache", coldLocal ? "forced-miss" : "warm");
    row.put("successes", timings.size());
    row.put("p50Ms", percentile(timings, 0.5));
    row.put("p95Ms", percentile(timings, 0.95));
    row.put("p99Ms", percentile(timings, 0.99));
    row.put("mysqlLoads", mysql);
    row.put("caffeineHits", local);
    row.put("redisHits", redis);
    row.put("memcachedHits", memcache);
    return row;
  }

  private Map<String, Object> phase(boolean enabled) throws Exception {
    ReflectionTestUtils.setField(cache, "enabled", enabled);
    cache.invalidate("cache:shop:1");
    double coldBefore = loads();
    request();
    double coldLoads = loads() - coldBefore;
    for (int i = 0; i < WARMUP; i++) {
      request();
    }
    double before = loads();
    ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
    CountDownLatch go = new CountDownLatch(1);
    List<Future<Long>> requests = new ArrayList<>();
    for (int i = 0; i < REQUESTS; i++) {
      requests.add(
          pool.submit(
              () -> {
                go.await();
                long started = System.nanoTime();
                request();
                return System.nanoTime() - started;
              }));
    }
    List<Long> latency = new ArrayList<>();
    long began = System.nanoTime();
    go.countDown();
    try {
      for (Future<Long> f : requests) {
        latency.add(f.get(30, TimeUnit.SECONDS));
      }
    } finally {
      pool.shutdownNow();
    }
    double seconds = (System.nanoTime() - began) / 1e9;
    double queries = loads() - before;
    Collections.sort(latency);
    if (enabled) {
      assertTrue(queries < REQUESTS / 10.0, "Cache did not reduce source reads");
    } else {
      assertEquals(REQUESTS, queries);
    }
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("successes", latency.size());
    out.put("errors", 0);
    out.put("duration_seconds", seconds);
    out.put("qps", REQUESTS / seconds);
    out.put("p50_ms", percentile(latency, 0.50));
    out.put("p95_ms", percentile(latency, 0.95));
    out.put("p99_ms", percentile(latency, 0.99));
    out.put("measured_mysql_detail_loads", queries);
    out.put("cold_request_mysql_detail_loads", coldLoads);
    return out;
  }

  @SuppressWarnings("unchecked")
  private void request() {
    ResponseEntity<Map> response = http.getForEntity("/shop/1", Map.class);
    assertEquals(200, response.getStatusCodeValue());
    assertEquals(true, response.getBody().get("success"));
    assertEquals(
        1, ((Number) ((Map<String, Object>) response.getBody().get("data")).get("id")).intValue());
  }

  private double percentile(List<Long> sorted, double p) {
    return sorted.get((int) Math.ceil(sorted.size() * p) - 1) / 1e6;
  }
}
