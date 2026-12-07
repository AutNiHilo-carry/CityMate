package com.citymate.reliability;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.hutool.json.JSONUtil;
import com.citymate.IntegrationEvidence;
import com.citymate.controller.UploadController;
import com.citymate.dto.Result;
import com.citymate.dto.ShopSearchDTO;
import com.citymate.dto.UserDTO;
import com.citymate.entity.Blog;
import com.citymate.entity.Shop;
import com.citymate.entity.VoucherOrder;
import com.citymate.enums.VoucherType;
import com.citymate.service.IBlogService;
import com.citymate.service.IFollowService;
import com.citymate.service.IShopService;
import com.citymate.service.IVoucherBrowseService;
import com.citymate.service.IVoucherOrderService;
import com.citymate.service.impl.BusinessOutboxServiceImpl;
import com.citymate.service.impl.MediaServiceImpl;
import com.citymate.service.impl.SeckillServiceImpl;
import com.citymate.service.impl.VoucherOrderServiceImpl;
import com.citymate.utils.CacheClient;
import com.citymate.utils.RedisConstants;
import com.citymate.utils.SystemConstants;
import com.citymate.utils.UserHolder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.ApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"citymate.reliability.scheduling-enabled=false"})
class ReliabilityIntegrationTest {
  @Autowired TestRestTemplate http;
  @Autowired JdbcTemplate jdbc;
  @Autowired StringRedisTemplate redis;
  @Autowired VoucherOrderServiceImpl orders;
  @Autowired SeckillServiceImpl coordinator;
  @Autowired IBlogService blogs;
  @Autowired IFollowService follows;
  @Autowired BusinessOutboxServiceImpl outbox;
  @Autowired IShopService shops;
  @Autowired IVoucherBrowseService voucherBrowse;
  @Autowired ApplicationContext context;
  @Autowired TransactionTemplate transactions;
  @Autowired RedissonClient redisson;
  @Autowired UploadController uploads;
  @Autowired MediaStorage mediaStorage;
  @Autowired MediaServiceImpl media;

  @Autowired DataSourceProperties datasourceProperties;

  private static final long SKU = 900001;
  private static final long OTHER = 900002;

  @BeforeEach
  void isolate() {
    // Hard guard: never run these destructive fixture resets against a user's business
    // database.
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    ReflectionTestUtils.setField(coordinator, "pendingCursor", "-");
    jdbc.update(
        "INSERT IGNORE INTO tb_user(id,phone,nick_name) "
            + "VALUES(1010,'13809991010','admin'),(1012,'13809991012','author')");
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setOutputStreaming(false);
    http.getRestTemplate().setRequestFactory(factory);
    jdbc.update("DELETE FROM tb_business_outbox");
    jdbc.update("DELETE FROM tb_seckill_dead_letter");
    jdbc.update("DELETE FROM tb_seckill_claim_receipt WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_seckill_reservation WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_voucher_order WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_seckill_activity WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_seckill_voucher WHERE voucher_id IN (?,?)", SKU, OTHER);
    jdbc.update("DELETE FROM tb_voucher WHERE id IN (?,?)", SKU, OTHER);
    redis.delete("stream.orders");
    redis.execute(
        (RedisCallback<Object>)
            connection ->
                connection.execute(
                    "XGROUP",
                    "CREATE".getBytes(),
                    "stream.orders".getBytes(),
                    "g1".getBytes(),
                    "0".getBytes(),
                    "MKSTREAM".getBytes()));
    for (long id : new long[] {SKU, OTHER}) {
      redis.delete(
          Arrays.asList(
              "seckill:stock:" + id,
              "seckill:order:" + id,
              "seckill:requests:" + id,
              "seckill:activity:" + id));
      jdbc.update(
          "INSERT INTO "
              + "tb_voucher(id,shop_id,title,rules,pay_value,actual_value,type,status) "
              + "VALUES(?,1,'test','rules',0,100,1,1)",
          id);
      jdbc.update(
          "INSERT INTO tb_seckill_voucher(voucher_id,stock,begin_time,end_time) "
              + "VALUES(?,1,TIMESTAMPADD(HOUR,-1,NOW()),TIMESTAMPADD(DAY,1,NOW()))",
          id);
      jdbc.update("INSERT INTO tb_seckill_activity(voucher_id,total_stock) VALUES(?,1)", id);
      assertTrue(coordinator.publishActivity(id).getSuccess());
    }
  }

  @AfterEach
  void clearUser() {
    UserHolder.removeUser();
  }

  private static void user(long id) {
    UserDTO user = new UserDTO();
    user.setId(id);
    UserHolder.saveUser(user);
  }

  private List<MapRecord<String, Object, Object>> read() {
    List<MapRecord<String, Object, Object>> list =
        redis
            .opsForStream()
            .read(
                Consumer.from("g1", "test-worker"),
                StreamReadOptions.empty().count(100),
                StreamOffset.create("stream.orders", ReadOffset.lastConsumed()));
    return list == null ? Collections.emptyList() : list;
  }

  private void handle(MapRecord<String, Object, Object> message) {
    ReflectionTestUtils.invokeMethod(coordinator, "handleOrderStreamMessage", message);
  }

  private Map<String, Object> inventorySnapshot(String stage, Long orderId) {
    Map<String, Object> row = new java.util.LinkedHashMap<>();
    row.put("stage", stage);
    row.put("observedAt", java.time.Instant.now().toString());
    row.put("voucherId", SKU);
    row.put("database", jdbc.queryForObject("SELECT DATABASE()", String.class));
    row.put(
        "databaseStock",
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
    row.put("redisStock", redis.opsForValue().get("seckill:stock:" + SKU));
    row.put(
        "orders",
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
    row.put("streamLength", redis.opsForStream().size("stream.orders"));
    row.put(
        "pending", redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
    if (orderId != null) {
      row.put("orderId", String.valueOf(orderId));
      row.put("reservationState", coordinator.queryReservationState(orderId));
    }
    return row;
  }

  private void savePhase3Evidence(String name, List<Map<String, Object>> trace) throws Exception {
    Map<String, Object> report = new java.util.LinkedHashMap<>();
    report.put("generatedAt", java.time.Instant.now().toString());
    report.put("scenario", name);
    report.put("passed", true);
    report.put("brokerEnabled", false);
    report.put("trace", trace);
    Path path = IntegrationEvidence.file("phase3-" + name + "-evidence.json");
    Files.write(
        path, JSONUtil.toJsonPrettyStr(report).getBytes(java.nio.charset.StandardCharsets.UTF_8));
  }

  @Test
  void sameUserConcurrentRequestsShareOneReservation() throws Exception {
    List<Map<String, Object>> trace = new ArrayList<>();
    trace.add(inventorySnapshot("initial_one_unit", null));
    ExecutorService workers = Executors.newFixedThreadPool(12);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Result>> responses = new ArrayList<>();
    long orderId = 0;
    try {
      for (int i = 0; i < 32; i++) {
        responses.add(
            workers.submit(
                () -> {
                  user(29101);
                  try {
                    if (!start.await(10, TimeUnit.SECONDS)) {
                      throw new IllegalStateException("concurrent admission start timed out");
                    }
                    return orders.seckillVoucher(SKU);
                  } finally {
                    UserHolder.removeUser();
                  }
                }));
      }
      start.countDown();
      for (Future<Result> response : responses) {
        Result result = response.get(20, TimeUnit.SECONDS);
        assertTrue(result.getSuccess());
        long returned = ((Number) result.getData()).longValue();
        if (orderId == 0) {
          orderId = returned;
        }
        assertEquals(orderId, returned, "Duplicates must return the original request identity");
      }
    } finally {
      start.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
    }
    assertEquals(1L, redis.opsForStream().size("stream.orders"));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
    trace.add(inventorySnapshot("32_responses_one_admission_before_fulfillment", orderId));
    List<MapRecord<String, Object, Object>> messages = read();
    assertEquals(1, messages.size());
    handle(messages.get(0));
    handle(messages.get(0));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=? AND user_id=29101",
            Long.class,
            SKU));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_seckill_reservation WHERE voucher_id=? AND state='SUCCESS'",
            Long.class,
            SKU));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals("SUCCESS", coordinator.queryReservationState(orderId));
    assertEquals(0L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
    trace.add(inventorySnapshot("one_fulfillment_despite_duplicate_delivery", orderId));
    savePhase3Evidence("same-user", trace);
  }

