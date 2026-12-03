// Finite model, not random sampling: every ordered nonempty book of length 1..3
// over eight order types. Each source book is evaluated by both real engines.
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import './bridge.js';
import {auctionIndex, corroborateBook, javaDecisions, requestFor} from './java-oracle.mjs';

const low = '99.00', high = '101.00';
// On a tie between these two prices the expected side of the midpoint is
// known by construction, without using either engine's price parser.
const references = [
  [null, high, 'HIGHEST_PRICE'],
  ['99.' + '9'.repeat(30), low, 'NEAREST_REFERENCE'],
  ['100.00', high, 'HIGHEST_PRICE'],
  ['100.' + '0'.repeat(29) + '1', high, 'NEAREST_REFERENCE']
];
const alphabet = ['BUY', 'SELL'].flatMap(side => [low, high].flatMap(price =>
  [1, 2].map(quantity => ({side, price, quantity}))));

function* sequences(prefix = []) {
  if (prefix.length) yield prefix;
  if (prefix.length < 3) for (const order of alphabet) yield* sequences([...prefix, order]);
}

// A pencil-and-paper oracle specific to two price levels. It never sorts an
// order book or calls a production helper. Do not generalize it into a matcher.
function model([buyLow, buyHigh, sellLow, sellHigh], [referencePrice, onTie, tieReason]) {
  const candidates = [];
  function add(price, buyQuantity, sellQuantity) {
    candidates.push({price, buyQuantity, sellQuantity, matchedQuantity: Math.min(buyQuantity, sellQuantity),
      imbalance: Math.abs(buyQuantity - sellQuantity)});
  }
  if (buyLow + sellLow) add(low, buyLow + buyHigh, sellLow);
  if (buyHigh + sellHigh) add(high, buyHigh, sellLow + sellHigh);
  const [a,b] = candidates;
  let clearingPrice = null, reason = 'NO_CROSS';
  if (candidates.some(c => c.matchedQuantity > 0)) {
    if (!b) { clearingPrice = a.price; reason = 'ONLY_CANDIDATE'; }
    else if (a.matchedQuantity !== b.matchedQuantity) {
      clearingPrice = a.matchedQuantity > b.matchedQuantity ? low : high; reason = 'MAX_VOLUME';
    } else if (a.imbalance !== b.imbalance) {
      clearingPrice = a.imbalance < b.imbalance ? low : high; reason = 'MIN_IMBALANCE';
    } else { clearingPrice = onTie; reason = tieReason; }
  }
  return {referencePrice, clearingPrice, reason, candidates};
}

test('reordering and same-price splits preserve the final decision across the finite two-price model', async t => {
  const {instance} = await WebAssembly.instantiate(await readFile(process.env.AUCTION_WASM ??
    new URL('../../target/auction-wasm/auction.wasm', import.meta.url)), {});
  const ordersList = [...sequences()];
  assert.equal(new Set(ordersList.map(orders => JSON.stringify(orders))).size, 8 + 64 + 512);
  assert.equal(ordersList.length, 584);
  const reasons = new Map();
  for (const setting of references) {
    const [ref] = setting;
    const {request, books} = requestFor(ordersList.map(orders => ({orders, ref})));
    const java = await javaDecisions(request), index = auctionIndex(java);
    const representatives = new Map();
    for (const book of books) {
      const totals = [0, 0, 0, 0]; // buy low, buy high, sell low, sell high
      for (const o of book.orders) totals[(o.side === 'SELL' ? 2 : 0) + (o.price === high ? 1 : 0)] += o.quantity;
      const key = totals.join(',');
      // The error message is also an input one can paste into the offline tool.
      const witness = 'ref=' + (ref ?? 'none') + '\n' +
        book.orders.map(o => [o.side, o.price, o.quantity].join(' ')).join('\n');
      const {decision} = corroborateBook(java, book, index);
      const wasm = globalThis.LimitForgeWasm.runAuction(instance.exports, book.orders, ref);
      assert.deepEqual(wasm, decision, 'Wasm vs Java:\n' + witness);
      assert.deepEqual(decision, model(totals, setting), 'Java vs two-price arithmetic:\n' + witness);
      const first = representatives.get(key);
      if (first) {
        assert.deepEqual(wasm, first.decision, 'Equivalent final books:\n' + first.witness + '\nvs\n' + witness);
        first.lengths.add(book.orders.length);
      } else representatives.set(key, {decision: wasm, witness, lengths: new Set([book.orders.length])});
      reasons.set(decision.reason, (reasons.get(decision.reason) ?? 0) + 1);
    }
    assert.equal(representatives.size, 128, 'distinct four-bin liquidity vectors at a fixed reference');
    assert.equal([...representatives.values()].filter(v => v.lengths.size > 1).length, 30,
      'same liquidity submitted in different numbers of orders, not just in different order');
  }
  assert.deepEqual(Object.fromEntries(reasons), {NO_CROSS:896, ONLY_CANDIDATE:448, MAX_VOLUME:480,
    MIN_IMBALANCE:288, NEAREST_REFERENCE:112, HIGHEST_PRICE:112});
  t.diagnostic('584 ordered books × 4 references = 2,336 full decisions; 128 liquidity groups per reference.');
});
