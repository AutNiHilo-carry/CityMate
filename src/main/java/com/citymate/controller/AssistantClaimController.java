package com.citymate.controller;

import com.citymate.dto.Result;
import com.citymate.enums.VoucherType;
import com.citymate.service.IVoucherBrowseService;
import com.citymate.service.IVoucherOrderService;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated coupon preview and one-time confirmation ticket. */
@RestController
public class AssistantClaimController {
  private final IVoucherBrowseService browse;
  private final IVoucherOrderService orders;

  public AssistantClaimController(IVoucherBrowseService browse, IVoucherOrderService orders) {
    this.browse = browse;
    this.orders = orders;
  }

  @PostMapping("/assistant/claim-ticket")
  public Result<Map<String, Object>> ticket(
      @RequestParam Long shopId, @RequestParam Long voucherId) {
    Result<Map<String, Object>> result = preview(shopId, voucherId);
    if (Boolean.TRUE.equals(result.getSuccess()) && available(result.getData())) {
      Map<String, Object> details = new LinkedHashMap<>(result.getData());
      details.put("claimId", orders.issueClaimTicket(
          voucherId, (Integer) details.get("type"), (String) details.get("termsFingerprint")));
      return Result.ok(details);
    }
    return result;
  }

  @GetMapping("/assistant/claim-preview")
  public Result<Map<String, Object>> preview(
      @RequestParam Long shopId, @RequestParam Long voucherId) {
    if (shopId == null || shopId <= 0 || voucherId == null || voucherId <= 0) {
      return Result.fail("店铺或优惠券编号无效");
    }
    return browse.preview(shopId, voucherId);
  }

  @GetMapping("/assistant/claim-retry")
  public Result<Map<String, Object>> retryEligibility(
      @RequestParam Long shopId, @RequestParam Long voucherId, @RequestParam Long claimId) {
    if (claimId == null || claimId <= 0) {
      return Result.fail("领取编号无效");
    }
    Result<Map<String, Object>> result = preview(shopId, voucherId);
    Map<String, Object> details = result.getData();
    boolean retryable = Boolean.TRUE.equals(result.getSuccess()) && available(details)
        && orders.canRetryClaim(
            claimId, voucherId, (Integer) details.get("type"),
            (String) details.get("termsFingerprint"));
    if (Boolean.TRUE.equals(result.getSuccess()) && !available(details)
        && Integer.valueOf(VoucherType.SECKILL.getCode()).equals(details.get("type"))) {
      retryable = orders.canRecoverSeckillClaim(
          claimId, voucherId, (String) details.get("termsFingerprint"));
    }
    return Result.ok(Collections.singletonMap("retryable", retryable));
  }

  private boolean available(Map<String, Object> preview) {
    Object type = preview.get("type");
    return Boolean.TRUE.equals(preview.get("availableAtQuery"))
        && (Integer.valueOf(0).equals(type) || Integer.valueOf(1).equals(type));
  }
}
