package com.citymate.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.citymate.dto.QueryToolResult;
import com.citymate.dto.QueryToolResult.Status;
import com.citymate.dto.Result;
import com.citymate.dto.ShopSearchDTO;
import com.citymate.dto.UserDTO;
import com.citymate.entity.Shop;
import com.citymate.entity.Voucher;
import com.citymate.reliability.VoucherAvailability;
import com.citymate.service.ISeckillService;
import com.citymate.service.IShopService;
import com.citymate.service.IVoucherOrderService;
import com.citymate.service.IVoucherService;
import com.citymate.utils.UserHolder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class QueryToolServiceTest {
  private final IShopService shops = mock(IShopService.class);
  private final IVoucherService vouchers = mock(IVoucherService.class);
  private final IVoucherOrderService orders = mock(IVoucherOrderService.class);
  private final ISeckillService claims = mock(ISeckillService.class);
  private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
  private final VoucherAvailability availability = new VoucherAvailability(redis);
  private final QueryToolServiceImpl tools =
      new QueryToolServiceImpl(shops, vouchers, orders, claims, availability);

  @AfterEach
  void clear() {
    UserHolder.removeUser();
    tools.close();
    availability.close();
  }

  private UserDTO login(long id) {
    UserDTO user = new UserDTO();
    user.setId(id);
    user.setNickName("not-needed-by-tools");
    UserHolder.saveUser(user);
    return user;
  }

  private Map<String, Object> arguments(Object... pairs) {
    Map<String, Object> result = new HashMap<>();
    for (int index = 0; index < pairs.length; index += 2) {
      result.put((String) pairs[index], pairs[index + 1]);
    }
    return result;
  }

  @Test
  void whitelistCannotInvokeWritesOrAcceptAnInjectedUser() {
    login(7);
    assertEquals(4, tools.supportedTools().size());
    assertEquals(Status.INVALID_ARGUMENT, tools.execute("claimVoucher", null).getStatus());
    assertEquals(
        Status.INVALID_ARGUMENT,
        tools.execute("listMyOrders", arguments("userId", 99)).getStatus());
    assertEquals(
        Status.INVALID_ARGUMENT,
        tools.execute("getClaimStatus", arguments("orderId", "1", "userId", 99)).getStatus());
    verifyNoInteractions(shops, vouchers, orders, claims);
  }

  @Test
  void anonymousPersonalQueriesNeverReachBusinessServices() {
    assertEquals(Status.UNAUTHENTICATED, tools.execute("listMyOrders", null).getStatus());
    assertEquals(
        Status.UNAUTHENTICATED,
        tools.execute("getClaimStatus", arguments("orderId", "1")).getStatus());
    verifyNoInteractions(orders, claims);
  }

  @Test
  void invalidSearchIsRejectedBeforeAnyDatabaseWork() {
    List<Map<String, Object>> invalid =
        Arrays.asList(
            arguments("typeId", 1, "size", 21),
            arguments("typeId", 1, "x", 120),
            arguments("typeId", 1, "x", Double.NaN, "y", 30),
            arguments("typeId", 1, "sort", "distance"),
            arguments("typeId", 1, "sort", "name desc"),
            arguments("typeId", 1, "hasVoucher", "false"),
            arguments("typeId", 1, "minScore", 51),
            arguments("typeId", 1, "maxPrice", -1),
            arguments("typeId", 1.5),
            arguments("typeId", "9223372036854775808"));
    for (Map<String, Object> input : invalid) {
      assertEquals(Status.INVALID_ARGUMENT, tools.execute("searchShops", input).getStatus());
    }
    verifyNoInteractions(shops);
  }

  @Test
  @SuppressWarnings("unchecked")
  void searchPreservesUnitsAndExactIdsWithoutInventingLocation() {
    when(shops.searchShops(any()))
        .thenReturn(
            Result.ok(
                Collections.singletonList(
                    new Shop().setId(9007199254740993L).setAvgPrice(50L).setScore(45)),
                1L));
    QueryToolResult result = tools.execute("searchShops", arguments("typeId", "1", "maxPrice", 50));
    assertEquals(Status.OK, result.getStatus());
    Map<String, Object> row = ((List<Map<String, Object>>) result.getData().get("items")).get(0);
    assertEquals("9007199254740993", row.get("shopId"));
    assertEquals(50L, row.get("avgPriceYuan"));
    assertEquals(45, row.get("scoreTenths"));
    ArgumentCaptor<ShopSearchDTO> criteria = ArgumentCaptor.forClass(ShopSearchDTO.class);
    verify(shops).searchShops(criteria.capture());
    assertNull(criteria.getValue().getX());
    assertEquals(10, criteria.getValue().getSize());
  }

  @Test
  @SuppressWarnings("unchecked")
  void workerUsesAuthenticatedOwnerAndWhitelistsOrderOutput() {
    UserDTO caller = login(7);
    when(orders.queryMyOrders(1, false))
        .thenAnswer(
            invocation -> {
              assertEquals(7L, UserHolder.getUser().getId());
              assertNull(UserHolder.getUser().getNickName());
              return Result.ok(
                  Collections.singletonList(
                      arguments("order_id", "9007199254740993", "user_id", 7, "token", "secret")),
                  1L);
            });
    QueryToolResult result = tools.execute("listMyOrders", null);
    assertEquals(Status.OK, result.getStatus());
    assertSame(caller, UserHolder.getUser());
    Map<String, Object> row = ((List<Map<String, Object>>) result.getData().get("items")).get(0);
    assertEquals(Collections.singletonMap("orderId", "9007199254740993"), row);
  }

  @Test
  void workerCannotLeakPreviousIdentityToNextUserOrAnonymousQuery() {
    ThreadPoolExecutor pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(tools, "workers");
    pool.setCorePoolSize(1);
    pool.setMaximumPoolSize(1);
    when(orders.queryMyOrders(anyInt(), anyBoolean()))
        .thenAnswer(
            invocation -> Result.ok(Collections.singletonList(arguments("order_id", 1L)), 1L));
    login(7);
    assertEquals(Status.OK, tools.execute("listMyOrders", null).getStatus());
    login(8);
    when(claims.queryReservationStatus(1, 8))
        .thenAnswer(
            invocation -> {
              assertEquals(8L, UserHolder.getUser().getId());
              return Result.ok(arguments("order_id", "1", "state", "PROCESSING"));
            });
    assertEquals(Status.OK, tools.execute("getClaimStatus", arguments("orderId", 1)).getStatus());
    UserHolder.removeUser();
    when(shops.searchShops(any()))
        .thenAnswer(
            invocation -> {
              assertNull(UserHolder.getUser());
              return Result.ok(Collections.emptyList(), 0L);
            });
    assertEquals(Status.OK, tools.execute("searchShops", arguments("typeId", 1)).getStatus());
  }

  @Test
  void claimStatesAreNotConfusedWithToolSuccessOrPayment() {
    login(7);
    for (String state : Arrays.asList("PROCESSING", "SUCCESS", "FAILED", "REVIEW")) {
      when(claims.queryReservationStatus(9007199254740993L, 7))
          .thenReturn(
              Result.ok(
                  arguments(
                      "order_id",
                      "9007199254740993",
                      "state",
                      state,
                      "reason",
                      "internal stack trace")));
      QueryToolResult result =
          tools.execute("getClaimStatus", arguments("orderId", "9007199254740993"));
      assertEquals(Status.OK, result.getStatus());
      assertEquals(state, result.getData().get("state"));
      assertEquals("NOT_CHECKED", result.getData().get("paymentStatus"));
      assertFalse(result.getData().containsKey("reason"));
    }
  }

  @Test
  void ownershipRejectionAndServiceFailureRevealNoInternalDetails() {
    login(8);
    when(claims.queryReservationStatus(1, 8)).thenReturn(Result.fail("other user 7 secret"));
    QueryToolResult rejected = tools.execute("getClaimStatus", arguments("orderId", 1));
    assertEquals(Status.BUSINESS_REJECTED, rejected.getStatus());
    assertFalse(rejected.getMessage().contains("secret"));
    assertNull(rejected.getData());
    when(shops.searchShops(any())).thenThrow(new IllegalStateException("jdbc password secret"));
    QueryToolResult unavailable = tools.execute("searchShops", arguments("typeId", 1));
    assertEquals(Status.UNAVAILABLE, unavailable.getStatus());
    assertFalse(unavailable.getMessage().contains("secret"));
  }

  @Test
  void vouchersBatchAdmissionSnapshotsAndKeepUnavailableStockUnknown() {
    when(vouchers.listCurrentShopVouchers(2L, 3)).thenAnswer(invocation -> Arrays.asList(
        voucher(1, 1), voucher(2, 1), voucher(3, 0)));
    List<String> keys = Arrays.asList(
        "seckill:stock:1", "seckill:activity:1", "seckill:stock:2", "seckill:activity:2");
    when(redis.execute(any(), eq(keys))).thenReturn(
        Arrays.asList(Arrays.asList(2L, 1000L, 2000L), Collections.emptyList()));
    QueryToolResult result = tools.execute("listShopVouchers", arguments("shopId", 2, "limit", 2));
    assertEquals(Status.OK, result.getStatus());
    assertEquals(true, result.getData().get("truncated"));
    assertEquals(false, result.getData().get("admissionSnapshotUnavailable"));
    List<Map<String, Object>> rows = voucherRows(result);
    assertEquals(200L, rows.get(0).get("payCents"));
    assertEquals(2, rows.get(0).get("stock"));
    assertEquals(true, rows.get(0).get("availableAtQuery"));
    assertFalse(rows.get(1).containsKey("stock"));
    assertFalse(rows.get(1).containsKey("endTime"));
    assertEquals("UNKNOWN", rows.get(1).get("availability"));
    assertFalse(rows.get(1).containsKey("availableAtQuery"));
    verify(redis).execute(any(), eq(keys));
  }

  @Test
  void vouchersPreserveCatalogueWhenRedisThrowsOrStalls() {
    when(vouchers.listCurrentShopVouchers(2L, 11)).thenAnswer(invocation -> Arrays.asList(
        voucher(1, 0), voucher(2, 1)));
    List<String> keys = Arrays.asList("seckill:stock:2", "seckill:activity:2");
    when(redis.execute(any(), eq(keys)))
        .thenThrow(new IllegalStateException("simulated Redis error"))
        .thenAnswer(invocation -> {
          new CountDownLatch(1).await();
          return null;
        });
    for (int attempt = 0; attempt < 2; attempt++) {
      QueryToolResult result = tools.execute("listShopVouchers", arguments("shopId", 2));
      assertEquals(Status.OK, result.getStatus());
      assertEquals(true, result.getData().get("admissionSnapshotUnavailable"));
      List<Map<String, Object>> rows = voucherRows(result);
      assertEquals(200L, rows.get(0).get("payCents"));
      assertEquals(true, rows.get(0).get("availableAtQuery"));
      assertEquals("UNKNOWN", rows.get(1).get("availability"));
      assertFalse(rows.get(1).containsKey("availableAtQuery"));
      assertFalse(rows.get(1).containsKey("stock"));
      assertFalse(rows.get(1).containsKey("endTime"));
    }
  }

  private static Voucher voucher(long id, int type) {
    return new Voucher().setId(id).setShopId(2L).setType(type).setPayValue(200L);
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> voucherRows(QueryToolResult result) {
    return (List<Map<String, Object>>) result.getData().get("items");
  }

  @Test
  void timeoutInterruptsReadWithoutChangingCallerIdentity() throws Exception {
    UserDTO caller = login(7);
    CountDownLatch finished = new CountDownLatch(1);
    AtomicBoolean interrupted = new AtomicBoolean();
    when(orders.queryMyOrders(1, false))
        .thenAnswer(
            invocation -> {
              try {
                new CountDownLatch(1).await();
                return Result.ok(Collections.emptyList(), 0L);
              } catch (InterruptedException stopped) {
                interrupted.set(true);
                throw stopped;
              } finally {
                finished.countDown();
              }
            });
    ReflectionTestUtils.setField(tools, "timeoutMillis", 80L);
    assertEquals(Status.TIMEOUT, tools.execute("listMyOrders", null).getStatus());
    assertTrue(finished.await(2, TimeUnit.SECONDS));
    assertTrue(interrupted.get());
    assertSame(caller, UserHolder.getUser());
  }

  @Test
  void saturatedPoolRejectsNewWorkInsteadOfGrowingWithoutBound() {
    ThreadPoolExecutor pool = (ThreadPoolExecutor) ReflectionTestUtils.getField(tools, "workers");
    CountDownLatch release = new CountDownLatch(1);
    try {
      for (int index = 0; index < 18; index++) {
        pool.execute(
            () -> {
              try {
                release.await();
              } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
              }
            });
      }
      assertEquals(Status.BUSY, tools.execute("searchShops", arguments("typeId", 1)).getStatus());
      verifyNoInteractions(shops);
    } finally {
      release.countDown();
    }
  }
}
