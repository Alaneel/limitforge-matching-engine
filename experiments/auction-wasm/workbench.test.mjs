// Interaction tests: real Wasm + UI scripts, with only the DOM surface replaced.
import assert from 'node:assert/strict';
import {resolveObjectURL} from 'node:buffer';
import {readFile} from 'node:fs/promises';
import {test} from 'node:test';
import vm from 'node:vm';

const read = p => readFile(new URL(p, import.meta.url), 'utf8');
const scripts = await Promise.all(['bridge.js','receipt.js','indications.js','workbench.js'].map(read));
const wasm = await readFile(process.env.AUCTION_WASM ?? new URL('../../target/auction-wasm/auction.wasm', import.meta.url));
const sample = await read('examples/midpoint-receipt.json');

async function mount(t) {
  const elements = new Map();
  let calls = 0;
  let ready;
  const initialized = new Promise(resolve => {ready = resolve;});
  function make(id) {
    const handlers = new Map();
    let text = '';
    return {
      value:'', disabled:true, children:[], open:false,
      get textContent() {return this.children.length ? this.children.map(child => child.textContent).join('') : text;},
      set textContent(value) {text=String(value); this.children=[];},
      append(...children) {this.children.push(...children);},
      replaceChildren(...children) {text=''; this.children=[...children];},
      setAttribute(k,v) {this[k]=v; if (k === 'open') this.open=true;},
      removeAttribute(k) {delete this[k]; if (k === 'open') this.open=false;},
      addEventListener(type, fn) {
        if (!handlers.has(type)) handlers.set(type, []);
        handlers.get(type).push(fn);
        if (id === 'receipt-file' && type === 'change') ready();
      },
      fire(type, target = this) {
        const results = (handlers.get(type) ?? []).map(fn => fn({target, currentTarget:this, preventDefault(){}}));
        return results.some(result => result?.then) ? Promise.all(results) : results.at(-1);
      }
    };
  }
  function el(id) {
    if (!elements.has(id)) elements.set(id, make(id));
    return elements.get(id);
  }
  el('orders').value = 'SELL 32.00 100\nBUY 32.20 100';
  el('kernel').content = {textContent:wasm.toString('base64')};
  const context = vm.createContext({Blob, URL, WebAssembly, TextEncoder, Uint8Array, atob, performance,
    location:{protocol:'file:'}, document:{readyState:'complete', getElementById:el, createElement:() => make('')}});
  for (const [index, source] of scripts.entries()) {
    vm.runInContext(source, context);
    if (index === 0) {
      const real = context.LimitForgeWasm;
      // Count evaluations while delegating every economic result to the real kernel.
      context.LimitForgeWasm = Object.freeze({...real, runAuction(...args) {calls++; return real.runAuction(...args);}});
    }
  }
  t.after(() => {if (el('save-receipt').href) URL.revokeObjectURL(el('save-receipt').href);});
  await initialized;
  el.calls = () => calls;
  return el;
}

const indicationRows = el => el('indication-rows').children.map(row => row.children.map(cell => cell.textContent));
const toggle = (el, open) => {
  el('indications-panel').open = open;
  el('indications-panel').fire('toggle'); // Keyboard activation of a details summary has this same event.
};
const select = (el, value) => {
  el('scenario').value = value;
  el('scenario').fire('change');
  assert.equal(el('indications-panel').open, true);
  el('indications-panel').fire('toggle'); // Browsers dispatch this after programmatic opening too.
};

test('only a freshly computed or matched decision has a downloadable JSON blob', {timeout:4000}, async t => {
  const el = await mount(t);
  const link = el('save-receipt'), draft = el('receipt-json'), orders = el('orders');
  const initialUrl = link.href;
  const initial = JSON.parse(await resolveObjectURL(initialUrl).text());
  assert.equal(initial.decision.clearingPrice, '32.20');
  orders.value = 'SELL 31.90 200\nBUY 32.40 200';
  el('form').fire('input', orders);
  assert.equal(link.href, undefined);
  assert.equal(resolveObjectURL(initialUrl), undefined);
  assert.equal(draft.value, '');
  el('form').fire('submit');
  const goodText = draft.value;
  const changed = JSON.parse(goodText);
  changed.decision.candidates[1].matchedQuantity = 199;
  draft.value = JSON.stringify(changed);
  draft.fire('input');
  el('replay-receipt').fire('click');
  assert.match(el('receipt-status').textContent, /\/decision\/candidates\/1\/matchedQuantity/);
  assert.equal(link.href, undefined);
  assert.equal(el('winner').textContent, '32.40');
  assert.equal(el('reference').value, '');
  draft.value = sample;
  draft.fire('input');
  el('replay-receipt').fire('click');
  assert.match(el('receipt-status').textContent, /matched every field/);
  assert.equal(el('reference').value, '32.150000000000000000000000000001');
  assert.deepEqual(JSON.parse(await resolveObjectURL(link.href).text()), JSON.parse(sample));
});

