// UI adapter only. Price selection and candidate volumes are Rust exports.
(() => {
  'use strict';
  const byId = id => document.getElementById(id);
  const books = {
    open: ['SELL 32.00 100\nBUY 32.20 100', ''],
    imbalance: ['SELL 31.90 100\nBUY 32.40 200\nBUY 31.90 100', ''],
    close: ['SELL 31.90 200\nBUY 32.40 200', '32.00'],
    'sell-third': ['SELL 99.00 40\nBUY 101.00 100\nSELL 100.00 80\nBUY 100.00 60', ''],
    'buy-third': ['SELL 99.00 40\nBUY 101.00 100\nBUY 100.00 60\nSELL 100.00 80', '']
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
  let kernel, downloadUrl;
  let historyBook;
  // Ignore a slow file read if the visitor has since chosen a different input.
  let revision = 0;

  function retireReceipt(message) {
    revision++;
    const link = byId('save-receipt');
    link.removeAttribute('href');
    link.setAttribute('aria-disabled', 'true');
    if (downloadUrl) URL.revokeObjectURL(downloadUrl);
    downloadUrl = null;
    byId('receipt-status').textContent = message;
  }

  function offerReceipt(text, message) {
    retireReceipt(message);
    downloadUrl = URL.createObjectURL(new Blob([text], {type: 'application/json'}));
    const link = byId('save-receipt');
    link.href = downloadUrl;
    link.setAttribute('aria-disabled', 'false');
    byId('receipt-json').value = text;
  }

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
  function calculate(orders, ref) {
    const start = performance.now();
    const decision = globalThis.LimitForgeWasm.runAuction(kernel, orders, ref);
    const elapsed = performance.now() - start;
    return { decision, elapsed };
  }
  function setHistory(book) {
    historyBook = book;
    byId('indication-rows').replaceChildren();
    byId('indications-status').textContent = book ? '' : 'Clear the book to see its indications.';
    if (book && byId('indications-panel').open) showHistory();
  }
  function showHistory() {
    if (!historyBook || !byId('indications-panel').open || historyBook.shown) return;
    const {orders, ref} = historyBook;
    const steps = globalThis.LimitForgeIndications.trace(orders, ref,
      (prefix, fixedRef) => globalThis.LimitForgeWasm.runAuction(kernel, prefix, fixedRef));
    const rows = steps.map(({step, clearingPrice, matchedQuantity, imbalanceSide, imbalanceQuantity, reason}) => {
      const order = orders[step - 1];
      const excess = imbalanceSide === null ? '—' : imbalanceSide === 'NONE' ? 'Balanced'
        : imbalanceQuantity + ' ' + imbalanceSide.toLowerCase();
      const row = document.createElement('tr');
      for (const value of [step, [order.side, order.price, order.quantity].join(' '), clearingPrice ?? '—',
        matchedQuantity, excess, reason]) {
        const cell = document.createElement('td'); cell.textContent = String(value); row.append(cell);
      }
      return row;
    });
    byId('indication-rows').replaceChildren(...rows);
    byId('indications-status').textContent = rows.length ? rows.length +
      (rows.length === 1 ? ' hypothetical close.' : ' hypothetical closes.') + ' No fills are carried forward.'
      : 'No orders, so there are no steps.';
    historyBook.shown = true;
  }
  function present(orders, ref, {decision, elapsed}, message) {
    const text = globalThis.LimitForgeReceipt.encode(orders, ref, decision);
    render(decision);
    offerReceipt(text, message);
    byId('timing').textContent = 'Last bridge + Wasm call: ' + (elapsed < 0.1 ? '<0.1' : elapsed.toFixed(1)) +
      ' ms. Excludes book text parsing, display and module startup; limited by the browser clock.';
    byId('status').textContent = 'Calculated in this browser · ' + orders.length + ' orders · ' + decision.reason;
    setHistory({orders, ref});
  }
  function clear(first = false) {
    const orders = parseBook(byId('orders').value);
    const ref = byId('reference').value.trim() || null;
    const result = calculate(orders, ref);
    const {decision} = result;
    if (first && (decision.clearingPrice !== '32.20' || decision.reason !== 'HIGHEST_PRICE' ||
        decision.candidates.length !== 2 || decision.candidates.some(c => c.matchedQuantity !== 100)))
      throw new Error('The opening example failed its startup check.');
    present(orders, ref, result, 'Receipt ready for the displayed calculation.');
    if (first) byId('startup').textContent = 'Navigation start to first checked result in the DOM: ' +
      performance.now().toFixed(1) + ' ms on this load (not first paint).';
  }
  function recalculate() {
    try { clear(); }
    catch (error) {
      setHistory(null);
      retireReceipt('No receipt to save. Correct the order book and clear it again.');
      byId('winner').textContent = 'No result';
      byId('why').textContent = 'Fix the input and clear the book again.';
      byId('rows').replaceChildren();
      byId('timing').textContent = 'Last evaluation: no valid result.';
      byId('status').textContent = error.message;
    }
  }
  function replay(text) {
    const codec = globalThis.LimitForgeReceipt;
    const {book, decision} = codec.decode(text);
    const result = calculate(book.orders, book.referencePrice);
    codec.assertDecision(decision, result.decision);
    // Do not replace the current book or its displayed decision on a mismatch.
    present(book.orders, book.referencePrice, result, 'Replay matched every field. This receipt can be saved again.');
    byId('orders').value = book.orders.map(o => [o.side, o.price, o.quantity].join(' ')).join('\n');
    byId('reference').value = book.referencePrice ?? '';
    byId('scenario').value = 'custom';
  }
  function replayFailed(error) {
    retireReceipt('Receipt not applied. ' + error.message + ' Displayed book has not been replaced.');
  }
  async function start() {
    const encoded = byId('kernel').content.textContent.trim();
    const bytes = Uint8Array.from(atob(encoded), ch => ch.charCodeAt(0));
    const {instance} = await WebAssembly.instantiate(bytes, {});
    kernel = instance.exports;
    clear(true);
    byId('indications-panel').addEventListener('toggle', showHistory);
    for (const id of ['scenario','orders','reference','run','receipt-json','replay-receipt','receipt-file']) byId(id).disabled = false;
    byId('form').addEventListener('submit', event => { event.preventDefault(); recalculate(); });
    byId('form').addEventListener('input', event => {
      if (event.target !== byId('scenario')) byId('scenario').value = 'custom';
      byId('status').textContent = 'Inputs changed. Clear the book to update the displayed result.';
      setHistory(null);
      retireReceipt('Book edited. Clear it before downloading a receipt.');
      byId('receipt-json').value = '';
    });
    byId('scenario').addEventListener('change', event => {
      if (event.target.value === 'sell-third' || event.target.value === 'buy-third') byId('indications-panel').open = true;
      [byId('orders').value, byId('reference').value] = books[event.target.value];
      recalculate();
    });
    byId('receipt-json').addEventListener('input', () => retireReceipt('Receipt edited. Replay it before downloading.'));
    byId('replay-receipt').addEventListener('click', () => {
      try { replay(byId('receipt-json').value); } catch (error) { replayFailed(error); }
    });
    byId('receipt-file').addEventListener('change', async event => {
      const file = event.target.files[0];
      if (!file) return;
      retireReceipt('Reading receipt file locally…');
      const current = revision;
      event.target.value = ''; // Allow the same file to be chosen again.
      try {
        if (file.size > globalThis.LimitForgeReceipt.MAX_BYTES) throw new Error('File exceeds 64 KiB.');
        const text = await file.text();
        if (current === revision) replay(text);
      } catch (error) { if (current === revision) replayFailed(error); }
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
