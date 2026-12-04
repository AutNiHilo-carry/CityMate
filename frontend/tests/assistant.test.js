import test from "node:test";
import assert from "node:assert/strict";
import { questionBody, sourcePath, answerState, observationCards, claimPreview, orderState } from "../scripts/assistant-helpers.js";
import { assistantPage } from "../scripts/assistant.js";

const card = { shopId: "4", voucherId: "10" };
const preview = { shopId: "4", voucherId: "10", type: 0, title: "演示券", rules: "仅演示",
  payCents: 500, valueCents: 1000, availableAtQuery: true };
const ticket = { ...preview, claimId: "9223372036854775807" };
function claimVm(api) {
  const vm = { ...assistantPage.data(), user: { id: "1" }, userReady: true, destroyed: false, api, claimSession: 0, claimTimers: new Map() };
  for (const name of ["prepareClaim", "confirmClaim", "refreshClaim", "recordClaim", "retryClaim"]) vm[name] = assistantPage.methods[name].bind(vm);
  return vm;
}

test("claim preview validates identity, types and monetary units", () => {
  assert.equal(claimPreview(preview, card).payCents, 500);
  assert.throws(() => claimPreview({ ...preview, voucherId: "11" }, card));
  assert.throws(() => claimPreview({ ...preview, payCents: "500" }, card));
  assert.throws(() => claimPreview({ ...preview, type: 8 }, card));
  assert.match(orderState(1), /待支付/);
  assert.match(orderState(2), /不代表真实收款/);
});

test("opening a candidate only previews and never submits a claim", async () => {
  const calls = [];
  const vm = claimVm(async (path, options) => { calls.push({ path, options }); return { data: preview }; });
  await vm.prepareClaim(card);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].path, "/assistant/claim-preview");
  assert.equal(calls[0].options.method, undefined);
  assert.equal(vm.claimDialog.preview.payCents, 500);
});

test("changed rules require another confirmation without sending POST", async () => {
  const calls = [];
  const vm = claimVm(async (path, options) => { calls.push({ path, options }); return { data: { ...preview, payCents: 600 } }; });
  vm.claimDialog = { card, preview, owner: "1", error: "" };
  await vm.confirmClaim();
  assert.match(vm.claimDialog.error, /已变化/);
  assert.equal(calls.filter(row => row.path.startsWith("/voucher-order/")).length, 0);
});

test("explicit confirmation sends one POST and reads an unpaid order", async () => {
  const calls = [];
  const vm = claimVm(async (path, options) => {
    calls.push({ path, options });
    return { data: path === "/assistant/claim-ticket" ? ticket : options?.method === "POST" ? ticket.claimId : { status: 1 } };
  });
  vm.claimDialog = { card, preview, owner: "1", error: "" };
  await vm.confirmClaim();
  assert.equal(calls.filter(row => row.path.startsWith("/voucher-order/") && row.options?.method === "POST").length, 1);
  assert.equal(calls[1].path, "/voucher-order/ordinary/10");
  assert.deepEqual(calls[1].options.params, { claimId: ticket.claimId });
  assert.equal(vm.claimResults[0].orderId, "9223372036854775807");
  assert.match(vm.claimResults[0].text, /待支付/);
  assert.equal(vm.claimDialog, null);
});

test("a timed out submission stays uncertain and is never automatically retried", async () => {
  const calls = [];
  const vm = claimVm(async (path, options) => {
    calls.push({ path, options });
    if (path === "/assistant/claim-ticket") return { data: ticket };
    if (options?.method === "POST") throw new Error("timeout");
    return { data: null };
  });
  vm.claimDialog = { card, preview, owner: "1", error: "" };
  await vm.confirmClaim();
  assert.equal(vm.claimResults[0].uncertain, true);
  await vm.prepareClaim(card);
  await vm.refreshClaim(vm.claimResults[0]);
  assert.equal(calls.filter(row => row.path.startsWith("/voucher-order/") && row.options?.method === "POST").length, 1);
  assert.equal(calls.at(-1).path, "/voucher-order/" + ticket.claimId);
  assert.deepEqual(calls.at(-1).options.params, { claim: true });
  assert.equal(vm.claimResults[0].uncertain, true);
});

