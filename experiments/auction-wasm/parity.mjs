// Differential test of static LIMIT-book price discovery, not of the whole exchange.
// Run: node experiments/auction-wasm/parity.mjs (Node 22+, Java, built JAR and Wasm).
import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import "./bridge.js";
import { auctionIndex, canonicalPrice as canonical, corroborateBook, javaDecisions,
  priceText, requestFor, requireExactJsonSupport } from "./java-oracle.mjs";

const root = fileURLToPath(new URL("../../", import.meta.url));
const wasmPath = resolve(process.env.AUCTION_WASM || join(root, "target/auction-wasm/auction.wasm"));
const scale = 10n ** 30n;
const seed = 0x51A243D;
const buy = (price, quantity = 1) => ({ side: "BUY", price, quantity });
const sell = (price, quantity = 1) => ({ side: "SELL", price, quantity });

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
  requireExactJsonSupport();
  const binary = await readFile(wasmPath);
  const { instance } = await WebAssembly.instantiate(binary, {});
  const run = (orders, ref) => globalThis.LimitForgeWasm.runAuction(instance.exports, orders, ref);
  const directed = directedBooks();
  const random = randomBooks();
  const { request, books } = requestFor([...directed, ...random]);
  const java = await javaDecisions(request);
  assert.deepEqual(java.simulation.rejections, [], "oracle books must be fully admitted");
  const index = auctionIndex(java);
  const reasonsSeen = new Set();
  for (const book of books) {
    const { decision: expected } = corroborateBook(java, book, index);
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
