package com.citymate.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.citymate.dto.KnowledgePublishRequest;
import com.citymate.service.IKnowledgeService;
import com.citymate.service.ISeckillService;
import com.citymate.utils.RedisConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerMapping;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citymate.reliability.scheduling-enabled=false",
      "hmdp.cdc.enabled=false",
      "hmdp.mq.enabled=false",
      "hmdp.analytics.enabled=false"
    })
class AgentQueryIntegrationTest {
  @Autowired private TestRestTemplate http;

  @Autowired private ApplicationContext context;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private IKnowledgeService knowledge;
  @Autowired private ISeckillService seckill;
  @Autowired private com.citymate.utils.CacheClient cache;
  @MockBean private DeepSeekClient model;
  private final ObjectMapper json = new ObjectMapper();
  private String token;

  @BeforeEach
  void setup() {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    token = UUID.randomUUID().toString();
    redis.opsForHash().put(RedisConstants.LOGIN_USER_KEY + token, "id", "1010");
    redis.expire(RedisConstants.LOGIN_USER_KEY + token, 1, TimeUnit.MINUTES);
    redis.delete(Arrays.asList("limit:agent-query-ip:127.0.0.1", "limit:agent-query-user:1010"));
    when(model.isAvailable()).thenReturn(true);
  }

  @AfterEach
  void clear() {
    redis.delete(RedisConstants.LOGIN_USER_KEY + token);
  }

  private ResponseEntity<String> post(boolean login) {
    return post(login, "{\"query\":\"有哪些商户分类\"}");
  }

