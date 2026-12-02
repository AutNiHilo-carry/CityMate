package com.citymate.controller;

import com.citymate.dto.Result;
import com.citymate.enums.VoucherType;
import com.citymate.service.ISeckillService;
import com.citymate.service.IVoucherOrderService;
import com.citymate.utils.UserHolder;
import javax.annotation.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 前端控制器
 *
 * @author 虎哥
 */
@RestController
@RequestMapping("/voucher-order")
public class VoucherOrderController {

  @Resource
  private IVoucherOrderService voucherOrderService;

  @Resource
  private ISeckillService coordinator;

  @GetMapping("requests/{id}")
  public Result queryReservationStatus(
      @PathVariable("id") Long orderId, @RequestParam(defaultValue = "false") boolean claim) {
    Long resolved =
        claim ? voucherOrderService.resolveClaimOrderId(orderId, VoucherType.SECKILL) : orderId;
    return coordinator.queryReservationStatus(resolved, UserHolder.getUser().getId());
  }

  @GetMapping("mine")
  public Result myOrders(@RequestParam(defaultValue = "1") Integer page) {
    return voucherOrderService.queryMyOrders(page, false);
  }

  @GetMapping("mine/vouchers")
  public Result myVouchers(@RequestParam(defaultValue = "1") Integer page) {
    return voucherOrderService.queryMyOrders(page, true);
  }

  @PostMapping("seckill/{id}")
  public Result seckillVoucher(
      @PathVariable("id") Long voucherId,
      @RequestParam(required = false) Long claimId,
      @RequestParam(required = false) String expectedTerms) {
    if (claimId == null && expectedTerms == null) {
      return voucherOrderService.seckillVoucher(voucherId);
    }
    try {
      return voucherOrderService.seckillVoucher(voucherId, claimId, expectedTerms);
    } catch (ResponseStatusException status) {
      throw status;
    } catch (RuntimeException unavailable) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "领取结果未确认", unavailable);
    }
  }

  @PostMapping("ordinary/{id}")
  public Result orderOrdinaryVoucher(
      @PathVariable("id") Long voucherId,
      @RequestParam(required = false) Long claimId,
      @RequestParam(required = false) String expectedTerms) {
    if (claimId == null && expectedTerms == null) {
      return voucherOrderService.orderOrdinaryVoucher(voucherId);
    }
    try {
      return voucherOrderService.orderOrdinaryVoucher(voucherId, claimId, expectedTerms);
    } catch (ResponseStatusException status) {
      throw status;
    } catch (RuntimeException unavailable) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "领取结果未确认", unavailable);
    }
  }

  @ExceptionHandler(ResponseStatusException.class)
  public ResponseEntity<Result<Void>> claimStatus(ResponseStatusException failure) {
    return ResponseEntity.status(failure.getStatus()).body(Result.fail(failure.getReason()));
  }

  @PostMapping("{id}/pay/mock")
  public Result payMockOrder(
      @PathVariable("id") Long orderId, @RequestParam Long expectedPayCents) {
    return voucherOrderService.payMockOrder(orderId, expectedPayCents);
  }

  @GetMapping("{id}")
  public Result queryMyOrder(
      @PathVariable("id") Long orderId, @RequestParam(defaultValue = "false") boolean claim) {
    return voucherOrderService.queryMyOrder(
        claim ? voucherOrderService.resolveClaimOrderId(orderId, VoucherType.ORDINARY) : orderId);
  }

  @GetMapping("of/voucher/{id}")
  public Result queryMyVoucherOrder(@PathVariable("id") Long voucherId) {
    return voucherOrderService.queryMyVoucherOrder(voucherId);
  }

  @PostMapping("{id}/cancel")
  public Result cancelUnpaidOrdinaryOrder(@PathVariable("id") Long orderId) {
    return voucherOrderService.cancelUnpaidOrdinaryOrder(orderId);
  }
}
