package com.citymate.reliability;

import com.citymate.entity.Voucher;
import com.citymate.enums.VoucherType;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/** Read-only availability shared by public coupon views and the assistant. */
@Component
@Slf4j
public class VoucherAvailability {
  private static final DefaultRedisScript<List> ADMISSION_SNAPSHOT =
      RedisScripts.list("seckill-read-admission-stock.lua");

  private final StringRedisTemplate redis;

  // A Redis stall must leave time to return the already-loaded catalogue.
  private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
      2, 2, 0, TimeUnit.SECONDS, new SynchronousQueue<>(),
      task -> {
        Thread thread = new Thread(task, "citymate-admission-read");
        thread.setDaemon(true);
        return thread;
      });

  public VoucherAvailability(StringRedisTemplate redis) {
    this.redis = redis;
  }

  public boolean apply(List<? extends Voucher> rows, long timeoutMillis) {
    List<Voucher> seckill = new ArrayList<>();
    List<String> keys = new ArrayList<>();
    for (Voucher voucher : rows) {
      resetAvailability(voucher);
      if (VoucherType.SECKILL.matches(voucher.getType())) {
        seckill.add(voucher);
        keys.add("seckill:stock:" + voucher.getId());
        keys.add("seckill:activity:" + voucher.getId());
      }
    }
    if (keys.isEmpty()) {
      return true;
    }
    List<?> snapshots = readAdmissionSnapshots(keys, timeoutMillis);
    if (snapshots == null || snapshots.size() != seckill.size()) {
      return false;
    }
    for (int index = 0; index < seckill.size(); index++) {
      applyAdmissionSnapshot(seckill.get(index), snapshots.get(index));
    }
    return true;
  }

  public void withoutAdmissionSnapshot(List<? extends Voucher> rows) {
    rows.forEach(this::resetAvailability);
  }

  private void resetAvailability(Voucher voucher) {
    boolean ordinary = VoucherType.ORDINARY.matches(voucher.getType());
    voucher.setOrderable(ordinary).setAvailability(ordinary ? "AVAILABLE" : "UNKNOWN")
        .setStock(null).setBeginTime(null).setEndTime(null);
  }

  private List<?> readAdmissionSnapshots(List<String> keys, long timeoutMillis) {
    Future<List<?>> pending = null;
    try {
      pending = workers.submit(() -> redis.execute(ADMISSION_SNAPSHOT, keys));
      return pending.get(timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException | TimeoutException | RejectedExecutionException unavailable) {
      log.warn("秒杀准入快照暂时不可用: {}", unavailable.getClass().getSimpleName());
      return null;
    } finally {
      if (pending != null && !pending.isDone()) {
        pending.cancel(true);
      }
    }
  }

  private void applyAdmissionSnapshot(Voucher voucher, Object value) {
    if (!(value instanceof List)) {
      return;
    }
    List<?> snapshot = (List<?>) value;
    if (snapshot.size() == 1) {
      voucher.setAvailability("INACTIVE");
      return;
    }
    if (snapshot.size() != 3) {
      return;
    }
    long remaining = ((Number) snapshot.get(0)).longValue();
    if (remaining < 0 || remaining > Integer.MAX_VALUE) {
      return;
    }
    voucher.setStock((int) remaining);
    voucher.setBeginTime(admissionTime(snapshot.get(1)));
    voucher.setEndTime(admissionTime(snapshot.get(2)));
    voucher.setOrderable(remaining > 0);
    voucher.setAvailability(remaining > 0 ? "AVAILABLE" : "SOLD_OUT");
  }

  private LocalDateTime admissionTime(Object millis) {
    return LocalDateTime.ofInstant(
        Instant.ofEpochMilli(((Number) millis).longValue()), ZoneId.systemDefault());
  }

  @PreDestroy
  public void close() {
    workers.shutdownNow();
  }
}
