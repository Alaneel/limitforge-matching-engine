// Interaction tests: real Wasm + UI scripts, with only the DOM surface replaced.
import assert from 'node:assert/strict';
import {resolveObjectURL} from 'node:buffer';
import {readFile} from 'node:fs/promises';
import {test} from 'node:test';
import vm from 'node:vm';

const read = p => readFile(new URL(p, import.meta.url), 'utf8');
const js = (await Promise.all(['bridge.js','receipt.js','workbench.js'].map(read))).join('\n');
const wasm = await readFile(process.env.AUCTION_WASM ?? new URL('../../target/auction-wasm/auction.wasm', import.meta.url));
const sample = await read('examples/midpoint-receipt.json');

async function mount(t) {
  const elements = new Map();
  let ready;
  const initialized = new Promise(resolve => {ready = resolve;});
  function make(id) {
    const handlers = new Map();
    return {
      value:'', textContent:'', disabled:true,
      append() {}, replaceChildren() {}, setAttribute(k,v) {this[k]=v;}, removeAttribute(k) {delete this[k];},
      addEventListener(type, fn) {
        handlers.set(type, fn);
        if (id === 'receipt-file' && type === 'change') ready();
      },
      fire(type, target = this) {return handlers.get(type)({target, preventDefault(){}});}
    };
  }
  function el(id) {
    if (!elements.has(id)) elements.set(id, make(id));
    return elements.get(id);
  }
  el('orders').value = 'SELL 32.00 100\nBUY 32.20 100';
  el('kernel').content = {textContent:wasm.toString('base64')};
  vm.runInNewContext(js, {Blob, URL, WebAssembly, TextEncoder, Uint8Array, atob, performance,
    location:{protocol:'file:'}, document:{readyState:'complete', getElementById:el, createElement:() => make('')}});
  t.after(() => {if (el('save-receipt').href) URL.revokeObjectURL(el('save-receipt').href);});
  await initialized;
  return el;
}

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
  let finish;
  files.files = [{size:sample.length, text:() => new Promise(resolve => {finish=resolve;})}];
  const pending = files.fire('change');
  el('orders').value = 'BUY 10.00 3';
  el('form').fire('input', el('orders'));
  finish(sample);
  await pending;
  assert.equal(el('orders').value, 'BUY 10.00 3');
  assert.equal(el('save-receipt').href, undefined);
  files.files = [{size:65537, text:() => {throw Error('Should not read');}}];
  await files.fire('change');
  assert.match(el('receipt-status').textContent, /exceeds 64 KiB/);
  files.files = [new Blob([sample])];
  await files.fire('change');
  assert.equal(el('orders').value, 'SELL 31.90 200\nBUY 32.40 200');
  assert.match(el('receipt-status').textContent, /matched every field/);
});