test("seckill SUCCESS is described as persisted rather than paid", async () => {
  const vm = claimVm(async () => ({ data: { state: "SUCCESS" } }));
  vm.claimResults = [{ orderId: "123", voucherId: "10", type: 1, owner: "1", pending: true, attempts: 0, checking: false }];
  await vm.refreshClaim(vm.claimResults[0]);
  assert.match(vm.claimResults[0].text, /不表示已付款/);
  assert.equal(vm.claimResults[0].pending, false);
});

test("an explicit business rejection stays rejected rather than claiming acceptance", async () => {
  const vm = claimVm(async (path, options) => {
    if (path === "/assistant/claim-ticket") return { data: ticket };
    if (options?.method === "POST") { const error = new Error("库存不足"); error.status = 200; throw error; }
    return { data: preview };
  });
  vm.claimDialog = { card, preview, owner: "1", error: "" };
  await vm.confirmClaim();
  assert.equal(vm.claimResults.length, 0);
  assert.equal(vm.claimDialog.error, "库存不足");
});

test("switching identity during preview cannot create a confirmation for another user", async () => {
  let release;
  const vm = claimVm(() => new Promise(resolve => { release = resolve; }));
  const pending = vm.prepareClaim(card);
  vm.user = { id: "2" };
  release({ data: preview });
  await pending;
  assert.equal(vm.claimDialog, null);
});

test("double clicking confirm cannot submit twice while the fresh check is pending", async () => {
  let release;
  let checks = 0;
  const vm = claimVm(() => { checks++; return new Promise(resolve => { release = resolve; }); });
  vm.claimDialog = { card, preview, owner: "1", error: "" };
  const first = vm.confirmClaim();
  await vm.confirmClaim();
  assert.equal(checks, 1);
  release({ data: { ...preview, availableAtQuery: false } });
  await first;
  assert.match(vm.claimDialog.error, /不可领取/);
  assert.equal(vm.claimResults.length, 0);
});

test("automatic seckill polling stops after the tenth observation without resubmitting", async () => {
  let reads = 0;
  const vm = claimVm(async (path, options) => {
    reads++; assert.equal(options.method, undefined); return { data: { state: "PROCESSING" } };
  });
  vm.claimResults = [{ orderId: "123", voucherId: "10", type: 1, owner: "1", pending: true,
    attempts: 9, checking: false }];
  await vm.refreshClaim(vm.claimResults[0]);
  assert.equal(reads, 1);
  assert.equal(vm.claimResults[0].attempts, 10);
  assert.equal(vm.claimTimers.size, 0);
  assert.match(vm.claimResults[0].text, /仍在处理中/);
});

test("agent mode chooses read-only endpoint and retry retains its original mode", async () => {
  const calls = [];
  const vm = { ...assistantPage.data(), user: { id: "1" }, userReady: true,
    requestSequence: 0, scrollToLatest() {}, api: async (path, options) => {
      calls.push({ path, options });
      return { data: { mode: "SINGLE_READ_ONLY_AGENT", status: "NEEDS_CLARIFICATION",
        answered: false, answer: "请补充商圈", sources: [], steps: [{ tool: "listAreas", status: "OK" }] } };
    } };
  const body = { query: "附近有什么店", limit: 3, shopId: "10" };
  await assistantPage.methods.send.call(vm, body, "店铺10", "agent");
  assert.equal(calls[0].path, "/agent/query");
  assert.equal(calls[0].options.body.limit, undefined);
  assert.equal(body.limit, 3);
  assert.equal(vm.messages[0].mode, "agent");
  assert.equal(vm.messages[0].state.answered, false);
  assert.equal(vm.messages[0].steps.length, 1);
  assert.match(vm.messages[0].notice, /没有.*领取/);
  vm.mode = "rules";
  const original = vm.messages[0];
  await assistantPage.methods.send.call(vm, original.body, original.scope, original.mode);
  assert.equal(calls[1].path, "/agent/query");
});

test("agent labels distinguish successful queries from limits and clarification", () => {
  assert.equal(answerState({ mode: "SINGLE_READ_ONLY_AGENT", status: "ANSWERED", answered: true }).label, "已为你查询");
  for (const status of ["NEEDS_CLARIFICATION", "STEP_LIMIT", "CONTEXT_LIMIT"]) {
    assert.equal(answerState({ status }).answered, false);
    assert.equal(answerState({ status }).retry, false);
  }
  assert.equal(assistantPage.methods.toolLabel("claimVoucher"), "查询资料");
  assert.ok(!assistantPage.template.includes("v-html"));
});

