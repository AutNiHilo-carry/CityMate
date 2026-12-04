package com.citymate.messaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.citymate.dto.UserDTO;
import com.citymate.mapper.BusinessOutboxMapper;
import com.citymate.service.impl.BusinessOutboxServiceImpl;
import com.citymate.service.impl.OutboxRelayServiceImpl;
import com.citymate.service.impl.SeckillServiceImpl;
import com.citymate.service.impl.VoucherOrderServiceImpl;
import com.citymate.utils.RedisConstants;
import com.citymate.utils.UserHolder;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "citymate.reliability.scheduling-enabled=false",
      "hmdp.mq.enabled=true",
      "hmdp.mq.seckill-enabled=true",
      "hmdp.mq.group-prefix=hmdp-integration"
    })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class RocketMqIntegrationTest {
  @Autowired JdbcTemplate jdbc;
  @Autowired TestRestTemplate http;
  @Autowired BusinessOutboxMapper businessOutboxMapper;
  @Autowired TransactionTemplate transactions;
  @Autowired BusinessOutboxServiceImpl outbox;
  @Autowired OutboxRelayServiceImpl relay;
  @Autowired RocketMqTransport transport;
  @Autowired VoucherOrderServiceImpl orders;
  @Autowired SeckillServiceImpl coordinator;
  @Autowired StringRedisTemplate redis;
  @Autowired MeterRegistry metrics;
  private static final long SKU = 916001;
  private static final long USER = 916002;
  private String loginKey;

  @BeforeEach
  void isolate() {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", SKU);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", SKU);
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'rocket-test','rules',100,200,0,1)",
        SKU);
    UserDTO user = new UserDTO();
    user.setId(USER);
    UserHolder.saveUser(user);
  }

  @AfterEach
  void clear() {
    UserHolder.removeUser();
    if (loginKey != null) {
      redis.delete(loginKey);
    }
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long until = System.currentTimeMillis() + 45000;
    while (System.currentTimeMillis() < until) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(100);
    }
    fail("真实 RocketMQ 消费未在 45 秒内完成");
  }

  @Test
  void realBrokerExpiresSeckillAndReturnsRedisStockThroughReleaseEvent() throws Exception {
    long sku = 917111;
    long orderId = 917110;
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + sku,
            "seckill:order:" + sku,
            "seckill:requests:" + sku,
            "seckill:activity:" + sku));
    jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", sku);
    jdbc.update(
        "INSERT INTO tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'paid seckill','one admission',100,200,1,1)",
        sku);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
            + "VALUES(?,1,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()))",
        sku);
    jdbc.update("INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES(?,1)", sku);
    assertTrue(coordinator.publishActivity(sku).getSuccess());
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id) VALUES(?,?,?)",
        orderId,
        sku,
        USER);
    redis.opsForValue().set("seckill:stock:" + sku, "0");
    redis.opsForSet().add("seckill:order:" + sku, String.valueOf(USER));
    redis
        .opsForHash()
        .put("seckill:requests:" + sku, String.valueOf(USER), String.valueOf(orderId));
    redis.delete("seckill:released:" + orderId);
    orders.persistSeckill(
        new com.citymate.entity.VoucherOrder().setId(orderId).setVoucherId(sku).setUserId(USER));
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,4,NOW(3)) WHERE id=?", orderId);
    jdbc.update(
        "UPDATE tb_business_outbox SET deliver_at="
            + "(SELECT expire_at FROM tb_voucher_order WHERE id=?) "
            + "WHERE aggregate_id=? AND kind='ORDER_EXPIRE'",
        orderId,
        orderId);
    relay.relayOutboxBatch();
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, orderId)
                == 4);
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, sku));
    long event =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox WHERE aggregate_id=? AND kind='SECKILL_RELEASE'",
            Long.class,
            orderId);
    relay.relayOutboxBatch();
    await(
        () ->
            "DONE"
                .equals(
                    jdbc.queryForObject(
                        "SELECT state FROM tb_business_outbox WHERE id=?", String.class, event)));
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + sku));
    transport.publish(BusinessEvent.from(businessOutboxMapper.selectEventById(event)));
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + sku));
    assertEquals(String.valueOf(orderId), redis.opsForValue().get("seckill:released:" + orderId));
  }

  @Test
  void realBrokerCompensatesFailedReservationOnce() throws Exception {
    long orderId = 916099;
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE order_id=?", orderId);
    jdbc.update(
        "INSERT INTO tb_seckill_reservation(order_id,voucher_id,user_id,state) "
            + "VALUES(?,?,?,'FAILED')",
        orderId,
        SKU,
        USER);
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + SKU,
            "seckill:order:" + SKU,
            "seckill:requests:" + SKU,
            "seckill:request:" + orderId));
    redis.opsForValue().set("seckill:stock:" + SKU, "0");
    redis.opsForSet().add("seckill:order:" + SKU, String.valueOf(USER));
    redis
        .opsForHash()
        .put("seckill:requests:" + SKU, String.valueOf(USER), String.valueOf(orderId));
    transactions.execute(
        tx -> {
          businessOutboxMapper.insertSeckillCompensation(orderId, USER);
          return null;
        });
    long eventId =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox "
                + "WHERE kind='SECKILL_COMPENSATE' AND aggregate_id=?",
            Long.class,
            orderId);
    BusinessEvent event = BusinessEvent.from(businessOutboxMapper.selectEventById(eventId));
    relay.relayOutboxBatch();
    await(
        () ->
            "DONE"
                .equals(
                    jdbc.queryForObject(
                        "SELECT state FROM tb_business_outbox WHERE id=?", String.class, eventId)));
    for (int i = 0; i < 3; i++) {
      transport.publish(event);
    }
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_message_inbox "
                        + "WHERE event_id=? AND consumer_group='activities'",
                    Integer.class,
                    eventId)
                == 1);
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals("FAILED", coordinator.queryReservationState(orderId));
  }

  @Test
  void realBrokerAcceptsAndDeduplicatesRepeatedDelivery() throws Exception {
    transactions.execute(
        tx -> {
          outbox.appendBusinessEvent("ORDER_CREATED", 916003, USER);
          return null;
        });
    long id = jdbc.queryForObject("SELECT MAX(id) FROM tb_business_outbox", Long.class);
    BusinessEvent event = BusinessEvent.from(businessOutboxMapper.selectEventById(id));
    for (int i = 0; i < 5; i++) {
      transport.publish(event);
    }
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_message_inbox WHERE event_id=? AND "
                        + "consumer_group='orders'",
                    Long.class,
                    id)
                == 1);
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_order_event_history WHERE event_id=?", Long.class, id));
    assertEquals(
        "DONE",
        jdbc.queryForObject("SELECT state FROM tb_business_outbox WHERE id=?", String.class, id));
  }

  @Test
  void realTimerClosesUnpaidOrderAndPreservesPaidOrder() throws Exception {
    long unpaid = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    long deadline =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox WHERE aggregate_id=? AND kind='ORDER_EXPIRE'",
            Long.class,
            unpaid);
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,4,NOW(3)) WHERE id=?", unpaid);
    jdbc.update(
        "UPDATE tb_business_outbox SET deliver_at=(SELECT expire_at FROM "
            + "tb_voucher_order WHERE id=?) WHERE id=?",
        unpaid,
        deadline);
    relay.relayOutboxBatch();
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, unpaid));
    await(
        () ->
            jdbc.queryForObject(
                    "SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, unpaid)
                == 4);
    long paid = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    assertNotEquals(unpaid, paid);
    long paidDeadline =
        jdbc.queryForObject(
            "SELECT id FROM tb_business_outbox WHERE aggregate_id=? AND kind='ORDER_EXPIRE'",
            Long.class,
            paid);
    jdbc.update(
        "UPDATE tb_voucher_order SET expire_at=TIMESTAMPADD(SECOND,4,NOW(3)) WHERE id=?", paid);
    jdbc.update(
        "UPDATE tb_business_outbox SET deliver_at=(SELECT expire_at FROM "
            + "tb_voucher_order WHERE id=?) WHERE id=?",
        paid,
        paidDeadline);
    assertTrue(orders.payMockOrder(paid, 100L).getSuccess());
    relay.relayOutboxBatch();
    await(
        () ->
            "DONE"
                .equals(
                    jdbc.queryForObject(
                        "SELECT state FROM tb_business_outbox WHERE id=?",
                        String.class,
                        paidDeadline)));
    assertEquals(
        2,
        jdbc.queryForObject("SELECT status FROM tb_voucher_order WHERE id=?", Integer.class, paid));
  }

  @Test
  void streamAckOutageKeepsDurableHandoffAndAllowsRocketFulfillment() throws Exception {
    long sku = 916010;
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id=?", sku);
    jdbc.update("DELETE FROM tb_voucher WHERE id=?", sku);
    jdbc.update(
        "INSERT INTO "
            + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
            + "VALUES(?,1,'mq-seckill','rules',100,200,1,1)",
        sku);
    jdbc.update(
        "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
            + "VALUES(?,1,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()))",
        sku);
    jdbc.update("INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES(?,1)", sku);
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + sku,
            "seckill:order:" + sku,
            "seckill:requests:" + sku,
            "seckill:activity:" + sku));
    assertTrue(coordinator.publishActivity(sku).getSuccess());
    String token = UUID.randomUUID().toString();
    loginKey = RedisConstants.LOGIN_USER_KEY + token;
    redis.opsForHash().put(loginKey, "id", Long.toString(USER));
    redis.expire(loginKey, 5, TimeUnit.MINUTES);
    HttpHeaders headers = new HttpHeaders();
    headers.set("authorization", token);
    HttpEntity<Void> auth = new HttpEntity<>(headers);
    String scope = "?shopId=1&voucherId=" + sku;
    JsonNode ticket = data(http.postForEntity("/assistant/claim-ticket" + scope, auth,
        JsonNode.class));
    assertEquals("AVAILABLE", ticket.path("availability").asText());
    long order = Long.parseLong(ticket.path("claimId").asText());
    assertEquals(Long.toString(order), data(http.postForEntity(
        "/voucher-order/seckill/" + sku + "?claimId=" + order, auth, JsonNode.class)).asText());
    String progress = "/voucher-order/requests/" + order + "?claim=true";
    assertEquals("PROCESSING", data(http.exchange(progress, HttpMethod.GET, auth, JsonNode.class))
        .path("state").asText());
    List<MapRecord<String, Object, Object>> records =
        redis
            .opsForStream()
            .read(
                Consumer.from("g1", "mq-test"),
                StreamReadOptions.empty().count(100),
                StreamOffset.create("stream.orders", ReadOffset.lastConsumed()));
    MapRecord<String, Object, Object> record =
        records.stream()
            .filter(r -> String.valueOf(order).equals(String.valueOf(r.getValue().get("id"))))
            .findFirst()
            .orElseThrow(AssertionError::new);
    StringRedisTemplate unavailableAck = spy(redis);
    RedisScript<?> ack =
        (RedisScript<?>) ReflectionTestUtils.getField(SeckillServiceImpl.class, "ACK_STREAM");
    doThrow(new DataAccessResourceFailureException("injected Stream ACK script failure"))
        .when(unavailableAck)
        .execute(
            ack,
            Collections.singletonList(SeckillServiceImpl.STREAM),
            SeckillServiceImpl.GROUP,
            record.getId().getValue());
    Counter ackRetries = metrics.counter("hmdp.seckill.handoffs", "result", "ack_retry");
    double retriesBefore = ackRetries.count();
    int failureCount = (Integer) ReflectionTestUtils.getField(coordinator, "maxDeliveries") + 1;
    long event;
    ReflectionTestUtils.setField(coordinator, "redis", unavailableAck);
    try {
      ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", record);
      event = fulfillmentEventId(order);
      for (int i = 1; i < failureCount; i++) {
        ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", record);
      }
    } finally {
      ReflectionTestUtils.setField(coordinator, "redis", redis);
    }
    assertTrue(isPending(record.getId()));
    assertEquals(failureCount, ackRetries.count() - retriesBefore);
    assertEquals("PROCESSING", coordinator.queryReservationState(order));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT attempts FROM tb_seckill_reservation WHERE order_id=?", Integer.class, order));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_seckill_dead_letter WHERE order_id=?", Long.class, order));
    assertEquals(
        0L,
        jdbc.queryForObject("SELECT COUNT(*) FROM tb_voucher_order WHERE id=?", Long.class, order));
    ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", record);
    assertFalse(isPending(record.getId()));
    assertTrue(
        redis
            .opsForStream()
            .range(
                SeckillServiceImpl.STREAM,
                Range.closed(record.getId().getValue(), record.getId().getValue()))
            .isEmpty());
    assertEquals(event, fulfillmentEventId(order));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_business_outbox WHERE idempotency_key=?",
            Long.class,
            "seckill:" + order));
    relay.relayOutboxBatch();
    await(() -> "SUCCESS".equals(coordinator.queryReservationState(order)));
    await(() -> "DONE".equals(businessOutboxMapper.selectEventById(event).getState()));
    Counter duplicates =
        metrics.counter("hmdp.mq.consumptions", "group", "fulfillment", "result", "duplicate");
    double duplicateBaseline = duplicates.count();
    transport.publish(BusinessEvent.from(businessOutboxMapper.selectEventById(event)));
    await(() -> duplicates.count() > duplicateBaseline);
    JsonNode finalProgress = data(http.exchange(progress, HttpMethod.GET, auth, JsonNode.class));
    assertEquals("SUCCESS", finalProgress.path("state").asText());
    assertEquals(Long.toString(order), finalProgress.path("order_id").asText());
    assertEquals(1, jdbc.queryForObject(
        "SELECT status FROM tb_voucher_order WHERE id=? AND user_id=? AND voucher_id=?",
        Integer.class, order, USER, sku));
    assertEquals(1, jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_voucher_order WHERE user_id=? AND voucher_id=?",
        Integer.class, USER, sku));
    assertEquals(1, jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_message_inbox WHERE event_id=? AND consumer_group='fulfillment'",
        Integer.class, event));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, sku));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + sku));
  }

  private JsonNode data(ResponseEntity<JsonNode> response) {
    assertEquals(200, response.getStatusCodeValue());
    JsonNode body = response.getBody();
    assertNotNull(body);
    assertTrue(body.path("success").asBoolean(), body.toString());
    return body.path("data");
  }

  private boolean isPending(RecordId id) {
    return !redis.opsForStream()
        .pending(
            SeckillServiceImpl.STREAM,
            SeckillServiceImpl.GROUP,
            Range.closed(id.getValue(), id.getValue()),
            1)
        .isEmpty();
  }

  private long fulfillmentEventId(long orderId) {
    return jdbc.queryForObject(
        "SELECT id FROM tb_business_outbox WHERE idempotency_key=?",
        Long.class,
        "seckill:" + orderId);
  }
}
