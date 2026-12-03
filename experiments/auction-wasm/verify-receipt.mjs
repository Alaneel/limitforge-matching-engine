// Review a saved receipt against fresh Java output; no Wasm build is required.
import { loadReceipt } from "./load-receipt.mjs";
import { auctionIndex, corroborateBook, javaDecisions, requestFor, requireExactJsonSupport } from "./java-oracle.mjs";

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
  const receipt = await loadReceipt(file);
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
