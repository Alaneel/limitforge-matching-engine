import test from "node:test";
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import vm from "node:vm";
import "./bridge.js";
import "./receipt.js";

const codec = globalThis.LimitForgeReceipt;
const { runAuction } = globalThis.LimitForgeWasm;
const wasmPath = process.env.AUCTION_WASM || new URL("../../target/auction-wasm/auction.wasm", import.meta.url);
const { instance } = await WebAssembly.instantiate(await readFile(wasmPath), {});
const reference = "32.150000000000000000000000000001";
const book = () => [{ side: "BUY", price: "32.40", quantity: 200 }, { side: "SELL", price: "31.90", quantity: 200 }];
const clone = value => JSON.parse(JSON.stringify(value));
const receipt = () => {
  const orders = book();
  return codec.decode(codec.encode(orders, reference, runAuction(instance.exports, orders, reference)));
};
const atPointer = pointer => error => error instanceof Error && error.message.endsWith(" at " + pointer);

test("frozen global API loads as classic script after bridge and exports the byte bound", async () => {
  assert.ok(Object.isFrozen(codec));
  assert.equal(codec.MAX_BYTES, 65536);
  assert.deepEqual(Object.keys(codec), ["MAX_BYTES", "encode", "decode", "assertDecision"]);
  const context = { TextEncoder };
  for (const file of ["bridge.js", "receipt.js"]) {
    vm.runInNewContext(await readFile(new URL(file, import.meta.url), "utf8"), context);
  }
  assert.ok(Object.isFrozen(context.LimitForgeReceipt));
  assert.equal(context.LimitForgeReceipt.MAX_BYTES, codec.MAX_BYTES);
  assert.equal(context.LimitForgeReceipt.encode([], null, {
    referencePrice: null, clearingPrice: null, reason: "NO_LIMIT_PRICE", candidates: []
  }), codec.encode([], null, { referencePrice: null, clearingPrice: null, reason: "NO_LIMIT_PRICE", candidates: [] }));
});

test("real Wasm round-trip keeps exact prices, numeric quantities, and detached data", () => {
  const orders = book();
  const actual = runAuction(instance.exports, orders, reference);
  const untouched = clone({ orders, actual });
  const encoded = codec.encode(orders, reference, actual);
  assert.ok(encoded.endsWith("\n"));
  assert.ok(encoded.includes('\n  "format": "limitforge.auction-receipt/v1"'));
  const decoded = codec.decode(encoded);
  assert.deepEqual(decoded, { format: "limitforge.auction-receipt/v1",
    book: { orders, referencePrice: reference }, decision: actual });
  assert.equal(codec.assertDecision(decoded.decision, runAuction(instance.exports, decoded.book.orders, decoded.book.referencePrice)), undefined);
  assert.equal(typeof decoded.decision.candidates[0].buyQuantity, "number");
  decoded.book.orders[0].quantity = 1;
  decoded.decision.candidates[0].price = "1.00";
  assert.deepEqual({ orders, actual }, untouched);
});

test("reordered object keys and equivalent price spellings yield deterministic bytes", () => {
  const original = receipt();
  const reversed = value => {
    if (Array.isArray(value)) return value.map(reversed);
    if (value && typeof value === "object") return Object.fromEntries(Object.entries(value).reverse().map(([k, v]) => [k, reversed(v)]));
    return value;
  };
  const shuffled = reversed(original);
  shuffled.book.orders[0].price = "00032.4000";
  shuffled.decision.candidates[0].price = "031.90000";
  const normalized = codec.decode(JSON.stringify(shuffled));
  assert.equal(codec.encode(normalized.book.orders, normalized.book.referencePrice, normalized.decision),
    codec.encode(original.book.orders, original.book.referencePrice, original.decision));
  assert.doesNotThrow(() => codec.assertDecision(shuffled.decision, original.decision));
});