  private ResponseEntity<String> post(boolean login, String query) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    if (login) {
      headers.set("authorization", token);
    }
    return http.postForEntity("/agent/query", new HttpEntity<>(query, headers), String.class);
  }

  @Test
  void javaDoesNotMapStaticResourcesButPublicCatalogStillWorks() throws Exception {
    assertFalse(context.getBeansOfType(HandlerMapping.class).containsKey("resourceHandlerMapping"));
    ResponseEntity<String> catalog = http.getForEntity("/shop/catalog", String.class);
    assertEquals(200, catalog.getStatusCodeValue());
    assertTrue(json.readTree(catalog.getBody()).path("success").asBoolean());
  }

  @Test
  void anonymousCannotStartModelLoop() {
    assertEquals(401, post(false).getStatusCodeValue());
    verify(model, never()).toolTurn(anyList(), anyList(), anyInt());
  }

  @Test
  void anonymousCannotReadConfirmationPreview() {
    assertEquals(
        401,
        http.getForEntity("/assistant/claim-preview?shopId=4&voucherId=10", String.class)
            .getStatusCodeValue());
  }

  @Test
  void previewThenRepeatedOrdinarySubmissionCreatesOneUnpaidOrder() throws Exception {
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(991081,1,'assistant confirmation test','demo only',500,1000,0,1)");
    cache.invalidate("cache:voucher-list:1");
    HttpHeaders headers = new HttpHeaders();
    headers.set("authorization", token);
    JsonNode preview =
        json.readTree(
                http.exchange(
                        "/assistant/claim-preview?shopId=1&voucherId=991081",
                        org.springframework.http.HttpMethod.GET,
                        new HttpEntity<>(headers),
                        String.class)
                    .getBody())
            .path("data");
    assertEquals(500, preview.path("payCents").asInt());
    assertTrue(preview.path("availableAtQuery").asBoolean());
    String path = "/voucher-order/ordinary/991081";
    String first =
        json.readTree(http.postForEntity(path, new HttpEntity<>(headers), String.class).getBody())
            .path("data")
            .asText();
    String second =
        json.readTree(http.postForEntity(path, new HttpEntity<>(headers), String.class).getBody())
            .path("data")
            .asText();
    assertEquals(first, second);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order " + "WHERE user_id=1010 AND voucher_id=991081",
            Integer.class));
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, first));
    assertEquals(
        500L,
        jdbc.queryForObject(
            "SELECT pay_value_snapshot FROM tb_voucher_order " + "WHERE id=?", Long.class, first));
  }

  @Test
  void bothPreviewsUseAdmissionStateForAnExactVoucherBeyondTheCatalogueWindow() throws Exception {
    long voucherId = 992120L;
    for (long id = 992100L; id <= voucherId; id++) {
      jdbc.update(
          "INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
              + "VALUES(?,1,'preview fixture','demo',500,1000,?,1)", id, id == voucherId ? 1 : 0);
    }
    jdbc.update(
        "INSERT INTO tb_seckill_activity(voucher_id,total_stock,shop_id_snapshot,"
            + "pay_value_snapshot,actual_value_snapshot,title_snapshot,rules_snapshot) "
            + "VALUES(?,2,1,500,1000,'preview fixture','demo')", voucherId);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
            + "VALUES(?,2,NOW() - INTERVAL 1 MINUTE,NOW() + INTERVAL 1 MINUTE)", voucherId);
    String stock = "seckill:stock:" + voucherId;
    String activity = "seckill:activity:" + voucherId;
    long now = System.currentTimeMillis();
    HttpHeaders headers = new HttpHeaders();
    headers.set("authorization", token);
    String params = "?shopId=1&voucherId=" + voucherId;
    String claimId = null;
    try {
      redis.opsForHash().put(activity, "state", "ACTIVE");
      redis.opsForHash().put(activity, "begin", Long.toString(now - 60000));
      redis.opsForHash().put(activity, "end", Long.toString(now + 60000));
      redis.opsForValue().set(stock, "2");
      assertPreviewAvailability(params, headers, "AVAILABLE", 2);
      JsonNode catalog = json.readTree(http.getForEntity(
          "/voucher/catalog?shopId=1&size=20", String.class).getBody()).path("data");
      assertEquals(voucherId, catalog.get(0).path("id").asLong());
      assertEquals("AVAILABLE", catalog.get(0).path("availability").asText());
      assertEquals(2, catalog.get(0).path("stock").asInt());
      JsonNode ticket = json.readTree(http.postForEntity("/assistant/claim-ticket" + params,
          new HttpEntity<>(headers), String.class).getBody());
      assertTrue(ticket.path("success").asBoolean());
      claimId = ticket.path("data").path("claimId").asText();
      assertFalse(claimId.isEmpty());
      String eligibility = "/assistant/claim-retry" + params + "&claimId=" + claimId;
      assertTrue(retryable(eligibility, headers));
      String submit = "/voucher-order/seckill/" + voucherId + "?claimId=" + claimId;
      long before = redis.opsForStream().size("stream.orders");
      JsonNode accepted = json.readTree(http.postForEntity(
          submit, new HttpEntity<>(headers), String.class).getBody());
      assertEquals(claimId, accepted.path("data").asText());
      assertEquals(409, http.postForEntity(submit, new HttpEntity<>(headers), String.class)
          .getStatusCodeValue());
      assertEquals(1, Integer.parseInt(redis.opsForValue().get(stock)));
      assertEquals(before + 1, redis.opsForStream().size("stream.orders"));
      assertFalse(retryable(eligibility, headers));
      String requestPath = "/voucher-order/requests/" + claimId + "?claim=true";
      assertEquals("PROCESSING", claimStatus(requestPath, headers, claimId));
      String streamId = (String) redis.opsForHash().get("seckill:request:" + claimId, "streamIds");
      assertNotNull(streamId);
      List<MapRecord<String, Object, Object>> records =
          redis.opsForStream().range("stream.orders", Range.closed(streamId, streamId));
      assertNotNull(records);
      assertEquals(1, records.size());
      ReflectionTestUtils.invokeMethod(seckill, "handleOrderStreamMessage", records.get(0));
      ReflectionTestUtils.invokeMethod(seckill, "handleOrderStreamMessage", records.get(0));
      assertEquals("SUCCESS", claimStatus(requestPath, headers, claimId));
      assertEquals(1, jdbc.queryForObject(
          "SELECT COUNT(*) FROM tb_voucher_order WHERE id=? AND user_id=1010 AND voucher_id=?",
          Integer.class, claimId, voucherId));
      assertEquals(1, jdbc.queryForObject(
          "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, claimId));
      assertEquals(1, jdbc.queryForObject(
          "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, voucherId));
      assertPreviewAvailability(params, headers, "AVAILABLE", 1);
      redis.opsForValue().set(stock, "0");
      assertPreviewAvailability(params, headers, "SOLD_OUT", 0);
      redis.opsForHash().put(activity, "state", "PAUSED");
      assertPreviewAvailability(params, headers, "INACTIVE", null);
      redis.delete(activity);
      assertPreviewAvailability(params, headers, "UNKNOWN", null);
    } finally {
      if (claimId != null && !claimId.isEmpty()) {
        String request = "seckill:request:" + claimId;
        Object streamId = redis.opsForHash().get(request, "streamIds");
        if (streamId != null) {
          redis.opsForStream().delete("stream.orders", streamId.toString());
        }
        redis.delete(Arrays.asList(request, "assistant:claim:" + claimId));
      }
      redis.delete(Arrays.asList(stock, activity, "seckill:order:" + voucherId,
          "seckill:requests:" + voucherId));
      jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_voucher WHERE id BETWEEN 992100 AND 992120");
    }
  }

  private String claimStatus(String path, HttpHeaders headers, String claimId) throws Exception {
    JsonNode result = json.readTree(http.exchange(path, org.springframework.http.HttpMethod.GET,
        new HttpEntity<>(headers), String.class).getBody());
    assertTrue(result.path("success").asBoolean());
    assertEquals(claimId, result.path("data").path("order_id").asText());
    return result.path("data").path("state").asText();
  }

  private boolean retryable(String path, HttpHeaders headers) throws Exception {
    JsonNode result = json.readTree(http.exchange(path, org.springframework.http.HttpMethod.GET,
        new HttpEntity<>(headers), String.class).getBody());
    assertTrue(result.path("success").asBoolean());
    return result.path("data").path("retryable").asBoolean();
  }

  private void assertPreviewAvailability(
      String params, HttpHeaders headers, String expected, Integer stock) throws Exception {
    for (String path : Arrays.asList("/voucher/preview", "/assistant/claim-preview")) {
      JsonNode result = json.readTree(http.exchange(path + params,
          org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), String.class)
          .getBody());
      assertTrue(result.path("success").asBoolean(), path);
      JsonNode data = result.path("data");
      assertEquals(expected, data.path("availability").asText(), path);
      assertEquals("AVAILABLE".equals(expected), data.path("availableAtQuery").asBoolean(), path);
      if (stock == null) {
        assertFalse(data.hasNonNull("stock"), path);
      } else {
        assertEquals(stock.intValue(), data.path("stock").asInt(-1), path);
      }
    }
  }

  @Test
  void authenticatedHttpLoopExecutesRealCatalogToolWithoutCreatingOrders() throws Exception {
    int before = jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class);
    JsonNode call =
        json.readTree(
            "{\"finish_reason\":\"tool_calls\",\"message\":{\"tool_calls\":["
                + "{\"id\":\"one\",\"type\":\"function\",\"function\":{"
                + "\"name\":\"listShopTypes\",\"arguments\":\"{}\"}}]}}");
    JsonNode end =
        json.readTree(
            "{\"finish_reason\":\"stop\",\"message\":{\"content\":"
                + json.writeValueAsString(
                    "{\"needsClarification\":false," + "\"answer\":\"商户分类包含美食。\",\"citations\":[]}")
                + "}}");
    when(model.toolTurn(anyList(), anyList(), anyInt())).thenReturn(call, end);
    when(model.completeBounded(anyString(), contains("美食"), anyInt()))
        .thenReturn(
            "{\"supported\":true,\"checks\":[{\"sentenceId\":1,\"witnesses\":["
                + "{\"sourceType\":\"TOOL\",\"sourceId\":1,\"quote\":\"美食\"}]}]}");
    ResponseEntity<String> response = post(true);
    assertEquals(200, response.getStatusCodeValue());
    JsonNode data = json.readTree(response.getBody()).path("data");
    assertEquals("ANSWERED", data.path("status").asText());
    assertEquals("OK", data.path("steps").get(0).path("status").asText());
    assertTrue(
        data.path("observations").get(0).path("result").path("data").path("items").size() > 0);
    assertEquals(
        before, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
  }

  @Test
  void agentReadsRedisAdmissionStockInsteadOfTheDatabaseStock() throws Exception {
    long voucherId = 991082L;
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'aurora offer','demo only',500,1000,1,1)",
        voucherId);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
            + "VALUES(?,9,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(HOUR,1,NOW()))",
        voucherId);
    cache.invalidate("cache:voucher-list:1");
    String activity = "seckill:activity:" + voucherId;
    long now = System.currentTimeMillis();
    redis.opsForHash().put(activity, "state", "ACTIVE");
    redis.opsForHash().put(activity, "begin", Long.toString(now - 60000));
    redis.opsForHash().put(activity, "end", Long.toString(now + 60000));
    redis.opsForValue().set("seckill:stock:" + voucherId, "2");

    scriptedReply("listShopVouchers", "{\"shopId\":\"1\",\"limit\":20}", "这张秒杀券还剩2张。");
    supportWithTool("\"stock\":2");
    JsonNode data = answer("极光秒杀券现在还剩几张？");
    assertEquals("ANSWERED", data.path("status").asText());
    JsonNode items = data.path("observations").get(0).path("result").path("data").path("items");
    JsonNode matching = null;
    for (JsonNode item : items) {
      if (Long.toString(voucherId).equals(item.path("voucherId").asText())) {
        matching = item;
      }
    }
    assertNotNull(matching);
    assertEquals(2, matching.path("stock").asInt());
    assertEquals(LocalDateTime.ofInstant(Instant.ofEpochMilli(now + 60000), ZoneId.systemDefault()),
        LocalDateTime.parse(matching.path("endTime").asText()));
    assertTrue(matching.path("availableAtQuery").asBoolean());
    assertEquals(0, data.path("sources").size());
    assertEquals(9, jdbc.queryForObject(
        "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, voucherId));
    redis.delete(Arrays.asList(activity, "seckill:stock:" + voucherId));
  }

  @Test
  void agentUsesOwnedOrderForPaymentAndOmitsOtherUsersOrder() throws Exception {
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,pay_value_snapshot) "
            + "VALUES(991091,1010,991089,1,500),(991092,1012,991089,2,500)");
    scriptedReply("listMyOrders", "{}", "你的订单目前待付款，尚未支付。");
    supportWithTool("待付款，尚未支付");
    JsonNode data = answer("我的代金券已经付款了吗？");
    assertEquals("ANSWERED", data.path("status").asText());
    assertEquals("listMyOrders", data.path("steps").get(0).path("tool").asText());
    JsonNode items = data.path("observations").get(0).path("result").path("data").path("items");
    assertTrue(items.toString().contains("991091"));
    assertFalse(items.toString().contains("991092"));
    assertEquals(0, data.path("sources").size());
  }

  @Test
  void exactOwnedPaymentStatusSurvivesRejectedModelText() throws Exception {
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,pay_value_snapshot) "
            + "VALUES(991093,1010,991089,1,500)");
    try {
      scriptedReply("listMyOrders", "{}", "你已实付五元。");
      when(model.completeBounded(anyString(), contains("991093"), anyInt()))
          .thenReturn("{\"supported\":false}");
      JsonNode data = answer("我的订单号 991093 付款了吗？");
      assertEquals("ANSWERED", data.path("status").asText());
      assertEquals("ORDER_STATUS", data.path("answerOrigin").asText());
      assertEquals("订单 991093：待付款，尚未支付。", data.path("answer").asText());
      assertTrue(data.path("observations").isEmpty());
      verify(model).completeBounded(anyString(), contains("991093"), anyInt());
    } finally {
      jdbc.update("DELETE FROM tb_voucher_order WHERE id=991093");
    }
  }

  @Test
  void rejectedPaymentAnswerCannotUseAnotherUsersOrderOrMismatchedScope() throws Exception {
    jdbc.update(
        "INSERT INTO tb_voucher_order(id,user_id,voucher_id,status,pay_value_snapshot) "
            + "VALUES(991094,1012,991089,1,500),(991095,1010,991089,1,500)");
    try {
      when(model.completeBounded(anyString(), anyString(), anyInt()))
          .thenReturn("{\"supported\":false}");

      scriptedReply("listMyOrders", "{}", "这笔订单待付款。");
      JsonNode other = answer("订单 991094 付款了吗?");
      assertEquals("INSUFFICIENT_EVIDENCE", other.path("status").asText());
      assertFalse(other.path("answer").asText().contains("991094"));

      scriptedReply("listMyOrders", "{}", "这笔订单待付款。");
      String scoped = json.createObjectNode().put("query", "订单 991095 付款了吗?")
          .put("voucherId", 991090).put("shopId", 1).toString();
      JsonNode mismatch = json.readTree(post(true, scoped).getBody()).path("data");
      assertEquals("INSUFFICIENT_EVIDENCE", mismatch.path("status").asText());
      assertFalse(mismatch.path("answer").asText().contains("991095"));
    } finally {
      jdbc.update("DELETE FROM tb_voucher_order WHERE id IN (991094,991095)");
    }
  }

  @Test
  void spokenPaymentFallbackRequiresMatchingShopAndOneOwnedOrder() throws Exception {
    long owner = 993707L;
    redis.opsForHash().put(RedisConstants.LOGIN_USER_KEY + token, "id", Long.toString(owner));
    long shopId = 991096L;
    long voucherId = 991097L;
    long orderId = 991098L;
    jdbc.update("INSERT INTO tb_shop(id,name,type_id,images,area,address,x,y,sold,comments,score) "
        + "VALUES(?,'Scoped Test Shop',1,'','','',120.1,30.2,0,0,45)", shopId);
    jdbc.update("INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
        + "VALUES(?,?,'Scoped coupon','',500,1000,0,1)", voucherId, shopId);
    jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(?,?,?,1)",
        orderId, owner, voucherId);
    try {
      assertEquals("ORDER_STATUS", askSpokenPayment("Scoped Test Shop", shopId)
          .path("answerOrigin").asText());
      JsonNode mismatch = askSpokenPayment("A Different Shop", shopId);
      assertEquals("SUPPORT_CHECK_UNAVAILABLE", mismatch.path("status").asText());
      jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(?,?,?,2)",
          orderId + 1, owner, voucherId);
      JsonNode ambiguous = askSpokenPayment("Scoped Test Shop", shopId);
      assertEquals("SUPPORT_CHECK_UNAVAILABLE", ambiguous.path("status").asText());
      assertFalse(ambiguous.path("answer").asText().contains(Long.toString(orderId)));
    } finally {
      jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", voucherId);
      jdbc.update("DELETE FROM tb_voucher WHERE id=?", voucherId);
      jdbc.update("DELETE FROM tb_shop WHERE id=?", shopId);
    }
  }

  private JsonNode askSpokenPayment(String shopName, long shopId) throws Exception {
    scriptedReply("listMyOrders", "{}", "你已实付五元。");
    when(model.completeBounded(anyString(), anyString(), anyInt())).thenReturn("{}");
    String body = json.createObjectNode()
        .put("query", shopName + "那张券，我的钱付出去了吗？")
        .put("shopId", shopId)
        .toString();
    ResponseEntity<String> response = post(true, body);
    assertEquals(200, response.getStatusCodeValue());
    return json.readTree(response.getBody()).path("data");
  }

  @Test
  void scopedBookingBlocksUnrequestedCouponsButMixedQuestionsCanQueryThem() throws Exception {
    JsonNode booking = requestCouponToolForQuestion("这家店四人怎么订位？");
    assertEquals("NO_EVIDENCE", booking.path("status").asText());
    assertEquals("SCOPE_MISMATCH", booking.path("steps").get(0).path("status").asText());

    JsonNode bookingAndAvailability = requestCouponToolForQuestion("怎么订位？现在还有空位吗？");
    assertEquals("SCOPE_MISMATCH",
        bookingAndAvailability.path("steps").get(0).path("status").asText());

    JsonNode combined = requestCouponToolForQuestion("这家店四人怎么订位，有优惠券吗？");
    assertEquals("OK", combined.path("steps").get(0).path("status").asText());
    assertEquals("listShopVouchers", combined.path("steps").get(0).path("tool").asText());
  }

  private JsonNode requestCouponToolForQuestion(String question) throws Exception {
    scriptedReply("listShopVouchers", "{\"shopId\":\"1\"}", "可以查看优惠券。");
    String body = json.createObjectNode().put("shopId", 1).put("query", question).toString();
    ResponseEntity<String> response = post(true, body);
    assertEquals(200, response.getStatusCodeValue());
    return json.readTree(response.getBody()).path("data");
  }

  @Test
  void agentDoesNotReturnInventedTableCountWhenReviewRejectsStaticEvidence() throws Exception {
    KnowledgePublishRequest source = new KnowledgePublishRequest();
    source.setSourceKey("agent-tables-" + UUID.randomUUID());
    source.setTitle("霁月订位与桌位说明");
    source.setKind("PLATFORM_FAQ");
    source.setExpectedVersion(0);
    String quote = "霁月订位请电话联系，店内桌位余量会实时变化";
    source.setContent(quote + "。");
    assertTrue(knowledge.publish(source).getSuccess());
    scriptedReply(
        "searchKnowledge", "{\"query\":\"霁月订位桌位\"}", "现在确定还有12张桌子。", 1);
    when(model.completeBounded(anyString(), contains(quote), anyInt()))
        .thenReturn("{\"supported\":false}");
    JsonNode data = answer("霁月现在还剩几张桌位？");
    assertEquals("INSUFFICIENT_EVIDENCE", data.path("status").asText());
    assertEquals("ANSWER_SUPPORT_UNSUPPORTED", data.path("failureReason").asText());
    assertFalse(data.path("answer").asText().contains("12"));
    verify(model).completeBounded(anyString(), contains(quote), anyInt());
  }

  private JsonNode answer(String question) throws Exception {
    String request = json.createObjectNode().put("query", question).toString();
    ResponseEntity<String> response = post(true, request);
    assertEquals(200, response.getStatusCodeValue());
    return json.readTree(response.getBody()).path("data");
  }

  private void scriptedReply(String tool, String arguments, String answer, int... citations) {
    ObjectNode call = json.createObjectNode().put("finish_reason", "tool_calls");
    ObjectNode function = call.putObject("message").putArray("tool_calls").addObject()
        .put("id", "live-read").put("type", "function").putObject("function");
    function.put("name", tool).put("arguments", arguments);
    ObjectNode payload = json.createObjectNode().put("needsClarification", false)
        .put("answer", answer);
    ArrayNode cited = payload.putArray("citations");
    for (int citation : citations) {
      cited.add(citation);
    }
    ObjectNode end = json.createObjectNode().put("finish_reason", "stop");
    end.putObject("message").put("content", payload.toString());
    when(model.toolTurn(anyList(), anyList(), anyInt())).thenReturn(call, end);
  }

  private void supportWithTool(String quote) {
    ObjectNode response = json.createObjectNode().put("supported", true);
    response.putArray("checks").addObject().put("sentenceId", 1).putArray("witnesses").addObject()
        .put("sourceType", "TOOL").put("sourceId", 1).put("quote", quote);
    when(model.completeBounded(anyString(), contains(quote), anyInt()))
        .thenReturn(response.toString());
  }

  @Test
  void ipLimitReturnsActualHttp429InsteadOfSuccessEnvelope() {
    redis.opsForValue().set("limit:agent-query-ip:127.0.0.1", "6", 1, TimeUnit.MINUTES);
    assertEquals(429, post(true).getStatusCodeValue());
    verify(model, never()).toolTurn(anyList(), anyList(), anyInt());
  }

  @Test
  void realKnowledgeToolSearchAndSourceRecheckProduceCitedAnswer() throws Exception {
    String sourceKey = "agent-live-" + UUID.randomUUID();
    KnowledgePublishRequest source = new KnowledgePublishRequest();
    source.setSourceKey(sourceKey);
    source.setTitle("进度规则");
    source.setKind("PLATFORM_FAQ");
    source.setExpectedVersion(0);
    String quote = "极光受理凭证的SUCCESS状态表示订单已落库，不表示付款";
    source.setContent(quote + "。");
    assertTrue(knowledge.publish(source).getSuccess());
    JsonNode call =
        json.readTree(
            "{\"finish_reason\":\"tool_calls\",\"message\":{\"tool_calls\":["
                + "{\"id\":\"rules\",\"type\":\"function\",\"function\":{"
                + "\"name\":\"searchKnowledge\","
                + "\"arguments\":\"{\\\"query\\\":\\\"极光受理凭证\\\"}\"}}]}}");
    JsonNode end =
        json.readTree(
            "{\"finish_reason\":\"stop\",\"message\":{\"content\":"
                + json.writeValueAsString(
                    "{\"needsClarification\":false,\"answer\":\"SUCCESS不表示付款\",\"citations\":[1]}")
                + "}}");
    when(model.toolTurn(anyList(), anyList(), anyInt())).thenReturn(call, end);
    when(model.completeBounded(anyString(), contains(quote), anyInt()))
        .thenReturn(
            "{\"supported\":true,\"checks\":[{\"sentenceId\":1,\"witnesses\":["
                + "{\"sourceType\":\"KNOWLEDGE\",\"sourceId\":1,\"quote\":"
                + json.writeValueAsString(quote)
                + "}]}]}");
    JsonNode data =
        json.readTree(post(true, "{\"query\":\"极光受理凭证SUCCESS表示已付款吗\"}").getBody())
            .path("data");
    assertEquals("ANSWERED", data.path("status").asText());
    assertEquals("OK", data.path("steps").get(0).path("status").asText());
    assertEquals(sourceKey, data.path("sources").get(0).path("sourceKey").asText());
    assertEquals(1, data.path("sources").get(0).path("version").asInt());
    verify(model).completeBounded(anyString(), contains(quote), anyInt());
  }
}
