package com.citymate.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.citymate.controller.AssistantClaimController;
import com.citymate.controller.VoucherOrderController;
import com.citymate.dto.Result;
import com.citymate.service.IVoucherBrowseService;
import com.citymate.service.IVoucherOrderService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class AssistantClaimControllerTest {
  private final IVoucherBrowseService browse = mock(IVoucherBrowseService.class);
  private final IVoucherOrderService orders = mock(IVoucherOrderService.class);
  private final AssistantClaimController controller = new AssistantClaimController(browse, orders);

  @Test
  void invalidIdsCannotDispatchAnyTool() {
    assertFalse(controller.preview(0L, 1L).getSuccess());
    verifyNoInteractions(browse);
  }

  @Test
  void mismatchedShopCannotSupplyPreview() {
    when(browse.preview(1L, 12L)).thenReturn(Result.fail("wrong shop"));
    assertFalse(controller.preview(1L, 12L).getSuccess());
    verifyNoInteractions(orders);
  }

  @Test
  void ticketAndRetryRequireAnAvailableExactVoucher() {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("voucherId", "21");
    row.put("shopId", "1");
    row.put("type", 0);
    row.put("termsFingerprint", "terms");
    row.put("availableAtQuery", true);
    when(browse.preview(1L, 21L)).thenReturn(Result.ok(row));
    when(orders.issueClaimTicket(eq(21L), eq(0), eq("terms"))).thenReturn("500");
    when(orders.canRetryClaim(500L, 21L, 0, "terms")).thenReturn(true);
    assertEquals("500", controller.ticket(1L, 21L).getData().get("claimId"));
    assertFalse(controller.preview(1L, 21L).getData().containsKey("claimId"));
    assertTrue((Boolean) controller.retryEligibility(1L, 21L, 500L).getData().get("retryable"));
    row.put("availableAtQuery", false);
    assertFalse(controller.ticket(1L, 21L).getData().containsKey("claimId"));
    assertFalse((Boolean) controller.retryEligibility(1L, 21L, 500L).getData().get("retryable"));
  }

  @Test
  void uncertainAdmissionRemainsAnHttpFailureInsteadOfABusinessRejection() throws Exception {
    IVoucherOrderService orders = mock(IVoucherOrderService.class);
    when(orders.seckillVoucher(12L, 500L, null))
        .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "待核对"));
    when(orders.orderOrdinaryVoucher(12L, 500L, null)).thenThrow(new IllegalStateException());
    VoucherOrderController controller = new VoucherOrderController();
    ReflectionTestUtils.setField(controller, "voucherOrderService", orders);
    MockMvcBuilders.standaloneSetup(controller)
        .build()
        .perform(post("/voucher-order/seckill/12").param("claimId", "500"))
        .andExpect(status().isServiceUnavailable());
    MockMvcBuilders.standaloneSetup(controller)
        .build()
        .perform(post("/voucher-order/ordinary/12").param("claimId", "500"))
        .andExpect(status().isServiceUnavailable());
  }

}
