import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { setImmediate as settle } from "node:timers/promises";
import test from "node:test";
import { inputPrice, startLab } from "../public/auction-lab/lab.js";

const corpus = JSON.parse(await readFile(new URL("../public/auction-lab/examples.json", import.meta.url), "utf8"));
const stored = id => corpus.presets.find(p => p.id === id).report;
const ok = json => ({ ok: true, json: async () => json });

// Minimal event and text surfaces only. The names/values below come from published Java receipts.
class Element extends EventTarget {
  dataset = {};
  children = [];
  attrs = {};
  setAttribute(k, v) { this.attrs[k] = v; }
  querySelectorAll() { return this.children; }
  append(child) { this.children.push(child); }
  replaceChildren(...children) { this.children = children; }
  fire(type) { this.dispatchEvent(new Event(type, { cancelable: true })); }
}

async function lab(mode, onPost, embedded = null) {
  const elements = new Map();
  const element = id => {
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  };
  const buttons = Object.fromEntries(corpus.presets.map(({ id }) => {
    const button = new Element();
    button.dataset.preset = id;
    element("presets").append(button);
    return [id, button];
  }));
  const calls = [];
  await startLab({ getElementById: element, createElement: () => new Element(),
    querySelector: () => embedded }, async (url, options) => {
    calls.push({ url, options });
    if (url === "./mode.json") return ok({ mode });
    if (url === "./examples.json") return ok(corpus);
    assert.equal(url, "./run");
    return onPost(options);
  });
  return { element, buttons, calls };
}

test("static presets replay without POST; no cross is not a zero-price close", async () => {
  const { element, buttons, calls } = await lab("replay");
  assert.equal(element("editor").disabled, true);
  assert.match(element("status").textContent, /stored Java replay: baseline/);
  assert.equal(element("winner").textContent, "31.90");
  assert.equal(element("rows").children[0].children.at(-1).textContent, "Selected");
  buttons["higher-open"].fire("click");
  assert.equal(element("winner").textContent, "32.40");
  assert.equal(element("reference").textContent, "32.30");
  buttons["no-cross"].fire("click");
  assert.equal(element("winner").textContent, "No closing price");
  assert.match(element("why").textContent, /0 closing executions.*1 execution.*32\.00/);
  assert.ok(element("rows").children.every(row => row.dataset.selected === "false"));
  assert.deepEqual(JSON.parse(element("receipt").textContent), stored("no-cross"));
  element("controls").fire("submit");
  assert.deepEqual(calls.map(c => c.url), ["./mode.json", "./examples.json"]);
});

test("live uses edited request, rejects superseded success/errors and never substitutes a replay", async () => {
  const pending = [];
  const { element, buttons, calls } = await lab("live", () =>
    new Promise((resolve, reject) => pending.push({ resolve, reject })));
  const edit = (id, value) => {
    element(id).value = value;
    element(id).fire("input");
  };
  assert.equal(element("editor").disabled, false);
  assert.match(element("status").textContent, /stored Java replay/);
  edit("opening", "32.30");
  edit("bid", "31.80");
  assert.equal(element("result").dataset.state, "stale");
  assert.equal(calls.length, 2, "typing alone must not run Java");
  element("controls").fire("submit");
  const { options } = calls.at(-1);
  assert.equal(options.method, "POST");
  const request = structuredClone(corpus.request);
  for (const order of request.orders) {
    if (["OS", "OB"].includes(order.orderId)) order.price = 32.3;
    if (order.orderId === "CB") order.price = 31.8;
  }
  assert.deepEqual(JSON.parse(options.body), request);
  edit("bid", "32.40");
  assert.equal(options.signal.aborted, true);
  pending[0].resolve(ok(stored("no-cross")));
  await settle();
  assert.equal(element("winner").textContent, "31.90");
  assert.equal(element("result").dataset.state, "stale");

  buttons.baseline.fire("click");
  buttons["higher-open"].fire("click");
  pending[2].resolve(ok(stored("higher-open")));
  await settle();
  pending[1].reject(new Error("superseded"));
  await settle();
  assert.equal(element("winner").textContent, "32.40");
  assert.match(element("status").textContent, /new local Java run/);
  assert.equal(element("result").dataset.state, "ready");
  buttons["no-cross"].fire("click");
  pending[3].resolve({ ok: false, status: 503 });
  await settle();
  assert.equal(element("result").dataset.state, "error");
  assert.match(element("status").textContent, /503.*Still showing a new local Java run.*32\.30/);
  assert.equal(element("winner").textContent, "32.40");
  assert.equal(element("run").disabled, false);
  edit("opening", "0.001");
  element("controls").fire("submit");
  assert.equal(pending.length, 4);
  assert.match(element("status").textContent, /at most two decimal places/);
});

test("price inputs are plain decimal amounts between one cent and 999.99", () => {
  for (const value of ["0", "0.00", "0.001", "1e2", "-1", "1000", "NaN", "", "3,2"]) {
    assert.equal(inputPrice(value), null, value);
  }
  for (const [value, expected] of [[".01", 0.01], ["32", 32], ["32.3", 32.3], ["999.99", 999.99]]) {
    assert.equal(inputPrice(value), expected);
  }
});

test("unknown server mode never enables the controls", async () => {
  const { element, buttons, calls } = await lab("unavailable");
  assert.equal(element("editor").disabled, true);
  assert.ok(Object.values(buttons).every(b => b.disabled));
  assert.equal(element("mode").dataset.mode, "unavailable");
  assert.match(element("status").textContent, /unavailable/i);
  assert.equal(calls.length, 2);
});

test("single-file replay switches verified cases without any fetch or runnable custom input", async () => {
  const { buttons, element, calls } = await lab(null, null, { textContent: JSON.stringify(corpus) });
  assert.equal(element("mode").dataset.mode, "replay");
  buttons["higher-open"].fire("click");
  assert.equal(element("winner").textContent, "32.40");
  assert.equal(element("editor").disabled, true);
  element("controls").fire("submit");
  assert.deepEqual(calls, []);
});
