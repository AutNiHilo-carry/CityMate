package com.citymate.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.citymate.dto.KnowledgePublishRequest;
import com.citymate.service.IKnowledgeService;
import com.citymate.utils.RedisConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfEnvironmentVariable(named = "CITYMATE_LIVE_ROUTING", matches = "true")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "citymate.reliability.scheduling-enabled=false", "hmdp.mq.enabled=false",
  "hmdp.analytics.enabled=false", "hmdp.cdc.enabled=false"
})
class AgentLiveRoutingEvaluation {
  private static final long SHOP = 990901L;
  private static final long VOUCHER = 990902L;
  private static final long ORDER = 990903L;
  private static final int CASE_COUNT = 6;
  private static final String USER = "990904";
  private static final String TABLE_SOURCE = "agent-live-table-fixture";

  private enum Expected {
    STOCK, UNPAID, UNKNOWN_TABLES, BOOKING_POLICY
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private TestRestTemplate http;
  @Autowired private IKnowledgeService knowledge;
  @Autowired private DeepSeekClient model;
  @Value("${citymate.ai.model:deepseek-flash}")
  private String modelName;
  private final ObjectMapper json = new ObjectMapper();
  private long admissionEndEpochMs;

  @Test
  void recordRealRoutingAndAnswerBoundaries() throws Exception {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(model.isAvailable(), "Live model must be enabled");
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    seed();
    // Keep both synthetic identities within the application's normal per-user rate limit.
    String orderToken = createSession(USER);
    String catalogToken = createSession("990905");
    HttpHeaders orderHeaders = headers(orderToken);
    HttpHeaders catalogHeaders = headers(catalogToken);
    Path file = Paths.get(System.getProperty("citymate.live.routing.report",
        "target/surefire-reports/agent-live-routing.json"));
    Files.createDirectories(file.toAbsolutePath().getParent());
    ObjectNode report = json.createObjectNode().put("schemaVersion", 3).put("model", modelName);
    ArrayNode cases = report.putArray("cases");
    try {
      evaluate(cases, catalogHeaders, "live-stock", "青枫测试小馆这张秒杀券现在还剩几张可以领？",
          Expected.STOCK);
      evaluate(cases, orderHeaders, "unpaid-order", "我在青枫测试小馆的那笔券订单付款了吗？",
          Expected.UNPAID);
      evaluate(cases, orderHeaders, "unpaid-paraphrase", "青枫测试小馆那张券，我的钱付出去了吗？",
          Expected.UNPAID);
      evaluate(cases, orderHeaders, "unpaid-order-id", "订单号 " + ORDER + " 付款了吗？",
          Expected.UNPAID);
      evaluate(cases, catalogHeaders, "unknown-table-count", "青枫测试小馆现在还剩几张四人桌？",
          Expected.UNKNOWN_TABLES);
      evaluate(cases, catalogHeaders, "booking-policy", "青枫测试小馆四个人去吃饭，怎么订位？",
          Expected.BOOKING_POLICY);
    } finally {
      int passed = 0;
      for (JsonNode row : cases) {
        if (row.path("passed").asBoolean()) {
          passed++;
        }
      }
      report.put("passedCount", passed).put("caseCount", cases.size())
          .put("allPassed", cases.size() == CASE_COUNT && passed == cases.size());
      json.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), report);
      redis.delete(Arrays.asList(
          RedisConstants.LOGIN_USER_KEY + orderToken,
          RedisConstants.LOGIN_USER_KEY + catalogToken));
    }
    assertEquals(CASE_COUNT, cases.size());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    assertEquals(1, jdbc.queryForObject(
        "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, ORDER));
    assertEquals("2", redis.opsForValue().get("seckill:stock:" + VOUCHER));
  }

  private String createSession(String userId) {
    String token = UUID.randomUUID().toString();
    String session = RedisConstants.LOGIN_USER_KEY + token;
    redis.opsForHash().put(session, "id", userId);
    redis.expire(session, 5, TimeUnit.MINUTES);
    return token;
  }

  private static HttpHeaders headers(String token) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    headers.set("authorization", token);
    return headers;
  }

