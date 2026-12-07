package com.citymate.service;

import com.baomidou.mybatisplus.extension.service.IService;
import com.citymate.dto.Result;
import com.citymate.entity.VoucherOrder;
import com.citymate.enums.VoucherType;

/**
 * 服务类
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IVoucherOrderService extends IService<VoucherOrder> {

  /** 在同一事务中锁定预约、条件扣减库存并保存订单。 */
  void persistSeckill(VoucherOrder order);

  Result seckillVoucher(Long voucherId);

  Result orderOrdinaryVoucher(Long voucherId);

  String issueClaimTicket(long voucherId, int type, String termsFingerprint);

  Result seckillVoucher(Long voucherId, Long claimId, String expectedTerms);

  Result orderOrdinaryVoucher(Long voucherId, Long claimId, String expectedTerms);

  boolean canRetryClaim(long claimId, long voucherId, int type, String termsFingerprint);

  boolean canRecoverSeckillClaim(long claimId, long voucherId, String termsFingerprint);

  Long resolveClaimOrderId(Long claimId, VoucherType type);

  Result queryMyOrder(Long orderId);

  Result queryMyVoucherOrder(Long voucherId);

  Result cancelUnpaidOrdinaryOrder(Long orderId);

  Result payMockOrder(Long orderId, Long expectedPayCents);

  Result queryMyOrders(Integer page, boolean heldOnly);
}
