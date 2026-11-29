package com.citymate.service.impl;

import com.citymate.enums.OrderStatus;
import com.citymate.enums.VoucherType;
import com.citymate.mapper.BusinessOutboxMapper;
import com.citymate.mapper.SeckillVoucherMapper;
import com.citymate.mapper.VoucherOrderMapper;
import com.citymate.reliability.ActivityInventoryLock;
import com.citymate.service.IBusinessOutboxService;
import com.citymate.service.IOrderLifecycleService;
import com.citymate.utils.FailureMessages;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import javax.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
public class OrderLifecycleServiceImpl implements IOrderLifecycleService {

  @Resource

  private VoucherOrderMapper voucherOrderMapper;

  @Resource

  private SeckillVoucherMapper seckillStock;

  @Resource

  private BusinessOutboxMapper businessOutbox;

  @Resource

  private ActivityInventoryLock inventoryLock;

  private final IBusinessOutboxService outbox;
  private final TransactionTemplate transactions;

  @Value("${citymate.reliability.order-timeout-minutes:30}")
  private int timeoutMinutes;

  private long expiryCursor;

  public OrderLifecycleServiceImpl(
      IBusinessOutboxService outbox, TransactionTemplate transactions) {
    this.outbox = outbox;
    this.transactions = transactions;
  }

  /**
   * 在订单创建事务内初始化截止时间，并登记创建事件及延迟关单事件。
   *
   * <p>登记成功不代表已发送消息；Relay 会在业务提交后投递，回滚时事件也一起回滚。
   */
  @Override
  public void registerOrderCreatedEventAndDeadline(long orderId) {
    requireTransaction();
    if (timeoutMinutes < 1 || timeoutMinutes > 1440) {
      throw new IllegalStateException("订单超时必须在 1～1440 分钟之间");
    }
    voucherOrderMapper.initializeDeadline(timeoutMinutes, orderId);
    Map<String, Object> row = voucherOrderMapper.selectDeadline(orderId);
    Long userId = ((Number) row.get("user_id")).longValue();
    outbox.appendBusinessEvent("ORDER_CREATED", orderId, userId);
    if (row.get("expire_at") != null) {
      outbox.appendOrderExpirationEvent(orderId, userId, (Timestamp) row.get("expire_at"));
    }
  }

  @Override
  public void registerOrderPaidEvent(long orderId, long userId) {
    requireTransaction();
    outbox.appendBusinessEvent("ORDER_PAID", orderId, userId);
  }

  @Override
  public void registerOrderClosedEvent(long orderId, long userId) {
    requireTransaction();
    outbox.appendBusinessEvent("ORDER_CLOSED", orderId, userId);
  }

  /**
   * 锁定订单并重新校验当前状态、类型和截止时间，再条件关闭未支付订单。
   *
   * <p>提前到达的消息只重新登记截止事件；支付或关闭已经完成时不再产生重复关闭事件。
   */
  @Override
  public boolean closeExpiredOrder(long orderId) {
    return Boolean.TRUE.equals(
        transactions.execute(
            tx -> {
              List<Map<String, Object>> rows =
                  voucherOrderMapper.selectExpiryStateForUpdate(orderId);
              if (rows.isEmpty()) {
                return false;
              }
              Map<String, Object> row = rows.get(0);
              if (!OrderStatus.UNPAID.matches(((Number) row.get("status")).intValue())
                  || row.get("voucher_type_snapshot") == null
                  || (!VoucherType.ORDINARY.matches(
                          ((Number) row.get("voucher_type_snapshot")).intValue())
                      && !VoucherType.SECKILL.matches(
                          ((Number) row.get("voucher_type_snapshot")).intValue()))) {
                return false;
              }
              if (row.get("expire_at") == null) {
                throw new IllegalStateException("订单缺少截止时间");
              }
              long userId = ((Number) row.get("user_id")).longValue();
              if (((Number) row.get("due")).intValue() == 0) {
                outbox.appendOrderExpirationEvent(
                    orderId, userId, (Timestamp) row.get("expire_at"));
                return false;
              }
              boolean seckill =
                  VoucherType.SECKILL.matches(
                      ((Number) row.get("voucher_type_snapshot")).intValue());
              long voucherId = ((Number) row.get("voucher_id")).longValue();
              if (seckill) {
                inventoryLock.holdUntilCompletion(voucherId);
              }
              if (voucherOrderMapper.closeExpiredOrder(orderId) == 0) {
                return false;
              }
              if (seckill) {
                if (seckillStock.returnCancelledStock(voucherId) != 1) {
                  throw new IllegalStateException("秒杀库存记录缺失，回滚关单");
                }
                businessOutbox.insertSeckillStockRelease(orderId, userId);
              }
              registerOrderClosedEvent(orderId, userId);
              return true;
            }));
  }

  private static void requireTransaction() {
    if (!TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("订单状态与事件必须同事务提交");
    }
  }

  @Override
  public synchronized void expireOverdueOrders() {
    List<Long> ids = voucherOrderMapper.selectExpiredUnpaidOrders(expiryCursor);
    if (ids.isEmpty() && expiryCursor != 0) {
      expiryCursor = 0;
      ids = voucherOrderMapper.selectExpiredUnpaidOrders(0);
    }
    for (Long orderId : ids) {
      expiryCursor = orderId;
      try {
        closeExpiredOrder(orderId);
      } catch (RuntimeException failure) {
        // Each order has its own transaction. Keep the failed row eligible for a later pass.
        log.warn(
            "Expired order {} remains pending: {}", orderId, FailureMessages.summarize(failure));
      }
    }
    if (ids.size() < 200) {
      expiryCursor = 0;
    }
  }
}