test('late file reads cannot replace newer edits; oversized files are never read', {timeout:4000}, async t => {
  const el = await mount(t), files = el('receipt-file');
  toggle(el, true);
  assert.equal(indicationRows(el).length, 2);
  let finish;
  files.files = [{size:sample.length, text:() => new Promise(resolve => {finish=resolve;})}];
  const pending = files.fire('change');
  el('orders').value = 'BUY 10.00 3';
  el('form').fire('input', el('orders'));
  finish(sample);
  await pending;
  assert.equal(el('orders').value, 'BUY 10.00 3');
  assert.equal(el('save-receipt').href, undefined);
  assert.deepEqual(indicationRows(el), []);
  assert.match(el('indications-status').textContent, /clear/i);
  files.files = [{size:65537, text:() => {throw Error('Should not read');}}];
  await files.fire('change');
  assert.match(el('receipt-status').textContent, /exceeds 64 KiB/);
  files.files = [new Blob([sample])];
  await files.fire('change');
  assert.equal(el('orders').value, 'SELL 31.90 200\nBUY 32.40 200');
  assert.match(el('receipt-status').textContent, /matched every field/);
  assert.equal(indicationRows(el).length, 2);
  assert.deepEqual(indicationRows(el)[1], ['2','BUY 32.40 200','32.40','200','Balanced','NEAREST_REFERENCE']);
});

test('arrival presets open the panel and show different verified paths to the same final decision', {timeout:4000}, async t => {
  const el = await mount(t);
  assert.equal(el('indications-panel').open, false);
  assert.equal(el.calls(), 1, 'closed initial panel must not run any prefixes');
  select(el, 'sell-third');
  assert.deepEqual(indicationRows(el), [
    ['1','SELL 99.00 40','—','0','—','NO_CROSS'],
    ['2','BUY 101.00 100','101.00','40','60 buy','HIGHEST_PRICE'],
    ['3','SELL 100.00 80','101.00','100','20 sell','HIGHEST_PRICE'],
    ['4','BUY 100.00 60','100.00','120','40 buy','MAX_VOLUME']
  ]);
  assert.equal(el('indications-status').textContent, '4 hypothetical closes. No fills are carried forward.');
  const sellDecision = JSON.parse(el('receipt-json').value).decision;
  const callsAfterSell = el.calls();
  select(el, 'buy-third');
  assert.deepEqual(indicationRows(el), [
    ['1','SELL 99.00 40','—','0','—','NO_CROSS'],
    ['2','BUY 101.00 100','101.00','40','60 buy','HIGHEST_PRICE'],
    ['3','BUY 100.00 60','101.00','40','60 buy','MIN_IMBALANCE'],
    ['4','SELL 100.00 80','100.00','120','40 buy','MAX_VOLUME']
  ]);
  assert.deepEqual(JSON.parse(el('receipt-json').value).decision, sellDecision);
  assert.equal(el.calls() - callsAfterSell, 5, 'one full decision plus four prefixes; toggle must not duplicate work');
});

