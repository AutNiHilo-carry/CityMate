package com.citymate.service.impl;

import com.citymate.entity.BusinessOutboxTask;
import com.citymate.enums.OutboxState;
import com.citymate.mapper.BusinessOutboxMapper;
import com.citymate.mapper.SeckillReservationMapper;
import com.citymate.messaging.BusinessEvent;
import com.citymate.messaging.DeliveryRetryPolicy;
import com.citymate.messaging.EventPublisher;
import com.citymate.service.IBusinessEventService;
import com.citymate.service.IOutboxRelayService;
import com.citymate.utils.FailureMessages;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import javax.annotation.PreDestroy;
import javax.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class OutboxRelayServiceImpl implements IOutboxRelayService {

  @Resource
  private BusinessOutboxMapper businessOutboxMapper;

  @Resource
  private SeckillReservationMapper seckillReservationMapper;

  private final TransactionTemplate transactions;
  private final ObjectProvider<EventPublisher> publishers;
  private final IBusinessEventService consumer;
  private final MeterRegistry metrics;
  private final Timer claimTimer;
  private final Timer renewTimer;
  private final Timer brokerTimer;
  private final Timer writebackTimer;
  private final AtomicLong pending = new AtomicLong();
  private final AtomicLong review = new AtomicLong();
  private final AtomicLong inflight = new AtomicLong();
  private final Object parallelBatchLock = new Object();
  private final ExecutorService secondaryRelay = Executors.newSingleThreadExecutor(runnable -> {
    Thread worker = new Thread(runnable, "outbox-relay-secondary");
    worker.setDaemon(true);
    return worker;
  });

  @Value("${hmdp.mq.enabled:false}")
  private boolean mqEnabled;

  @Value("${hmdp.mq.lease-seconds:60}")
  private int leaseSeconds;

  @Value("${hmdp.mq.relay-batch-size:20}")
  private int batchSize;

  @Value("${hmdp.mq.relay-workers:1}")
  private int relayWorkers;

  @Value("${hmdp.mq.redelivery-seconds:300}")
  private int redeliverySeconds;

  public OutboxRelayServiceImpl(
      TransactionTemplate transactions,
      ObjectProvider<EventPublisher> publishers,
      IBusinessEventService consumer,
      MeterRegistry metrics) {
    this.transactions = transactions;
    this.publishers = publishers;
    this.consumer = consumer;
    this.metrics = metrics;
    claimTimer = metrics.timer("hmdp.outbox.relay.stage", "stage", "claim_batch");
    renewTimer = metrics.timer("hmdp.outbox.relay.stage", "stage", "renew_lease");
    brokerTimer = metrics.timer("hmdp.outbox.relay.stage", "stage", "broker_send");
    writebackTimer = metrics.timer("hmdp.outbox.relay.stage", "stage", "sent_writeback");
    metrics.gauge("hmdp.outbox.pending", pending);
    metrics.gauge("hmdp.outbox.review", review);
    metrics.gauge("hmdp.outbox.inflight", inflight);
  }

  /**
   * 用短事务领取一批可投递任务，写入租约后提交。
   *
   * <p>SKIP LOCKED 允许其他 worker 领取不同任务；网络投递放在提交之后，避免长时间持有行锁。
   */
  @Override
  public List<BusinessOutboxTask> claimOutboxBatch(String leaseOwner) {
    return claimTimer.record(
        () ->
            transactions.execute(
                tx -> {
                  List<BusinessOutboxTask> tasks =
                      businessOutboxMapper.selectClaimableEvents(
                          Math.max(1, Math.min(100, batchSize)));
                  for (BusinessOutboxTask task : tasks) {
                    businessOutboxMapper.claimEvent(
                        leaseOwner, effectiveLeaseSeconds(), task.getId());
                  }
                  return tasks;
                }));
  }

  /**
   * 领取并投递一批 Outbox 任务，不保证一次清空所有待处理任务。
   *
   * <p>每批使用独立租约 owner，过期或重叠执行时通过 owner 条件避免覆盖新 worker 的结果。
   */
  @Override
  public void relayOutboxBatch() {
    if (mqEnabled && relayWorkers == 2) {
      synchronized (parallelBatchLock) {
        relayParallelBatch();
      }
      return;
    }
    // 批次独立 owner 防止同进程重叠调用在租约过期后互相覆盖。
    String leaseOwner = UUID.randomUUID().toString();
    for (BusinessOutboxTask task : claimOutboxBatch(leaseOwner)) {
      sendClaimedTask(task, leaseOwner);
    }
  }

  private void relayParallelBatch() {
    String leaseOwner = UUID.randomUUID().toString();
    List<BusinessOutboxTask> primary = new ArrayList<>();
    List<BusinessOutboxTask> secondary = new ArrayList<>();
    // 同一 aggregate 在本批保留领取顺序，两路结束后才领取下一批。
    for (BusinessOutboxTask task : claimOutboxBatch(leaseOwner)) {
      Long aggregateId = task.getAggregateId();
      List<BusinessOutboxTask> lane =
          aggregateId != null && (aggregateId & 1L) != 0 ? secondary : primary;
      lane.add(task);
    }
    if (secondary.isEmpty()) {
      primary.forEach(task -> sendClaimedTask(task, leaseOwner));
      return;
    }
    CompletableFuture<Void> sending = CompletableFuture.runAsync(
        () -> secondary.forEach(task -> sendClaimedTask(task, leaseOwner)), secondaryRelay);
    try {
      primary.forEach(task -> sendClaimedTask(task, leaseOwner));
    } finally {
      sending.join();
    }
  }

  @PreDestroy
  public void stopSecondaryRelay() {
    secondaryRelay.shutdown();
  }

  private void sendClaimedTask(BusinessOutboxTask task, String leaseOwner) {
    long started = System.nanoTime();
    try {
      int renewed = renewTimer.record(
          () -> businessOutboxMapper.renewLease(effectiveLeaseSeconds(), task.getId(), leaseOwner));
      if (renewed == 0) {
        return;
      }
      if (deliverOutboxTask(task, leaseOwner)) {
        metrics.counter("hmdp.mq.sends", "result", "success").increment();
      }
    } catch (RuntimeException failure) {
      recordSendFailure(task, leaseOwner, failure);
      metrics.counter("hmdp.mq.sends", "result", "retry").increment();
      log.warn("事件 {} 投递失败，将按原事件号重试: {}", task.getId(), FailureMessages.summarize(failure));
    } finally {
      metrics.timer("hmdp.mq.send").record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
    }
  }

  private boolean deliverOutboxTask(BusinessOutboxTask task, String leaseOwner) {
    BusinessEvent event = BusinessEvent.from(task);
    if (mqEnabled) {
      brokerTimer.record(() -> publishers.getObject().publish(event));
      metrics.counter("hmdp.mq.broker.accepted").increment();
      // 快速消费可能已经完成；owner/state 条件防止 DONE 被覆盖成 SENT。
      int changed;
      try {
        changed =
            writebackTimer.record(() -> businessOutboxMapper.markSent(task.getId(), leaseOwner));
      } catch (RuntimeException failure) {
        metrics.counter("hmdp.outbox.sent.writeback", "result", "error").increment();
        throw failure;
      }
      metrics
          .counter("hmdp.outbox.sent.writeback", "result", changed > 0 ? "updated" : "not_matched")
          .increment();
      return changed > 0;
    }
    if (event.getDeliverAt() != null && event.getDeliverAt() > System.currentTimeMillis()) {
      businessOutboxMapper.deferDeadline(task.getId(), leaseOwner);
      return false;
    }
    consumer.consume(event, BusinessEventServiceImpl.resolveConsumerGroup(event.getKind()));
    return true;
  }

  private void recordSendFailure(
      BusinessOutboxTask task, String leaseOwner, RuntimeException failure) {
    int attempts = task.getAttempts() + 1;
    boolean needsReview = attempts >= DeliveryRetryPolicy.MAX_SEND_ATTEMPTS;
    String reason = FailureMessages.summarize(failure);
    transactions.execute(
        tx -> {
          int changed =
              businessOutboxMapper.recordSendFailure(
                  attempts,
                  DeliveryRetryPolicy.delaySeconds(attempts),
                  needsReview ? OutboxState.REVIEW.name() : OutboxState.PENDING.name(),
                  reason,
                  task.getId(),
                  leaseOwner);
          if (changed > 0 && needsReview && "SECKILL_FULFILL".equals(task.getKind())) {
            seckillReservationMapper.markProcessingForReview(reason, task.getAggregateId());
          }
          return null;
        });
  }

  private int effectiveLeaseSeconds() {
    return Math.max(10, leaseSeconds);
  }

  @Scheduled(fixedDelay = 60000)
  /**
   * 重新排队已发送但超过观察窗口仍未消费的事件，沿用原事件号。
   *
   * <p>未来才到期的关单事件暂不重投；重投后的重复消费由 Inbox 与业务幂等规则处理。
   */
  @Override
  public void redriveUnconsumedEvents() {
    int age = Math.max(30, redeliverySeconds);
    // Future deadlines are expected to remain unconsumed. Redrive only after their due time.
    businessOutboxMapper.redriveUnconsumedEvents(-age, -age);
  }

  @Scheduled(fixedDelay = 10000)
  @Override
  public void refreshMetrics() {
    pending.set(businessOutboxMapper.countPendingEvents());
    review.set(businessOutboxMapper.countReviewEvents());
    inflight.set(businessOutboxMapper.countDueSentEvents());
  }
}
