// Differential test of static LIMIT-book price discovery, not of the whole exchange.
// Run: node experiments/auction-wasm/parity.mjs (Node 22+, Java, built JAR and Wasm).
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, readFile, rmdir, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import "./bridge.js";

const root = fileURLToPath(new URL("../../", import.meta.url));
const jarPath = resolve(process.env.AUCTION_JAR || join(root, "target/limitforge-engine-1.0.0.jar"));
const wasmPath = resolve(process.env.AUCTION_WASM || join(root, "target/auction-wasm/auction.wasm"));
const scale = 10n ** 30n;
const seed = 0x51A243D;
const buy = (price, quantity = 1) => ({ side: "BUY", price, quantity });
const sell = (price, quantity = 1) => ({ side: "SELL", price, quantity });

function priceText(units) {
  const [whole, fraction] = [units / scale, (units % scale).toString().padStart(30, "0")];
  return whole + "." + fraction.replace(/0+$/, "").padEnd(2, "0");
}

// Jackson can emit 1E-30. Work from the exact JSON token, not the reviver's
// IEEE-754 value. Normalize only monetary leaves; quantities remain safe integers.
function canonical(token) {
  const match = /^(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$/.exec(token);
  assert.ok(match, "invalid Java price token: " + token);
  const fraction = match[2] || "";
  const shift = 30n - BigInt(fraction.length) + BigInt(match[3] || 0);
  assert.ok(shift >= 0n && shift <= 33n, "unexpected price scale: " + token);
  return priceText(BigInt(match[1] + fraction) * 10n ** shift);
}

function directedBooks() {
  const books = [];
  const add = (name, orders, ref, reason, winner) => books.push({ name, orders, ref, reason, winner });
  add("named opening: ask 32.00 and bid 32.20 at 09:29", [sell("32.00", 100), buy("32.20", 100)],
    null, "HIGHEST_PRICE", "32.20");
  const editedOpeningBid = "32.200000000000000000000000000001";
  add("README custom opening bid", [sell("32.00", 100), buy(editedOpeningBid, 100)],
    null, "HIGHEST_PRICE", editedOpeningBid);
  add("one-sided", [buy("20", 5), buy("21", 7)], null, "NO_CROSS", null);
  add("uncrossed limits", [buy("31.80", 5), sell("31.90", 5)], "32.00", "NO_CROSS", null);
  add("numeric level deduplication", [buy("012.1000", 9), sell("12.10", 3), sell("12.1", 2)],
    null, "ONLY_CANDIDATE", "12.10");
  add("unique executable maximum", [buy("10", 8), buy("11", 4), sell("10", 12)], "11", "MAX_VOLUME", "10.00");
  add("imbalance before reference", [buy("11", 5), buy("10", 10), sell("10", 5)], "10", "MIN_IMBALANCE", "11.00");
  const span = [sell("31.90", 200), buy("32.40", 200)];
  const midpoint = 3215n * scale / 100n;
  for (const [name, delta, reason, winner] of [
    ["just below midpoint", -1n, "NEAREST_REFERENCE", "31.90"],
    ["exact midpoint", 0n, "HIGHEST_PRICE", "32.40"],
    ["just above midpoint", 1n, "NEAREST_REFERENCE", "32.40"]
  ]) add(name, span, priceText(midpoint + delta), reason, winner);
  const adjacent = priceText(319n * scale / 10n + 1n);
  add("adjacent prices that collapse as binary64", [sell("31.90"), buy(adjacent)], "32.15", "NEAREST_REFERENCE", adjacent);
  add("first and last admissible price", [sell(priceText(1n)), buy(priceText(1000n * scale - 1n))],
    priceText(2n), "NEAREST_REFERENCE", priceText(1n));

  // 32-ish prices straddle both the signed i64 low-limb boundary and a carry into the high limb.
  const base = (32n * scale >> 64n) << 64n;
  const limbPrices = [0n, (1n << 63n) - 1n, 1n << 63n, (1n << 63n) + 1n,
    (1n << 64n) - 1n, 1n << 64n, (1n << 64n) + 1n].map(lo => priceText(base + lo));
  add("unsigned low limb and carry", limbPrices.flatMap(p => [sell(p, 17), buy(p, 17)]),
    limbPrices[3], "MAX_VOLUME", limbPrices[3]);
  add("64 distinct levels / 64 million submitted shares", Array.from({ length: 64 }, (_, i) =>
    (i % 2 ? buy : sell)(priceText((10000n + BigInt(i)) * scale / 100n), 1_000_000)),
    null, undefined, undefined);
  return books;
}

function randomBooks() {
  let state = seed;
  function next(n) {
    state ^= state << 13; state ^= state >>> 17; state ^= state << 5;
    return (state >>> 0) % n;
  }
  return Array.from({ length: 128 }, (_, index) => {
    const base = BigInt(2 + next(990)) * scale;
    const levels = Array.from({ length: 2 + next(8) }, () => priceText(base +
      BigInt(next(11) - 5) * (scale / 100n) + BigInt(next(3) - 1)));
    const orders = Array.from({ length: 1 + next(20) }, () =>
      (next(2) ? buy : sell)(levels[next(levels.length)], 1 + next(900)));
    return { name: "seed " + seed + " book " + index, orders, ref: next(2) ? levels[next(levels.length)] : null };
  });
}

function requestFor(books) {
  const instruments = [{ instrumentId: "EMPTY", currency: "SGD", lotSize: 1 }];
  const orders = [];
  for (const [i, book] of books.entries()) {
    const id = book.instrument = "CASE_" + i;
    instruments.push({ instrumentId: id, currency: "SGD", lotSize: 1 });
    const append = (order, time) => orders.push({
      instrumentId: id, orderId: "ID_" + orders.length, clientId: order.side === "BUY" ? "BUYER" : "SELLER",
      type: "LIMIT", side: order.side, time, quantity: order.quantity,
      // Java consumes genuine numeric JSON tokens, with no float round trip.
      price: JSON.rawJSON(canonical(order.price))
    });
    if (book.ref !== null) {
      // A real, fully consumed opening pair sets this instrument's reference; no residual inventory in its book.
      append(buy(book.ref), "09:28:00");
      append(sell(book.ref), "09:29:00");
    }
    book.orders.forEach(order => append(order, book.ref === null ? "09:29:00" : "16:02:00"));
  }
  const clients = ["BUYER", "SELLER"].map(clientId => ({ clientId, currencies: ["SGD"], positionCheck: false, rating: 1 }));
  return { clients, instruments, orders };
}

async function javaDecisions(request) {
  const directory = await mkdtemp(join(tmpdir(), "auction-wasm-parity-"));
  const file = join(directory, "books.json");
  const body = JSON.stringify(request);
  assert.ok(Buffer.byteLength(body) < 1_048_576, "parity batch must fit the CLI request limit");
  let created = false;
  try {
    await writeFile(file, body, { flag: "wx" });
    created = true;
    const result = spawnSync("java", ["-jar", jarPath, "--explain-auctions", file], {
      cwd: directory, encoding: "utf8", maxBuffer: 64 * 1024 * 1024, timeout: 60_000
    });
    if (result.error) throw result.error;
    assert.equal(result.status, 0, "Java failed: " + result.stderr);
    const priceKeys = new Set(["price", "clearingPrice", "referencePrice", ...request.instruments.map(i => i.instrumentId)]);
    return JSON.parse(result.stdout, (key, value, context) => {
      if (value === null || !priceKeys.has(key)) return value;
      assert.equal(typeof value, "number", "expected an exact Java numeric price token at " + key);
      assert.ok(context?.source, "JSON reviver source not supported; use Node 22+");
      return canonical(context.source);
    });
  } finally {
    if (created) await unlink(file);
    await rmdir(directory);
  }
}

function invalidInputs(run) {
  // Bridge-domain negative tests (not Java parity: Java supports a larger price / order domain).
  const invalid = [
    ["zero price", [sell("0.00")], null], ["price ceiling", [buy("1000")], null],
    ["overprecision", [buy("1." + "0".repeat(30) + "1")], null], ["non-string price", [buy(12)], null],
    ["quantity zero", [buy("3", 0)], null], ["quantity ceiling", [sell("3", 1_000_001)], null],
    ["65 orders", Array.from({ length: 65 }, () => buy("1")), null], ["bad reference", [], "1000"],
    ["unsupported side", [{ side: "HOLD", price: "1.00", quantity: 1 }], null]
  ];
  for (const [label, orders, ref] of invalid) assert.throws(() => run(orders, ref), label);
  return invalid.length;
}

async function main() {
  assert.equal(typeof JSON.rawJSON, "function", "requires Node 22+ with exact JSON token support");
  const binary = await readFile(wasmPath);
  const { instance } = await WebAssembly.instantiate(binary, {});
  const run = (orders, ref) => globalThis.LimitForgeWasm.runAuction(instance.exports, orders, ref);
  const directed = directedBooks();
  const random = randomBooks();
  const books = [...directed, ...random];
  const java = await javaDecisions(requestFor(books));
  assert.deepEqual(java.simulation.rejections, [], "oracle books must be fully admitted");
  const index = new Map(java.auctions.map(a => [a.instrument + ":" + a.phase, a.decision]));
  assert.equal(index.size, java.auctions.length, "duplicate Java auction evidence");
  const reasonsSeen = new Set();
  for (const book of books) {
    const phase = book.ref === null ? "OPEN" : "CLOSE";
    const expected = index.get(book.instrument + ":" + phase);
    assert.ok(expected, book.name + ": missing Java " + phase + " evidence");
    assert.equal(expected.referencePrice, book.ref === null ? null : canonical(book.ref), book.name + ": reference setup");
    if (book.reason !== undefined) {
      assert.equal(expected.reason, book.reason, book.name + ": directed Java reason");
      assert.equal(expected.clearingPrice, book.winner, book.name + ": directed Java winner");
    }
    const actual = run(book.orders, book.ref);
    assert.deepEqual(actual, expected, book.name + ": full Wasm decision differs from Java");
    reasonsSeen.add(actual.reason);
  }
  assert.ok(!index.has("EMPTY:OPEN") && !index.has("EMPTY:CLOSE"), "Java should omit untouched books");
  const bad = invalidInputs(run);
  assert.deepEqual(run([], null), { referencePrice: null, clearingPrice: null, reason: "NO_LIMIT_PRICE", candidates: [] },
    "empty Wasm limit book has no price (Java deliberately omits an empty phase)");
  assert.deepEqual([...reasonsSeen].sort(), ["HIGHEST_PRICE", "MAX_VOLUME", "MIN_IMBALANCE", "NEAREST_REFERENCE",
    "NO_CROSS", "ONLY_CANDIDATE"], "every reachable nonempty limit-book reason must have Java evidence");
  console.log("PASS: actual Wasm matched Java on " + books.length + " admitted limit books (" + directed.length +
    " directed, " + random.length + " seeded; seed=0x" + seed.toString(16) + "). Every price, row, quantity and reason matched.");
  console.log("Bridge only: " + bad + " out-of-domain inputs rejected; empty book returned NO_LIMIT_PRICE (Java omits it).");
  console.log("Scope: one-instrument limit-book price discovery per case; not order admission, matching, fills or full-engine parity.");
}

await main();