test('keyboard-equivalent toggle computes lazily and a closed edited panel stays dormant until reopened', {timeout:4000}, async t => {
  const el = await mount(t);
  assert.deepEqual(indicationRows(el), []);
  const initial = el.calls();
  toggle(el, true);
  assert.equal(el.calls() - initial, 2);
  assert.equal(indicationRows(el).length, 2);
  const shown = el.calls();
  toggle(el, false);
  toggle(el, true);
  assert.equal(el.calls(), shown, 'reopening unchanged verified history must reuse its rows');
  toggle(el, false);
  el('orders').value = 'BUY 32.00 100\nSELL 32.00 100\nSELL 32.00 20';
  el('form').fire('input', el('orders'));
  assert.deepEqual(indicationRows(el), []);
  assert.match(el('indications-status').textContent, /clear/i);
  assert.equal(el.calls(), shown, 'typing must not calculate hidden hypothetical closes');
  el('form').fire('submit');
  assert.equal(el.calls(), shown + 1, 'closed panel only computes the ordinary full decision');
  assert.deepEqual(indicationRows(el), []);
  el('indications-panel').fire('toggle');
  assert.equal(el.calls(), shown + 1, 'closed toggle must not evaluate prefixes');
  toggle(el, true);
  assert.equal(el.calls(), shown + 4);
  assert.deepEqual(indicationRows(el), [
    ['1','BUY 32.00 100','—','0','—','NO_CROSS'],
    ['2','SELL 32.00 100','32.00','100','Balanced','ONLY_CANDIDATE'],
    ['3','SELL 32.00 20','32.00','100','20 sell','ONLY_CANDIDATE']
  ]);
});

test('custom edits and failed runs cannot leave an old indication path, including empty-book state', {timeout:4000}, async t => {
  const el = await mount(t);
  select(el, 'sell-third');
  assert.equal(indicationRows(el).length, 4);
  el('orders').value = 'BUY not-a-price 1';
  el('form').fire('input', el('orders'));
  assert.equal(el('scenario').value, 'custom');
  assert.deepEqual(indicationRows(el), []);
  assert.match(el('indications-status').textContent, /clear/i);
  el('form').fire('submit');
  assert.equal(el('winner').textContent, 'No result');
  assert.deepEqual(indicationRows(el), []);
  assert.match(el('indications-status').textContent, /clear/i);
  const failed = el.calls();
  toggle(el, false);
  toggle(el, true);
  assert.equal(el.calls(), failed, 'an invalid run must not become a traceable book');
  assert.deepEqual(indicationRows(el), []);
  el('orders').value = 'SELL 99.00 40';
  el('form').fire('input', el('orders'));
  el('form').fire('submit');
  assert.deepEqual(indicationRows(el), [['1','SELL 99.00 40','—','0','—','NO_CROSS']]);
  assert.equal(el('indications-status').textContent, '1 hypothetical close. No fills are carried forward.');
  el('orders').value = '';
  el('form').fire('input', el('orders'));
  el('form').fire('submit');
  assert.deepEqual(indicationRows(el), []);
  assert.match(el('indications-status').textContent, /no orders/i);
});

test('only a matched receipt replaces open history; tampered or malformed JSON preserves the verified path', {timeout:4000}, async t => {
  const el = await mount(t);
  select(el, 'sell-third');
  const verified = indicationRows(el);
  const verifiedBook = el('orders').value;
  const draft = el('receipt-json');
  const tampered = JSON.parse(sample);
  tampered.decision.candidates[1].matchedQuantity = 199;
  for (const text of [JSON.stringify(tampered), '{']) {
    draft.value = text;
    draft.fire('input');
    assert.deepEqual(indicationRows(el), verified, 'receipt text editing is not a new verified book');
    el('replay-receipt').fire('click');
    assert.match(el('receipt-status').textContent, /Receipt not applied/);
    assert.deepEqual(indicationRows(el), verified);
    assert.equal(el('orders').value, verifiedBook);
    assert.equal(el('winner').textContent, '100.00');
    toggle(el, false);
    toggle(el, true);
    assert.deepEqual(indicationRows(el), verified, 'reopening cannot expose an unverified receipt prefix');
  }
  draft.value = sample;
  draft.fire('input');
  const beforeReplay = el.calls();
  el('replay-receipt').fire('click');
  assert.equal(el.calls() - beforeReplay, 3, 'matched full decision then two real prefix calls');
  assert.match(el('receipt-status').textContent, /matched every field/);
  assert.deepEqual(indicationRows(el), [
    ['1','SELL 31.90 200','—','0','—','NO_CROSS'],
    ['2','BUY 32.40 200','32.40','200','Balanced','NEAREST_REFERENCE']
  ]);
  assert.equal(el('reference').value, '32.150000000000000000000000000001');
  assert.equal(el('indications-status').textContent, '2 hypothetical closes. No fills are carried forward.');
});
