// Review a saved receipt against fresh Java output; no Wasm build is required.
import { constants } from "node:fs";
import { open } from "node:fs/promises";
import "./bridge.js";
import "./receipt.js";
import { auctionIndex, corroborateBook, javaDecisions, requestFor, requireExactJsonSupport } from "./java-oracle.mjs";

async function readReceipt(path, maximum) {
  let file;
  try {
    // Nonblocking open lets us reject FIFOs/devices by fstat without reading them.
    file = await open(path, constants.O_RDONLY | (constants.O_NONBLOCK ?? 0));
    const info = await file.stat();
    if (!info.isFile()) throw new Error("/file: receipt must be a regular file");
    if (info.size > maximum) throw new Error("/file: receipt exceeds " + maximum + " bytes");
    const bytes = Buffer.alloc(maximum + 1);
    let length = 0;
    while (length < bytes.length) {
      const { bytesRead } = await file.read(bytes, length, bytes.length - length, null);
      if (!bytesRead) break;
      length += bytesRead;
    }
    if (length > maximum) throw new Error("/file: receipt exceeds " + maximum + " bytes");
    try { return new TextDecoder("utf-8", { fatal: true }).decode(bytes.subarray(0, length)); }
    catch { throw new Error("/file: receipt must be valid UTF-8"); }
  } catch (error) {
    if (error.message?.startsWith("/file:")) throw error;
    throw new Error("/file: unable to read receipt: " + error.message);
  } finally {
    await file?.close();
  }
}

async function main() {
  const args = process.argv.slice(2);
  const indications = args[0] === "--indications";
  const file = args[indications ? 1 : 0];
  if (args.length !== (indications ? 2 : 1) || !file) {
    console.error("Usage: node experiments/auction-wasm/verify-receipt.mjs [--indications] FILE");
    process.exitCode = 2;
    return;
  }
  requireExactJsonSupport();
  const codec = globalThis.LimitForgeReceipt;
  const receipt = codec.decode(await readReceipt(file, codec.MAX_BYTES));
  const { orders, referencePrice } = receipt.book;
  // Each prefix is an independent instrument, not a continuation of earlier
  // fills. A supplied reference is established afresh by a consumed opening
  // pair in every instrument. Keep one empty target for omission checks.
  const sourceBooks = indications && orders.length > 0
    ? orders.map((_, index) => ({ orders: orders.slice(0, index + 1), ref: referencePrice }))
    : [{ orders, ref: referencePrice }];
  const { request, books } = requestFor(sourceBooks);
  const report = await javaDecisions(request);
  const index = auctionIndex(report);
  const corroborations = books.map(book => corroborateBook(report, book, index));
  const corroboration = corroborations[corroborations.length - 1];
  // Never publish prefix results for an unverified full receipt.
  codec.assertDecision(receipt.decision, corroboration.decision);
  if (indications) {
    const steps = orders.length === 0 ? [] : corroborations.map(({ decision }, index) => {
      const step = index + 1;
      if (decision.clearingPrice === null) {
        return { step, clearingPrice: null, matchedQuantity: 0,
          imbalanceQuantity: null, imbalanceSide: null, reason: decision.reason };
      }
      const winner = decision.candidates.find(row => row.price === decision.clearingPrice);
      if (!winner) throw new Error("/indications/steps/" + index + ": Java omitted the winning candidate");
      return { step, clearingPrice: decision.clearingPrice, matchedQuantity: winner.matchedQuantity,
        imbalanceQuantity: winner.imbalance,
        imbalanceSide: winner.buyQuantity > winner.sellQuantity ? "BUY"
          : winner.buyQuantity < winner.sellQuantity ? "SELL" : "NONE",
        reason: decision.reason };
    });
    console.log(JSON.stringify({ format: "limitforge.auction-indications/v1", referencePrice, steps }, null, 2));
    return;
  }
  if (corroboration.kind === "omitted-empty-phase") {
    console.log("PASS: canonical empty receipt semantics matched; Java omitted empty phase " + corroboration.phase + ".");
    console.log("Java emitted no decision for that phase; target omission and " +
      (receipt.book.referencePrice === null ? "absence of a reference" : "the real opening reference fill") + " were checked.");
  } else {
    console.log("PASS: Java reproduced /decision for the declared " + corroboration.phase + " LIMIT book.");
  }
}

try { await main(); }
catch (error) {
  console.error("Receipt verification failed: " + error.message);
  process.exitCode = 1;
}