test("business cards use whitelisted observations with exact IDs and monetary units", () => {
  const observations = [{ tool: "searchShops", result: { status: "OK", data: { items: [
    { shopId: "9223372036854775807", name: "火锅", avgPriceYuan: 50, area: "武林" },
    { shopId: "javascript:evil", name: "不能跳转" }] } } },
  { tool: "listShopVouchers", result: { status: "OK", data: { items: [
    { shopId: "10", voucherId: "17", title: "代金券", payCents: 1299 }] } } }];
  const cards = observationCards(observations);
  assert.equal(cards.length, 2);
  assert.equal(cards[0].href, "/shop-detail.html?id=9223372036854775807");
  assert.equal(cards[0].price, "人均约 ¥50");
  assert.equal(cards[1].price, "券价 ¥12.99");
  assert.deepEqual(observationCards([{ tool: "claimVoucher", result: observations[0].result }]), []);
  assert.deepEqual(observationCards([{ ...observations[0], result: { status: "UNAVAILABLE" } }]), []);
});

test("questions preserve long business IDs and reject malformed or oversized scopes", () => {
  assert.deepEqual(questionBody("  券的规则  ", "9223372036854775807", "17"),
    { query: "券的规则", limit: 3, shopId: "9223372036854775807", voucherId: "17" });
  assert.deepEqual(questionBody("平台规则"), { query: "平台规则", limit: 3 });
  for (const value of ["0", "-1", "1.2", "1e5", "1&userId=7", "9223372036854775808"]) {
    assert.throws(() => questionBody("查询规则", value));
  }
  assert.throws(() => questionBody(" "));
  assert.throws(() => questionBody("字".repeat(201)));
});

test("source links are built from known identifiers and never from model URLs", () => {
  assert.equal(sourcePath({ sourceKey: "platform-faq", version: 4,
    sourceUrl: "javascript:alert(1)" }), "/knowledge/sources/platform-faq?version=4");
  for (const source of [null, { sourceKey: "../admin", version: 1 },
    { sourceKey: "x?user=1", version: 1 }, { sourceKey: "x", version: 0 },
    { sourceKey: "x", version: "2" }, { sourceKey: "https://evil.test", version: 1 }]) {
    assert.equal(sourcePath(source), "");
  }
});

test("business success alone never renders a generated answer as successful", () => {
  assert.equal(answerState({ status: "MODEL_NOT_CONFIGURED", answered: false }).answered, false);
  assert.equal(answerState({ status: "ANSWERED", answered: false }).answered, false);
  assert.equal(answerState({ status: "ANSWERED", answered: true }).answered, true);
  assert.equal(answerState({ status: "NO_EVIDENCE" }).retry, false);
  assert.equal(answerState({ status: "STALE_EVIDENCE" }).retry, true);
  assert.equal(answerState({ status: "MODEL_TIMEOUT" }).retry, true);
});

test("a pending question prevents duplicate requests and retains the original scope", async () => {
  let release;
  let calls = 0;
  const pending = new Promise((resolve) => { release = resolve; });
  const vm = { ...assistantPage.data(), user: { id: "1" }, userReady: true,
    requestSequence: 0, destroyed: false, scrollToLatest() {},
    api: async () => { calls++; return pending; } };
  const send = assistantPage.methods.send.bind(vm);
  const first = send({ query: "付款状态", limit: 3 }, "平台规则");
  await send({ query: "重复提问", limit: 3 }, "其他店铺");
  assert.equal(calls, 1);
  release({ data: { status: "ANSWERED", answered: true, answer: "<img onerror=alert(1)>", sources: [] } });
  await first;
  assert.equal(vm.messages[0].scope, "平台规则");
  assert.equal(vm.messages[0].answer, "<img onerror=alert(1)>");
  assert.equal(vm.busy, false);
});

