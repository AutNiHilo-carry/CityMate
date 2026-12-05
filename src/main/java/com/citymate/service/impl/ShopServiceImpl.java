package com.citymate.service.impl;

import static com.citymate.utils.RedisConstants.CACHE_SHOP_KEY;
import static com.citymate.utils.RedisConstants.CACHE_SHOP_TTL;
import static com.citymate.utils.RedisConstants.SHOP_GEO_KEY;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.citymate.cache.PublicCatalogFallback;
import com.citymate.dto.Result;
import com.citymate.dto.ShopSearchDTO;
import com.citymate.entity.Shop;
import com.citymate.mapper.ShopMapper;
import com.citymate.service.IBehaviorJournalService;
import com.citymate.service.IBusinessOutboxService;
import com.citymate.service.IShopService;
import com.citymate.utils.CacheClient;
import com.citymate.utils.SystemConstants;
import com.citymate.utils.UserHolder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.annotation.Resource;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 服务实现类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class ShopServiceImpl extends ServiceImpl<ShopMapper, Shop> implements IShopService {
  @Resource
  private IBehaviorJournalService behavior;

  @Resource
  private StringRedisTemplate stringRedisTemplate;

  @Resource
  private CacheClient cacheClient;

  @Resource
  private PublicCatalogFallback catalogFallback;

  @Resource
  private IBusinessOutboxService outbox;

  @Override
  public Result queryById(Long id) {
    Shop shop = catalogFallback.read(() -> readCachedShop(id), () -> getById(id));
    return shop == null ? Result.fail("店铺不存在！") : Result.ok(shop);
  }

  private Shop readCachedShop(Long id) {
    // 解决缓存穿透
    Shop shop =
        cacheClient.queryWithPassThrough(
            CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL, TimeUnit.MINUTES);

    // 互斥锁解决缓存击穿
    // Shop shop = cacheClient
    //         .queryWithMutex(CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL,
    // TimeUnit.MINUTES);

    // 逻辑过期解决缓存击穿
    // Shop shop = cacheClient
    //         .queryWithLogicalExpire(CACHE_SHOP_KEY, id, Shop.class, this::getById, 20L,
    // TimeUnit.SECONDS);

    // Course cache strategies share the same key. A logical-expiry wrapper cannot
    // be deserialized as a Shop by pass-through; repair malformed/mismatched entries.
    if (shop != null && !id.equals(shop.getId())) {
      cacheClient.invalidate(CACHE_SHOP_KEY + id);
      shop =
          cacheClient.queryWithMutex(
              CACHE_SHOP_KEY, id, Shop.class, this::getById, CACHE_SHOP_TTL, TimeUnit.MINUTES);
    }
    return shop;
  }

  @Override
  @Transactional
  public Result update(Shop shop) {
    Long id = shop.getId();
    if (id == null) {
      return Result.fail("店铺id不能为空");
    }
    // 1.更新数据库
    if (!updateById(shop)) {
      return Result.fail("店铺不存在或未修改");
    }
    // Durable invalidation event commits with the update; immediate deletion runs after commit.
    outbox.appendShopCacheInvalidation(id);
    return Result.ok();
  }

  @Override
  public Result queryShopByType(Integer typeId, Integer current, Double x, Double y) {
    if (typeId == null || typeId <= 0 || current == null || current < 1 || current > 10000) {
      return Result.fail("分类或分页参数无效");
    }
    if ((x == null) != (y == null)
        || (x != null
            && (!Double.isFinite(x)
                || !Double.isFinite(y)
                || x < -180
                || x > 180
                || y < -85.05112878
                || y > 85.05112878))) {
      return Result.fail("附近查询坐标无效");
    }
    // 1.判断是否需要根据坐标查询
    if (x == null || y == null) {
      // 不需要坐标查询，按数据库查询
      Page<Shop> page =
          query()
              .eq("type_id", typeId)
              .page(new Page<>(current, SystemConstants.DEFAULT_PAGE_SIZE));
      // 返回数据
      return Result.ok(page.getRecords());
    }

    // 2.计算分页参数
    int from = (current - 1) * SystemConstants.DEFAULT_PAGE_SIZE;
    int end = current * SystemConstants.DEFAULT_PAGE_SIZE;

    // 3.查询redis、按照距离排序、分页。结果：shopId、distance
    String key = SHOP_GEO_KEY + typeId;
    // A fresh Redis has no course GEO fixtures; the default page must still show nearby shops.
    if (!Boolean.TRUE.equals(stringRedisTemplate.hasKey(key))) {
      ShopSearchDTO criteria = new ShopSearchDTO();
      criteria.setTypeId(typeId.longValue());
      criteria.setX(x);
      criteria.setY(y);
      criteria.setPage(current);
      criteria.setSize(SystemConstants.DEFAULT_PAGE_SIZE);
      criteria.setSort("distance");
      return searchShops(criteria);
    }
    GeoResults<RedisGeoCommands.GeoLocation<String>> results =
        stringRedisTemplate
            .opsForGeo() // GEOSEARCH key BYLONLAT x y BYRADIUS 10 WITHDISTANCE
            .search(
                key,
                GeoReference.fromCoordinate(x, y),
                new Distance(5000),
                RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                    .includeDistance()
                    .sortAscending()
                    .limit(end));
    // 4.解析出id
    if (results == null) {
      return Result.ok(Collections.emptyList());
    }
    List<GeoResult<RedisGeoCommands.GeoLocation<String>>> list = results.getContent();
    if (list.size() <= from) {
      // 没有下一页了，结束
      return Result.ok(Collections.emptyList());
    }
    // 4.1.截取 from ~ end的部分
    List<Long> ids = new ArrayList<>(list.size());
    Map<String, Distance> distanceMap = new HashMap<>(list.size());
    list.stream()
        .skip(from)
        .forEach(
            result -> {
              // 4.2.获取店铺id
              String shopIdStr = result.getContent().getName();
              ids.add(Long.valueOf(shopIdStr));
              // 4.3.获取距离
              Distance distance = result.getDistance();
              distanceMap.put(shopIdStr, distance);
            });
    // 5.根据id查询Shop
    String idStr = StrUtil.join(",", ids);
    List<Shop> shops = query().in("id", ids).last("ORDER BY FIELD(id," + idStr + ")").list();
    for (Shop shop : shops) {
      shop.setDistance(distanceMap.get(shop.getId().toString()).getValue());
    }
    // 6.返回
    return Result.ok(shops);
  }

  @Override
  public Result searchShops(ShopSearchDTO criteria) {
    if (criteria.getTypeId() == null || criteria.getTypeId() <= 0) {
      return Result.fail("typeId 必须是正整数");
    }
    Integer page = criteria.getPage();
    Integer size = criteria.getSize();
    if (page == null || page < 1 || page > 100000 || size == null || size < 1 || size > 20) {
      return Result.fail("page 必须为 1~100000，size 必须为 1~20");
    }
    if (criteria.getMaxPrice() != null && criteria.getMaxPrice() < 0) {
      return Result.fail("maxPrice 不能为负数");
    }
    if (criteria.getMinScore() != null
        && (criteria.getMinScore() < 0 || criteria.getMinScore() > 50)) {
      return Result.fail("minScore 必须为 0~50");
    }
    Double x = criteria.getX();
    Double y = criteria.getY();
    if ((x == null) != (y == null)) {
      return Result.fail("x 和 y 必须一起提供");
    }
    if (x != null
        && (!Double.isFinite(x)
            || !Double.isFinite(y)
            || x < -180
            || x > 180
            || y < -90
            || y > 90)) {
      return Result.fail("坐标超出范围");
    }
    String sort = StrUtil.blankToDefault(criteria.getSort(), "score");
    if (!"score".equals(sort) && !"price".equals(sort) && !"distance".equals(sort)) {
      return Result.fail("sort 只支持 score、price、distance");
    }
    if ("distance".equals(sort) && x == null) {
      return Result.fail("按距离排序需要 x 和 y");
    }

    QueryWrapper<Shop> query = new QueryWrapper<>();
    query.eq("type_id", criteria.getTypeId());
    if (StrUtil.isNotBlank(criteria.getKeyword())) {
      query.like("name", criteria.getKeyword().trim());
    }
    if (StrUtil.isNotBlank(criteria.getArea())) {
      String area = criteria.getArea().trim();
      query.and(q -> q.like("area", area).or().like("address", area));
    }
    if (criteria.getMaxPrice() != null) {
      query.le("avg_price", criteria.getMaxPrice());
    }
    if (criteria.getMinScore() != null) {
      query.ge("score", criteria.getMinScore());
    }
    if (Boolean.TRUE.equals(criteria.getHasVoucher())) {
      query.apply(
          "EXISTS (SELECT 1 FROM tb_voucher v "
              + "LEFT JOIN tb_seckill_voucher sv ON sv.voucher_id = v.id "
              + "WHERE v.shop_id = tb_shop.id AND v.status = 1 "
              + "AND (v.type = 0 OR (v.type = 1 AND sv.stock > 0 "
              + "AND sv.begin_time <= NOW() AND sv.end_time >= NOW())))");
    }

    if (x == null) {
      if ("price".equals(sort)) {
        query.orderByAsc("avg_price").orderByDesc("score").orderByAsc("id");
      } else {
        query.orderByDesc("score").orderByAsc("avg_price").orderByAsc("id");
      }
      Page<Shop> resultPage = page(new Page<>(page, size), query);
      return Result.ok(resultPage.getRecords(), resultPage.getTotal());
    }

    // 先用经纬度范围缩小 MySQL 候选集，再用球面距离精确筛选 5 公里范围。
    final double radiusMeters = 5000.0;
    double latDelta = radiusMeters / 111320.0;
    double lonDelta = radiusMeters / (111320.0 * Math.max(0.01, Math.cos(Math.toRadians(y))));
    query.between("x", x - lonDelta, x + lonDelta).between("y", y - latDelta, y + latDelta);
    // Bound heap usage by doing distance filtering, ordering and pagination in MySQL.
    String distance =
        "(6371000.0 * 2 * ASIN(SQRT(LEAST(1.0, POW(SIN(RADIANS(y - "
            + y
            + ")/2),2) + COS(RADIANS("
            + y
            + ")) * COS(RADIANS(y)) * POW(SIN(RADIANS(x - "
            + x
            + ")/2),2)))))";
    query.apply(distance + " <= {0}", radiusMeters);
    if ("distance".equals(sort)) {
      query.orderByAsc(distance);
    } else if ("price".equals(sort)) {
      query.orderByAsc("avg_price");
    } else {
      query.orderByDesc("score");
    }
    query.orderByAsc("id");
    Page<Shop> nearbyPage = page(new Page<>(page, size), query);
    for (Shop shop : nearbyPage.getRecords()) {
      shop.setDistance(distanceMeters(x, y, shop.getX(), shop.getY()));
    }
    return Result.ok(nearbyPage.getRecords(), nearbyPage.getTotal());
  }

  private static double distanceMeters(double x1, double y1, double x2, double y2) {
    double lat1 = Math.toRadians(y1);
    double lat2 = Math.toRadians(y2);
    double deltaLat = lat2 - lat1;
    double deltaLon = Math.toRadians(x2 - x1);
    double a =
        Math.pow(Math.sin(deltaLat / 2), 2)
            + Math.cos(lat1) * Math.cos(lat2) * Math.pow(Math.sin(deltaLon / 2), 2);
    return 6371000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  @Override
  public Result catalog(String keyword, Long typeId, Integer page, Integer size, String sort) {
    ShopSearchDTO criteria = new ShopSearchDTO();
    criteria.setKeyword(keyword);
    criteria.setTypeId(typeId);
    criteria.setPage(page);
    criteria.setSize(size);
    criteria.setSort(sort);
    return catalog(criteria);
  }

  @Override
  public Result catalog(ShopSearchDTO criteria) {
    if (criteria == null) {
      return Result.fail("店铺查询参数无效");
    }
    Integer page = criteria.getPage();
    Integer size = criteria.getSize();
    Long typeId = criteria.getTypeId();
    String keyword = criteria.getKeyword() == null ? "" : criteria.getKeyword().trim();
    String sort = criteria.getSort();
    if (page == null || size == null || page < 1
        || page > 10000
        || size < 1
        || size > 20
        || keyword.length() > 50
        || (typeId != null && typeId <= 0)
        || (criteria.getArea() != null && criteria.getArea().length() > 50)
        || (criteria.getMaxPrice() != null
            && (criteria.getMaxPrice() < 0 || criteria.getMaxPrice() > 100000))
        || (criteria.getMinScore() != null
            && (criteria.getMinScore() < 0 || criteria.getMinScore() > 50))
        || !("score".equals(sort) || "price".equals(sort))) {
      return Result.fail("店铺查询参数无效");
    }
    QueryWrapper<Shop> query = new QueryWrapper<>();
    query
        .eq(typeId != null, "type_id", typeId);
    if (StrUtil.isNotBlank(keyword)) {
      query.apply("name LIKE {0} ESCAPE '!'", literalContains(keyword));
    }
    if (StrUtil.isNotBlank(criteria.getArea())) {
      String area = literalContains(criteria.getArea().trim());
      query.and(q -> q.apply("area LIKE {0} ESCAPE '!'", area)
          .or().apply("address LIKE {0} ESCAPE '!'", area));
    }
    if (criteria.getMaxPrice() != null) {
      query.le("avg_price", criteria.getMaxPrice());
    }
    if (criteria.getMinScore() != null) {
      query.ge("score", criteria.getMinScore());
    }
    if (Boolean.TRUE.equals(criteria.getHasVoucher())) {
      query.apply("EXISTS (SELECT 1 FROM tb_voucher v "
          + "LEFT JOIN tb_seckill_voucher sv ON sv.voucher_id=v.id "
          + "WHERE v.shop_id=tb_shop.id AND v.status=1 "
          + "AND (v.type=0 OR (v.type=1 AND sv.stock>0 "
          + "AND sv.begin_time<=NOW() AND sv.end_time>=NOW())))");
    }
    if ("price".equals(sort)) {
      query.orderByAsc("avg_price");
    } else {
      query.orderByDesc("score");
    }
    query.orderByAsc("id");
    Page<Shop> result = page(new Page<>(page, size), query);
    return Result.ok(result.getRecords(), result.getTotal());
  }

  private String literalContains(String value) {
    return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
  }

  @Override
  public Result queryShopsByIds(List<Long> ids) {
    if (ids == null
        || ids.isEmpty()
        || ids.size() > 40
        || ids.stream().anyMatch(id -> id == null || id <= 0)) {
      return Result.fail("ids 必须包含 1~40 个正整数");
    }
    List<Long> uniqueIds = ids.stream().distinct().collect(Collectors.toList());
    return Result.ok(listByIds(uniqueIds));
  }

  @Override
  public Result listAreas() {
    List<String> areas =
        list(new QueryWrapper<Shop>().select("DISTINCT area").isNotNull("area").ne("area", ""))
            .stream()
            .map(Shop::getArea)
            .sorted()
            .collect(Collectors.toList());
    return Result.ok(areas);
  }

  @Override
  public Result saveShop(Shop shop) {
    // 写入数据库
    save(shop);
    // 返回店铺id
    return Result.ok(shop.getId());
  }

  @Override
  public Result queryShopByName(String name, Integer current) {
    if (current == null
        || current < 1
        || current > 10000
        || (name != null && name.length() > 100)) {
      return Result.fail("搜索或分页参数无效");
    }
    // 根据类型分页查询
    Page<Shop> page =
        query()
            .like(StrUtil.isNotBlank(name), "name", name)
            .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
    // 返回数据
    return Result.ok(page.getRecords());
  }

  @Override
  public Result queryShopDetail(Long id) {
    Result result = queryById(id);
    if (Boolean.TRUE.equals(result.getSuccess()) && result.getData() != null) {
      behavior.recordShopVisit(
          id, UserHolder.getUser() == null ? null : UserHolder.getUser().getId());
    }
    return result;
  }
}