test("legal very long leading-zero input is normalized before export size checking", () => {
  const orders = [{ side: "BUY", price: "0".repeat(codec.MAX_BYTES * 2) + "32.4000", quantity: 1 }];
  const ref = "0".repeat(codec.MAX_BYTES * 2) + "32.150000000000000000000000000001";
  const actual = runAuction(instance.exports, orders, ref);
  const encoded = codec.encode(orders, ref, actual);
  assert.ok(new TextEncoder().encode(encoded).length < codec.MAX_BYTES);
  const decoded = codec.decode(encoded);
  assert.equal(decoded.book.orders[0].price, "32.40");
  assert.equal(decoded.book.referencePrice, reference);
  assert.equal(decoded.decision.referencePrice, reference);
});

test("one-unit precision changes are preserved and mismatch at the reference pointer", () => {
  const expected = receipt().decision;
  const below = "32.149999999999999999999999999999";
  const actual = runAuction(instance.exports, book(), below);
  assert.equal(expected.clearingPrice, "32.40");
  assert.equal(actual.clearingPrice, "31.90");
  assert.throws(() => codec.assertDecision(expected, actual), atPointer("/decision/referencePrice"));
  for (const value of ["0.000000000000000000000000000001", "999.999999999999999999999999999999"]) {
    const orders = [{ side: "BUY", price: value, quantity: 1 }];
    const decoded = codec.decode(codec.encode(orders, null, runAuction(instance.exports, orders)));
    assert.equal(decoded.book.orders[0].price, value);
    assert.equal(decoded.decision.candidates[0].price, value);
  }
});

test("unknown and missing fields reject at every schema object", () => {
  const mutations = [
    [r => { r.extra = 1; }, "/extra"],
    [r => { delete r.format; }, "/format"],
    [r => { r.format = "limitforge.auction-receipt/v2"; }, "/format"],
    [r => { r.book.extra = 1; }, "/book/extra"],
    [r => { delete r.book.referencePrice; }, "/book/referencePrice"],
    [r => { r.book.orders[0].orderId = "ignored"; }, "/book/orders/0/orderId"],
    [r => { delete r.book.orders[0].price; }, "/book/orders/0/price"],
    [r => { r.decision.extra = 1; }, "/decision/extra"],
    [r => { delete r.decision.clearingPrice; }, "/decision/clearingPrice"],
    [r => { r.decision.candidates[0].extra = 1; }, "/decision/candidates/0/extra"],
    [r => { delete r.decision.candidates[0].imbalance; }, "/decision/candidates/0/imbalance"]
  ];
  for (const [mutate, path] of mutations) {
    const data = receipt();
    mutate(data);
    assert.throws(() => codec.decode(JSON.stringify(data)), atPointer(path));
  }
});

test("wrong types, precision, integer bounds and sparse or oversized arrays reject", () => {
  const cases = [
    [r => { r.book.orders[0].side = "buy"; }, "/book/orders/0/side"],
    [r => { r.book.orders[0].price = 32; }, "/book/orders/0/price"],
    [r => { r.book.orders[0].price = "1e2"; }, "/book/orders/0/price"],
    [r => { r.book.orders[0].price = "1.1234567890123456789012345678901"; }, "/book/orders/0/price"],
    [r => { r.book.referencePrice = "0"; }, "/book/referencePrice"],
    [r => { r.book.orders[0].quantity = "200"; }, "/book/orders/0/quantity"],
    [r => { r.book.orders[0].quantity = 0; }, "/book/orders/0/quantity"],
    [r => { r.book.orders[0].quantity = 1000001; }, "/book/orders/0/quantity"],
    [r => { r.decision.candidates[0].buyQuantity = true; }, "/decision/candidates/0/buyQuantity"],
    [r => { r.decision.candidates[0].imbalance = 64000001; }, "/decision/candidates/0/imbalance"],
    [r => { r.decision.reason = "guessed"; }, "/decision/reason"],
    [r => { r.book.orders = Array(65).fill(r.book.orders[0]); }, "/book/orders"],
    [r => { r.decision.candidates = Array(65).fill(r.decision.candidates[0]); }, "/decision/candidates"]
  ];
  for (const [mutate, path] of cases) {
    const data = receipt();
    mutate(data);
    assert.throws(() => codec.decode(JSON.stringify(data)), atPointer(path));
  }
  assert.throws(() => codec.encode(new Array(1), null, runAuction(instance.exports, [])), atPointer("/book/orders/0"));
});

