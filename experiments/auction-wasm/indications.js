// An indication is a fresh auction over a prefix, not a trade or a book update.
// The selector supplied by the caller owns all prices, quantities and tie-breaks.
(() => {
  'use strict';
  function trace(orders, referencePrice, run) {
    if (!Array.isArray(orders) || orders.length > 64) throw new RangeError('Expected at most 64 orders');
    return orders.map((_, index) => {
      const {clearingPrice, candidates, reason} = run(orders.slice(0, index + 1), referencePrice);
      const base = {step: index + 1, clearingPrice, reason};
      // No clearing price means there is no selected level to measure excess at.
      if (clearingPrice === null) return {...base, matchedQuantity: 0, imbalanceQuantity: null, imbalanceSide: null};
      const row = candidates.find(c => c.price === clearingPrice);
      if (!row) throw new Error('Missing selected candidate at step ' + (index + 1));
      return {...base, matchedQuantity: row.matchedQuantity, imbalanceQuantity: row.imbalance,
        imbalanceSide: row.buyQuantity > row.sellQuantity ? 'BUY' : row.buyQuantity < row.sellQuantity ? 'SELL' : 'NONE'};
    });
  }
  globalThis.LimitForgeIndications = Object.freeze({trace});
})();
