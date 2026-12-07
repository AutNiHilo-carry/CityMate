package com.citymate.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.extension.conditions.query.LambdaQueryChainWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.citymate.dto.Result;
import com.citymate.entity.Voucher;
import com.citymate.entity.VoucherOrder;
import com.citymate.enums.OrderStatus;
import com.citymate.enums.VoucherType;
import com.citymate.mapper.SeckillVoucherMapper;
import com.citymate.mapper.VoucherMapper;
import com.citymate.mapper.VoucherOrderMapper;
import com.citymate.reliability.RedisScripts;
import com.citymate.reliability.VoucherTerms;
import com.citymate.service.IOrderLifecycleService;
import com.citymate.service.ISeckillService;
import com.citymate.service.ISeckillVoucherService;
import com.citymate.service.IVoucherOrderService;
import com.citymate.service.IVoucherService;
import com.citymate.utils.RedisIdWorker;
import com.citymate.utils.UserHolder;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class VoucherOrderServiceImpl extends ServiceImpl<VoucherOrderMapper, VoucherOrder>
    implements IVoucherOrderService {

  @Value("${citymate.payment.mock-enabled:false}")
  private boolean mockPaymentEnabled;

  @Resource
  private ISeckillVoucherService seckillVoucherService;

  @Resource
  private SeckillVoucherMapper seckillVoucherMapper;

  @Resource
  private VoucherMapper voucherMapper;

  @Resource
  private IVoucherService voucherService;

  @Resource
  private RedisIdWorker redisIdWorker;

  @Resource
  private RedissonClient redissonClient;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private TransactionTemplate transactionTemplate;

  @Resource
  private IOrderLifecycleService lifecycle;

  private static final DefaultRedisScript<Long> SECKILL_SCRIPT = RedisScripts.number("seckill.lua");

  @Resource
  private ISeckillService coordinator;

  @Override
  public void persistSeckill(VoucherOrder order) {
    createVoucherOrder(order);
  }

  protected void createVoucherOrder(VoucherOrder voucherOrder) {
    Long userId = voucherOrder.getUserId();
    Long voucherId = voucherOrder.getVoucherId();
    transactionTemplate.execute(
        status -> {
          if (!coordinator.lockReservationForFulfillment(voucherOrder)) {
            return null;
          }
          VoucherOrder existing = getById(voucherOrder.getId());
          if (existing != null) {
            if (!userId.equals(existing.getUserId())
                || !voucherId.equals(existing.getVoucherId())) {
              throw new IllegalStateException("订单号冲突");
            }
            coordinator.markReservationSuccessful(voucherOrder.getId());
            return null;
          }
          if (query().eq("user_id", userId).eq("voucher_id", voucherId).count() > 0) {
            throw new IllegalStateException("资格对应的订单号不一致，保留消息核对");
          }
          boolean deducted =
              seckillVoucherService
                  .update()
                  .setSql("stock = stock - 1")
                  .eq("voucher_id", voucherId)
                  .gt("stock", 0)
                  .update();
          if (!deducted) {
            throw new IllegalStateException("库存不足，保留消息核对");
          }
          Voucher voucher = seckillVoucherMapper.selectFrozenTerms(voucherId);
          if (voucher == null) {
            throw new IllegalStateException("活动条款快照不存在，保留消息核对");
          }
          snapshot(voucherOrder, voucher);
          voucherOrder.setStatus(initialOrderStatus(voucher));
          if (!save(voucherOrder)) {
            throw new IllegalStateException("订单写入失败，回滚库存");
          }
          coordinator.markReservationSuccessful(voucherOrder.getId());
          lifecycle.registerOrderCreatedEventAndDeadline(voucherOrder.getId());
          return null;
        });
  }

  @Autowired(required = false)
  private MeterRegistry metrics;

  @Override
  public String issueClaimTicket(long voucherId, int type, String termsFingerprint) {
    long orderId = redisIdWorker.nextId("order");
    stringRedisTemplate
        .opsForValue()
        .set(
            "assistant:claim:" + orderId,
            claimTicketOwner(voucherId, type) + termsFingerprint,
            10,
            TimeUnit.MINUTES);
    return Long.toString(orderId);
  }

  @Override
  public boolean canRetryClaim(long claimId, long voucherId, int type, String termsFingerprint) {
    Long userId = UserHolder.getUser().getId();
    if (VoucherType.ORDINARY.matches(type)
        && baseMapper.selectOrdinaryClaimOrder(claimId, userId) != null) {
      return false;
    }
    if (VoucherType.SECKILL.matches(type)
        && baseMapper.selectSeckillClaimOrder(claimId, userId, null) != null) {
      return false;
    }
    String ticket = stringRedisTemplate.opsForValue().get("assistant:claim:" + claimId);
    return (claimTicketOwner(voucherId, type) + termsFingerprint).equals(ticket);
  }

  private String claimResultKey(long claimId, VoucherType type) {
    long userId = UserHolder.getUser().getId();
    return "assistant:claim-result:" + userId + ":" + type.getCode() + ":" + claimId;
  }

  private String pendingSeckillClaimKey(long userId, long claimId) {
    return "assistant:seckill-claim-pending:" + userId + ":" + claimId;
  }

  @Override
  public boolean canRecoverSeckillClaim(long claimId, long voucherId, String termsFingerprint) {
    long userId = UserHolder.getUser().getId();
    return Boolean.TRUE.equals(stringRedisTemplate.hasKey(pendingSeckillClaimKey(userId, claimId)))
        && canRetryClaim(claimId, voucherId, VoucherType.SECKILL.getCode(), termsFingerprint);
  }

  @Override
  public Long resolveClaimOrderId(Long claimId, VoucherType type) {
    long userId = UserHolder.getUser().getId();
    Long orderId = type == VoucherType.ORDINARY
        ? baseMapper.selectOrdinaryClaimOrder(claimId, userId)
        : baseMapper.selectSeckillClaimOrder(claimId, userId, null);
    if (orderId != null) {
      return orderId;
    }
    // Keep older Redis receipts readable for the rest of their original TTL.
    String result = stringRedisTemplate.opsForValue().get(claimResultKey(claimId, type));
    return result == null ? claimId : Long.valueOf(result);
  }

  private Result reusedSeckillOrder(Long claimId, long userId, long voucherId, long orderId) {
    if (claimId == null) {
      return Result.ok(orderId);
    }
    // A legacy buyer index can lack the order number. Preserve the fallback before writing SQL.
    String key = pendingSeckillClaimKey(userId, claimId);
    stringRedisTemplate.opsForValue()
        .setIfAbsent(key, Long.toString(orderId), 10, TimeUnit.MINUTES);
    String pending = stringRedisTemplate.opsForValue().get(key);
    return persistSeckillClaimReceipt(
        claimId, userId, voucherId, pending == null ? orderId : Long.parseLong(pending));
  }

  private Result persistSeckillClaimReceipt(
      long claimId, long userId, long voucherId, long orderId) {
    // The original request can still be in the Stream, so there is no order foreign key.
    baseMapper.insertSeckillClaimReceipt(claimId, userId, voucherId, orderId);
    Long recorded = baseMapper.selectSeckillClaimOrder(claimId, userId, voucherId);
    if (recorded == null) {
      throw invalidClaimTicket();
    }
    return Result.ok(recorded);
  }

  private String claimTicketOwner(long voucherId, int type) {
    return UserHolder.getUser().getId() + ":" + voucherId + ":" + type + ":";
  }

  private String checkoutTermsFingerprint(Voucher voucher, String expectedTerms) {
    if (voucher == null) {
      throw termsChanged();
    }
    String current = VoucherTerms.fingerprint(voucher);
    if (expectedTerms != null && !current.equals(expectedTerms)) {
      throw termsChanged();
    }
    return current;
  }

  private static ResponseStatusException termsChanged() {
    return new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "券价或规则已变化，请核对后重新确认");
  }

  private static ResponseStatusException invalidClaimTicket() {
    return new ResponseStatusException(HttpStatus.CONFLICT, "确认已失效或已提交，请核对领取进度");
  }

  private void validateOrdinaryClaim(Voucher voucher, long claimId, long userId, String current) {
    // The receipt consumes the claim only when the order transaction commits.
    if (baseMapper.selectOrdinaryClaimOrder(claimId, userId) != null) {
      throw invalidClaimTicket();
    }
    String ticket = stringRedisTemplate.opsForValue().get("assistant:claim:" + claimId);
    String owner = claimTicketOwner(voucher.getId(), voucher.getType());
    if (ticket == null || !ticket.startsWith(owner)) {
      throw invalidClaimTicket();
    }
    if (!ticket.equals(owner + current)) {
      throw termsChanged();
    }
  }

  @Override
  public Result seckillVoucher(Long voucherId) {
    return seckillVoucher(voucherId, null, null);
  }

  @Override
  public Result seckillVoucher(Long voucherId, Long claimId, String expectedTerms) {
    if (voucherId == null || voucherId <= 0) {
      return Result.fail("秒杀券参数无效");
    }
    Long userId = UserHolder.getUser().getId();
    if (claimId != null && baseMapper.selectSeckillClaimOrder(claimId, userId, null) != null) {
      throw invalidClaimTicket();
    }
    String currentTerms = "";
    if (claimId != null || expectedTerms != null) {
      currentTerms =
          checkoutTermsFingerprint(
              seckillVoucherMapper.selectFrozenTerms(voucherId), expectedTerms);
    }
    long orderId = claimId == null ? redisIdWorker.nextId("order") : claimId;
    List<String> keys =
        new ArrayList<>(
            Arrays.asList(
                "seckill:stock:" + voucherId,
                "seckill:order:" + voucherId,
                "stream.orders",
                "seckill:activity:" + voucherId,
                "seckill:requests:" + voucherId,
                "seckill:request:" + orderId));
    if (claimId != null) {
      keys.add(pendingSeckillClaimKey(userId, claimId));
      keys.add("assistant:claim:" + claimId);
    }
    long started = System.nanoTime();
    Long result;
    try {
      result =
          stringRedisTemplate.execute(
              SECKILL_SCRIPT,
              keys,
              voucherId.toString(),
              userId.toString(),
              String.valueOf(orderId),
              claimId == null ? "" : claimTicketOwner(voucherId, VoucherType.SECKILL.getCode()),
              currentTerms);
    } catch (RuntimeException unavailable) {
      if (metrics != null) {
        metrics.counter("hmdp.seckill.admissions", "result", "transport_error").increment();
      }
      if (claimId != null) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "领取结果未确认", unavailable);
      }
      return Result.fail("订单服务暂时不可用，请稍后查询订单状态");
    } finally {
      if (metrics != null) {
        metrics
            .timer("hmdp.seckill.admission")
            .record(System.nanoTime() - started, TimeUnit.NANOSECONDS);
      }
    }
    if (metrics != null) {
      metrics
          .counter("hmdp.seckill.admissions", "result", admissionMetricLabel(result))
          .increment();
    }
    if (result == null) {
      if (claimId != null) {
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "领取结果未确认");
      }
      return Result.fail("订单服务暂时不可用");
    }
    int admissionCode = result.intValue();
    if (admissionCode == 5) {
      throw invalidClaimTicket();
    }
    if (admissionCode == 6) {
      throw termsChanged();
    }
    // 2.判断结果是否为0
    if (admissionCode != 0) {
      // 2.1.不为0 ，代表没有购买资格
      if (admissionCode == 2) {
        if (claimId != null) {
          String pending =
              stringRedisTemplate.opsForValue().get(pendingSeckillClaimKey(userId, claimId));
          if (pending != null) {
            return persistSeckillClaimReceipt(claimId, userId, voucherId, Long.parseLong(pending));
          }
        }
        Object original =
            stringRedisTemplate
                .opsForHash()
                .get("seckill:requests:" + voucherId, userId.toString());
        if (original != null) {
          return reusedSeckillOrder(
              claimId, userId, voucherId, Long.parseLong(original.toString()));
        }
        VoucherOrder existing =
            query()
                .eq("user_id", userId)
                .eq("voucher_id", voucherId)
                .orderByDesc("create_time")
                .last("LIMIT 1")
                .one();
        if (existing != null) {
          return reusedSeckillOrder(claimId, userId, voucherId, existing.getId());
        }
        return Result.fail("已有抢购资格，请查询处理状态");
      }
      return Result.fail(
          admissionCode == 1 ? "库存不足" : admissionCode == 3 ? "活动尚未就绪、已暂停或不在购买时段" : "活动数据异常，请稍后重试");
    }
    // 3.返回订单id
    return Result.ok(orderId);
  }

  @Override
  public Result orderOrdinaryVoucher(Long voucherId) {
    return orderOrdinaryVoucher(voucherId, null, null);
  }

  @Override
  public Result orderOrdinaryVoucher(Long voucherId, Long claimId, String expectedTerms) {
    if (voucherId == null || voucherId <= 0) {
      return Result.fail("普通券参数无效");
    }
    boolean verifyTerms = claimId != null || expectedTerms != null;
    Long userId = UserHolder.getUser().getId();
    RLock lock = redissonClient.getLock("lock:order:ordinary:" + userId);
    if (!lock.tryLock()) {
      return Result.fail("订单正在处理，请稍后查询");
    }
    try {
      return transactionTemplate.execute(
          tx -> {
            baseMapper.insertOrdinarySlot(userId, voucherId);
            baseMapper.lockOrdinarySlot(userId, voucherId);
            Voucher voucher =
                verifyTerms
                    ? voucherMapper.selectForCheckout(voucherId)
                    : voucherService.getById(voucherId);
            if (voucher == null
                || voucher.getStatus() == null
                || voucher.getStatus() != 1
                || voucher.getType() == null
                || !VoucherType.ORDINARY.matches(voucher.getType())) {
              tx.setRollbackOnly();
              return Result.fail("普通券不存在或已下架");
            }
            if (verifyTerms) {
              String current = checkoutTermsFingerprint(voucher, expectedTerms);
              if (claimId != null) {
                validateOrdinaryClaim(voucher, claimId, userId, current);
              }
            }
            VoucherOrder existing =
                query()
                    .eq("user_id", userId)
                    .eq("voucher_id", voucherId)
                    .ne("status", OrderStatus.CANCELLED.getCode())
                    .orderByDesc("create_time")
                    .last("LIMIT 1")
                    .one();
            if (existing != null) {
              if (claimId != null) {
                baseMapper.insertOrdinaryClaimReceipt(claimId, userId, existing.getId());
              }
              return Result.ok(existing.getId());
            }
            VoucherOrder order = new VoucherOrder();
            order.setId(claimId == null ? redisIdWorker.nextId("order") : claimId);
            order.setUserId(userId);
            order.setVoucherId(voucherId);
            snapshot(order, voucher);
            // 免费券直接领取；付费券只创建待支付订单，不能冒充支付成功。
            order.setStatus(initialOrderStatus(voucher));
            if (!save(order)) {
              return Result.fail("创建订单失败");
            }
            if (claimId != null) {
              baseMapper.insertOrdinaryClaimReceipt(claimId, userId, order.getId());
            }
            lifecycle.registerOrderCreatedEventAndDeadline(order.getId());
            return Result.ok(order.getId());
          });
    } finally {
      lock.unlock();
    }
  }

  @Override
  public Result queryMyOrder(Long orderId) {
    VoucherOrder order = getById(orderId);
    if (order == null || !UserHolder.getUser().getId().equals(order.getUserId())) {
      return Result.fail("订单不存在");
    }
    Map<String, Object> detail = BeanUtil.beanToMap(order);
    Voucher voucher = voucherService.getById(order.getVoucherId());
    if (voucher != null) {
      detail.put(
          "voucherType",
          order.getVoucherTypeSnapshot() == null
              ? voucher.getType()
              : order.getVoucherTypeSnapshot());
      detail.put(
          "payValue",
          order.getPayValueSnapshot() == null
              ? voucher.getPayValue()
              : order.getPayValueSnapshot());
      detail.put("shopId", voucher.getShopId());
      detail.put(
          "voucherTitle",
          order.getTitleSnapshot() == null ? voucher.getTitle() : order.getTitleSnapshot());
    }
    return Result.ok(detail);
  }

  @Override
  public Result queryMyVoucherOrder(Long voucherId) {
    VoucherOrder order =
        query()
            .eq("user_id", UserHolder.getUser().getId())
            .eq("voucher_id", voucherId)
            .orderByDesc("create_time")
            .last("LIMIT 1")
            .one();
    return Result.ok(order);
  }

  @Override
  public Result queryMyOrders(Integer page, boolean heldOnly) {
    if (page == null || page < 1 || page > 10000) {
      return Result.fail("分页参数无效");
    }
    LambdaQueryChainWrapper<VoucherOrder> query =
        lambdaQuery().eq(VoucherOrder::getUserId, UserHolder.getUser().getId());
    if (heldOnly) {
      query.eq(VoucherOrder::getStatus, OrderStatus.PAID.getCode());
    }
    Page<VoucherOrder> result =
        query
            .orderByDesc(VoucherOrder::getCreateTime)
            .orderByDesc(VoucherOrder::getId)
            .page(new Page<>(page, 20));
    Map<Long, Voucher> vouchers =
        result.getRecords().isEmpty()
            ? Collections.emptyMap()
            : voucherService
                .listByIds(
                    result.getRecords().stream()
                        .map(VoucherOrder::getVoucherId)
                        .collect(Collectors.toSet()))
                .stream()
                .collect(Collectors.toMap(Voucher::getId, v -> v));
    List<Map<String, Object>> items = new ArrayList<>();
    for (VoucherOrder order : result.getRecords()) {
      Voucher voucher = vouchers.get(order.getVoucherId());
      Map<String, Object> item = new HashMap<>();
      item.put("order_id", order.getId().toString());
      item.put("voucher_id", order.getVoucherId());
      item.put("status", order.getStatus());
      item.put("created_at", order.getCreateTime());
      if (voucher != null) {
        item.put("shop_id", voucher.getShopId());
        item.put(
            "title",
            order.getTitleSnapshot() == null ? voucher.getTitle() : order.getTitleSnapshot());
        item.put(
            "pay_cents",
            order.getPayValueSnapshot() == null
                ? voucher.getPayValue()
                : order.getPayValueSnapshot());
        item.put(
            "voucher_type",
            order.getVoucherTypeSnapshot() == null
                ? voucher.getType()
                : order.getVoucherTypeSnapshot());
        item.put(
            "rules",
            order.getRulesSnapshot() == null ? voucher.getRules() : order.getRulesSnapshot());
      }
      items.add(item);
    }
    return Result.ok(items, result.getTotal());
  }

  @Override
  public Result payMockOrder(Long orderId, Long expectedPayCents) {
    if (!mockPaymentEnabled) {
      return Result.fail("本地模拟支付未启用");
    }
    return transactionTemplate.execute(
        tx -> {
          Long userId = UserHolder.getUser().getId();
          VoucherOrder order = getById(orderId);
          if (order == null || !userId.equals(order.getUserId())) {
            return Result.fail("订单不存在");
          }
          Voucher voucher = voucherService.getById(order.getVoucherId());
          Long payable =
              order.getPayValueSnapshot() == null
                  ? (voucher == null ? null : voucher.getPayValue())
                  : order.getPayValueSnapshot();
          if (payable == null || payable <= 0 || !payable.equals(expectedPayCents)) {
            return Result.fail("支付金额不匹配，请重新查询");
          }
          if (OrderStatus.PAID.matches(order.getStatus())) {
            return Result.ok(orderId.toString());
          }
          if (!OrderStatus.UNPAID.matches(order.getStatus())) {
            return Result.fail("订单不是待支付状态");
          }
          boolean changed =
              update()
                  .set("status", OrderStatus.PAID.getCode())
                  .set("pay_time", LocalDateTime.now())
                  .eq("id", orderId)
                  .eq("user_id", userId)
                  .eq("status", OrderStatus.UNPAID.getCode())
                  .apply("(expire_at IS NULL OR expire_at > NOW(3))")
                  .update();
          if (!changed) {
            VoucherOrder latest = getById(orderId);
            if (latest == null
                || !userId.equals(latest.getUserId())
                || !OrderStatus.PAID.matches(latest.getStatus())) {
              return Result.fail("订单状态已变化，请刷新后重试");
            }
          }
          if (changed) {
            lifecycle.registerOrderPaidEvent(orderId, userId);
          }
          return Result.ok(orderId.toString());
        });
  }

  @Override
  public Result cancelUnpaidOrdinaryOrder(Long orderId) {
    return transactionTemplate.execute(
        tx -> {
          Long userId = UserHolder.getUser().getId();
          VoucherOrder order = getById(orderId);
          if (order == null || !userId.equals(order.getUserId())) {
            return Result.fail("订单不存在");
          }
          Voucher voucher = voucherService.getById(order.getVoucherId());
          if (voucher == null
              || voucher.getType() == null
              || !VoucherType.ORDINARY.matches(voucher.getType())
              || voucher.getPayValue() == null
              || voucher.getPayValue() <= 0) {
            return Result.fail("仅支持取消未支付的普通券订单");
          }
          if (OrderStatus.CANCELLED.matches(order.getStatus())) {
            return Result.ok(orderId);
          }
          if (!OrderStatus.UNPAID.matches(order.getStatus())) {
            return Result.fail("订单不是待支付状态");
          }
          boolean changed =
              update()
                  .set("status", OrderStatus.CANCELLED.getCode())
                  .eq("id", orderId)
                  .eq("user_id", userId)
                  .eq("status", OrderStatus.UNPAID.getCode())
                  .update();
          if (changed) {
            lifecycle.registerOrderClosedEvent(orderId, userId);
          }
          return changed ? Result.ok(orderId) : Result.fail("订单状态已变化，请刷新后重试");
        });
  }

  private static int initialOrderStatus(Voucher voucher) {
    boolean freeVoucher = voucher.getPayValue() != null && voucher.getPayValue() == 0L;
    return freeVoucher ? OrderStatus.PAID.getCode() : OrderStatus.UNPAID.getCode();
  }

  private static String admissionMetricLabel(Long result) {
    if (result == null) {
      return "unavailable";
    }
    if (result == 0) {
      return "accepted";
    }
    if (result == 1) {
      return "sold_out";
    }
    if (result == 2) {
      return "duplicate";
    }
    if (result == 5) {
      return "invalid_claim";
    }
    if (result == 6) {
      return "stale_claim";
    }
    return result == 3 ? "inactive" : "invalid";
  }

  private static void snapshot(VoucherOrder order, Voucher voucher) {
    order.setShopIdSnapshot(voucher.getShopId());
    order.setPayValueSnapshot(voucher.getPayValue());
    order.setActualValueSnapshot(voucher.getActualValue());
    order.setTitleSnapshot(voucher.getTitle());
    order.setRulesSnapshot(voucher.getRules());
    order.setVoucherTypeSnapshot(voucher.getType());
  }
}