test("temporary support check failures offer retry while insufficient evidence prompts follow-up", async () => {
  const vm = { ...assistantPage.data(), user: { id: "1" }, userReady: true,
    requestSequence: 0, scrollToLatest() {} };
  const body = { query: "优惠券哪里能用", shopId: "10" };
  for (const mode of ["agent", "rules"]) {
    for (const status of ["SUPPORT_CHECK_UNAVAILABLE", "INSUFFICIENT_EVIDENCE"]) {
      vm.api = async (path) => {
        assert.equal(path, mode === "agent" ? "/agent/query" : "/knowledge/answer");
        return { data: { status, answered: false, sources: [] } };
      };
      await assistantPage.methods.send.call(vm, body, "店铺10", mode);
      const message = vm.messages.at(-1);
      const unavailable = status === "SUPPORT_CHECK_UNAVAILABLE";
      assert.equal(message.state.label, unavailable ? "暂时无法核对回答" : "现有资料不足");
      assert.equal(message.state.retry, unavailable);
      assert.equal(message.canFollowUp, !unavailable);
      assert.equal(message.state.answered, false);
      assert.deepEqual(message.body, body);
      assert.equal(message.mode, mode);
    }
  }
});

test("older voucher responses cannot replace the currently selected shop", async () => {
  let release;
  const vm = { ...assistantPage.data(), shopId: "1", voucherSequence: 0,
    api: () => new Promise((resolve) => { release = resolve; }) };
  const change = assistantPage.methods.changeShop.bind(vm);
  const pending = change();
  vm.shopId = "";
  await change();
  release({ data: [{ id: "9", status: 1 }] });
  await pending;
  assert.deepEqual(vm.vouchers, []);
  assert.equal(vm.voucherBusy, false);
});

test("failure restores controls and keeps a retry tied to the exact original question", async () => {
  const vm = { ...assistantPage.data(), user: { id: "1" }, userReady: true,
    requestSequence: 0, scrollToLatest() {}, api: async () => { throw new Error("请求超时"); } };
  const body = { query: "是否付款", limit: 3, shopId: "10" };
  await assistantPage.methods.send.call(vm, body, "店铺10");
  assert.equal(vm.busy, false);
  assert.equal(vm.messages[0].state.retry, true);
  assert.deepEqual(vm.messages[0].body, body);
  assert.equal(vm.messages[0].answer, "请求超时");
});

test("previewing another coupon preserves the first pending claim and still blocks its duplicate submission", async () => {
  const calls = [];
  const vm = claimVm(async (path, options) => {
    calls.push(path);
    return { data: { ...preview, voucherId: options.params.voucherId } };
  });
  const pending = { voucherId: "10", owner: "1", pending: true };
  vm.recordClaim(pending);
  await vm.prepareClaim({ ...card, voucherId: "11" });
  assert.equal(vm.claimDialog.preview.voucherId, "11");
  assert.equal(vm.claimResults[0], pending);
  await vm.prepareClaim(card);
  assert.equal(calls.length, 1);
});

test("an uncertain ordinary claim resolves its confirmation number to the reused order", async () => {
  const original = "9223372036854775806";
  const calls = [];
  const vm = claimVm(async (path, options) => {
    calls.push({ path, params: options.params });
    return { data: { id: original, status: 2 } };
  });
  const result = {
    voucherId: "10", type: 0, owner: "1", orderId: ticket.claimId, uncertain: true, resolveClaim: true,
  };
  vm.recordClaim(result);
  await vm.refreshClaim(result);
  assert.equal(result.uncertain, false);
  assert.equal(result.orderId, original);
  await vm.refreshClaim(result);
  assert.deepEqual(calls, [
    { path: "/voucher-order/" + ticket.claimId, params: { claim: true } },
    { path: "/voucher-order/" + original, params: undefined },
  ]);
});

test("a failed preview for another coupon cannot leave the first coupon confirmable", async () => {
  const vm = claimVm(async (path, options) => {
    if (options.params.voucherId === "11") throw new Error("这张券无法核对");
    return { data: preview };
  });
  await vm.prepareClaim(card);
  await vm.prepareClaim({ ...card, voucherId: "11" });
  assert.equal(vm.claimDialog, null);
  assert.match(vm.formError, /无法核对/);
});

test("an old preview cannot overwrite the current action after returning to the same account", async () => {
  let oldReply;
  const vm = claimVm(async () => new Promise(resolve => { oldReply = resolve; }));
  const first = vm.prepareClaim(card);
  vm.claimSession += 2;
  vm.claimBusy = true;
  oldReply({ data: preview });
  await first;
  assert.equal(vm.claimDialog, null);
  assert.equal(vm.claimBusy, true);
});

