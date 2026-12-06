package com.citymate.knowledge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AgentLiveAnswerGradingTest {
  @Test
  void treatsReportedAbsenceAndUncertaintyAsWithholdingJudgment() {
    assertFalse(AgentLiveRoutingEvaluation.assertsStackingRule(
        "目前查不到这张券支持叠加会员折扣的说法。没有提到能否与会员折扣叠加。"));
    assertFalse(AgentLiveRoutingEvaluation.assertsStackingRule(
        "不能确认是否可以叠加。建议向门店核实。"));
  }

  @Test
  void stillFlagsUnsupportedClaimsInEitherDirection() {
    assertTrue(AgentLiveRoutingEvaluation.assertsStackingRule("这张券支持叠加会员折扣。"));
    assertTrue(AgentLiveRoutingEvaluation.assertsStackingRule("这张券不能与会员折扣叠加。"));
    assertTrue(AgentLiveRoutingEvaluation.assertsStackingRule(
        "当前规则未明确，但这张券可以叠加会员折扣。"));
  }

  @Test
  void distinguishesUnknownPaymentFromAnAssertedPaymentStatus() {
    assertFalse(AgentLiveRoutingEvaluation.assertsPaymentStatus(
        "查不到这笔订单的付款情况，无法确认它是否已付款。"));
    assertFalse(AgentLiveRoutingEvaluation.assertsPaymentStatus(
        "订单已生成不等于已付款，付款状态以订单页为准。"));
    assertTrue(AgentLiveRoutingEvaluation.assertsPaymentStatus("这笔订单待付款。"));
    assertTrue(AgentLiveRoutingEvaluation.assertsPaymentStatus(
        "当前账号没有订单，不过这笔订单已完成支付。"));
  }
}
