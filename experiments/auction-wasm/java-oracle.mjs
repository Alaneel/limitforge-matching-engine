// Shared Java oracle for admitted, static LIMIT books. No Wasm is loaded here.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, rmdir, stat, unlink, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../../", import.meta.url));
const scale = 10n ** 30n;
const limit = 1000n * scale;

export function requireExactJsonSupport() {
  assert.equal(typeof JSON.rawJSON, "function", "Node 22+ with exact JSON token support is required");
  const source = JSON.parse("1", (key, value, context) => context?.source ?? value);
  assert.equal(source, "1", "Node 22+ JSON reviver source support is required");
}

export function priceText(units) {
  const fraction = (units % scale).toString().padStart(30, "0").replace(/0+$/, "");
  return (units / scale).toString() + "." + fraction.padEnd(2, "0");
}

// Java may emit an exponent such as 1E-30. Use the original JSON token, never
// the IEEE-754 value that JSON.parse supplies before invoking its reviver.
export function canonicalPrice(token) {
  assert.equal(typeof token, "string", "Java price must have an exact decimal token");
  const match = /^(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$/.exec(token);
  assert.ok(match && match[0] === token, "Invalid Java price token: " + token);
  const fraction = match[2] || "";
  let digits = match[1] + fraction;
  let shift = 30n - BigInt(fraction.length) + BigInt(match[3] || 0);
  while (shift < 0n && digits.endsWith("0")) {
    digits = digits.slice(0, -1);
    shift++;
  }
  assert.ok(shift >= 0n && shift <= 33n, "Java price exceeds the fixed-precision domain: " + token);
  const units = BigInt(digits) * 10n ** shift;
  assert.ok(units > 0n && units < limit, "Java price must be positive and less than 1000");
  return priceText(units);
}

/** Build independent instrument books without changing the supplied objects. */
export function requestFor(sourceBooks) {
  requireExactJsonSupport();
  assert.ok(Array.isArray(sourceBooks) && sourceBooks.length > 0, "At least one oracle book is required");
  const instruments = [{ instrumentId: "EMPTY", currency: "SGD", lotSize: 1 }];
  const orders = [];
  const books = sourceBooks.map((book, index) => ({ ...book, instrument: "CASE_" + index }));
  for (const book of books) {
    const id = book.instrument;
    instruments.push({ instrumentId: id, currency: "SGD", lotSize: 1 });
    const append = (order, time) => orders.push({
      instrumentId: id, orderId: "ID_" + orders.length,
      clientId: order.side === "BUY" ? "BUYER" : "SELLER",
      type: "LIMIT", side: order.side, time, quantity: order.quantity,
      price: JSON.rawJSON(canonicalPrice(order.price))
    });
    if (book.ref !== null) {
      // The reference is established by a real, fully consumed opening pair.
      append({ side: "BUY", price: book.ref, quantity: 1 }, "09:28:00");
      append({ side: "SELL", price: book.ref, quantity: 1 }, "09:29:00");
    }
    for (const order of book.orders) append(order, book.ref === null ? "09:29:00" : "16:02:00");
  }
  if (orders.length === 0) {
    // The HTTP/CLI contract rejects a wholly empty request. This isolated
    // one-sided order makes the request valid without touching a target book.
    const id = "ORACLE_SENTINEL";
    instruments.push({ instrumentId: id, currency: "SGD", lotSize: 1 });
    orders.push({ instrumentId: id, orderId: "SENTINEL_ONLY", clientId: "BUYER", type: "LIMIT",
      side: "BUY", time: "09:29:00", quantity: 1, price: JSON.rawJSON("1.00") });
  }
  const clients = ["BUYER", "SELLER"].map(clientId => ({
    clientId, currencies: ["SGD"], positionCheck: false, rating: 1
  }));
  return { request: { clients, instruments, orders }, books };
}

export function parseJavaReport(text, instruments) {
  requireExactJsonSupport();
  const monetaryKeys = new Set(["price", "clearingPrice", "referencePrice",
    ...instruments.map(instrument => instrument.instrumentId)]);
  const report = JSON.parse(text, (key, value, context) => {
    if (value === null) return value;
    if (monetaryKeys.has(key)) {
      assert.equal(typeof value, "number", "Expected a Java numeric price token at " + key);
      assert.ok(context?.source, "Node 22+ JSON reviver source support is required");
      return canonicalPrice(context.source);
    }
    if (typeof value === "number") {
      assert.ok(Number.isSafeInteger(value), "Java returned an unsafe non-price number at " + key);
    }
    return value;
  });
  assert.ok(report && typeof report === "object" && !Array.isArray(report), "Java returned no report object");
  assert.ok(report.simulation && typeof report.simulation === "object", "Java omitted /simulation");
  for (const key of ["executions", "rejections", "positions"]) {
    assert.ok(Array.isArray(report.simulation[key]), "Java omitted /simulation/" + key);
  }
  for (const key of ["openPrices", "closePrices"]) {
    assert.ok(report.simulation[key] && typeof report.simulation[key] === "object"
      && !Array.isArray(report.simulation[key]), "Java omitted /simulation/" + key);
  }
  assert.ok(Array.isArray(report.auctions), "Java omitted /auctions");
  assert.deepEqual(report.simulation.rejections, [], "Java rejected an oracle order");
  return report;
}

/** Run the genuine built Java CLI, writing only one private temporary input. */
export async function javaDecisions(request) {
  requireExactJsonSupport();
  const jar = resolve(process.env.AUCTION_JAR || join(root, "target/limitforge-engine-1.0.0.jar"));
  let jarInfo;
  try { jarInfo = await stat(jar); } catch {
    throw new Error("/java: built JAR not found; build it first or set AUCTION_JAR");
  }
  assert.ok(jarInfo.isFile(), "/java: AUCTION_JAR must point to a regular JAR file");
  const body = JSON.stringify(request);
  assert.ok(Buffer.byteLength(body) <= 1_048_576, "/java: oracle batch exceeds the 1 MiB request limit");
  const directory = await mkdtemp(join(tmpdir(), "limitforge-java-oracle-"));
  const file = join(directory, "books.json");
  let created = false;
  try {
    await writeFile(file, body, { flag: "wx", mode: 0o600 });
    created = true;
    const result = spawnSync("java", ["-jar", jar, "--explain-auctions", file], {
      cwd: directory, encoding: "utf8", maxBuffer: 64 * 1024 * 1024, timeout: 60_000
    });
    if (result.error) throw new Error("/java: unable to run Java: " + result.error.message);
    assert.equal(result.status, 0, "/java: --explain-auctions failed: " + result.stderr.trim());
    assert.equal(result.stderr.trim(), "", "/java: unexpected diagnostic: " + result.stderr.trim());
    return parseJavaReport(result.stdout, request.instruments);
  } finally {
    if (created) await unlink(file);
    await rmdir(directory);
  }
}

export function auctionIndex(report) {
  const index = new Map();
  for (const auction of report.auctions) {
    assert.ok(auction && typeof auction.instrument === "string" && ["OPEN", "CLOSE"].includes(auction.phase),
      "Java returned an invalid auction evidence header");
    const key = auction.instrument + ":" + auction.phase;
    assert.ok(!index.has(key), "Java returned duplicate auction evidence for " + key);
    index.set(key, auction.decision);
  }
  return index;
}

/**
 * Return an emitted Java decision, or explicitly corroborate an omitted empty
 * phase. The empty decision below is the receipt convention, not Java output.
 */
export function corroborateBook(report, book, index = auctionIndex(report)) {
  const phase = book.ref === null ? "OPEN" : "CLOSE";
  const reference = book.ref === null ? null : canonicalPrice(book.ref);
  const decision = index.get(book.instrument + ":" + phase);
  if (book.ref !== null) {
    const opening = index.get(book.instrument + ":OPEN");
    assert.deepEqual(opening, {
      referencePrice: null, clearingPrice: reference, reason: "ONLY_CANDIDATE",
      candidates: [{ price: reference, buyQuantity: 1, sellQuantity: 1, matchedQuantity: 1, imbalance: 0 }]
    }, "/java: reference was not established by the expected opening book");
    assert.equal(report.simulation.openPrices[book.instrument], reference,
      "/java: the target opening price does not establish the declared reference");
  } else {
    assert.ok(!Object.hasOwn(report.simulation.openPrices, book.instrument) || book.orders.length > 0,
      "/java: an empty no-reference target unexpectedly has an opening price");
  }
  if (book.orders.length > 0) {
    assert.ok(decision, "/java: missing " + phase + " decision for the admitted target book");
    assert.equal(decision.referencePrice, reference, "/java: target decision reference differs from the declared book");
    return { kind: "emitted-decision", phase, decision };
  }

  assert.ok(!index.has(book.instrument + ":CLOSE"), "/java: expected omission of an empty closing phase");
  assert.ok(!Object.hasOwn(report.simulation.closePrices, book.instrument), "/java: empty target has a closing price");
  const fills = report.simulation.executions.filter(fill => fill.instrument === book.instrument);
  if (reference === null) {
    assert.ok(!index.has(book.instrument + ":OPEN"), "/java: expected omission of the untouched opening phase");
    assert.deepEqual(fills, [], "/java: untouched target unexpectedly traded");
    assert.ok(!report.simulation.positions.some(position => position.instrument === book.instrument),
      "/java: untouched target unexpectedly has positions");
  } else {
    assert.deepEqual(fills, [{ time: "09:30", instrument: book.instrument, price: reference,
      quantity: 1, seller: "SELLER", buyer: "BUYER" }],
    "/java: the reference must come from one real opening fill and no target closing trades");
  }
  return { kind: "omitted-empty-phase", phase,
    decision: { referencePrice: reference, clearingPrice: null, reason: "NO_LIMIT_PRICE", candidates: [] } };
}
