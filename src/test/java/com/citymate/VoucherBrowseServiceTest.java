package com.citymate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citymate.dto.Result;
import com.citymate.dto.VoucherOffer;
import com.citymate.mapper.VoucherBrowseMapper;
import com.citymate.reliability.VoucherAvailability;
import com.citymate.service.impl.VoucherBrowseService;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class VoucherBrowseServiceTest {
  private final VoucherBrowseMapper mapper = mock(VoucherBrowseMapper.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final VoucherAvailability availability = new VoucherAvailability(redis);
  private final VoucherBrowseService service = new VoucherBrowseService(mapper, availability);

  @AfterEach
  void close() {
    availability.close();
  }

  @Test
  void rejectsUnboundedOrInvalidQueriesBeforeDatabase() {
    assertFalse(service.search("", 0L, null, 1, 12).getSuccess());
    assertFalse(service.search("", null, -1L, 1, 12).getSuccess());
    assertFalse(service.search("", null, null, Integer.MAX_VALUE, 12).getSuccess());
    assertFalse(service.search("", null, null, 1, 21).getSuccess());
    assertFalse(service.shops(-1L).getSuccess());
    verifyNoInteractions(mapper);
  }

  @Test
  void preservesCombinedFiltersAndEscapesLiteralWildcards() {
    when(mapper.count(any(), any(), any())).thenReturn(19L);
    when(mapper.search(any(), any(), any(), anyInt(), anyInt()))
        .thenReturn(Collections.emptyList());
    Result result = service.search("  50%_!  ", 2L, 5L, 2, 12);
    assertEquals(19L, result.getTotal());
    verify(mapper).search(eq("50!%!_!!"), eq(2L), eq(5L), eq(12), eq(12));
  }

  @Test
  void stockAndTimeWindowDetermineAvailabilityWithoutRemovingBrowseRows() {
    VoucherOffer ordinary = new VoucherOffer();
    ordinary.setType(0);
    VoucherOffer expired = new VoucherOffer();
    expired.setId(1L).setType(1).setStock(10);
    VoucherOffer empty = new VoucherOffer();
    empty.setId(2L).setType(1).setStock(10);
    when(redis.execute(any(), eq(Arrays.asList(
        "seckill:stock:1", "seckill:activity:1", "seckill:stock:2", "seckill:activity:2"))))
        .thenReturn(Arrays.asList(Collections.singletonList(-1L), Arrays.asList(0L, 1000L, 2000L)));
    when(mapper.count(any(), any(), any())).thenReturn(3L);
    when(mapper.search(any(), any(), any(), anyInt(), anyInt()))
        .thenReturn(Arrays.asList(ordinary, expired, empty));
    assertTrue(service.search(null, null, null, 1, 12).getSuccess());
    assertTrue(ordinary.getOrderable());
    assertFalse(expired.getOrderable());
    assertFalse(empty.getOrderable());
    assertEquals("INACTIVE", expired.getAvailability());
    assertEquals("SOLD_OUT", empty.getAvailability());
  }

  @Test
  void previewQueriesTheExactVoucherWithoutDependingOnTheFirstTwentyRows() {
    VoucherOffer row = new VoucherOffer();
    row.setId(9007199254740993L).setShopId(5L).setType(0).setStatus(1)
        .setPayValue(500L).setActualValue(1000L).setTitle("voucher").setRules("rules");
    when(mapper.find(5L, 9007199254740993L)).thenReturn(row);
    Map<?, ?> data = (Map<?, ?>) service.preview(5L, 9007199254740993L).getData();
    assertEquals("9007199254740993", data.get("voucherId"));
    assertEquals("5", data.get("shopId"));
    assertEquals(500L, data.get("payCents"));
    assertEquals(true, data.get("availableAtQuery"));
    verify(mapper).find(5L, 9007199254740993L);
  }

  @Test
  void missingOrMismatchedVoucherCannotProduceAPreview() {
    assertFalse(service.preview(5L, 99L).getSuccess());
    assertFalse(service.preview(null, 99L).getSuccess());
    assertFalse(service.preview(5L, 0L).getSuccess());
  }
}
