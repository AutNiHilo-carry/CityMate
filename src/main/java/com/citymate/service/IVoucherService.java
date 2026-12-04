package com.citymate.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.citymate.dto.Result;
import com.citymate.entity.Voucher;
import java.util.List;

/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherService extends IService<Voucher> {

  Result queryVoucherOfShop(Long shopId);

  List<Voucher> listCurrentShopVouchers(long shopId, int limit);

  void addSeckillVoucher(Voucher voucher);

  Result capabilities();

  Result createSeckillVoucher(Voucher voucher);

  Result createVoucher(Voucher voucher);
}
