import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import vm from "node:vm";
import "./bridge.js";

const { readPrice, runAuction } = globalThis.LimitForgeWasm;
const SCALE = 10n ** 30n;
const wasmPath = process.env.AUCTION_WASM || new URL("../../target/auction-wasm/auction.wasm", import.meta.url);
const { instance } = await WebAssembly.instantiate(await readFile(wasmPath), {});
const kernel = instance.exports;
const order = (side, price, quantity = 200) => ({ side, price, quantity });
const crossed = () => [order("BUY", "32.40"), order("SELL", "31.90")];

test("bridge is a frozen global API and also loads as an inline classic script", async () => {
  assert.ok(Object.isFrozen(globalThis.LimitForgeWasm));
  assert.deepEqual(Object.keys(globalThis.LimitForgeWasm), ["readPrice", "runAuction"]);
  const context = {};
  vm.runInNewContext(await readFile(new URL("./bridge.js", import.meta.url), "utf8"), context);
  assert.equal(context.LimitForgeWasm.readPrice("32.10"), 321n * SCALE / 10n);
  assert.ok(Object.isFrozen(context.LimitForgeWasm));
});

test("readPrice uses an exact 30-digit scale, including leading zeros and smallest price", () => {
  assert.equal(readPrice("32.1000"), 321n * SCALE / 10n);
  assert.equal(readPrice("00032.10"), readPrice("32.1"));
  assert.equal(readPrice("0.000000000000000000000000000001"), 1n);
  assert.equal(readPrice("999.999999999999999999999999999999"), 1000n * SCALE - 1n);
  assert.equal(readPrice("32.149999999999999999999999999999"), readPrice("32.15") - 1n);
  assert.equal(readPrice("32.150000000000000000000000000001"), readPrice("32.15") + 1n);
});

test("invalid price forms are rejected rather than rounded or coerced", () => {
  for (const price of [null, undefined, 32.1, NaN, Infinity, 1n, {}, [], new String("32.10"),
    "", "0", "0.00", "00.000", "-1", "+1", ".1", "1.", "1e2", "1E-2", "0x20",
    " 1", "1 ", "1\n", "1\r\n", "1\u2028", "1000", "0001000.00", "1.1234567890123456789012345678901"]) {
    assert.throws(() => readPrice(price), undefined, String(price));
  }
});

test("all inputs, including a bad final order or reference, are rejected before any WASM call", () => {
  let calls = 0;
  const untouched = new Proxy({}, { get() { calls++; throw new Error("WASM must not be touched"); } });
  const badBooks = [null, {}, new Array(1), Array.from({ length: 65 }, () => order("BUY", "1")),
    [null], [order("buy", "1")], [order("BUY", "1", 0)], [order("BUY", "1", -1)],
    [order("BUY", "1", 1.5)], [order("BUY", "1", "1")], [order("BUY", "1", true)],
    [order("BUY", "1", 1000001)], [order("BUY", "1", Infinity)],
    [order("BUY", "1"), order("SELL", "1e1")]];
  for (const book of badBooks) assert.throws(() => runAuction(untouched, book));
  for (const reference of ["0", "32.15 ", ".1", 32.15, {}]) {
    assert.throws(() => runAuction(untouched, crossed(), reference));
  }
  assert.equal(calls, 0);
});

test("empty and one-sided books return exact non-clearing decisions", () => {
  assert.deepEqual(runAuction(kernel, []), {
    referencePrice: null, clearingPrice: null, reason: "NO_LIMIT_PRICE", candidates: []
  });
  assert.deepEqual(runAuction(kernel, [order("BUY", "0001.0000", 2)], "01.000"), {
    referencePrice: "1.00", clearingPrice: null, reason: "NO_CROSS",
    candidates: [{ price: "1.00", buyQuantity: 2, sellQuantity: 0, matchedQuantity: 0, imbalance: 2 }]
  });
});

