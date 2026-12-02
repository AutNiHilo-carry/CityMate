package com.citymate.reliability;

import cn.hutool.crypto.digest.DigestUtil;
import cn.hutool.json.JSONUtil;
import com.citymate.entity.Voucher;
import java.util.Arrays;
import java.util.Objects;

/** Identifies the displayed commercial terms, independently of inventory. */
public final class VoucherTerms {
  private VoucherTerms() {}

  public static String fingerprint(Voucher voucher) {
    return fingerprint(
        voucher.getShopId(),
        voucher.getType(),
        voucher.getPayValue(),
        voucher.getActualValue(),
        voucher.getTitle(),
        voucher.getRules());
  }

  public static String fingerprint(
      Object shop, Object type, Object price, Object value, String title, String rules) {
    return DigestUtil.sha256Hex(
        JSONUtil.toJsonStr(
            Arrays.asList(
                Objects.toString(shop, ""),
                Objects.toString(type, ""),
                Objects.toString(price, ""),
                Objects.toString(value, ""),
                Objects.toString(title, ""),
                Objects.toString(rules, ""))));
  }

  public static void applyFrozen(Voucher target, Voucher frozen) {
    target.setTitle(frozen.getTitle());
    target.setRules(frozen.getRules());
    target.setPayValue(frozen.getPayValue());
    target.setActualValue(frozen.getActualValue());
    target.setTermsFrozen(true);
  }
}
