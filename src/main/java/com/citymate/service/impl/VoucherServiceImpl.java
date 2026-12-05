package com.citymate.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.citymate.cache.PublicCatalogFallback;
import com.citymate.cache.VoucherCatalog;
import com.citymate.dto.Result;
import com.citymate.entity.SeckillVoucher;
import com.citymate.entity.Voucher;
import com.citymate.mapper.SeckillVoucherMapper;
import com.citymate.mapper.VoucherMapper;
import com.citymate.reliability.VoucherAvailability;
import com.citymate.reliability.VoucherTerms;
import com.citymate.service.IBusinessOutboxService;
import com.citymate.service.ISeckillVoucherService;
import com.citymate.service.IShopService;
import com.citymate.service.IVoucherService;
import com.citymate.utils.CacheClient;
import com.citymate.utils.UserHolder;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class VoucherServiceImpl extends ServiceImpl<VoucherMapper, Voucher>
    implements IVoucherService {

  @Resource
  private SeckillVoucherMapper seckillVoucherMapper;

  @Resource
  private ISeckillVoucherService seckillVoucherService;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private IBusinessOutboxService outbox;

  @Resource
  private CacheClient cache;

  @Resource
  private VoucherAvailability availability;
  @Resource
  private PublicCatalogFallback catalogFallback;

  @Override
  public Result queryVoucherOfShop(Long shopId) {
    return Result.ok(catalogFallback.read(
        () -> readCachedVouchers(shopId), () -> readVouchersWithoutRedis(shopId)));
  }

  private List<Voucher> readCachedVouchers(Long shopId) {
    VoucherCatalog catalog =
        cache.queryWithMutex(
            "cache:voucher-list:",
            shopId,
            VoucherCatalog.class,
            id -> {
              VoucherCatalog value = new VoucherCatalog();
              value.setIds(baseMapper.selectActiveVoucherIds(id));
              return value;
            },
            10L,
            TimeUnit.MINUTES);
    List<Voucher> vouchers = new ArrayList<>();
    if (catalog == null || catalog.getIds() == null || catalog.getIds().isEmpty()) {
      return vouchers;
    }
    Map<Long, Voucher> frozenTerms = frozenTerms(catalog.getIds());
    for (Long id : catalog.getIds()) {
      Voucher voucher =
          cache.queryWithMutex(
              "cache:voucher-meta:", id, Voucher.class, this::getById, 10L, TimeUnit.MINUTES);
      if (voucher == null
          || !Objects.equals(voucher.getStatus(), 1)
          || !Objects.equals(voucher.getShopId(), shopId)) {
        continue;
      }
      Voucher terms = frozenTerms.get(id);
      if (Objects.equals(voucher.getType(), 1) && terms != null) {
        VoucherTerms.applyFrozen(voucher, terms);
      }
      vouchers.add(voucher);
    }
    availability.apply(vouchers, 500);
    return vouchers;
  }

  private List<Voucher> readVouchersWithoutRedis(Long shopId) {
    List<Voucher> rows = baseMapper.selectList(new LambdaQueryWrapper<Voucher>()
        .eq(Voucher::getShopId, shopId)
        .eq(Voucher::getStatus, 1)
        .orderByAsc(Voucher::getId));
    applyFrozenTerms(rows);
    availability.withoutAdmissionSnapshot(rows);
    return rows;
  }

  @Override
  public List<Voucher> listCurrentShopVouchers(long shopId, int limit) {
    List<Voucher> rows = baseMapper.selectActiveShopVouchers(shopId, limit);
    applyFrozenTerms(rows);
    return rows;
  }

  private void applyFrozenTerms(List<Voucher> rows) {
    List<Long> seckillIds = rows.stream()
        .filter(voucher -> Integer.valueOf(1).equals(voucher.getType()))
        .map(Voucher::getId).collect(Collectors.toList());
    Map<Long, Voucher> frozen = frozenTerms(seckillIds);
    for (Voucher row : rows) {
      Voucher terms = frozen.get(row.getId());
      if (terms != null) {
        VoucherTerms.applyFrozen(row, terms);
      }
    }
  }

  private Map<Long, Voucher> frozenTerms(List<Long> ids) {
    Map<Long, Voucher> terms = new HashMap<>();
    if (!ids.isEmpty()) {
      for (Voucher frozen : seckillVoucherMapper.selectFrozenTermsByIds(ids)) {
        terms.put(frozen.getId(), frozen);
      }
    }
    return terms;
  }

  @Override
  @Transactional
  public void addSeckillVoucher(Voucher voucher) {
    // 保存优惠券
    save(voucher);
    // 保存秒杀信息
    SeckillVoucher seckillVoucher = new SeckillVoucher();
    seckillVoucher.setVoucherId(voucher.getId());
    seckillVoucher.setStock(voucher.getStock());
    seckillVoucher.setBeginTime(voucher.getBeginTime());
    seckillVoucher.setEndTime(voucher.getEndTime());
    seckillVoucherService.save(seckillVoucher);
    seckillVoucherMapper.insertActivity(voucher.getId(), voucher.getStock());
    outbox.appendBusinessEvent("SECKILL_PUBLISH", voucher.getId(), null);
  }

  @Resource
  private IShopService shopService;

  @Value("${citymate.catalog-admin-ids:}")
  private String catalogAdminIds;

  private boolean canManage() {
    return UserHolder.getUser() != null
        && Arrays.stream(catalogAdminIds.split(","))
            .map(String::trim)
            .anyMatch(id -> id.equals(UserHolder.getUser().getId().toString()));
  }

  private String validate(Voucher v, boolean seckill) {
    if (!canManage()) {
      return "当前账号没有演示商品管理权限";
    }
    if (v.getId() != null
        || v.getShopId() == null
        || v.getShopId() <= 0
        || shopService.getById(v.getShopId()) == null) {
      return "关联店铺不存在或参数无效";
    }
    if (v.getTitle() == null
        || v.getTitle().trim().isEmpty()
        || v.getTitle().length() > 100
        || v.getRules() == null
        || v.getRules().trim().isEmpty()
        || v.getRules().length() > 1000
        || (v.getSubTitle() != null && v.getSubTitle().length() > 200)) {
      return "标题或规则无效";
    }
    if (v.getPayValue() == null
        || v.getActualValue() == null
        || v.getPayValue() < 0
        || v.getActualValue() <= 0
        || v.getActualValue() > 10000000
        || v.getPayValue() > v.getActualValue()) {
      return "券金额无效";
    }
    if (seckill
        && (v.getStock() == null
            || v.getStock() <= 0
            || v.getStock() > 100000
            || v.getBeginTime() == null
            || v.getEndTime() == null
            || !v.getEndTime().isAfter(v.getBeginTime()))) {
      return "秒杀库存或时间无效";
    }
    v.setType(seckill ? 1 : 0);
    v.setStatus(1);
    v.setCreateTime(null);
    v.setUpdateTime(null);
    if (!v.getTitle().startsWith("【演示】")) {
      v.setTitle("【演示】" + v.getTitle().trim());
    }
    return v.getTitle().length() > 100 ? "标题过长" : null;
  }

  @Override
  public Result capabilities() {
    Map<String, Object> data = new HashMap<>();
    data.put("can_create_voucher", canManage());
    data.put("server_time", LocalDateTime.now().toString());
    data.put("server_zone", ZoneId.systemDefault().toString());
    return Result.ok(data);
  }

  @Override
  @Transactional
  public Result createSeckillVoucher(Voucher voucher) {
    String error = validate(voucher, true);
    if (error != null) {
      return Result.fail(error);
    }
    addSeckillVoucher(voucher);
    return Result.ok(voucher.getId());
  }

  @Override
  @Transactional
  public Result createVoucher(Voucher voucher) {
    String error = validate(voucher, false);
    if (error != null) {
      return Result.fail(error);
    }
    if (!save(voucher)) {
      return Result.fail("保存失败");
    }
    return Result.ok(voucher.getId());
  }
}
