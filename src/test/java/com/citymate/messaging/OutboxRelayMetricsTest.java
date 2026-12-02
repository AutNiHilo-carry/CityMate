package com.citymate.messaging;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.citymate.entity.BusinessOutboxTask;
import com.citymate.mapper.BusinessOutboxMapper;
import com.citymate.service.IBusinessEventService;
import com.citymate.service.impl.OutboxRelayServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.util.Arrays;
import java.util.Collections;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

class OutboxRelayMetricsTest {
  private final BusinessOutboxMapper mapper = mock(BusinessOutboxMapper.class);
  private final EventPublisher publisher = mock(EventPublisher.class);
  private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
  private OutboxRelayServiceImpl relay;

  @BeforeEach
  @SuppressWarnings("unchecked")
  void setUp() {
    TransactionTemplate transactions = mock(TransactionTemplate.class);
    when(transactions.execute(any()))
        .thenAnswer(call -> ((TransactionCallback<?>) call.getArgument(0)).doInTransaction(null));
    ObjectProvider<EventPublisher> publishers = mock(ObjectProvider.class);
    when(publishers.getObject()).thenReturn(publisher);
    relay =
        new OutboxRelayServiceImpl(
            transactions, publishers, mock(IBusinessEventService.class), metrics);
    ReflectionTestUtils.setField(relay, "mqEnabled", true);
    ReflectionTestUtils.setField(relay, "businessOutboxMapper", mapper);
    BusinessOutboxTask task = new BusinessOutboxTask();
    task.setId(1L);
    task.setKind("ORDER_EXPIRE");
    task.setAggregateId(2L);
    task.setCreatedAt(new Timestamp(0));
    when(mapper.selectClaimableEvents(anyInt())).thenReturn(Collections.singletonList(task));
    when(mapper.renewLease(anyInt(), eq(1L), anyString())).thenReturn(1);
  }

  @Test
  void brokerAcceptanceAndSuccessfulWritebackAreBothCounted() {
    when(mapper.markSent(eq(1L), anyString())).thenReturn(1);
    relay.relayOutboxBatch();
    assertEquals(1.0, metrics.get("hmdp.mq.broker.accepted").counter().count());
    assertEquals(1.0, writeback("updated"));
    assertEquals(1.0, metrics.get("hmdp.mq.sends").tag("result", "success").counter().count());
    assertEquals(1, stageCount("claim_batch"));
    assertEquals(1, stageCount("renew_lease"));
    assertEquals(1, stageCount("broker_send"));
    assertEquals(1, stageCount("sent_writeback"));
  }

  @Test
  void brokerAcceptanceWithNoMatchingRowIsNeitherWritebackSuccessNorRetry() {
    when(mapper.markSent(eq(1L), anyString())).thenReturn(0);
    relay.relayOutboxBatch();
    assertEquals(1.0, metrics.get("hmdp.mq.broker.accepted").counter().count());
    assertEquals(1.0, writeback("not_matched"));
    assertEquals(0, metrics.find("hmdp.mq.sends").counters().size());
    verify(mapper, never())
        .recordSendFailure(anyInt(), anyLong(), anyString(), anyString(), anyLong(), anyString());
  }

  @Test
  void writebackExceptionStillEntersExistingRetryPath() {
    when(mapper.markSent(eq(1L), anyString())).thenThrow(new IllegalStateException("database"));
    relay.relayOutboxBatch();
    assertEquals(1.0, metrics.get("hmdp.mq.broker.accepted").counter().count());
    assertEquals(1.0, writeback("error"));
    assertEquals(1, stageCount("sent_writeback"));
    assertEquals(1.0, metrics.get("hmdp.mq.sends").tag("result", "retry").counter().count());
    verify(mapper)
        .recordSendFailure(eq(1), anyLong(), eq("PENDING"), anyString(), eq(1L), anyString());
  }

  @AfterEach
  void stopRelay() {
    relay.stopSecondaryRelay();
  }

  @Test
  void parallelRelayKeepsAggregateOrderAndDoesNotSendAfterLosingLease() {
    ReflectionTestUtils.setField(relay, "relayWorkers", 2);
    BusinessOutboxTask first = task(1L, 20L);
    BusinessOutboxTask independent = task(2L, 21L);
    BusinessOutboxTask next = task(3L, 20L);
    BusinessOutboxTask expired = task(4L, 21L);
    when(mapper.selectClaimableEvents(anyInt()))
        .thenReturn(Arrays.asList(first, independent, next, expired));
    when(mapper.renewLease(anyInt(), anyLong(), anyString())).thenReturn(1);
    when(mapper.renewLease(anyInt(), eq(4L), anyString())).thenReturn(0);
    CountDownLatch concurrentSends = new CountDownLatch(2);
    Queue<Long> sent = new ConcurrentLinkedQueue<>();
    doAnswer(call -> {
      BusinessEvent event = call.getArgument(0);
      sent.add(event.getEventId());
      if (event.getEventId() <= 2L) {
        concurrentSends.countDown();
        assertTrue(concurrentSends.await(5, TimeUnit.SECONDS));
      }
      return null;
    }).when(publisher).publish(any());

    relay.relayOutboxBatch();

    assertEquals(3, sent.size());
    assertEquals(Arrays.asList(1L, 3L),
        sent.stream().filter(id -> id != 2L).collect(Collectors.toList()));
    verify(mapper, never()).markSent(eq(4L), anyString());
  }

  private BusinessOutboxTask task(long id, long aggregateId) {
    BusinessOutboxTask task = new BusinessOutboxTask();
    task.setId(id);
    task.setKind("ORDER_CREATED");
    task.setAggregateId(aggregateId);
    task.setCreatedAt(new Timestamp(0));
    return task;
  }

  private double writeback(String result) {
    return metrics.get("hmdp.outbox.sent.writeback").tag("result", result).counter().count();
  }

  private long stageCount(String stage) {
    return metrics.get("hmdp.outbox.relay.stage").tag("stage", stage).timer().count();
  }
}