test("numeric-equivalent prices collapse and normalize only for display", () => {
  const book = [order("BUY", "00032.10000", 100), order("SELL", "32.1", 200)];
  const before = JSON.stringify(book);
  assert.deepEqual(runAuction(kernel, book, "32.100000"), {
    referencePrice: "32.10", clearingPrice: "32.10", reason: "ONLY_CANDIDATE",
    candidates: [{ price: "32.10", buyQuantity: 100, sellQuantity: 200, matchedQuantity: 100, imbalance: 100 }]
  });
  assert.equal(JSON.stringify(book), before);
});

test("signed i64 low words round-trip through BigInt.asUintN", () => {
  const result = runAuction(kernel, [order("BUY", "2.00", 1), order("SELL", "2", 1)]);
  assert.ok(kernel.price_lo(0) < 0n, "the real ABI must exercise a signed low word");
  assert.equal(result.clearingPrice, "2.00");
  assert.equal(result.candidates[0].price, "2.00");
});

test("one-unit midpoint differences select opposite winners without Number prices", () => {
  for (const [reference, winner] of [
    ["32.149999999999999999999999999999", "31.90"],
    ["32.150000000000000000000000000001", "32.40"]
  ]) {
    const result = runAuction(kernel, crossed(), reference);
    assert.equal(result.referencePrice, reference);
    assert.equal(result.clearingPrice, winner);
    assert.equal(result.reason, "NEAREST_REFERENCE");
    assert.deepEqual(result.candidates, [
      { price: "31.90", buyQuantity: 200, sellQuantity: 200, matchedQuantity: 200, imbalance: 0 },
      { price: "32.40", buyQuantity: 200, sellQuantity: 200, matchedQuantity: 200, imbalance: 0 }
    ]);
  }
});

test("kernel reason codes cover volume, imbalance, final tie-break and no-cross", () => {
  const volume = runAuction(kernel, ["31", "32", "33"].flatMap(price =>
    [order("BUY", price, 100), order("SELL", price, 100)]));
  assert.equal(volume.reason, "MAX_VOLUME");
  assert.equal(volume.clearingPrice, "32.00");
  const imbalance = runAuction(kernel, [order("BUY", "31", 100), order("BUY", "32", 200), order("SELL", "31", 200)]);
  assert.equal(imbalance.reason, "MIN_IMBALANCE");
  assert.equal(imbalance.clearingPrice, "32.00");
  for (const reference of [null, "32.1500"]) {
    const tie = runAuction(kernel, crossed(), reference);
    assert.equal(tie.reason, "HIGHEST_PRICE");
    assert.equal(tie.clearingPrice, "32.40");
  }
  const noCross = runAuction(kernel, [order("BUY", "31.90"), order("SELL", "32.40")]);
  assert.equal(noCross.reason, "NO_CROSS");
  assert.equal(noCross.clearingPrice, null);
});

test("64 orders at the quantity limit stay exact JS integer quantities", () => {
  const result = runAuction(kernel, Array.from({ length: 64 }, () => order("BUY", "1", 1000000)));
  assert.deepEqual(result.candidates, [
    { price: "1.00", buyQuantity: 64000000, sellQuantity: 0, matchedQuantity: 0, imbalance: 64000000 }
  ]);
});

test("repeated calls reset all kernel state, including a prior reference and winner", () => {
  assert.equal(runAuction(kernel, crossed(), "32.30").clearingPrice, "32.40");
  assert.deepEqual(runAuction(kernel, [order("SELL", "3", 1)]), {
    referencePrice: null, clearingPrice: null, reason: "NO_CROSS",
    candidates: [{ price: "3.00", buyQuantity: 0, sellQuantity: 1, matchedQuantity: 0, imbalance: 1 }]
  });
  assert.deepEqual(runAuction(kernel, [], "0032.15000"), {
    referencePrice: "32.15", clearingPrice: null, reason: "NO_LIMIT_PRICE", candidates: []
  });
});