  @Test
  void databaseInsertFailureRollsBackStockAndPendingMessageCanRetry() throws Exception {
    List<Map<String, Object>> trace = new ArrayList<>();
    user(29201);
    Result accepted = orders.seckillVoucher(SKU);
    assertTrue(accepted.getSuccess());
    long orderId = ((Number) accepted.getData()).longValue();
    MapRecord<String, Object, Object> message = read().get(0);
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    // Actual MySQL INSERT failure, after the conditional stock UPDATE in the same transaction.
    jdbc.execute(
        "CREATE TRIGGER phase3_reject_order_insert BEFORE INSERT ON tb_voucher_order "
            + "FOR EACH ROW BEGIN IF NEW.voucher_id=900001 THEN "
            + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='phase3 injected order insert failure'; "
            + "END IF; END");
    try {
      handle(message);
      assertEquals(
          1L,
          jdbc.queryForObject(
              "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
      assertEquals(
          0L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
      assertEquals("PROCESSING", coordinator.queryReservationState(orderId));
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT attempts FROM tb_seckill_reservation WHERE order_id=?",
              Integer.class,
              orderId));
      assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
      assertEquals(
          1L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
      trace.add(
          inventorySnapshot("insert_failed_database_stock_rolled_back_message_pending", orderId));
    } finally {
      jdbc.execute("DROP TRIGGER IF EXISTS phase3_reject_order_insert");
    }
    handle(message);
    handle(message);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
    assertEquals("SUCCESS", coordinator.queryReservationState(orderId));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(0L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
    trace.add(inventorySnapshot("same_message_retried_once_then_duplicate_is_noop", orderId));
    savePhase3Evidence("database-rollback", trace);
  }

  @Test
  void concurrentLastStockAndDuplicateDeliveryRemainConsistent() throws Exception {
    ExecutorService workers = Executors.newFixedThreadPool(12);
    List<Future<Result>> responses = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      final long id = 20000 + i;
      responses.add(
          workers.submit(
              () -> {
                user(id);
                try {
                  return orders.seckillVoucher(SKU);
                } finally {
                  UserHolder.removeUser();
                }
              }));
    }
    long winner = 0;
    Result accepted = null;
    int successes = 0;
    for (int i = 0; i < responses.size(); i++) {
      Result result = responses.get(i).get(15, TimeUnit.SECONDS);
      if (Boolean.TRUE.equals(result.getSuccess())) {
        successes++;
        winner = 20000 + i;
        accepted = result;
      }
    }
    workers.shutdownNow();
    assertEquals(1, successes);
    user(winner);
    assertEquals(accepted.getData(), orders.seckillVoucher(SKU).getData());
    List<MapRecord<String, Object, Object>> messages = read();
    assertEquals(1, messages.size());
    handle(messages.get(0));
    // At-least-once replay after transaction commit must not deduct stock twice.
    redis.opsForStream().add("stream.orders", messages.get(0).getValue());
    handle(read().get(0));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
    assertEquals(
        "SUCCESS", coordinator.queryReservationState(((Number) accepted.getData()).longValue()));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
  }

  @Test
  void sameUserCanFulfillTwoActivitiesWhileDuplicateDeliveryStillDeductsOnce() throws Exception {
    long buyerId = 21003;
    user(buyerId);
    assertTrue(orders.seckillVoucher(SKU).getSuccess());
    assertTrue(orders.seckillVoucher(OTHER).getSuccess());
    List<MapRecord<String, Object, Object>> records = read();
    assertEquals(2, records.size());
    ExecutorService workers = Executors.newFixedThreadPool(3);
    CountDownLatch start = new CountDownLatch(1);
    RLock previousUserLock = redisson.getLock("lock:order:" + buyerId);
    assertTrue(previousUserLock.tryLock());
    try {
      List<Future<?>> results = new ArrayList<>();
      for (MapRecord<String, Object, Object> record :
          Arrays.asList(records.get(0), records.get(1), records.get(0))) {
        results.add(
            workers.submit(
                () -> {
                  start.await();
                  handle(record);
                  return null;
                }));
      }
      start.countDown();
      for (Future<?> result : results) {
        result.get(10, TimeUnit.SECONDS);
      }
    } finally {
      previousUserLock.unlock();
      workers.shutdownNow();
    }
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE user_id=? AND voucher_id IN (?,?)",
            Integer.class,
            buyerId,
            SKU,
            OTHER));
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_seckill_reservation "
                + "WHERE user_id=? AND voucher_id IN (?,?) AND state='SUCCESS' AND attempts=0",
            Integer.class,
            buyerId,
            SKU,
            OTHER));
    assertEquals(
        2,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_seckill_voucher WHERE voucher_id IN (?,?) AND stock=0",
            Integer.class,
            SKU,
            OTHER));
  }

  @Test
  void poisonMessageIsQuarantinedAndCompensationIsIdempotent() {
    user(21001);
    Result first = orders.seckillVoucher(SKU);
    assertTrue(first.getSuccess());
    jdbc.update("UPDATE tb_seckill_voucher SET stock=0 WHERE voucher_id=?", SKU);
    MapRecord<String, Object, Object> bad = read().get(0);
    for (int i = 0; i < 5; i++) {
      handle(bad);
    }
    long id = ((Number) first.getData()).longValue();
    assertEquals("REVIEW", coordinator.queryReservationState(id));
    user(21002);
    assertTrue(orders.seckillVoucher(OTHER).getSuccess());
    handle(read().get(0));
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, OTHER));
    assertTrue(coordinator.markReservationFailedAndCompensateRedis(id).getSuccess());
    assertTrue(coordinator.markReservationFailedAndCompensateRedis(id).getSuccess());
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
    // A replay after compensation cannot resurrect the failed reservation.
    handle(bad);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
  }

  @Test
  void restartClaimsAnotherConsumersPendingMessage() {
    user(22001);
    assertTrue(orders.seckillVoucher(SKU).getSuccess());
    List<MapRecord<String, Object, Object>> abandoned = read();
    assertEquals(1, abandoned.size());
    List<MapRecord<String, Object, Object>> claimed =
        ReflectionTestUtils.invokeMethod(
            coordinator, "claim", "replacement", Duration.ZERO, abandoned.get(0).getId());
    assertEquals(1, claimed.size());
    handle(claimed.get(0));
    assertEquals(0L, redis.opsForStream().pending("stream.orders", "g1").getTotalPendingMessages());
  }

  @Test
  void missingRedisStockFailsClosedAndRecoveryRestoresPurchaseQualifications() {
    user(23001);
    Result result = orders.seckillVoucher(SKU);
    handle(read().get(0));
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + SKU,
            "seckill:order:" + SKU,
            "seckill:requests:" + SKU,
            "seckill:activity:" + SKU));
    user(23002);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    user(23001);
    assertEquals(result.getData(), orders.seckillVoucher(SKU).getData());
    user(23002);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    @SuppressWarnings("unchecked")
    Map<String, Object> report =
        (Map<String, Object>) coordinator.queryInventoryReconciliationReport(SKU).getData();
    assertEquals(true, report.get("database_consistent"));
  }

  @Test
  void activityRecoveryWaitsForDeliveryBeforeDatabaseRegistration() {
    user(23001);
    Result accepted = orders.seckillVoucher(SKU);
    assertTrue(accepted.getSuccess());
    long orderId = ((Number) accepted.getData()).longValue();

    assertFalse(coordinator.recoverActivity(SKU).getSuccess());
    MapRecord<String, Object, Object> pending = read().get(0);
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_seckill_reservation WHERE order_id=?", Long.class, orderId));
    assertFalse(coordinator.recoverActivity(SKU).getSuccess());
    assertEquals("PREPARING", redis.opsForHash().get("seckill:activity:" + SKU, "state"));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));

    handle(pending);
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(accepted.getData(), orders.seckillVoucher(SKU).getData());
  }

  @Test
  void assistantOrdinaryTicketTracksNewOrderInsteadOfTheCancelledOrder() {
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    user(24001);
    long historical = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    assertTrue(orders.cancelUnpaidOrdinaryOrder(historical).getSuccess());
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 0, checkoutTerms(SKU)));
    assertFalse(orders.queryMyOrder(ticket).getSuccess());
    assertEquals(historical, ((VoucherOrder) orders.queryMyVoucherOrder(SKU).getData()).getId());

    user(24002);
    assertThrows(
        ResponseStatusException.class, () -> orders.orderOrdinaryVoucher(SKU, ticket, null));
    user(24001);
    jdbc.update("UPDATE tb_voucher SET type=0 WHERE id=?", OTHER);
    assertThrows(
        ResponseStatusException.class, () -> orders.orderOrdinaryVoucher(OTHER, ticket, null));
    assertThrows(ResponseStatusException.class, () -> orders.seckillVoucher(SKU, ticket, null));
    assertEquals(ticket, orders.orderOrdinaryVoucher(SKU, ticket, null).getData());
    assertTrue(orders.queryMyOrder(ticket).getSuccess());
    assertThrows(
        ResponseStatusException.class, () -> orders.orderOrdinaryVoucher(SKU, ticket, null));
  }

  @Test
  void assistantSeckillTicketIsTheReservationAndAlreadyUsedTicketCannotSpendStockAgain() {
    user(24001);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 1, checkoutTerms(SKU)));
    assertEquals(ticket, orders.seckillVoucher(SKU, ticket, null).getData());
    Map<?, ?> request = (Map<?, ?>) coordinator.queryReservationStatus(ticket, 24001L).getData();
    assertEquals("PROCESSING", request.get("state"));
    assertFalse(coordinator.queryReservationStatus(ticket, 24002L).getSuccess());
    assertThrows(ResponseStatusException.class, () -> orders.seckillVoucher(SKU, ticket, null));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(1L, redis.opsForStream().size("stream.orders"));
  }

  @Test
  void assistantSeckillTicketCanRetryWhenAdmissionDidNotAcceptIt() {
    user(24001);
    String terms = checkoutTerms(SKU);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 1, terms));
    redis.rename("stream.orders", "stream.orders:test-backup");
    redis.opsForValue().set("stream.orders", "unavailable for admission");
    try {
      assertFalse(orders.seckillVoucher(SKU, ticket, terms).getSuccess());
      assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
      assertFalse(coordinator.queryReservationStatus(ticket, 24001L).getSuccess());
    } finally {
      redis.rename("stream.orders:test-backup", "stream.orders");
    }

    assertEquals(ticket, orders.seckillVoucher(SKU, ticket, terms).getData());
    assertThrows(
        ResponseStatusException.class, () -> orders.seckillVoucher(SKU, ticket, terms));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(1L, redis.opsForStream().size("stream.orders"));
    handle(read().get(0));
    assertEquals(1L, jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_voucher_order WHERE id=?", Long.class, ticket));
    assertEquals(0, jdbc.queryForObject(
        "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Integer.class, SKU));
  }

  @Test
  void assistantOrdinaryClaimCanRetryAfterOrderAndReceiptRollback() {
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    user(24001);
    String terms = checkoutTerms(SKU);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 0, terms));
    jdbc.execute(
        "CREATE TRIGGER reject_claim_order_event BEFORE INSERT ON tb_business_outbox "
            + "FOR EACH ROW BEGIN IF NEW.kind='ORDER_CREATED' AND NEW.aggregate_id=" + ticket
            + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='reject claim order event'; "
            + "END IF; END");
    try {
      assertThrows(
          DataAccessException.class,
          () -> orders.orderOrdinaryVoucher(SKU, ticket, terms));
      assertFalse(orders.queryMyOrder(ticket).getSuccess());
      assertEquals(0L, jdbc.queryForObject(
          "SELECT COUNT(*) FROM tb_ordinary_claim_receipt WHERE claim_id=?", Long.class, ticket));
    } finally {
      jdbc.execute("DROP TRIGGER IF EXISTS reject_claim_order_event");
    }

    assertTrue(orders.canRetryClaim(ticket, SKU, 0, terms));
    assertFalse(orders.canRetryClaim(ticket, OTHER, 0, terms));
    user(24002);
    assertFalse(orders.canRetryClaim(ticket, SKU, 0, terms));
    user(24001);
    assertEquals(ticket, orders.orderOrdinaryVoucher(SKU, ticket, terms).getData());
    assertFalse(orders.canRetryClaim(ticket, SKU, 0, terms));
    assertEquals(ticket, jdbc.queryForObject(
        "SELECT order_id FROM tb_ordinary_claim_receipt WHERE claim_id=?", Long.class, ticket));
    assertTrue(orders.cancelUnpaidOrdinaryOrder(ticket).getSuccess());
    assertThrows(
        ResponseStatusException.class, () -> orders.orderOrdinaryVoucher(SKU, ticket, terms));
    assertEquals(1L, jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
    assertEquals(1L, jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_business_outbox WHERE kind='ORDER_CREATED' AND aggregate_id=?",
        Long.class, ticket));
  }

  @Test
  void assistantOrdinaryRetryCanLocateReusedOrderThroughTheConfirmationNumber() {
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    user(24001);
    long original = ((Number) orders.orderOrdinaryVoucher(SKU).getData()).longValue();
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 0, checkoutTerms(SKU)));
    assertNotEquals(original, ticket);
    assertFalse(orders.queryMyOrder(ticket).getSuccess());
    assertEquals(original, orders.orderOrdinaryVoucher(SKU, ticket, null).getData());
    assertThrows(
        ResponseStatusException.class, () -> orders.orderOrdinaryVoucher(SKU, ticket, null));

    redis.delete("assistant:claim:" + ticket);
    assertFalse(Boolean.TRUE.equals(redis.hasKey("assistant:claim-result:24001:0:" + ticket)));

    String path = "/voucher-order/" + ticket + "?claim=true";
    Map<?, ?> receipt = queryClaimAs(path, 24001);
    assertEquals(Boolean.TRUE, receipt.get("success"));
    assertEquals(Long.toString(original), ((Map<?, ?>) receipt.get("data")).get("id").toString());
    assertEquals(Boolean.FALSE, queryClaimAs(path, 24002).get("success"));
    assertEquals(1L, jdbc.queryForObject(
        "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU));
  }

  @Test
  void assistantSeckillRetryCanLocateExistingReservationWithoutSpendingStockAgain() {
    user(24001);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 1, checkoutTerms(SKU)));
    long original = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
    assertNotEquals(original, ticket);
    assertEquals(original, orders.seckillVoucher(SKU, ticket, null).getData());
    assertThrows(ResponseStatusException.class, () -> orders.seckillVoucher(SKU, ticket, null));
    redis.delete(Arrays.asList(
        "assistant:claim:" + ticket, "assistant:claim-result:24001:1:" + ticket,
        "assistant:seckill-claim-pending:24001:" + ticket));
    String path = "/voucher-order/requests/" + ticket + "?claim=true";
    Map<?, ?> receipt = queryClaimAs(path, 24001);
    assertEquals(Boolean.TRUE, receipt.get("success"));
    assertEquals(Long.toString(original), ((Map<?, ?>) receipt.get("data")).get("order_id"));
    assertEquals(Boolean.FALSE, queryClaimAs(path, 24002).get("success"));
    assertEquals(original, jdbc.queryForObject(
        "SELECT order_id FROM tb_seckill_claim_receipt WHERE claim_id=?", Long.class, ticket));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(1L, redis.opsForStream().size("stream.orders"));
  }

  @Test
  void duplicateSeckillReceiptCanRetryAfterDatabaseFailureWhileActivityIsSoldOut() {
    user(24001);
    String terms = checkoutTerms(SKU);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 1, terms));
    long original = ((Number) orders.seckillVoucher(SKU).getData()).longValue();
    jdbc.execute(
        "CREATE TRIGGER reject_seckill_receipt BEFORE INSERT ON tb_seckill_claim_receipt "
            + "FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='receipt write unavailable'");
    try {
      assertThrows(DataAccessException.class, () -> orders.seckillVoucher(SKU, ticket, terms));
      assertEquals(ticket, orders.resolveClaimOrderId(ticket, VoucherType.SECKILL));
      assertEquals(0, jdbc.queryForObject(
          "SELECT COUNT(*) FROM tb_seckill_claim_receipt WHERE claim_id=?", Integer.class, ticket));
    } finally {
      jdbc.execute("DROP TRIGGER IF EXISTS reject_seckill_receipt");
    }

    String retry = "/assistant/claim-retry?shopId=1&voucherId=" + SKU + "&claimId=" + ticket;
    assertEquals(
        Boolean.TRUE, ((Map<?, ?>) queryClaimAs(retry, 24001).get("data")).get("retryable"));
    assertEquals(
        Boolean.FALSE, ((Map<?, ?>) queryClaimAs(retry, 24002).get("data")).get("retryable"));
    assertEquals(original, orders.seckillVoucher(SKU, ticket, terms).getData());
    assertFalse(orders.canRetryClaim(ticket, SKU, 1, terms));
    assertEquals("0", redis.opsForValue().get("seckill:stock:" + SKU));
    assertEquals(1L, redis.opsForStream().size("stream.orders"));
  }

  private Map<?, ?> queryClaimAs(String path, long userId) {
    String token = "claim-recovery-test-" + userId;
    redis.opsForHash().put("login:token:" + token, "id", Long.toString(userId));
    HttpHeaders headers = new HttpHeaders();
    headers.set("authorization", token);
    return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), Map.class).getBody();
  }

  private Map<?, ?> checkoutPreview(long voucherId) {
    return (Map<?, ?>) voucherBrowse.preview(1L, voucherId).getData();
  }

  private String checkoutTerms(long voucherId) {
    return (String) checkoutPreview(voucherId).get("termsFingerprint");
  }

  @Test
  void ordinaryCheckoutRejectsChangedPriceAndRulesBeforeWritingAnOrder() {
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=30 WHERE id=?", SKU);
    user(24001);
    String firstTerms = checkoutTerms(SKU);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 0, firstTerms));
    jdbc.update("UPDATE tb_voucher SET pay_value=40,rules='new rules' WHERE id=?", SKU);

    ResponseStatusException ticketFailure =
        assertThrows(
            ResponseStatusException.class, () -> orders.orderOrdinaryVoucher(SKU, ticket, null));
    ResponseStatusException directFailure =
        assertThrows(
            ResponseStatusException.class,
            () -> orders.orderOrdinaryVoucher(SKU, null, firstTerms));
    assertEquals(HttpStatus.PRECONDITION_FAILED, ticketFailure.getStatus());
    assertEquals(HttpStatus.PRECONDITION_FAILED, directFailure.getStatus());
    assertFalse(orders.queryMyOrder(ticket).getSuccess());
    assertNull(orders.queryMyVoucherOrder(SKU).getData());

    long next = Long.parseLong(orders.issueClaimTicket(SKU, 0, checkoutTerms(SKU)));
    assertEquals(next, orders.orderOrdinaryVoucher(SKU, next, null).getData());
    VoucherOrder order = orders.getById(next);
    assertEquals(40L, order.getPayValueSnapshot());
    assertEquals("new rules", order.getRulesSnapshot());
  }

  @Test
  void seckillKeepsPublishedTermsThroughCatalogChangesFulfillmentAndRecovery() {
    String published = checkoutTerms(SKU);
    user(24001);
    long ticket = Long.parseLong(orders.issueClaimTicket(SKU, 1, published));
    jdbc.update(
        "UPDATE tb_voucher SET title='new title',pay_value=40,actual_value=200,"
            + "rules='new rules' WHERE id=?",
        SKU);
    assertEquals(published, checkoutTerms(SKU));
    assertEquals(ticket, orders.seckillVoucher(SKU, ticket, null).getData());
    jdbc.update("UPDATE tb_voucher SET pay_value=60,rules='later rules' WHERE id=?", SKU);
    handle(read().get(0));
    VoucherOrder order = orders.getById(ticket);
    assertEquals(0L, order.getPayValueSnapshot());
    assertEquals(100L, order.getActualValueSnapshot());
    assertEquals("test", order.getTitleSnapshot());
    assertEquals("rules", order.getRulesSnapshot());
    assertEquals(2, order.getStatus());
    assertTrue(coordinator.recoverActivity(SKU).getSuccess());
    assertEquals(published, checkoutTerms(SKU));
  }

  @Test
  void seckillPublicationTermsSurviveRollbackOfTheOuterOutboxTransaction() {
    redis.delete("seckill:activity:" + SKU);
    jdbc.update(
        "UPDATE tb_seckill_activity SET has_published=0,pay_value_snapshot=NULL WHERE voucher_id=?",
        SKU);
    jdbc.update("UPDATE tb_voucher SET pay_value=30,rules='published' WHERE id=?", SKU);

    transactions.executeWithoutResult(
        tx -> {
          assertTrue(coordinator.publishActivity(SKU).getSuccess());
          tx.setRollbackOnly();
        });

    jdbc.update("UPDATE tb_voucher SET pay_value=40,rules='updated' WHERE id=?", SKU);
    assertEquals(30L, ((Number) checkoutPreview(SKU).get("payCents")).longValue());
    assertEquals("published", checkoutPreview(SKU).get("rules"));
  }

  @Test
  void ordinaryCancellationAllowsReorderAndSnapshotSurvivesPriceChanges() {
    jdbc.update("UPDATE tb_voucher SET type=0,pay_value=100 WHERE id=?", SKU);
    user(24001);
    Result created = orders.orderOrdinaryVoucher(SKU);
    assertTrue(created.getSuccess());
    long id = ((Number) created.getData()).longValue();
    assertEquals(created.getData(), orders.orderOrdinaryVoucher(SKU).getData());
    jdbc.update("UPDATE tb_voucher SET pay_value=200,title='changed' WHERE id=?", SKU);
    assertFalse(orders.payMockOrder(id, 200L).getSuccess());
    assertTrue(orders.payMockOrder(id, 100L).getSuccess());
    assertEquals(100L, orders.getById(id).getPayValueSnapshot());
    jdbc.update("UPDATE tb_voucher_order SET status=1 WHERE id=?", id);
    assertTrue(orders.cancelUnpaidOrdinaryOrder(id).getSuccess());
    assertNotEquals(created.getData(), orders.orderOrdinaryVoucher(SKU).getData());
  }

  @Test
  void explicitLikesAndFollowsAreIdempotentAndFeedIsRecoverable() {
    jdbc.update("DELETE FROM tb_follow_edge WHERE user_id=1010 AND follow_user_id=1012");
    user(1010);
    assertTrue(follows.follow(1012L, true).getSuccess());
    assertTrue(follows.follow(1012L, true).getSuccess());
    assertEquals(
        1L,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM tb_follow_edge WHERE user_id=1010 AND follow_user_id=1012",
            Long.class));
    Blog blog = new Blog().setShopId(1L).setTitle("isolation test").setContent("test");
    user(1012);
    Result saved = blogs.saveBlog(blog);
    assertTrue(saved.getSuccess());
    long id = ((Number) saved.getData()).longValue();
    user(1010);
    assertTrue(blogs.setBlogLike(id, true).getSuccess());
    assertTrue(blogs.setBlogLike(id, true).getSuccess());
    assertEquals(1L, jdbc.queryForObject("SELECT liked FROM tb_blog WHERE id=?", Long.class, id));
    outbox.relayOutboxBatch();
    assertNotNull(redis.opsForZSet().score("feed:1010", String.valueOf(id)));
    assertTrue(blogs.setBlogLike(id, false).getSuccess());
    assertTrue(blogs.setBlogLike(id, false).getSuccess());
    assertEquals(0L, jdbc.queryForObject("SELECT liked FROM tb_blog WHERE id=?", Long.class, id));
  }

  @Test
  void httpAuthorizationAndPendingRequestOwnershipAreEnforced() {
    assertEquals(200, http.getForEntity("/shop/1", String.class).getStatusCodeValue());
    assertEquals(401, http.postForEntity("/shop", new Shop(), String.class).getStatusCodeValue());
    user(25001);
    Result result = orders.seckillVoucher(SKU);
    long id = ((Number) result.getData()).longValue();
    assertTrue(coordinator.queryReservationStatus(id, 25001).getSuccess());
    assertFalse(coordinator.queryReservationStatus(id, 25002).getSuccess());
    Map<String, String> identity = new HashMap<>();
    identity.put("id", "1012");
    identity.put("nickName", "test");
    redis.opsForHash().putAll("login:token:isolation-non-admin", identity);
    HttpHeaders headers = new HttpHeaders();
    headers.set("authorization", "isolation-non-admin");
    ResponseEntity<String> forbidden =
        http.exchange("/shop", HttpMethod.PUT, new HttpEntity<>(new Shop(), headers), String.class);
    assertEquals(403, forbidden.getStatusCodeValue());
    assertEquals(
        403,
        http.exchange(
                "/shop;v=1", HttpMethod.PUT, new HttpEntity<>(new Shop(), headers), String.class)
            .getStatusCodeValue());
    assertEquals(
        403,
        http.exchange("/ops;v=1/outbox", HttpMethod.GET, new HttpEntity<>(headers), String.class)
            .getStatusCodeValue());
    assertEquals(
        401, http.getForEntity("/actuator;v=1/prometheus", String.class).getStatusCodeValue());
  }

  @Test
  void wrongStreamTypeDoesNotPreDeductAndCodeIsConsumedOnlyOnce() {
    redis.delete("stream.orders");
    redis.opsForValue().set("stream.orders", "wrong-type");
    user(26001);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    assertEquals("1", redis.opsForValue().get("seckill:stock:" + SKU));
    assertFalse(Boolean.TRUE.equals(redis.opsForSet().isMember("seckill:order:" + SKU, "26001")));
    redis.opsForValue().set("test:code", "123456");
    assertEquals(
        1L,
        redis.execute(
            RedisScripts.number("consume-code.lua"),
            Collections.singletonList("test:code"),
            "123456"));
    assertEquals(
        0L,
        redis.execute(
            RedisScripts.number("consume-code.lua"),
            Collections.singletonList("test:code"),
            "123456"));
  }

  @Test
  void coldCacheCoalescesConcurrentLoadsAndFencesStaleFill() throws Exception {
    CacheClient cache = new CacheClient(redis);
    ExecutorService workers = Executors.newFixedThreadPool(8);
    String prefix = "isolation:cache:";
    redis.delete(Arrays.asList(prefix + "1", prefix + "1:version"));
    AtomicInteger loads = new AtomicInteger();
    List<Future<Shop>> reads = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      reads.add(
          workers.submit(
              () ->
                  cache.queryWithMutex(
                      prefix,
                      1L,
                      Shop.class,
                      id -> {
                        loads.incrementAndGet();
                        try {
                          Thread.sleep(40);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        return new Shop().setId(1L).setName("fresh");
                      },
                      1L,
                      TimeUnit.MINUTES)));
    }
    for (Future<Shop> read : reads) {
      assertEquals("fresh", read.get(5, TimeUnit.SECONDS).getName());
    }
    assertEquals(1, loads.get());
    cache.invalidate(prefix + "1");
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch finish = new CountDownLatch(1);

    Future<Shop> old =
        workers.submit(
            () ->
                cache.queryWithMutex(
                    prefix,
                    1L,
                    Shop.class,
                    id -> {
                      started.countDown();
                      try {
                        finish.await(5, TimeUnit.SECONDS);
                      } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      return new Shop().setId(1L).setName("old");
                    },
                    1L,
                    TimeUnit.MINUTES));
    assertTrue(started.await(3, TimeUnit.SECONDS));
    cache.invalidate(prefix + "1");
    finish.countDown();
    old.get(3, TimeUnit.SECONDS);
    assertNull(redis.opsForValue().get(prefix + "1"));
    cache.close();
    workers.shutdownNow();
  }

  @Test
  void twoLiveConsumersFulfilEachReservationOnce() throws Exception {
    jdbc.update("UPDATE tb_seckill_voucher SET stock=10 WHERE voucher_id=?", SKU);
    jdbc.update("UPDATE tb_seckill_activity SET total_stock=10 WHERE voucher_id=?", SKU);
    redis.opsForValue().set("seckill:stock:" + SKU, "10");
    SeckillServiceImpl first =
        new SeckillServiceImpl(
            redis,
            transactions,
            redisson,
            context.getBeanProvider(IVoucherOrderService.class),
            new SimpleMeterRegistry());
    SeckillServiceImpl second =
        new SeckillServiceImpl(
            redis,
            transactions,
            redisson,
            context.getBeanProvider(IVoucherOrderService.class),
            new SimpleMeterRegistry());
    for (SeckillServiceImpl worker : new SeckillServiceImpl[] {first, second}) {
      context.getAutowireCapableBeanFactory().autowireBean(worker);
      ReflectionTestUtils.setField(worker, "enabled", true);
      ReflectionTestUtils.setField(worker, "maxDeliveries", 5);
      ReflectionTestUtils.setField(worker, "idleMillis", 100L);
      worker.start();
    }
    try {
      for (int i = 0; i < 10; i++) {
        user(27000 + i);
        assertTrue(orders.seckillVoucher(SKU).getSuccess());
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
      long count = 0;

      while (System.nanoTime() < deadline) {
        count =
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM tb_voucher_order WHERE voucher_id=?", Long.class, SKU);
        if (count == 10) {
          break;
        }
        Thread.sleep(50);
      }
      assertEquals(10, count);
      assertEquals(
          0L,
          jdbc.queryForObject(
              "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
      assertEquals(
          10L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_seckill_reservation WHERE voucher_id=? AND state='SUCCESS'",
              Long.class,
              SKU));
    } finally {
      first.stop();
      second.stop();
    }
  }

  @Test
  void retriesFirstPublicationWhenSqlCommittedButRedisActivationWasInterrupted() {
    String activityKey = "seckill:activity:" + SKU;
    String stockKey = "seckill:stock:" + SKU;
    // The publication transaction committed, while Redis had yet to activate the activity.
    redis.delete(Arrays.asList(activityKey, stockKey));
    redis.opsForHash().put(activityKey, "state", "INITIAL_PREPARING");
    jdbc.update("UPDATE tb_voucher SET pay_value=42 WHERE id=?", SKU);

    user(28001);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
    coordinator.start();
    assertEquals("ACTIVE", redis.opsForHash().get(activityKey, "state"));
    assertEquals("1", redis.opsForValue().get(stockKey));
    assertEquals(0L, ((Number) checkoutPreview(SKU).get("payCents")).longValue());

    assertTrue(orders.seckillVoucher(SKU).getSuccess());
    assertTrue(coordinator.publishActivity(SKU).getSuccess());
    assertEquals("0", redis.opsForValue().get(stockKey));
  }

  @Test
  void publishedActivityNeverAutoReopensAfterUnconsumedRedisDataLoss() {
    user(28001);
    Result accepted = orders.seckillVoucher(SKU);
    assertTrue(accepted.getSuccess());
    redis.delete(
        Arrays.asList(
            "seckill:stock:" + SKU,
            "seckill:order:" + SKU,
            "seckill:requests:" + SKU,
            "seckill:activity:" + SKU,
            "seckill:request:" + accepted.getData(),
            "stream.orders"));
    coordinator.start(); // Simulate a restart before the request ever reaches MySQL.
    assertFalse(Boolean.TRUE.equals(redis.hasKey("seckill:stock:" + SKU)));
    assertFalse(coordinator.publishActivity(SKU).getSuccess());
    user(28002);
    assertFalse(orders.seckillVoucher(SKU).getSuccess());
  }

  @Test
  void nearbySearchUsesDatabasePaginationAndStableOrdering() {
    ShopSearchDTO query = new ShopSearchDTO();
    query.setTypeId(1L);
    query.setX(120.15);
    query.setY(30.32);
    query.setSort("distance");
    query.setPage(1);
    query.setSize(2);
    Result result = shops.searchShops(query);
    assertTrue(result.getSuccess());
    @SuppressWarnings("unchecked")
    List<Shop> page = (List<Shop>) result.getData();
    assertTrue(page.size() <= 2);
    assertTrue(result.getTotal() > 0);
    if (page.size() == 2) {
      assertTrue(page.get(0).getDistance() <= page.get(1).getDistance());
    }
    redis.delete(RedisConstants.SHOP_GEO_KEY + "1");
    Result defaultPage = shops.queryShopByType(1, 1, 120.15, 30.32);
    assertTrue(defaultPage.getSuccess());
    @SuppressWarnings("unchecked")
    List<Shop> defaults = (List<Shop>) defaultPage.getData();
    assertFalse(defaults.isEmpty());
    assertTrue(defaults.size() <= SystemConstants.DEFAULT_PAGE_SIZE);
  }

  @Test
  void defaultFrontendImagePathsAndLegacyDeleteKeepOwnershipChecks() throws Exception {
    Path directory = Files.createTempDirectory("citymate-images-");
    Object original = ReflectionTestUtils.getField(media, "uploadDir");
    Object storageOriginal = ReflectionTestUtils.getField(mediaStorage, "uploadDir");
    ReflectionTestUtils.setField(media, "uploadDir", directory.toString());
    ReflectionTestUtils.setField(mediaStorage, "uploadDir", directory.toString());
    try {
      user(1010);
      byte[] png = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 0};
      String path =
          (String)
              uploads
                  .uploadImage(new MockMultipartFile("file", "default.png", "image/png", png))
                  .getData();
      String frontendPath = "/imgs" + path;
      user(1012);
      assertFalse(
          blogs
              .saveBlog(
                  new Blog()
                      .setShopId(1L)
                      .setTitle("other owner")
                      .setContent("test")
                      .setImages(frontendPath))
              .getSuccess());
      user(1010);
      assertTrue(
          blogs
              .saveBlog(
                  new Blog()
                      .setShopId(1L)
                      .setTitle("default frontend")
                      .setContent("test")
                      .setImages(frontendPath))
              .getSuccess());
      assertFalse(uploads.deleteBlogImgLegacy(frontendPath).getSuccess());
      String unused =
          (String)
              uploads
                  .uploadImage(new MockMultipartFile("file", "unused.png", "image/png", png))
                  .getData();
      HttpHeaders headers = new HttpHeaders();
      headers.set("authorization", "default-ui-owner");
      redis.opsForHash().put("login:token:default-ui-owner", "id", "1010");
      String response =
          http.exchange(
                  "/upload/blog/delete?name=/imgs" + unused,
                  HttpMethod.GET,
                  new HttpEntity<>(headers),
                  String.class)
              .getBody();
      assertTrue(JSONUtil.parseObj(response).getBool("success"));
      outbox.relayOutboxBatch();
      assertFalse(Files.exists(directory.resolve(unused.substring(1))));
    } finally {
      ReflectionTestUtils.setField(media, "uploadDir", original);
      ReflectionTestUtils.setField(mediaStorage, "uploadDir", storageOriginal);
      try (Stream<Path> paths = Files.walk(directory)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  @Test
  void parallelUploadsShareAccountQuota(@TempDir Path directory) throws Exception {
    long uploader = 24501L;
    jdbc.update(
        "INSERT INTO tb_user(id,phone,nick_name) VALUES(24501,'13801024501','media quota')");
    Object originalDir = ReflectionTestUtils.getField(media, "uploadDir");
    Object originalLimit = ReflectionTestUtils.getField(media, "maxUploads");
    ReflectionTestUtils.setField(media, "uploadDir", directory.toString());
    ReflectionTestUtils.setField(media, "maxUploads", 1);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    CountDownLatch start = new CountDownLatch(1);
    try {
      byte[] png = {(byte) 137, 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 0};
      Callable<Result> upload =
          () -> {
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return media.upload(
                new MockMultipartFile("file", "quota.png", "image/png", png), uploader);
          };
      Future<Result> first = workers.submit(upload);
      Future<Result> second = workers.submit(upload);
      start.countDown();
      Result a = first.get(10, TimeUnit.SECONDS);
      Result b = second.get(10, TimeUnit.SECONDS);
      assertTrue(a.getSuccess() ^ b.getSuccess());
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_media_owner WHERE user_id=? AND state='ACTIVE'",
              Integer.class,
              uploader));
      String path = (String) (a.getSuccess() ? a : b).getData();
      assertTrue(Files.isRegularFile(directory.resolve(path.substring(1))));
    } finally {
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
      jdbc.update("DELETE FROM tb_media_owner WHERE user_id=?", uploader);
      jdbc.update("DELETE FROM tb_user WHERE id=?", uploader);
      ReflectionTestUtils.setField(media, "uploadDir", originalDir);
      ReflectionTestUtils.setField(media, "maxUploads", originalLimit);
    }
  }

  @Test
  void abandonedUploadUsesExistingDurableDeletion(@TempDir Path directory) throws Exception {
    String old = "/blogs/0/0/dbaaa101.png";
    String fresh = "/blogs/0/0/dbaaa102.png";
    String active = "/blogs/0/0/dbaaa103.png";
    Object originalDir = ReflectionTestUtils.getField(mediaStorage, "uploadDir");
    ReflectionTestUtils.setField(mediaStorage, "uploadDir", directory.toString());
    Path partialFile = directory.resolve(old.substring(1));
    try {
      Files.createDirectories(partialFile.getParent());
      Files.write(partialFile, new byte[] {1});
      jdbc.update(
          "INSERT INTO tb_media_owner(path,user_id,state,created_at) VALUES "
              + "(?,1010,'UPLOADING',NOW()-INTERVAL 2 HOUR),"
              + "(?,1010,'UPLOADING',NOW()),"
              + "(?,1010,'ACTIVE',NOW()-INTERVAL 2 HOUR)",
          old,
          fresh,
          active);

      media.recoverAbandonedUploads();
      media.recoverAbandonedUploads();
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_business_outbox "
                  + "WHERE kind='MEDIA_DELETE' AND resource_path=?",
              Integer.class,
              old));
      outbox.relayOutboxBatch();
      assertFalse(Files.exists(partialFile));
      String state = "SELECT state FROM tb_media_owner WHERE path=?";
      assertEquals("DELETED", jdbc.queryForObject(state, String.class, old));
      assertEquals("UPLOADING", jdbc.queryForObject(state, String.class, fresh));
      assertEquals("ACTIVE", jdbc.queryForObject(state, String.class, active));
    } finally {
      jdbc.update("DELETE FROM tb_media_owner WHERE path IN (?,?,?)", old, fresh, active);
      ReflectionTestUtils.setField(mediaStorage, "uploadDir", originalDir);
    }
  }

  @Test
  void conflictingMessageCannotPoisonTheRealReservation() {
    user(29001);
    Result accepted = orders.seckillVoucher(SKU);
    long id = ((Number) accepted.getData()).longValue();
    MapRecord<String, Object, Object> original = read().get(0);
    ReflectionTestUtils.invokeMethod(
        coordinator,
        "registerAndValidateReservation",
        new VoucherOrder().setId(id).setUserId(29001L).setVoucherId(SKU));
    Map<Object, Object> wrong = new HashMap<>(original.getValue());
    wrong.put("userId", "29002");
    redis.opsForStream().add(SeckillServiceImpl.STREAM, wrong);
    MapRecord<String, Object, Object> conflict = read().get(0);
    for (int attempt = 0; attempt < 6; attempt++) {
      handle(conflict);
    }
    assertEquals("PROCESSING", coordinator.queryReservationState(id));
    assertEquals(
        0,
        jdbc.queryForObject(
            "SELECT attempts FROM tb_seckill_reservation WHERE order_id=?", Integer.class, id));
    assertEquals("PROCESSING", redis.opsForHash().get("seckill:request:" + id, "state"));
    assertEquals(
        1L, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_dead_letter", Long.class));
    handle(original);
    assertEquals("SUCCESS", coordinator.queryReservationState(id));
    assertEquals(29001L, orders.getById(id).getUserId());
  }

  @Test
  void statusCacheFailureAfterCommitCannotDowngradeSuccess() {
    user(30001);
    Result accepted = orders.seckillVoucher(SKU);
    long id = ((Number) accepted.getData()).longValue();
    MapRecord<String, Object, Object> original = read().get(0);
    ReflectionTestUtils.invokeMethod(
        coordinator,
        "registerAndValidateReservation",
        new VoucherOrder().setId(id).setUserId(30001L).setVoucherId(SKU));
    jdbc.update("UPDATE tb_seckill_reservation SET attempts=5 WHERE order_id=?", id);
    String key = "seckill:request:" + id;
    redis.delete(key);
    redis.opsForValue().set(key, "simulate status cache failure");
    assertThrows(RuntimeException.class, () -> handle(original));
    assertEquals("SUCCESS", coordinator.queryReservationState(id));
    assertEquals(
        0L, jdbc.queryForObject("SELECT COUNT(*) FROM tb_seckill_dead_letter", Long.class));
    assertEquals(
        1L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
    redis.delete(key);
    handle(original);
    assertEquals("SUCCESS", redis.opsForHash().get(key, "state"));
    assertEquals(
        0L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
    assertEquals(
        0L,
        jdbc.queryForObject(
            "SELECT stock FROM tb_seckill_voucher WHERE voucher_id=?", Long.class, SKU));
  }

  @Test
  void pendingCursorReachesOldTailBehindFiftyYoungEntries() {
    for (int i = 0; i < 50; i++) {
      redis
          .opsForStream()
          .add(SeckillServiceImpl.STREAM, Collections.singletonMap("sentinel", "young-" + i));
    }
    user(31001);
    Result accepted = orders.seckillVoucher(SKU);
    List<MapRecord<String, Object, Object>> abandoned = read();
    assertEquals(51, abandoned.size());
    String tail = abandoned.get(50).getId().getValue();
    redis.execute(
        (RedisCallback<Object>)
            connection ->
                connection.execute(
                    "XCLAIM",
                    SeckillServiceImpl.STREAM.getBytes(),
                    SeckillServiceImpl.GROUP.getBytes(),
                    "abandoned".getBytes(),
                    "0".getBytes(),
                    tail.getBytes(),
                    "IDLE".getBytes(),
                    "120000".getBytes()));
    ReflectionTestUtils.invokeMethod(coordinator, "reclaimPending");
    assertEquals(
        51L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
    ReflectionTestUtils.invokeMethod(coordinator, "reclaimPending");
    assertEquals(
        "SUCCESS", coordinator.queryReservationState(((Number) accepted.getData()).longValue()));
    assertEquals(
        50L,
        redis
            .opsForStream()
            .pending(SeckillServiceImpl.STREAM, SeckillServiceImpl.GROUP)
            .getTotalPendingMessages());
  }

  @Test
  void imageDeletionWaitsForPublicationAndCannotDeleteTheCommittedReference() throws Exception {
    String path = "/blogs/0/0/" + UUID.randomUUID() + ".png";
    jdbc.update("INSERT INTO tb_media_owner(path,user_id) VALUES(?,1010)", path);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    CountDownLatch saved = new CountDownLatch(1);
    CountDownLatch commit = new CountDownLatch(1);
    CountDownLatch deleting = new CountDownLatch(1);

    try {
      Future<Result> publication =
          workers.submit(
              () -> {
                user(1010);
                try {
                  return transactions.execute(
                      tx -> {
                        Result result =
                            blogs.saveBlog(
                                new Blog()
                                    .setShopId(1L)
                                    .setTitle("media race")
                                    .setContent("test")
                                    .setImages("/imgs" + path));
                        saved.countDown();
                        try {
                          if (!commit.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("commit timeout");
                          }
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                          throw new IllegalStateException(e);
                        }
                        return result;
                      });
                } finally {
                  UserHolder.removeUser();
                }
              });
      assertTrue(saved.await(3, TimeUnit.SECONDS));
      Future<Result> deletion =
          workers.submit(
              () -> {
                deleting.countDown();
                return media.delete(path, 1010);
              });
      assertTrue(deleting.await(1, TimeUnit.SECONDS));
      assertThrows(TimeoutException.class, () -> deletion.get(200, TimeUnit.MILLISECONDS));
      commit.countDown();
      assertTrue(publication.get(3, TimeUnit.SECONDS).getSuccess());
      assertFalse(deletion.get(3, TimeUnit.SECONDS).getSuccess());
      assertEquals(
          "ACTIVE",
          jdbc.queryForObject("SELECT state FROM tb_media_owner WHERE path=?", String.class, path));
      assertEquals(
          1L,
          jdbc.queryForObject("SELECT COUNT(*) FROM tb_blog_media WHERE path=?", Long.class, path));
    } finally {
      commit.countDown();
      workers.shutdownNow();
    }
  }

  @Test
  void failedFileDeletionIsDurableAndBlocksReuseUntilIdempotentRetryCompletes() throws Exception {
    Path directory = Files.createTempDirectory("hmdp-media-retry-");
    Object original = ReflectionTestUtils.getField(mediaStorage, "uploadDir");
    ReflectionTestUtils.setField(mediaStorage, "uploadDir", directory.toString());
    String path = "/blogs/0/0/" + UUID.randomUUID() + ".png";
    Path file = directory.resolve(path.substring(1));
    try {
      Files.createDirectories(
          file); // Simulate an invalid storage entry which cannot be removed as a file.
      jdbc.update("INSERT INTO tb_media_owner(path,user_id) VALUES(?,1010)", path);
      assertTrue(media.delete("/imgs" + path, 1010).getSuccess());
      assertTrue(media.delete(path, 1010).getSuccess());
      assertFalse(media.delete(path, 1012).getSuccess());
      outbox.relayOutboxBatch();
      assertEquals(
          "DELETING",
          jdbc.queryForObject("SELECT state FROM tb_media_owner WHERE path=?", String.class, path));
      assertEquals(
          1,
          jdbc.queryForObject(
              "SELECT attempts FROM tb_business_outbox WHERE resource_path=?",
              Integer.class,
              path));
      user(1010);
      assertFalse(
          blogs
              .saveBlog(
                  new Blog()
                      .setShopId(1L)
                      .setTitle("deleted reference")
                      .setContent("test")
                      .setImages("/imgs" + path))
              .getSuccess());
      Files.delete(file);
      jdbc.update(
          "UPDATE tb_business_outbox SET next_attempt_at=NOW() WHERE resource_path=?", path);
      outbox.relayOutboxBatch();
      assertEquals(
          "DELETED",
          jdbc.queryForObject("SELECT state FROM tb_media_owner WHERE path=?", String.class, path));
      jdbc.update(
          "UPDATE tb_business_outbox SET state='PENDING',next_attempt_at=NOW() "
              + "WHERE resource_path=?",
          path);
      outbox.relayOutboxBatch();
      assertEquals(
          "DONE",
          jdbc.queryForObject(
              "SELECT state FROM tb_business_outbox WHERE resource_path=?", String.class, path));
      assertTrue(media.delete(path, 1010).getSuccess());
      assertEquals(
          1L,
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM tb_business_outbox WHERE resource_path=?", Long.class, path));
    } finally {
      ReflectionTestUtils.setField(mediaStorage, "uploadDir", original);
      try (Stream<Path> paths = Files.walk(directory)) {
        for (Path entry : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
          Files.deleteIfExists(entry);
        }
      }
    }
  }

  @Test
  void mediaMigrationPreservesPreviouslyPublishedOwnedImages() throws Exception {
    assertEquals("hmdp_optimization_test", jdbc.queryForObject("SELECT DATABASE()", String.class));
    String schema = "hmdp_media_upgrade_test_" + Long.toHexString(System.nanoTime());
    jdbc.execute("CREATE DATABASE " + schema);
    try {
      DriverManagerDataSource source =
          new DriverManagerDataSource(
              datasourceProperties.getUrl().replace("hmdp_optimization_test", schema),
              datasourceProperties.getUsername(),
              datasourceProperties.getPassword());
      try (Connection connection = source.getConnection()) {
        ScriptUtils.executeSqlScript(connection, new ClassPathResource("db/hmdp.sql"));
      }
      Flyway.configure()
          .dataSource(source)
          .baselineOnMigrate(true)
          .baselineVersion("0")
          .target("3")
          .load()
          .migrate();
      JdbcTemplate before = new JdbcTemplate(source);
      String first = "/blogs/0/0/" + UUID.randomUUID() + ".png";
      String second = "/blogs/1/1/" + UUID.randomUUID() + ".jpg";

      before.update(
          "INSERT INTO tb_media_owner(path,user_id) VALUES(?,1010),(?,1010)", first, second);
      before.update(
          "INSERT INTO tb_blog(id,shop_id,user_id,title,content,images) "
              + "VALUES(990001,1,1010,'upgrade','test',?)",
          "/imgs" + first + "," + second + ",/imgs" + first + ",/imgs/blogs/legacy.jpg");
      Flyway.configure()
          .dataSource(source)
          .baselineOnMigrate(true)
          .baselineVersion("0")
          .load()
          .migrate();
      assertEquals(
          2L,
          before.queryForObject(
              "SELECT COUNT(*) FROM tb_blog_media WHERE blog_id=990001", Long.class));
      assertEquals(
          "ACTIVE",
          before.queryForObject(
              "SELECT state FROM tb_media_owner WHERE path=?", String.class, first));
      assertEquals(
          1L,
          before.queryForObject(
              "SELECT COUNT(*) FROM tb_blog_media WHERE blog_id=990001 AND path=?",
              Long.class,
              first));
    } finally {
      jdbc.execute("DROP DATABASE " + schema);
    }
  }
}
