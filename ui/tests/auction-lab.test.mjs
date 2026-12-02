import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { setImmediate as settle } from "node:timers/promises";
import test from "node:test";
import { inputPrice, startLab } from "../public/auction-lab/lab.js";

const corpus = JSON.parse(await readFile(new URL("../public/auction-lab/examples.json", import.meta.url), "utf8"));
const stored = id => corpus.presets.find(p => p.id === id).report;
const ok = json => ({ ok: true, json: async () => json });
const below = "32.149999999999999999999999999999";
const above = "32.150000000000000000000000000001";
const cases = [
  ["baseline", "32.00", "31.90"],
  ["higher-open", "32.30", "32.40"],
  ["no-cross", "32.00", "No closing price"],
  ["below-midpoint", below, "31.90"],
  ["above-midpoint", above, "32.40"]
];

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
    assert.equal(url, "./run-view");
    return onPost(options);
  });
  return { element, buttons, calls };
}

function assertShown(element, id, reference, winner) {
  assert.equal(element("winner").textContent, winner, id);
  assert.equal(element("reference").textContent, reference, id);
  assert.deepEqual(JSON.parse(element("receipt").textContent), stored(id), id);
  const selected = element("rows").children.filter(row => row.dataset.selected === "true");
  assert.deepEqual(selected.map(row => row.children[0].textContent), winner === "No closing price" ? [] : [winner], id);
  if (selected.length) assert.equal(selected[0].children.at(-1).textContent, "Selected", id);
}

test("static presets replay without POST; no cross is not a zero-price close", async () => {
  const { element, buttons, calls } = await lab("replay");
  assert.equal(element("editor").disabled, true);
  assert.match(element("status").textContent, /stored Java replay: baseline/);
  assert.equal(Number(below), Number(above), "this witness must collapse under binary64");
  for (const [id, reference, winner] of cases) {
    assert.equal(buttons[id].disabled, false, id);
    buttons[id].fire("click");
    assertShown(element, id, reference, winner);
    if (id === "no-cross") assert.match(element("why").textContent, /0 closing executions.*1 execution.*32\.00/);
  }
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
    if (["OS", "OB"].includes(order.orderId)) order.price = "32.30";
    if (order.orderId === "CB") order.price = "31.80";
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
  const callsBeforeInvalidInput = calls.length;
  for (const invalid of ["0.001", "999.990000000000000000000000000001", "32." + "0".repeat(31)]) {
    edit("opening", invalid);
    element("controls").fire("submit");
    assert.equal(element("result").dataset.state, "stale", invalid);
  }
  assert.equal(pending.length, 4);
  assert.equal(calls.length, callsBeforeInvalidInput, "invalid inputs must not issue a request");
});

test("input canonicalization preserves exact bounds, 30-digit fractions, and at least two places", () => {
  for (const value of ["0", "0.00", "0.001", "1e2", "-1", "1000", "NaN", "", "3,2",
    "0.009999999999999999999999999999", "999.990000000000000000000000000001", "32." + "0".repeat(31)]) {
    assert.equal(inputPrice(value), null, value);
  }
  for (const [value, expected] of [[".01", "0.01"], ["32", "32.00"], ["32.3", "32.30"],
    ["000032.100100", "32.1001"], ["999.990000", "999.99"], ["999.989999999999999999999999999999", "999.989999999999999999999999999999"],
    [below, below], [above, above]]) {
    assert.equal(inputPrice(value), expected, value);
  }
});

test("live custom input sends the last fractional digit unchanged and displays the returned Java winner", async () => {
  let response;
  const { element, calls } = await lab("live", () => ok(response));
  for (const [id, reference, winner] of cases.slice(-2)) {
    element("opening").value = reference;
    element("opening").fire("input");
    response = stored(id);
    element("controls").fire("submit");
    await settle();
    const { url, options } = calls.at(-1);
    assert.equal(url, "./run-view");
    assert.equal(options.method, "POST");
    const request = JSON.parse(options.body);
    assert.deepEqual(Object.fromEntries(request.orders.map(o => [o.orderId, o.price])),
      { OS: reference, OB: reference, CS: "31.90", CB: "32.40" });
    assert.equal(element("result").dataset.state, "ready");
    assertShown(element, id, reference, winner);
  }
});

test("two candidate rows that collapse to the same Number retain distinct labels and a single exact winner", async () => {
  const ask = "31.90";
  const bid = "31.900000000000000000000000000001";
  assert.equal(Number(ask), Number(bid));
  // UI-only receipt: substitute two price strings throughout an existing winning-bid case.
  // This specifies the engine's answer for the renderer; it does not test the auction algorithm.
  const receipt = JSON.parse(JSON.stringify(stored("higher-open")), (_, value) =>
    value === "32.30" ? "32.15" : value === "32.40" ? bid : value);
  const { element } = await lab("live", () => ok(receipt));
  for (const [id, value] of [["opening", "32.15"], ["bid", bid]]) {
    element(id).value = value;
    element(id).fire("input");
  }
  element("controls").fire("submit");
  await settle();
  assert.equal(element("result").dataset.state, "ready");
  assert.equal(element("winner").textContent, bid);
  assert.deepEqual(element("rows").children.map(row => [
    row.children[0].textContent, row.dataset.selected, row.children.at(-1).textContent
  ]), [[ask, "false", "Not selected"], [bid, "true", "Selected"]]);
});

test("numeric prices in either auction decision are rejected without overwriting the last verified receipt", async () => {
  let bad;
  const { element, buttons } = await lab("live", () => ok(bad));
  for (const [phase, field] of [["CLOSE", "referencePrice"], ["OPEN", "clearingPrice"]]) {
    bad = structuredClone(stored("above-midpoint"));
    const decision = bad.auctions.find(a => a.phase === phase && a.instrument === "SIA").decision;
    assert.equal(decision[field], above, phase);
    decision[field] = Number(decision[field]); // Rounded to 32.15; no longer the engine's exact decimal.
    buttons["above-midpoint"].fire("click");
    await settle();
    assert.equal(element("result").dataset.state, "error", phase);
    assertShown(element, "baseline", "32.00", "31.90");
  }
});

test("an embedded corpus with a numeric candidate price fails closed, without fetching a fallback", async () => {
  const altered = structuredClone(corpus);
  const closing = altered.presets.find(p => p.id === "above-midpoint").report.auctions.find(a => a.phase === "CLOSE").decision;
  closing.candidates[0].price = Number(closing.candidates[0].price);
  const { element, buttons, calls } = await lab(null, null, { textContent: JSON.stringify(altered) });
  assert.equal(element("mode").dataset.mode, "unavailable");
  assert.ok(Object.values(buttons).every(b => b.disabled));
  assert.deepEqual(calls, []);
});

test("the base request cannot silently round an unedited price", async () => {
  const altered = structuredClone(corpus);
  altered.request.orders.find(order => order.orderId === "CS").price = 31.9;
  const { element, calls } = await lab(null, null, { textContent: JSON.stringify(altered) });
  assert.equal(element("mode").dataset.mode, "unavailable");
  assert.deepEqual(calls, []);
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
  for (const [id, reference, winner] of cases) {
    assert.equal(buttons[id].disabled, false, id);
    buttons[id].fire("click");
    assertShown(element, id, reference, winner);
  }
  assert.equal(element("editor").disabled, true);
  element("controls").fire("submit");
  assert.deepEqual(calls, []);
});
