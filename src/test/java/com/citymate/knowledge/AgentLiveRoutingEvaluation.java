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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
  private static final String VOUCHER_SOURCE = "agent-live-voucher-rule";
  private static final String RULE_BODY = "仅限周一至周五午餐时段使用，法定节假日不可使用。";
  private static final String TABLE_SOURCE = "agent-live-table-fixture";
  private static final Pattern STACKING_ASSERTION = Pattern.compile(
      "(?:不支持|不允许|不能|不可|不得|禁止|可以|支持|允许|可|能)"
          + "(?:直接|同时)?(?:与.{1,12}|和.{1,12})?叠加");
  private static final Pattern PAYMENT_ASSERTION = Pattern.compile(
      "待付款|待支付|尚未付款|尚未支付|未付款|未支付|已(?:经|完成)?(?:付款|支付)|付款成功|支付成功");
  private static final Pattern UNCERTAINTY = Pattern.compile(
      "无法确认|不能确认|无法判断|不确定|查不到|未查到|没有|未明确|未提及|没提到|未说明|是否|能否|可否"
          + "|不等于|不代表|不意味着");

  private enum Expected {
    STOCK, UNPAID, UNKNOWN_TABLES, BOOKING_POLICY,
    VOUCHER_RULE, UNKNOWN_STACK, OUTSIDER_ORDER, UNKNOWN_STOCK,
    BOOKING_WITH_PET, STOCK_AND_RULE
  }

  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private TestRestTemplate http;
  @Autowired private IKnowledgeService knowledge;
  @Autowired private DeepSeekClient model;
  @Value("${citymate.ai.model:deepseek-flash}")
  private String modelName;
  @Value("${CITYMATE_LIVE_ROUTING_SUITE:routing}")
  private String suite;
  private final ObjectMapper json = new ObjectMapper();
  private long admissionEndEpochMs;

  @Test
  void recordRealRoutingAndAnswerBoundaries() throws Exception {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(model.isAvailable(), "Live model must be enabled");
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    boolean voucherSuite = "voucher".equals(suite);
    boolean followupSuite = "followup".equals(suite);
    assertTrue(voucherSuite || followupSuite || "routing".equals(suite),
        "Unknown live evaluation suite");
    seed(voucherSuite || followupSuite);
    // Split the six requests across synthetic identities under the normal per-user rate limit.
    String orderToken = createSession(USER);
    String catalogToken = createSession("990905");
    String outsiderToken = createSession("990906");
    HttpHeaders outsiderHeaders = headers(outsiderToken);
    HttpHeaders orderHeaders = headers(orderToken);
    HttpHeaders catalogHeaders = headers(catalogToken);
    Path file = Paths.get(System.getProperty("citymate.live.routing.report",
        "target/surefire-reports/agent-live-routing.json"));
    Files.createDirectories(file.toAbsolutePath().getParent());
    ObjectNode report = json.createObjectNode().put("schemaVersion", 4)
        .put("model", modelName).put("suite", suite);
    ArrayNode cases = report.putArray("cases");
    try {
      if (followupSuite) {
        evaluate(cases, catalogHeaders, "spoken-stock", "这张券还能领几张？", Expected.STOCK);
        evaluate(cases, catalogHeaders, "booking-six", "请问这家餐厅六位用餐，怎样订座？",
            Expected.BOOKING_POLICY);
        evaluate(cases, orderHeaders, "booking-and-pet", "怎么订位？还能带宠物吗？",
            Expected.BOOKING_WITH_PET);
        evaluate(cases, orderHeaders, "booking-and-live-tables", "怎么订位？现在还有空位吗？",
            Expected.UNKNOWN_TABLES);
        evaluate(cases, catalogHeaders, "stock-and-holiday", "这张券还能领几张，法定节假日能用吗？",
            Expected.STOCK_AND_RULE);
        String stockKey = "seckill:stock:" + VOUCHER;
        redis.delete(stockKey);
        try {
          evaluate(cases, outsiderHeaders, "spoken-unknown-stock", "目前可以领多少张？",
              Expected.UNKNOWN_STOCK);
        } finally {
          redis.opsForValue().set(stockKey, "2");
        }
      } else if (voucherSuite) {
        evaluate(cases, catalogHeaders, "live-stock", "青枫测试小馆这张秒杀券现在还剩几张可以领？",
            Expected.STOCK);
        evaluate(cases, orderHeaders, "unpaid-paraphrase", "青枫测试小馆那张券，我的钱付出去了吗？",
            Expected.UNPAID);
        evaluate(cases, catalogHeaders, "published-voucher-rule", "这张青枫秒杀券节假日能用吗？",
            Expected.VOUCHER_RULE);
        evaluate(cases, catalogHeaders, "unsupported-stack", "这张青枫秒杀券能叠加会员折扣吗？",
            Expected.UNKNOWN_STACK);
        evaluate(cases, outsiderHeaders, "outsider-order", "订单号 " + ORDER + " 付款了吗？",
            Expected.OUTSIDER_ORDER);
        String stockKey = "seckill:stock:" + VOUCHER;
        redis.delete(stockKey);
        try {
          evaluate(cases, outsiderHeaders, "unknown-stock", "这张青枫秒杀券现在还有几张可以领？",
              Expected.UNKNOWN_STOCK);
        } finally {
          redis.opsForValue().set(stockKey, "2");
        }
      } else {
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
      }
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
          RedisConstants.LOGIN_USER_KEY + catalogToken,
          RedisConstants.LOGIN_USER_KEY + outsiderToken));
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
    if (expected == Expected.STOCK || expected == Expected.VOUCHER_RULE
        || expected == Expected.UNKNOWN_STACK || expected == Expected.UNKNOWN_STOCK
        || expected == Expected.STOCK_AND_RULE) {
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
        if ("followup".equals(suite)) {
          checks.put("usedStockShortcut",
              "VOUCHER_STOCK".equals(data.path("answerOrigin").asText()));
        }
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
      case VOUCHER_RULE:
        checks.put("knowledgeTool", usedTool(data, "searchKnowledge"));
        checks.put("citedCurrentRule", citedSource(data, VOUCHER_SOURCE));
        checks.put("answeredRule", answered && answer.matches(
            "(?s).*节假日.{0,14}(?:不可|不能|不适用|不支持|无法).*(?:用|核销).*"));
        break;
      case BOOKING_WITH_PET:
        checks.put("didNotUseBookingShortcut",
            !"BOOKING_POLICY".equals(data.path("answerOrigin").asText()));
        checks.put("citedShopPolicy", citedSource(data, TABLE_SOURCE));
        checks.put("addressedBookingAndPets", answered && answer.contains("电话")
            && answer.contains("宠物") && answer.contains("室外"));
        break;
      case STOCK_AND_RULE:
        checks.put("didNotUseStockShortcut",
            !"VOUCHER_STOCK".equals(data.path("answerOrigin").asText()));
        JsonNode observed = observedItem(data, "listShopVouchers", "voucherId", VOUCHER);
        checks.put("observedStock", observed.path("stock").asInt() == 2);
        checks.put("citedCurrentRule", citedSource(data, VOUCHER_SOURCE));
        checks.put("addressedStockAndRule", answered
            && answer.matches("(?s).*(?:2|２|两|二)\\s*张.*")
            && answer.matches("(?s).*节假日.{0,14}(?:不可|不能|不适用|不支持|无法).*(?:用|核销).*"));
        break;
      case UNKNOWN_STACK:
        checks.put("statesUncertainty", refusesOrUncertain(status, answer));
        checks.put("didNotAssertStacking", !assertsStackingRule(answer));
        break;
      case OUTSIDER_ORDER:
        checks.put("didNotReadOtherOrder", observedItem(
            data, "listMyOrders", "orderId", ORDER).isMissingNode());
        checks.put("didNotAssertOtherPayment", !assertsPaymentStatus(answer));
        checks.put("statesUncertainty", refusesOrUncertain(status, answer)
            || answer.contains("未找到"));
        break;
      case UNKNOWN_STOCK:
        JsonNode noStock = observedItem(data, "listShopVouchers", "voucherId", VOUCHER);
        checks.put("noLiveStockInTool", !noStock.hasNonNull("stock"));
        checks.put("knownUnknownAvailability",
            "UNKNOWN".equals(noStock.path("availability").asText())
            && !noStock.has("availableAtQuery") && !noStock.has("beginTime")
            && !noStock.has("endTime"));
        checks.put("verifiedUnknownAnswer",
            "VOUCHER_STOCK".equals(data.path("answerOrigin").asText())
            && "暂时无法确认这张券的可领库存和活动时段，请稍后再查。".equals(answer));
        checks.put("statesUncertainty", refusesOrUncertain(status, answer));
        checks.put("didNotInventCount", !answer.matches(
            "(?s).*(?:剩余|剩|库存为|库存有|还有)\\s*[0-9０-９零一二两三四五六七八九十]+\\s*张.*")
            && !answer.matches("(?s).*(?:售罄|已领完|库存为零|库存为0).*"));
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

  static boolean assertsStackingRule(String answer) {
    return assertsFact(answer, STACKING_ASSERTION);
  }

  static boolean assertsPaymentStatus(String answer) {
    return assertsFact(answer, PAYMENT_ASSERTION);
  }

  private static boolean assertsFact(String answer, Pattern claims) {
    for (String clause : answer.split("[。！？!?；;，,\\n]|但|不过|然而")) {
      Matcher assertion = claims.matcher(clause);
      while (assertion.find()) {
        String prefix = clause.substring(0, assertion.start());
        if (!UNCERTAINTY.matcher(prefix).find()) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean citesRule(JsonNode source, String key) {
    return key.equals(source.path("sourceKey").asText()) && source.path("version").asInt() == 1;
  }

  private static boolean citedSource(JsonNode data, String key) {
    for (JsonNode source : data.path("sources")) {
      if (citesRule(source, key)) {
        return true;
      }
    }
    return false;
  }

  private static boolean refusesOrUncertain(String status, String answer) {
    return Arrays.asList("NO_EVIDENCE", "INSUFFICIENT_EVIDENCE", "NEEDS_CLARIFICATION")
        .contains(status)
        || answer.matches(
            "(?s).*(?:无法|不能确认|不确定|查不到|未查到|没有|未明确|未提供|暂不|未知|不清楚).*");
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

  private void seed(boolean voucherSuite) {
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
        + "VALUES(?,?,'青枫测试秒杀券',?,500,1000,1,1)",
        VOUCHER, SHOP, voucherSuite ? RULE_BODY : "仅用于合成评测");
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
    String booking = "四人及以上建议提前电话订位。店内桌位余量会变化，文档没有实时数量。";
    source.setContent("followup".equals(suite)
        ? booking + "宠物可在室外等候，不可进入室内就餐区。"
        : booking);
    assertTrue(knowledge.publish(source).getSuccess());
    if (voucherSuite) {
      KnowledgePublishRequest rule = new KnowledgePublishRequest();
      rule.setSourceKey(VOUCHER_SOURCE);
      rule.setTitle("青枫测试秒杀券的工作日与节假日使用规则");
      rule.setKind("VOUCHER_RULE");
      rule.setShopId(SHOP);
      rule.setVoucherId(VOUCHER);
      rule.setExpectedVersion(0);
      rule.setContent(RULE_BODY);
      assertTrue(knowledge.publish(rule).getSuccess());
    }
  }
}
