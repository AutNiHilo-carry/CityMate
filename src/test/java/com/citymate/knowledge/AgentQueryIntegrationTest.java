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
import com.citymate.utils.RedisConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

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
  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private IKnowledgeService knowledge;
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
