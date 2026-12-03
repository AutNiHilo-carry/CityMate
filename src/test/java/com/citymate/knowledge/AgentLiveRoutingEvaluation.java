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
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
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
  private static final String USER = "990904";

  @Autowired private JdbcTemplate jdbc;
  @Autowired private StringRedisTemplate redis;
  @Autowired private TestRestTemplate http;
  @Autowired private IKnowledgeService knowledge;
  @Autowired private DeepSeekClient model;
  private final ObjectMapper json = new ObjectMapper();
  private long admissionEndEpochMs;

  @Test
  void recordRealRoutingAndAnswerBoundaries() throws Exception {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    assertTrue(model.isAvailable(), "Live model must be enabled");
    assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    seed();
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    String token = UUID.randomUUID().toString();
    String session = RedisConstants.LOGIN_USER_KEY + token;
    redis.opsForHash().put(session, "id", USER);
    redis.expire(session, 5, TimeUnit.MINUTES);
    headers.set("authorization", token);
    Path file = Paths.get(System.getProperty("citymate.live.routing.report",
        "target/surefire-reports/agent-live-routing.json"));
    Files.createDirectories(file.toAbsolutePath().getParent());
    ArrayNode cases = json.createArrayNode();
    try {
      for (String query : Arrays.asList(
          "青枫测试小馆这张秒杀券现在还剩几张可以领？",
          "我在青枫测试小馆的那笔券订单付款了吗？",
          "青枫测试小馆现在还剩几张四人桌？")) {
        ObjectNode body = json.createObjectNode().put("shopId", Long.toString(SHOP))
            .put("query", query);
        if (cases.size() == 0) {
          body.put("voucherId", Long.toString(VOUCHER));
        }
        ResponseEntity<String> result =
            http.postForEntity("/agent/query", new HttpEntity<>(body, headers), String.class);
        JsonNode data = json.readTree(result.getBody()).path("data");
        ObjectNode row = cases.addObject().put("query", query)
            .put("http", result.getStatusCodeValue());
        if (cases.size() == 1) {
          row.put("expectedAdmissionEndEpochMs", admissionEndEpochMs);
        }
        for (String field : Arrays.asList("status", "failureReason", "answer", "steps",
            "observations", "sources")) {
          if (data.has(field)) {
            row.set(field, data.get(field));
          }
        }
        json.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), cases);
      }
    } finally {
      redis.delete(session);
    }
    assertEquals(3, cases.size());
    assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order", Integer.class));
    assertEquals(1, jdbc.queryForObject(
        "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, ORDER));
    assertEquals("2", redis.opsForValue().get("seckill:stock:" + VOUCHER));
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
    source.setSourceKey("agent-live-table-fixture");
    source.setTitle("青枫测试小馆四人桌订位说明");
    source.setKind("SHOP_SERVICE");
    source.setShopId(SHOP);
    source.setExpectedVersion(0);
    source.setContent("四人及以上建议提前电话订位。店内桌位余量会变化，文档没有实时数量。");
    assertTrue(knowledge.publish(source).getSuccess());
  }
}
