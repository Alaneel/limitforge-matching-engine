// Frozen price discovery is invariant here; execution-row granularity is not.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import "./bridge.js";
import { parseJavaReport, requireExactJsonSupport } from "./java-oracle.mjs";

const root = fileURLToPath(new URL("../../", import.meta.url));
const jar = resolve(process.env.AUCTION_JAR || join(root, "target/limitforge-engine-1.0.0.jar"));
const wasm = resolve(process.env.AUCTION_WASM || join(root, "target/auction-wasm/auction.wasm"));
const baselineFile = fileURLToPath(new URL("./examples/order-split/baseline.json", import.meta.url));
const splitFile = fileURLToPath(new URL("./examples/order-split/split.json", import.meta.url));
const baseline = JSON.parse(await readFile(baselineFile, "utf8"));
const split = JSON.parse(await readFile(splitFile, "utf8"));

function aggregate(request) {
  const levels = new Map();
  for (const order of request.orders) {
    const key = order.side + ":" + globalThis.LimitForgeWasm.readPrice(order.price);
    levels.set(key, (levels.get(key) || 0) + order.quantity);
  }
  return [...levels].sort(([a], [b]) => a.localeCompare(b));
}

function explain(file, request) {
  const result = spawnSync("java", ["-jar", jar, "--explain-auctions", file], {
    cwd: root, encoding: "utf8", timeout: 30_000, maxBuffer: 1024 * 1024
  });
  if (result.error) throw result.error;
  assert.equal(result.signal, null, "Java must finish rather than be killed");
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stderr, "");
  return parseJavaReport(result.stdout, request.instruments);
}

test("the checked-in pair changes only one BUY into same-participant 60 + 40 orders", () => {
  assert.equal(baseline.orders.length, 2);
  const [buy, sell] = baseline.orders;
  assert.equal(buy.side, "BUY");
  assert.equal(sell.side, "SELL");
  for (const order of baseline.orders) {
    assert.equal(order.quantity, 100);
    assert.equal(order.price, "32.00");
    assert.equal(order.time, "09:29:00");
  }
  assert.deepEqual(baseline.orders.map(order => order.orderId), ["B1", "S1"]);
  const expectedSplit = structuredClone(baseline);
  expectedSplit.orders.splice(0, 1, { ...buy, quantity: 60 },
    { ...buy, orderId: "B2", quantity: 40 });
  assert.deepEqual(split, expectedSplit, "no participant, time, price, instrument or other request changes");
  assert.deepEqual(aggregate(split), aggregate(baseline), "the entire frozen aggregate must match");
});

test("actual Java decisions and positions match, execution rows differ, and actual Wasm confirms both decisions", async () => {
  requireExactJsonSupport();
  // Execute the committed files, not separately generated copies of their books.
  const before = explain(baselineFile, baseline);
  const after = explain(splitFile, split);
  for (const [name, actual] of [["baseline", before], ["split", after]]) {
    const saved = await readFile(new URL("./examples/order-split/" + name + "-report.json", import.meta.url), "utf8");
    assert.deepEqual(parseJavaReport(saved, baseline.instruments), actual, "published " + name + " report is stale");
  }
  const decision = { referencePrice: null, clearingPrice: "32.00", reason: "ONLY_CANDIDATE",
    candidates: [{ price: "32.00", buyQuantity: 100, sellQuantity: 100, matchedQuantity: 100, imbalance: 0 }] };
  assert.deepEqual(before.auctions, [{ phase: "OPEN", instrument: "SIA", decision }]);
  assert.deepEqual(after.auctions, before.auctions, "compare the complete evidence, not just the winner");
  const execution = { time: "09:30", instrument: "SIA", price: "32.00", quantity: 100,
    seller: "SELLER", buyer: "BUYER" };
  assert.deepEqual(before.simulation.executions, [execution]);
  assert.deepEqual(after.simulation.executions, [{ ...execution, quantity: 60 }, { ...execution, quantity: 40 }]);
  const positions = [{ clientId: "BUYER", instrument: "SIA", netPosition: 100 },
    { clientId: "SELLER", instrument: "SIA", netPosition: -100 }];
  for (const report of [before, after]) {
    assert.deepEqual(report.simulation.rejections, [], "all orders must be admitted");
    assert.deepEqual(report.simulation.positions, positions);
    assert.deepEqual(report.simulation.openPrices, { SIA: "32.00" });
    assert.deepEqual(report.simulation.closePrices, {});
    assert.equal(report.simulation.executions.reduce((total, fill) => total + fill.quantity, 0), 100);
  }
  assert.deepEqual({ ...after.simulation, executions: [] }, { ...before.simulation, executions: [] },
    "every non-execution simulation field remains identical in this example");

  const { instance } = await WebAssembly.instantiate(await readFile(wasm), {});
  for (const [request, report] of [[baseline, before], [split, after]]) {
    const orders = request.orders.map(({ side, price, quantity }) => ({ side, price, quantity }));
    assert.deepEqual(globalThis.LimitForgeWasm.runAuction(instance.exports, orders, null),
      report.auctions[0].decision, "Wasm confirms only the frozen auction decision, not Java executions");
  }
});