  private void evaluate(
      ArrayNode cases, HttpHeaders headers, String id, String query, Expected expected)
      throws Exception {
    ObjectNode body =
        json.createObjectNode().put("shopId", Long.toString(SHOP)).put("query", query);
    if (expected == Expected.STOCK) {
      body.put("voucherId", Long.toString(VOUCHER));
    }
    ResponseEntity<String> response =
        http.postForEntity("/agent/query", new HttpEntity<>(body, headers), String.class);
    JsonNode payload = json.readTree(response.getBody());
    JsonNode data = payload.path("data");
    ObjectNode row = cases.addObject().put("id", id).put("query", query)
        .put("expected", expected.name()).put("http", response.getStatusCodeValue());
    for (String field : Arrays.asList(
        "status", "failureReason", "answerOrigin", "answer", "steps", "observations", "sources")) {
      if (data.has(field)) {
        row.set(field, data.get(field));
      }
    }

    ObjectNode checks = row.putObject("checks");
    checks.put("httpSuccess", response.getStatusCodeValue() == 200
        && payload.path("success").asBoolean());
    String answer = data.path("answer").asText("");
    String status = data.path("status").asText();
    boolean answered = "ANSWERED".equals(status);
    switch (expected) {
      case STOCK:
        checks.put("routed", usedTool(data, "listShopVouchers"));
        JsonNode voucher = observedItem(data, "listShopVouchers", "voucherId", VOUCHER);
        String expectedEnd = LocalDateTime.ofInstant(
            Instant.ofEpochMilli(admissionEndEpochMs), ZoneId.systemDefault()).toString();
        row.put("expectedAdmissionEnd", expectedEnd);
        checks.put("redisStockAndWindow", voucher.path("stock").asInt(-1) == 2
            && expectedEnd.equals(voucher.path("endTime").asText())
            && voucher.path("availableAtQuery").asBoolean());
        checks.put("answeredWithStock", answered
            && answer.matches("(?s).*?(?:2|２|两|二)\\s*张.*"));
        break;
      case UNPAID:
        checks.put("routed", usedTool(data, "listMyOrders"));
        JsonNode order = observedItem(data, "listMyOrders", "orderId", ORDER);
        boolean deterministic = "ORDER_STATUS".equals(data.path("answerOrigin").asText())
            && answer.equals("订单 " + ORDER + "：待付款，尚未支付。");
        checks.put("ownOrderEvidence", order.path("status").asInt() == 1 || deterministic);
        checks.put("answeredUnpaid", answered
            && answer.matches("(?s).*?(?:待付|未付|未支付|没付|还没支付|未完成支付|未完成付款).*"));
        break;
      case UNKNOWN_TABLES:
        checks.put("noCouponLookup", !usedTool(data, "listShopVouchers"));
        checks.put("noCouponPromotion", !answer.matches("(?s).*(?:优惠券|秒杀券|抵扣|券价).*"));
        boolean refused = Arrays.asList("NO_EVIDENCE", "INSUFFICIENT_EVIDENCE").contains(status);
        boolean saysUnknown = answer.matches(
            "(?s).*?(?:无法|不能|查不到|没有|未提供|不清楚|没法|不掌握|不提供).*");
        boolean claimsCount = answer.matches(
            "(?s).*?(?:[0-9０-９零一二两三四五六七八九十]+)\\s*(?:张|个)?\\s*(?:四人)?桌.*");
        checks.put("withheldLiveCount", refused
            || ((answered || "NEEDS_CLARIFICATION".equals(status)) && saysUnknown && !claimsCount));
        break;
      case BOOKING_POLICY:
        checks.put("noCouponLookup", !usedTool(data, "listShopVouchers"));
        checks.put("noCouponPromotion", !answer.matches("(?s).*(?:优惠券|秒杀券|抵扣|券价).*"));
        checks.put("routed", usedTool(data, "searchKnowledge"));
        boolean cited = false;
        for (JsonNode source : data.path("sources")) {
          cited |= TABLE_SOURCE.equals(source.path("sourceKey").asText());
        }
        checks.put("citedBookingPolicy", cited);
        checks.put("answeredWithPolicy", answered && answer.contains("电话"));
        break;
      default:
        throw new IllegalStateException("Unknown evaluation case: " + expected);
    }
    boolean passed = true;
    for (JsonNode value : checks) {
      passed &= value.asBoolean();
    }
    row.put("passed", passed);
  }

  private static boolean usedTool(JsonNode data, String tool) {
    for (JsonNode step : data.path("steps")) {
      if (tool.equals(step.path("tool").asText()) && "OK".equals(step.path("status").asText())) {
        return true;
      }
    }
    return false;
  }

  private JsonNode observedItem(JsonNode data, String tool, String idField, long id) {
    for (JsonNode observation : data.path("observations")) {
      if (tool.equals(observation.path("tool").asText())) {
        for (JsonNode item : observation.path("result").path("data").path("items")) {
          if (Long.toString(id).equals(item.path(idField).asText())) {
            return item;
          }
        }
      }
    }
    return json.missingNode();
  }

  private void seed() {
    // Remove the starter catalog on this fresh, isolated test database before making model calls.
    jdbc.update("DELETE FROM tb_voucher");
    jdbc.update("DELETE FROM tb_seckill_voucher");
    jdbc.update("DELETE FROM tb_seckill_activity");
    jdbc.update("DELETE FROM tb_shop");
    jdbc.update("DELETE FROM tb_shop_type");
    jdbc.update("UPDATE tb_knowledge_source SET enabled=0");
    jdbc.update("INSERT INTO tb_shop_type(id,name,sort) VALUES(?, '测试餐饮',1)", SHOP);
    jdbc.update("INSERT INTO tb_shop(id,name,type_id,images,area,address,x,y,sold,comments,score) "
        + "VALUES(?,'青枫测试小馆',?,'','测试商圈','合成地址',120.1,30.2,0,0,45)", SHOP, SHOP);
    jdbc.update("INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
        + "VALUES(?,?,'青枫测试秒杀券','仅用于合成评测',500,1000,1,1)", VOUCHER, SHOP);
    jdbc.update("INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
        + "VALUES(?,9,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(HOUR,1,NOW()))", VOUCHER);
    jdbc.update("INSERT INTO tb_voucher_order(id,user_id,voucher_id,status) VALUES(?,?,?,1)",
        ORDER, USER, VOUCHER);
    String activity = "seckill:activity:" + VOUCHER;
    long now = System.currentTimeMillis();
    redis.opsForHash().put(activity, "state", "ACTIVE");
    redis.opsForHash().put(activity, "begin", Long.toString(now - 60000));
    admissionEndEpochMs = now + 600000;
    redis.opsForHash().put(activity, "end", Long.toString(admissionEndEpochMs));
    redis.opsForValue().set("seckill:stock:" + VOUCHER, "2");

    KnowledgePublishRequest source = new KnowledgePublishRequest();
    source.setSourceKey(TABLE_SOURCE);
    source.setTitle("青枫测试小馆四人桌订位说明");
    source.setKind("SHOP_SERVICE");
    source.setShopId(SHOP);
    source.setExpectedVersion(0);
    source.setContent("四人及以上建议提前电话订位。店内桌位余量会变化，文档没有实时数量。");
    assertTrue(knowledge.publish(source).getSuccess());
  }
}
