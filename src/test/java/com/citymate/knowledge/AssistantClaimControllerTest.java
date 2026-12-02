package com.citymate.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.citymate.controller.AssistantClaimController;
import com.citymate.controller.VoucherOrderController;
import com.citymate.dto.QueryToolResult;
import com.citymate.service.IQueryToolService;
import com.citymate.service.IVoucherOrderService;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class AssistantClaimControllerTest {
  @Test
  void invalidIdsCannotDispatchAnyTool() {
    IQueryToolService tools = mock(IQueryToolService.class);
    assertFalse(
        new AssistantClaimController(tools, mock(IVoucherOrderService.class))
            .preview(0L, 1L)
            .getSuccess());
    verifyNoInteractions(tools);
  }

  @Test
  void differentShopCannotSupplyThePreviewAndNoWriteToolIsUsed() {
    IQueryToolService tools = mock(IQueryToolService.class);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("voucherId", "12");
    row.put("shopId", "2");
    when(tools.execute(eq("listShopVouchers"), anyMap()))
        .thenReturn(
            QueryToolResult.ok(
                "listShopVouchers",
                Collections.singletonMap("items", Collections.singletonList(row)),
                null));
    assertFalse(
        new AssistantClaimController(tools, mock(IVoucherOrderService.class))
            .preview(1L, 12L)
            .getSuccess());
  }

  @Test
  void ticketIsIssuedOnlyForAnAvailableCouponInTheRequestedShop() {
    IQueryToolService tools = mock(IQueryToolService.class);
    IVoucherOrderService orders = mock(IVoucherOrderService.class);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("voucherId", "12");
    row.put("shopId", "1");
    row.put("type", 0);
    row.put("availableAtQuery", true);
    when(tools.execute(eq("listShopVouchers"), anyMap()))
        .thenReturn(
            QueryToolResult.ok(
                "listShopVouchers",
                Collections.singletonMap("items", Collections.singletonList(row)),
                null));
    when(orders.issueClaimTicket(eq(12L), eq(0), anyString())).thenReturn("500");
    AssistantClaimController controller = new AssistantClaimController(tools, orders);
    assertEquals("500", controller.ticket(1L, 12L).getData().get("claimId"));
    assertFalse(controller.preview(1L, 12L).getData().containsKey("claimId"));
    row.put("availableAtQuery", false);
    assertFalse(controller.ticket(1L, 12L).getData().containsKey("claimId"));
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

  @Test
  void previewReturnsOnlyWhitelistedServerFields() {
    IQueryToolService tools = mock(IQueryToolService.class);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("voucherId", "12");
    row.put("shopId", "1");
    row.put("internalNote", "private");
    when(tools.execute(eq("listShopVouchers"), anyMap()))
        .thenReturn(
            QueryToolResult.ok(
                "listShopVouchers",
                Collections.singletonMap("items", Collections.singletonList(row)),
                null));
    Map<?, ?> data =
        (Map<?, ?>)
            new AssistantClaimController(tools, mock(IVoucherOrderService.class))
                .preview(1L, 12L)
                .getData();
    assertTrue(data.containsKey("observedAt"));
    assertFalse(data.containsKey("internalNote"));
  }
}
