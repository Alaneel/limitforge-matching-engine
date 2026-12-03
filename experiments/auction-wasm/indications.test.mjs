// Integration contract: browser trace over the actual compiled Wasm versus a fresh Java-backed CLI run.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import "./bridge.js";
import "./receipt.js";
import "./indications.js";

const root = fileURLToPath(new URL("../../", import.meta.url));
const cli = fileURLToPath(new URL("./verify-receipt.mjs", import.meta.url));
const wasm = resolve(process.env.AUCTION_WASM || join(root, "target/auction-wasm/auction.wasm"));
const jar = resolve(process.env.AUCTION_JAR || join(root, "target/limitforge-engine-1.0.0.jar"));
const { instance } = await WebAssembly.instantiate(await readFile(wasm), {});
const clear = (orders, reference) => globalThis.LimitForgeWasm.runAuction(instance.exports, orders, reference);
const order = (side, price, quantity) => ({ side, price, quantity });
const row = (step, clearingPrice, matchedQuantity, imbalanceQuantity, imbalanceSide, reason) =>
  ({ step, clearingPrice, matchedQuantity, imbalanceQuantity, imbalanceSide, reason });

async function runCLI(t, receipt) {
  const dir = await mkdtemp(join(tmpdir(), "auction-indications-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  await writeFile(join(dir, "my auction.json"), receipt, { flag: "wx" });
  const result = spawnSync(process.execPath, [cli, "--indications", "my auction.json"], {
    cwd: dir, env: { ...process.env, AUCTION_JAR: jar }, encoding: "utf8", timeout: 60_000, maxBuffer: 1024 * 1024
  });
  if (result.error) throw result.error;
  assert.equal(result.signal, null);
  return result;
}

async function compare(t, orders, referencePrice = null) {
  const decision = clear(orders, referencePrice);
  const receipt = globalThis.LimitForgeReceipt.encode(orders, referencePrice, decision);
  const actualOrders = [];
  const steps = globalThis.LimitForgeIndications.trace(orders, referencePrice, (prefix, givenReference) => {
    // Prior hypothetical fills never consume the next prefix, and its reference isn't the prior step's winner.
    assert.equal(givenReference, referencePrice);
    actualOrders.push(structuredClone(prefix));
    return clear(prefix, givenReference);
  });
  assert.deepEqual(actualOrders, orders.map((_, i) => orders.slice(0, i + 1)));
  const result = await runCLI(t, receipt);
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stderr, "");
  const parsed = JSON.parse(result.stdout); // A trailing PASS line or other non-JSON output must fail.
  assert.deepEqual(parsed, { format: "limitforge.auction-indications/v1", referencePrice, steps });
  return { decision, steps: parsed.steps, receipt };
}

test("different arrival paths lead to the same full decision, without consuming earlier indicative fills", async t => {
  const a = order("SELL", "99.00", 40), b = order("BUY", "101.00", 100);
  const c = order("SELL", "100.00", 80), d = order("BUY", "100.00", 60);
  const original = await compare(t, [a, b, c, d]);
  const swapped = await compare(t, [a, b, d, c]);
  for (const [filename, expected] of [
    ["sell-third-receipt.json", original.receipt], ["buy-third-receipt.json", swapped.receipt]
  ]) {
    assert.deepEqual(await readFile(new URL("./examples/" + filename, import.meta.url)), Buffer.from(expected),
      filename + " must reproduce byte-for-byte from the documented order sequence and actual Wasm");
  }
  assert.deepEqual(original.decision, swapped.decision);
  const first = row(1, null, 0, null, null, "NO_CROSS");
  const second = row(2, "101.00", 40, 60, "BUY", "HIGHEST_PRICE");
  const final = row(4, "100.00", 120, 40, "BUY", "MAX_VOLUME");
  assert.deepEqual(original.steps, [first, second, row(3, "101.00", 100, 20, "SELL", "HIGHEST_PRICE"), final]);
  assert.deepEqual(swapped.steps, [first, second, row(3, "101.00", 40, 60, "BUY", "MIN_IMBALANCE"), final]);
});

test("reducing only the third sell from 80 to 60 changes the final winner from volume to imbalance", async t => {
  const { book, decision: baseline } = globalThis.LimitForgeReceipt.decode(
    await readFile(new URL("./examples/sell-third-receipt.json", import.meta.url), "utf8"));
  assert.equal(book.referencePrice, null);
  assert.deepEqual(book.orders[2], order("SELL", "100.00", 80));
  assert.deepEqual([baseline.clearingPrice, baseline.reason], ["100.00", "MAX_VOLUME"]);

  const orders = structuredClone(book.orders);
  orders[2].quantity = 60;
  const changed = await compare(t, orders, book.referencePrice);
  // Undo just that field in the produced receipt: every input must match the published example again.
  const replayBook = globalThis.LimitForgeReceipt.decode(changed.receipt).book;
  assert.equal(replayBook.orders[2].quantity, 60);
  replayBook.orders[2].quantity = 80;
  assert.deepEqual(replayBook, book);

  assert.deepEqual(changed.steps[2], row(3, "101.00", 100, 0, "NONE", "HIGHEST_PRICE"));
  assert.deepEqual(changed.steps[3], row(4, "101.00", 100, 0, "NONE", "MIN_IMBALANCE"));
  assert.equal(changed.decision.referencePrice, null);
  // The CLI verified the complete final Wasm decision against Java, including these losing and winning rows.
  assert.deepEqual(changed.decision.candidates.filter(c => ["100.00", "101.00"].includes(c.price)), [
    { price: "100.00", buyQuantity: 160, sellQuantity: 100, matchedQuantity: 100, imbalance: 60 },
    { price: "101.00", buyQuantity: 100, sellQuantity: 100, matchedQuantity: 100, imbalance: 0 }
  ]);
});

test("same price, paired shares and absolute excess do not identify the surplus side", async t => {
  const base = [order("BUY", "32.00", 100), order("SELL", "32.00", 100)];
  for (const side of ["BUY", "SELL"]) {
    const { steps } = await compare(t, [...base, order(side, "32.00", 20)]);
    assert.deepEqual(steps, [
      row(1, null, 0, null, null, "NO_CROSS"), // Not balanced: no winning price exists to evaluate.
      row(2, "32.00", 100, 0, "NONE", "ONLY_CANDIDATE"),
      row(3, "32.00", 100, 20, side, "ONLY_CANDIDATE")
    ]);
  }
});

test("each Java and Wasm prefix retains the fixed reference down to its 30th decimal", async t => {
  const below = "32.149999999999999999999999999999";
  const above = "32.150000000000000000000000000001";
  assert.equal(Number(below), Number(above), "only the precision witness is coerced, never the receipt");
  const orders = [order("SELL", "31.90", 200), order("BUY", "32.40", 200), order("BUY", "32.40", 1)];
  for (const [reference, winner] of [[below, "31.90"], [above, "32.40"]]) {
    const { steps } = await compare(t, orders, reference);
    assert.deepEqual(steps, [row(1, null, 0, null, null, "NO_CROSS"),
      row(2, winner, 200, 0, "NONE", "NEAREST_REFERENCE"),
      row(3, winner, 200, 1, "BUY", "NEAREST_REFERENCE")]);
  }
});

test("an empty book yields no fictitious indication, even with a known reference", async t => {
  for (const reference of [null, "32.15"]) {
    assert.deepEqual((await compare(t, [], reference)).steps, []);
  }
});

test("all 64 admitted order prefixes fit a single bounded book", async t => {
  const orders = Array.from({ length: 64 }, (_, i) => order(i % 2 ? "BUY" : "SELL", "12.00", 1_000_000));
  const { steps } = await compare(t, orders);
  assert.equal(steps.length, 64);
  assert.deepEqual(steps[62], row(63, "12.00", 31_000_000, 1_000_000, "SELL", "ONLY_CANDIDATE"));
  assert.deepEqual(steps[63], row(64, "12.00", 32_000_000, 0, "NONE", "ONLY_CANDIDATE"));
});

test("a credible but changed final receipt is rejected before any indication output is published", async t => {
  const orders = [order("SELL", "99.00", 40), order("BUY", "101.00", 100)];
  const receipt = JSON.parse(globalThis.LimitForgeReceipt.encode(orders, null, clear(orders, null)));
  receipt.decision.clearingPrice = "99.00"; // Valid and in the book, but not the engine's winning price.
  const result = await runCLI(t, JSON.stringify(receipt));
  assert.notEqual(result.status, 0);
  assert.equal(result.stdout, "");
  assert.match(result.stderr, /\/decision\/clearingPrice/);
});
