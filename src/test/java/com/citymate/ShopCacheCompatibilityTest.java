package com.citymate;

import static com.citymate.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.citymate.utils.RedisConstants.CACHE_SHOP_TTL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.citymate.cache.PublicCatalogFallback;
import com.citymate.dto.Result;
import com.citymate.entity.Shop;
import com.citymate.service.impl.ShopServiceImpl;
import com.citymate.utils.CacheClient;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.Serializable;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ShopCacheCompatibilityTest {
  static class Service extends ShopServiceImpl {
    int reads;
    Shop database;

    Service() {
      ReflectionTestUtils.setField(
          this, "catalogFallback", new PublicCatalogFallback(new SimpleMeterRegistry()));
    }

    @Override
    public Shop getById(Serializable id) {
      reads++;
      return database;
    }
  }

  @Test
  void repairsLogicalWrapperDecodedAsEmptyShop() {
    Service service = new Service();
    Shop actual = new Shop();
    actual.setId(1L);
    actual.setName("test");
    service.database = actual;
    CacheClient cache = mock(CacheClient.class);
    ReflectionTestUtils.setField(service, "cacheClient", cache);
    when(cache.queryWithPassThrough(
            eq(CACHE_SHOP_KEY),
            eq(1L),
            eq(Shop.class),
            any(),
            eq(CACHE_SHOP_TTL),
            eq(TimeUnit.MINUTES)))
        .thenReturn(new Shop());
    when(cache.queryWithMutex(
            eq(CACHE_SHOP_KEY),
            eq(1L),
            eq(Shop.class),
            any(),
            eq(CACHE_SHOP_TTL),
            eq(TimeUnit.MINUTES)))
        .thenAnswer(
            call -> {
              Function<Long, Shop> load = call.getArgument(3);
              return load.apply(1L);
            });
    Result result = service.queryById(1L);
    assertTrue(result.getSuccess());
    assertEquals(actual, result.getData());
    assertEquals(1, service.reads);
    verify(cache).invalidate(CACHE_SHOP_KEY + 1);
    verify(cache)
        .queryWithMutex(
            eq(CACHE_SHOP_KEY),
            eq(1L),
            eq(Shop.class),
            any(),
            eq(CACHE_SHOP_TTL),
            eq(TimeUnit.MINUTES));
  }

  @Test
  void validCachedShopDoesNotQueryDatabase() {
    Service service = new Service();
    Shop cached = new Shop();
    cached.setId(1L);
    CacheClient cache = mock(CacheClient.class);
    ReflectionTestUtils.setField(service, "cacheClient", cache);
    when(cache.queryWithPassThrough(
            eq(CACHE_SHOP_KEY),
            eq(1L),
            eq(Shop.class),
            any(),
            eq(CACHE_SHOP_TTL),
            eq(TimeUnit.MINUTES)))
        .thenReturn(cached);
    assertEquals(cached, service.queryById(1L).getData());
    assertEquals(0, service.reads);
  }
}
