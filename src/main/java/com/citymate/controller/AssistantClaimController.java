package com.citymate.controller;

import com.citymate.dto.QueryToolResult;
import com.citymate.dto.Result;
import com.citymate.reliability.VoucherTerms;
import com.citymate.service.IQueryToolService;
import com.citymate.service.IVoucherOrderService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Authenticated coupon preview and one-time confirmation ticket. */
@RestController
public class AssistantClaimController {
  private final IQueryToolService queries;
  private final IVoucherOrderService orders;

  public AssistantClaimController(IQueryToolService queries, IVoucherOrderService orders) {
    this.queries = queries;
    this.orders = orders;
  }

  @PostMapping("/assistant/claim-ticket")
  public Result<Map<String, Object>> ticket(
      @RequestParam Long shopId, @RequestParam Long voucherId) {
    Result<Map<String, Object>> result = preview(shopId, voucherId);
    if (Boolean.TRUE.equals(result.getSuccess())) {
      Map<String, Object> details = result.getData();
      Object type = details.get("type");
      if (Boolean.TRUE.equals(details.get("availableAtQuery"))
          && (Integer.valueOf(0).equals(type) || Integer.valueOf(1).equals(type))) {
        String terms =
            VoucherTerms.fingerprint(
                details.get("shopId"),
                type,
                details.get("payCents"),
                details.get("valueCents"),
                (String) details.get("title"),
                (String) details.get("rules"));
        details.put("claimId", orders.issueClaimTicket(voucherId, (Integer) type, terms));
      }
    }
    return result;
  }

  @GetMapping("/assistant/claim-preview")
  public Result<Map<String, Object>> preview(
      @RequestParam Long shopId, @RequestParam Long voucherId) {
    if (shopId == null || shopId <= 0 || voucherId == null || voucherId <= 0) {
      return Result.fail("店铺或优惠券编号无效");
    }
    Map<String, Object> arguments = new LinkedHashMap<>();
    arguments.put("shopId", shopId);
    arguments.put("limit", 20);
    QueryToolResult result = queries.execute("listShopVouchers", arguments);
    if (result.getStatus() != QueryToolResult.Status.OK) {
      return Result.fail("暂时无法核对优惠券，请稍后重试");
    }
    Object items = result.getData().get("items");
    if (items instanceof List) {
      for (Object item : (List<?>) items) {
        if (!(item instanceof Map)) {
          continue;
        }
        Map<?, ?> row = (Map<?, ?>) item;
        if (voucherId.toString().equals(row.get("voucherId"))
            && shopId.toString().equals(row.get("shopId"))) {
          Map<String, Object> preview = new LinkedHashMap<>();
          for (String field :
              new String[] {
                "shopId",
                "voucherId",
                "title",
                "rules",
                "type",
                "payCents",
                "valueCents",
                "stock",
                "beginTime",
                "endTime",
                "availableAtQuery"
              }) {
            if (row.containsKey(field)) {
              preview.put(field, row.get(field));
            }
          }
          preview.put("observedAt", result.getObservedAt());
          return Result.ok(preview);
        }
      }
    }
    return Result.fail("优惠券已变化、已下架或不在当前可核对列表，请重新查询");
  }
}
