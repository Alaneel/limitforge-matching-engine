/**
 * Find a deletion-minimal book that exhibits the original reference-sensitive
 * prices AND tie-break reasons. The oracle evaluates the same order sequence at
 * both canonical references and returns its full decisions in that order.
 * Prices, quantities and order sequence are never edited.
 */
export async function shrinkReferenceWitness(orders, originalRef, alternateRef, evaluatePairs) {
  if (!Array.isArray(orders) || orders.length > 64) throw new Error("Expected a book of at most 64 orders");
  if (originalRef === alternateRef) throw new Error("The two references must be distinct");
  const refs = [originalRef, alternateRef];
  async function evaluate(books) {
    const pairs = await evaluatePairs(books);
    if (!Array.isArray(pairs) || pairs.length !== books.length) throw new Error("Oracle returned the wrong number of pairs");
    for (const pair of pairs) {
      if (!Array.isArray(pair) || pair.length !== 2) throw new Error("Oracle omitted a decision pair");
      for (const [i, ref] of refs.entries()) {
        const d = pair[i];
        if (!d || d.referencePrice !== ref || typeof d.reason !== "string" ||
            (d.clearingPrice !== null && typeof d.clearingPrice !== "string")) {
          throw new Error("Oracle decision is missing or does not match its reference");
        }
      }
    }
    return pairs;
  }

  let kept = orders.map((_, i) => i);
  const bookFor = positions => positions.map(i => orders[i]);
  const [target] = await evaluate([bookFor(kept)]);
  if (target.some(d => d.clearingPrice === null) || target[0].clearingPrice === target[1].clearingPrice) {
    const outcomes = target.map(d => (d.referencePrice ?? "no reference") + " → " +
      (d.clearingPrice ?? "no trade") + " (" + d.reason + ")");
    throw new Error("No reference witness: the original book must produce different non-null clearing prices; " +
      outcomes.join("; "));
  }
  const preserves = pair => target.every((d, i) =>
    d.clearingPrice === pair[i].clearingPrice && d.reason === pair[i].reason);

  let decisions = target;
  // Any two-order witness must be a buy at the higher winning price and a
  // sell at the lower one, whichever reference won at each price. At both
  // levels the entire pair is eligible, so changing the positive quantities
  // cannot change their ranking. Try the first representative of each side.
  // Canonical plain prices have no leading zeros and at least two decimals:
  // compare integer digit counts, then the strings (never binary64).
  if (kept.length > 2) {
    const [low, high] = target.map(d => d.clearingPrice).sort((a, b) =>
      a.indexOf(".") - b.indexOf(".") || (a < b ? -1 : a > b ? 1 : 0));
    const bid = orders.findIndex(o => o.price === high && o.side === "BUY");
    const ask = orders.findIndex(o => o.price === low && o.side === "SELL");
    if (bid !== -1 && ask !== -1) {
      const positions = [bid, ask].sort((a, b) => a - b);
      const [probe] = await evaluate([bookFor(positions)]);
      if (preserves(probe)) {
        kept = positions;
        decisions = probe;
      }
    }
  }
  // When the pair did not suffice, try dropping whole contiguous chunks.
  // A failed chunk says nothing about its subsets. Always finish with size 1,
  // and if any single deletion succeeds, test ALL deletions on the new book.
  let size = kept.length >= 8 ? Math.floor(kept.length / 2) : 1;
  while (kept.length > 0) {
    const trials = [];
    for (let start = 0; start + size <= kept.length; start += size) {
      trials.push([...kept.slice(0, start), ...kept.slice(start + size)]);
    }
    if (trials.length) {
      const pairs = await evaluate(trials.map(bookFor));
      const first = pairs.findIndex(preserves);
      if (first !== -1) {
        kept = trials[first];
        decisions = pairs[first];
        continue;
      }
    }
    if (size === 1) break;
    size = Math.max(1, Math.floor(size / 2));
  }
  return { keptPositions: kept.map(i => i + 1), orders: bookFor(kept), decisions };
}
