// Find a small replayable explanation of a reference-sensitive close.
import { loadReceipt } from "./load-receipt.mjs";
import { auctionIndex, corroborateBook, javaDecisions, priceText, requestFor, requireExactJsonSupport } from "./java-oracle.mjs";
import { shrinkReferenceWitness } from "./reference-witness.mjs";

async function decisionsFor(inputs) {
  const { request, books } = requestFor(inputs);
  const report = await javaDecisions(request);
  const index = auctionIndex(report);
  return books.map(book => corroborateBook(report, book, index).decision);
}

async function main() {
  const args = process.argv.slice(2);
  const usage = "Usage: node experiments/auction-wasm/find-reference-witness.mjs CLOSING_RECEIPT ALTERNATE_REFERENCE";
  if (args.length === 1 && args[0] === "--help") {
    console.log(usage + "\n\nSupply a saved closing-auction receipt and a second exact decimal reference price. " +
      "Java verifies the source and finds orders that preserve both winning prices and deciding rules. " +
      "Writes JSON with one-based source positions and two replayable receipts to stdout.");
    return;
  }
  if (args.length !== 2) {
    console.error(usage);
    process.exitCode = 2;
    return;
  }
  requireExactJsonSupport();
  const receipt = await loadReceipt(args[0]);
  const { orders, referencePrice: original } = receipt.book;
  if (original === null) throw new Error("Use a closing receipt with a reference price; opening books are not compared.");
  let alternate;
  try { alternate = priceText(globalThis.LimitForgeWasm.readPrice(args[1])); }
  catch (error) { throw new Error("Invalid alternate reference: " + error.message); }
  const codec = globalThis.LimitForgeReceipt;
  // Reject incorrect evidence before looking for ways to explain it.
  const [sourceDecision] = await decisionsFor([{ orders, ref: original }]);
  codec.assertDecision(receipt.decision, sourceDecision);

  async function evaluatePairs(subsets) {
    const pairs = [];
    // Each pair needs two separate closing books with their own opening fills.
    // Even 32 pairs of maximum-size admitted books fit the oracle's 1 MiB cap.
    for (let i = 0; i < subsets.length; i += 32) {
      const inputs = subsets.slice(i, i + 32).flatMap(orders =>
        [{ orders, ref: original }, { orders, ref: alternate }]);
      const decisions = await decisionsFor(inputs);
      for (let j = 0; j < decisions.length; j += 2) pairs.push(decisions.slice(j, j + 2));
    }
    return pairs;
  }
  const result = await shrinkReferenceWitness(orders, original, alternate, evaluatePairs);
  const pack = (ref, decision) => JSON.parse(codec.encode(result.orders, ref, decision));
  console.log(JSON.stringify({
    format: "limitforge.reference-witness/v1", sourceOrderCount: orders.length,
    keptPositions: result.keptPositions, receipts: {
      original: pack(original, result.decisions[0]), alternate: pack(alternate, result.decisions[1])
    }
  }, null, 2));
}

try { await main(); }
catch (error) {
  console.error("Reference witness failed: " + error.message);
  process.exitCode = 1;
}