test("schema-valid tampering requires a fresh engine comparison with precise first pointers", () => {
  const original = receipt();
  const edits = [
    [d => { d.clearingPrice = "31.90"; }, "/decision/clearingPrice"],
    [d => { d.reason = "HIGHEST_PRICE"; }, "/decision/reason"],
    [d => { d.candidates[0].buyQuantity = 199; }, "/decision/candidates/0/buyQuantity"],
    [d => { d.candidates[0].matchedQuantity = 199; }, "/decision/candidates/0/matchedQuantity"],
    [d => { d.candidates[1].imbalance = 1; }, "/decision/candidates/1/imbalance"],
    [d => { d.candidates.reverse(); }, "/decision/candidates/0/price"],
    [d => { d.candidates.pop(); }, "/decision/candidates/1"]
  ];
  for (const [edit, path] of edits) {
    const data = clone(original);
    edit(data.decision);
    const decoded = codec.decode(JSON.stringify(data));
    const actual = runAuction(instance.exports, decoded.book.orders, decoded.book.referencePrice);
    assert.throws(() => codec.assertDecision(decoded.decision, actual), atPointer(path));
  }
});

test("empty, one-sided and maximum-size legal books round-trip without an arithmetic oracle", () => {
  for (const orders of [[], [{ side: "SELL", price: "2.00", quantity: 1 }],
    Array.from({ length: 64 }, (_, index) => ({ side: index % 2 ? "BUY" : "SELL", price: String(index + 1), quantity: 1000000 }))]) {
    const actual = runAuction(instance.exports, orders);
    const decoded = codec.decode(codec.encode(orders, null, actual));
    codec.assertDecision(decoded.decision, actual);
    assert.ok(new TextEncoder().encode(codec.encode(decoded.book.orders, null, decoded.decision)).length < codec.MAX_BYTES);
  }
});

test("UTF-8 byte limit, malformed JSON and duplicate or escaped-duplicate members reject", () => {
  assert.throws(() => codec.decode(" ".repeat(codec.MAX_BYTES + 1)), /MAX_BYTES=65536/);
  const multibyte = "é".repeat(codec.MAX_BYTES / 2 + 1);
  assert.ok(multibyte.length < codec.MAX_BYTES);
  assert.throws(() => codec.decode(multibyte), /MAX_BYTES=65536/);
  assert.throws(() => codec.decode("{"), /Invalid receipt JSON/);
  assert.throws(() => codec.decode({}), /Receipt text must be a string/);
  const text = codec.encode([], null, runAuction(instance.exports, []));
  const exactLimit = text + " ".repeat(codec.MAX_BYTES - new TextEncoder().encode(text).length);
  assert.doesNotThrow(() => codec.decode(exactLimit));
  assert.throws(() => codec.decode(exactLimit + " "), /MAX_BYTES=65536/);
  assert.throws(() => codec.decode(text.replace('"format":', '"format":"discarded", "format":')), /Duplicate JSON member/);
  assert.throws(() => codec.decode(text.replace('"reason":', '"reason":"discarded", "rea\\u0073on":')), /Duplicate JSON member/);
});

test("quantity token validation rejects fractional rounding, exponent notation and negative zero", () => {
  const original = receipt();
  const text = codec.encode(original.book.orders, original.book.referencePrice, original.decision);
  for (const token of ["200.0000000000000000000001", "200.0", "2e2", "2E+2", "-0", "-1", "1e309"]) {
    const changed = text.replace('"quantity": 200', '"quantity": ' + token);
    assert.notEqual(changed, text);
    assert.throws(() => codec.decode(changed), /plain nonnegative integer JSON tokens/);
  }
  const negativeZero = clone(original.decision);
  negativeZero.candidates[0].imbalance = -0;
  assert.throws(() => codec.encode(original.book.orders, reference, negativeZero), atPointer("/decision/candidates/0/imbalance"));
});
