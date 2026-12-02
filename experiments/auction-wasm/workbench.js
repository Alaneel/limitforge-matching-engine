// UI adapter only. Price selection and candidate volumes are Rust exports.
(() => {
  'use strict';
  const byId = id => document.getElementById(id);
  const books = {
    open: ['SELL 32.00 100\nBUY 32.20 100', ''],
    imbalance: ['SELL 31.90 100\nBUY 32.40 200\nBUY 31.90 100', ''],
    close: ['SELL 31.90 200\nBUY 32.40 200', '32.00']
  };
  const explanations = {
    MAX_VOLUME: 'This level matches more shares than its closest competitor.',
    MIN_IMBALANCE: 'Paired volume ties. This level leaves fewer shares unpaired.',
    NEAREST_REFERENCE: 'Volume and imbalance tie. This level is closest to the last trade.',
    HIGHEST_PRICE: 'Volume, imbalance and any reference did not break the tie. The higher price wins.',
    ONLY_CANDIDATE: 'Only one eligible limit price could trade.',
    NO_CROSS: 'No candidate can pair a buyer and seller.',
    NO_LIMIT_PRICE: 'The book has no candidate price.'
  };
  let kernel;

  function parseBook(text) {
    return text.split(/\r?\n/).flatMap((line, i) => {
      if (!line.trim()) return [];
      const fields = line.trim().split(/\s+/);
      if (fields.length !== 3 || !/^[1-9]\d{0,6}$/.test(fields[2]) || Number(fields[2]) > 1000000)
        throw new Error('Line ' + (i + 1) + ': use SIDE PRICE SHARES (1 to 1,000,000 shares).');
      return [{side: fields[0].toUpperCase(), price: fields[1], quantity: Number(fields[2])}];
    });
  }
  function render(d) {
    byId('winner').textContent = d.clearingPrice ?? 'No clearing price';
    byId('why').textContent = explanations[d.reason];
    const rows = d.candidates.map(c => {
      const row = document.createElement('tr');
      const selected = c.price === d.clearingPrice;
      if (selected) row.className = 'chosen';
      for (const value of [c.price, c.buyQuantity, c.sellQuantity, c.matchedQuantity, c.imbalance, selected ? 'Yes' : '—']) {
        const cell = document.createElement('td'); cell.textContent = String(value); row.append(cell);
      }
      return row;
    });
    byId('rows').replaceChildren(...rows);
  }
  function clear(first = false) {
    const orders = parseBook(byId('orders').value);
    const ref = byId('reference').value.trim() || null;
    const start = performance.now();
    const decision = globalThis.LimitForgeWasm.runAuction(kernel, orders, ref);
    const elapsed = performance.now() - start;
    if (first && (decision.clearingPrice !== '32.20' || decision.reason !== 'HIGHEST_PRICE' ||
        decision.candidates.length !== 2 || decision.candidates.some(c => c.matchedQuantity !== 100)))
      throw new Error('The opening example failed its startup check.');
    render(decision);
    byId('timing').textContent = 'Last bridge + Wasm call: ' + (elapsed < 0.1 ? '<0.1' : elapsed.toFixed(1)) +
      ' ms. Excludes book text parsing, display and module startup; limited by the browser clock.';
    byId('status').textContent = 'Calculated in this browser · ' + orders.length + ' orders · ' + decision.reason;
    if (first) byId('startup').textContent = 'Navigation start to first checked result in the DOM: ' +
      performance.now().toFixed(1) + ' ms on this load (not first paint).';
  }
  function recalculate() {
    try { clear(); }
    catch (error) {
      byId('winner').textContent = 'No result';
      byId('why').textContent = 'Fix the input and clear the book again.';
      byId('rows').replaceChildren();
      byId('timing').textContent = 'Last evaluation: no valid result.';
      byId('status').textContent = error.message;
    }
  }
  async function start() {
    const encoded = byId('kernel').content.textContent.trim();
    const bytes = Uint8Array.from(atob(encoded), ch => ch.charCodeAt(0));
    const {instance} = await WebAssembly.instantiate(bytes, {});
    kernel = instance.exports;
    clear(true);
    for (const id of ['scenario','orders','reference','run']) byId(id).disabled = false;
    byId('form').addEventListener('submit', event => { event.preventDefault(); recalculate(); });
    byId('form').addEventListener('input', () => { byId('status').textContent = 'Inputs changed. Clear the book to update the displayed result.'; });
    byId('scenario').addEventListener('change', event => {
      [byId('orders').value, byId('reference').value] = books[event.target.value];
      recalculate();
    });
  }
  function delivery() {
    const nav = performance.getEntriesByType('navigation')[0];
    byId('delivery').textContent = location.protocol === 'file:' ? 'Document opened from disk: no HTTP transfer.'
      : nav?.encodedBodySize ? 'Navigation Timing: ' + nav.encodedBodySize + ' encoded document body bytes, ' +
        nav.transferSize + ' transfer bytes (cache and headers can affect this).'
      : 'Browser did not report the encoded navigation size; see the build receipt for the uncompressed file size.';
  }
  if (document.readyState === 'complete') delivery();
  else window.addEventListener('load', delivery, {once:true});
  start().catch(() => { byId('status').textContent = 'The embedded calculation could not start or verify its result. Open the built HTML in a browser with WebAssembly and BigInt enabled.'; });
})();