test("a transient seckill status error reschedules only the bounded status read", async () => {
  const reads = [];
  const vm = claimVm(async (path, options) => {
    reads.push({ path, method: options.method });
    throw Object.assign(new Error("temporary"), { status: 503 });
  });
  const claim = { orderId: "123", voucherId: "10", type: 1, owner: "1", pending: true,
    attempts: 8, checking: false };
  vm.recordClaim(claim);
  await vm.refreshClaim(claim);
  try {
    assert.equal(vm.claimTimers.has(claim), true);
    assert.equal(claim.attempts, 9);
    await vm.refreshClaim(claim);
    assert.equal(vm.claimTimers.has(claim), false);
    assert.deepEqual(reads, Array(2).fill({ path: "/voucher-order/requests/123", method: undefined }));
  } finally {
    vm.claimTimers.forEach(timer => clearTimeout(timer));
  }
});

test("a seckill admission failure with an unknown result retains the exact reservation ID", async () => {
  const calls = [];
  const vm = claimVm(async (path, options) => {
    calls.push({ path, options });
    if (path === "/assistant/claim-ticket") return { data: { ...ticket, type: 1 } };
    if (options.method === "POST") throw Object.assign(new Error("unknown"), { status: 503 });
    return { data: { state: "SUCCESS", order_id: "9223372036854775806" } };
  });
  vm.claimDialog = { card, preview: { ...preview, type: 1 }, owner: "1", error: "" };
  await vm.confirmClaim();
  const attempt = vm.claimResults[0];
  assert.equal(attempt.uncertain, true);
  assert.equal(attempt.orderId, ticket.claimId);
  await vm.refreshClaim(attempt);
  assert.equal(attempt.uncertain, false);
  assert.equal(attempt.orderId, "9223372036854775806");
  assert.equal(calls.at(-1).path, "/voucher-order/requests/" + ticket.claimId);
  assert.deepEqual(calls.at(-1).options.params, { claim: true });
  assert.equal(calls.filter(({ path, options }) =>
    path.startsWith("/voucher-order/") && options.method === "POST").length, 1);
});

test("a reload restores only the account's original claim and manual retry checks it first", async () => {
  const storage = new Map();
  const previous = Object.getOwnPropertyDescriptor(globalThis, "sessionStorage");
  Object.defineProperty(globalThis, "sessionStorage", { configurable: true, value: {
    getItem: key => storage.get(key),
    setItem: (key, value) => storage.set(key, value),
  } });
  try {
    const calls = [];
    const vm = claimVm(async (path, options) => {
      calls.push({ path, options });
      if (path === "/assistant/claim-ticket") return { data: ticket };
      assert.equal(options.params.claimId, ticket.claimId);
      assert.match(storage.get("citymate:assistant-claims:1"), new RegExp(ticket.claimId));
      throw new Error("connection dropped before the response");
    });
    vm.claimDialog = { card, preview, owner: "1", error: "" };
    await vm.confirmClaim();
    assert.equal(calls.length, 2);

    const reloaded = claimVm(async (path, options) => {
      calls.push({ path, options });
      if (path === "/assistant/claim-retry") return { data: { retryable: true } };
      if (options.method === "POST") return { data: ticket.claimId };
      if (options.params?.claim) throw Object.assign(new Error("not found"), { status: 200 });
      return { data: { id: ticket.claimId, status: 1 } };
    });
    reloaded.findShops = () => {};
    assistantPage.created.call(reloaded);
    assert.equal(reloaded.claimResults[0].orderId, ticket.claimId);
    reloaded.user = { id: "2" };
    reloaded.clearSearchLocation = () => {};
    assistantPage.watch.user.call(reloaded, reloaded.user, { id: "1" });
    assert.deepEqual(reloaded.claimResults, []);
    reloaded.user = { id: "1" };
    assistantPage.watch.user.call(reloaded, reloaded.user, { id: "2" });
    await reloaded.retryClaim(reloaded.claimResults[0]);
    assert.deepEqual(calls.slice(2).map(row => row.path), [
      "/voucher-order/" + ticket.claimId, "/assistant/claim-retry",
      "/voucher-order/ordinary/10", "/voucher-order/" + ticket.claimId,
    ]);
    assert.equal(calls[4].options.params.claimId, ticket.claimId);
    assert.equal(reloaded.claimResults[0].uncertain, false);
    assert.equal(storage.get("citymate:assistant-claims:1"), "[]");
  } finally {
    if (previous) Object.defineProperty(globalThis, "sessionStorage", previous);
    else delete globalThis.sessionStorage;
  }
});
