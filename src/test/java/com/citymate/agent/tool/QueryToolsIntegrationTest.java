package com.citymate.agent.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citymate.dto.QueryToolResult;
import com.citymate.dto.QueryToolResult.Status;
import com.citymate.dto.UserDTO;
import com.citymate.reliability.VoucherAvailability;
import com.citymate.service.IQueryToolService;
import com.citymate.service.ISeckillService;
import com.citymate.service.IShopService;
import com.citymate.service.IVoucherOrderService;
import com.citymate.service.IVoucherService;
import com.citymate.utils.UserHolder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只允许在现有隔离测试 Compose 的独立数据库中执行。 */
@SpringBootTest(
    properties = {
      "citymate.reliability.scheduling-enabled=false",
      "hmdp.cdc.enabled=false",
      "hmdp.mq.enabled=false",
      "hmdp.analytics.enabled=false",
      "hmdp.agent.query-tools.timeout-ms=10000"
    })
class QueryToolsIntegrationTest {
  @Autowired private IQueryToolService tools;
  @Autowired private IVoucherOrderService orders;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private IShopService shops;
  @Autowired private IVoucherService vouchers;
  @Autowired private ISeckillService claims;

  @BeforeEach
  void isolate() {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
  }

  @AfterEach
  void clear() {
    UserHolder.removeUser();
  }

  private void login(long id) {
    UserDTO user = new UserDTO();
    user.setId(id);
    UserHolder.saveUser(user);
  }

  private Map<String, Object> arguments(Object... pairs) {
    Map<String, Object> result = new HashMap<>();
    for (int index = 0; index < pairs.length; index += 2) {
      result.put((String) pairs[index], pairs[index + 1]);
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  private List<Map<String, Object>> rows(QueryToolResult result) {
    assertEquals(Status.OK, result.getStatus(), result.getMessage());
    return (List<Map<String, Object>>) result.getData().get("items");
  }

  @Test
  void realShopAndVoucherQueryRejectsCachedOldPrices() {
    assertFalse(
        rows(tools.execute("searchShops", arguments("typeId", 1, "keyword", "火锅"))).isEmpty());
    Map<String, Object> first =
        rows(tools.execute("listShopVouchers", arguments("shopId", 1, "limit", 20))).stream()
            .filter(row -> "1".equals(row.get("voucherId")))
            .findFirst()
            .get();
    long original = ((Number) first.get("payCents")).longValue();
    try {
      jdbc.update("UPDATE tb_voucher SET pay_value=? WHERE id=1", original - 1);
      Map<String, Object> second =
          rows(tools.execute("listShopVouchers", arguments("shopId", 1, "limit", 20))).stream()
              .filter(row -> "1".equals(row.get("voucherId")))
              .findFirst()
              .get();
      assertEquals(original - 1, ((Number) second.get("payCents")).longValue());
    } finally {
      jdbc.update("UPDATE tb_voucher SET pay_value=? WHERE id=1", original);
    }
  }

  @Test
  void catalogueSurvivesAnUnreachableAdmissionRedis() {
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,pay_value,actual_value,type,status) "
            + "VALUES(990711,990710,'ordinary fixture',100,200,0,1),"
            + "(990712,990710,'seckill fixture',300,500,1,1)");
    // Closed TCP endpoint in the isolated audit container, using the actual Redis client.
    LettuceConnectionFactory offline = new LettuceConnectionFactory("127.0.0.1", 1);
    offline.afterPropertiesSet();
    VoucherAvailability availability = new VoucherAvailability(new StringRedisTemplate(offline));
    QueryToolServiceImpl isolated =
        new QueryToolServiceImpl(shops, vouchers, orders, claims, availability);
    try {
      QueryToolResult result =
          isolated.execute("listShopVouchers", arguments("shopId", 990710));
      List<Map<String, Object>> items = rows(result);
      assertEquals(true, result.getData().get("admissionSnapshotUnavailable"));
      assertEquals(2, items.size());
      assertEquals(100L, items.get(0).get("payCents"));
      assertEquals(true, items.get(0).get("availableAtQuery"));
      assertEquals("UNKNOWN", items.get(1).get("availability"));
      assertFalse(items.get(1).containsKey("availableAtQuery"));
      assertFalse(items.get(1).containsKey("stock"));
      assertFalse(items.get(1).containsKey("endTime"));
    } finally {
      isolated.close();
      availability.close();
      offline.destroy();
      jdbc.update("DELETE FROM tb_voucher WHERE id IN (990711,990712)");
    }
  }

  @Test
  void realOrderLookupIsBoundToAuthenticatedOwner() {
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(990701,1,'query tools test','rules',0,1000,0,1) "
            + "ON DUPLICATE KEY UPDATE status=1");
    login(1);
    String orderId = orders.orderOrdinaryVoucher(990701L).getData().toString();
    assertTrue(
        rows(tools.execute("listMyOrders", null)).stream()
            .anyMatch(row -> orderId.equals(row.get("orderId"))));
    login(2);
    assertFalse(
        rows(tools.execute("listMyOrders", null)).stream()
            .anyMatch(row -> orderId.equals(row.get("orderId"))));
  }

  @Test
  void realReservationLookupChecksOwnerAndKeepsProcessingState() {
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id,state) "
            + "VALUES(99070001,990702,1,'PROCESSING') "
            + "ON DUPLICATE KEY UPDATE state='PROCESSING'");
    login(1);
    QueryToolResult own = tools.execute("getClaimStatus", arguments("orderId", "99070001"));
    assertEquals(Status.OK, own.getStatus());
    assertEquals("PROCESSING", own.getData().get("state"));
    assertEquals("NOT_CHECKED", own.getData().get("paymentStatus"));
    login(2);
    assertEquals(
        Status.BUSINESS_REJECTED,
        tools.execute("getClaimStatus", arguments("orderId", "99070001")).getStatus());
  }
}
