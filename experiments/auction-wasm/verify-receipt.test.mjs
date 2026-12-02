// End-to-end: the real compiled Wasm authors each decision and the real Java CLI checks the saved receipt.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import "./bridge.js";
import "./receipt.js";

const root = fileURLToPath(new URL("../../", import.meta.url));
const cli = fileURLToPath(new URL("./verify-receipt.mjs", import.meta.url));
const jar = resolve(process.env.AUCTION_JAR || join(root, "target/limitforge-engine-1.0.0.jar"));
const wasm = resolve(process.env.AUCTION_WASM || join(root, "target/auction-wasm/auction.wasm"));
const { instance } = await WebAssembly.instantiate(await readFile(wasm), {});
const codec = globalThis.LimitForgeReceipt;
const order = (side, price, quantity = 100) => ({ side, price, quantity });

function makeReceipt(orders, referencePrice = null) {
  const decision = globalThis.LimitForgeWasm.runAuction(instance.exports, orders, referencePrice);
  return { decision, text: codec.encode(orders, referencePrice, decision) };
}

async function workspace(t) {
  const dir = await mkdtemp(join(tmpdir(), "auction-receipt-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

function verify(dir, args, engineJar = jar) {
  const result = spawnSync(process.execPath, [cli, ...args], {
    cwd: dir, env: { ...process.env, AUCTION_JAR: engineJar }, encoding: "utf8", timeout: 30_000,
    maxBuffer: 1024 * 1024
  });
  if (result.error) throw result.error;
  assert.equal(result.signal, null, "verifier was killed instead of returning a result");
  return result;
}

function accepted(result) {
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stderr, "");
  assert.match(result.stdout, /Java/i, "success should identify the independent verifier");
}

function rejected(result, diagnostic) {
  assert.notEqual(result.status, 0, "unexpected success: " + result.stdout);
  assert.equal(result.stdout, "", "failure must not publish a successful verification");
  assert.match(result.stderr, diagnostic);
}

test("a saved 30-place custom opening receipt survives JSON decoding and verifies in Java", async t => {
  const dir = await workspace(t);
  const bid = "32.200000000000000000000000000001";
  const orders = [order("SELL", "32.00"), order("BUY", bid)];
  const { text, decision } = makeReceipt(orders);
  assert.equal(decision.clearingPrice, bid);
  assert.equal(decision.reason, "HIGHEST_PRICE");
  await writeFile(join(dir, "my opening.json"), text);
  const saved = await readFile(join(dir, "my opening.json"), "utf8");
  const envelope = { format: "limitforge.auction-receipt/v1", book: { orders, referencePrice: null }, decision };
  assert.deepEqual(JSON.parse(saved), envelope);
  assert.deepEqual(codec.decode(saved), envelope);
  accepted(verify(dir, ["my opening.json"]));
});

test("closing reference selects the second of two prices with identical Number values", async t => {
  const dir = await workspace(t);
  const ask = "31.90", bid = "31.900000000000000000000000000001";
  assert.equal(Number(ask), Number(bid), "this regression requires a real binary64 collision");
  const { text, decision } = makeReceipt([order("SELL", ask, 200), order("BUY", bid, 200)], "32.15");
  assert.equal(decision.referencePrice, "32.15");
  assert.deepEqual(decision.candidates.map(row => row.price), [ask, bid]);
  assert.equal(decision.clearingPrice, bid);
  assert.equal(decision.reason, "NEAREST_REFERENCE");
  await writeFile(join(dir, "closing.json"), text);
  accepted(verify(dir, ["closing.json"]));
});

test("the published midpoint example reproduces from actual Wasm and verifies with actual Java", async t => {
  const dir = await workspace(t);
  const example = fileURLToPath(new URL("./examples/midpoint-receipt.json", import.meta.url));
  const reference = "32.150000000000000000000000000001";
  const { text, decision } = makeReceipt([order("SELL", "31.90", 200), order("BUY", "32.40", 200)], reference);
  assert.equal(decision.reason, "NEAREST_REFERENCE");
  assert.equal(decision.clearingPrice, "32.40");
  assert.deepEqual(codec.decode(await readFile(example, "utf8")), codec.decode(text));
  accepted(verify(dir, [example]));
});

test("Java verifies a one-sided no-cross and accounts for empty phases with or without a reference", async t => {
  const dir = await workspace(t);
  for (const [filename, orders, reference, reason] of [
    ["no-cross", [order("BUY", "11"), order("BUY", "11.00", 50)], null, "NO_CROSS"],
    ["empty-open", [], null, "NO_LIMIT_PRICE"], ["empty-close", [], "32.15", "NO_LIMIT_PRICE"]
  ]) {
    const { text, decision } = makeReceipt(orders, reference);
    assert.equal(decision.reason, reason);
    assert.equal(decision.clearingPrice, null);
    assert.equal(decision.referencePrice, reference);
    await writeFile(join(dir, filename), text);
    const result = verify(dir, [filename]);
    accepted(result);
    if (!orders.length) assert.match(result.stdout, /empty|omit/i, "Java omits an empty book; do not claim matching rows");
  }
});

test("changing one valid row, winner or reason in a saved receipt identifies the mismatched field", async t => {
  const dir = await workspace(t);
  const { text } = makeReceipt([order("SELL", "32.00"), order("BUY", "32.20")]);
  for (const [pointer, edit] of [
    ["/decision/candidates/0/price", d => { d.candidates[0].price = "32.01"; }],
    ["/decision/clearingPrice", d => { d.clearingPrice = "32.00"; }],
    ["/decision/reason", d => { d.reason = "MAX_VOLUME"; }]
  ]) {
    const altered = JSON.parse(text);
    edit(altered.decision);
    await writeFile(join(dir, "altered.json"), JSON.stringify(altered));
    rejected(verify(dir, ["altered.json"]), new RegExp(pointer));
  }
});

test("invalid files, out-of-domain books and an unavailable Java engine cannot verify", async t => {
  const dir = await workspace(t);
  const { text } = makeReceipt([order("SELL", "1.00"), order("BUY", "1.00")]);
  rejected(verify(dir, []), /usage|file/i);
  rejected(verify(dir, ["missing.json"]), /file|missing|ENOENT/i);
  // Still valid JSON if parsed without the byte limit: proves oversized, not merely malformed.
  await writeFile(join(dir, "large.json"), text + " ".repeat(codec.MAX_BYTES + 1 - Buffer.byteLength(text)));
  rejected(verify(dir, ["large.json"]), /size|large|byte|65536|64\s*KiB/i);
  const invalid = JSON.parse(text);
  invalid.book.orders[0].quantity = 1_000_001;
  await writeFile(join(dir, "invalid.json"), JSON.stringify(invalid));
  rejected(verify(dir, ["invalid.json"]), /\/book\/orders\/0\/quantity/);
  await writeFile(join(dir, "valid.json"), text);
  rejected(verify(dir, ["valid.json"], join(dir, "absent-engine.jar")), /java|jar|ENOENT/i);
});
