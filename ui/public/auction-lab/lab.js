// All prices, quantities, and reasons displayed as results come from a Java receipt.
// The browser edits request inputs and presents the response; it does not rank candidates.
const reasons = {
  MAX_VOLUME: "This price matches more shares than the next-best candidate.",
  MIN_IMBALANCE: "The best candidates match the same number of shares. This one leaves fewer shares unpaired.",
  NEAREST_REFERENCE: "The best candidates tie on paired shares and imbalance. This price is closer to the reference.",
  HIGHEST_PRICE: "Paired shares, imbalance and any available reference did not break the tie. The higher price wins.",
  ONLY_CANDIDATE: "This was the only limit price in the closing book, and shares could trade there.",
  NO_CROSS: "No candidate price could pair a buyer with a seller.",
  NO_LIMIT_PRICE: "The closing book contained no limit price to test."
};
const price = value => value == null ? "None" : value.toFixed(2);
const count = (n, noun) => n + " " + noun + (n === 1 ? "" : "s");
const isQuantity = n => Number.isSafeInteger(n) && n >= 0;
const isPrice = n => Number.isFinite(n) && n > 0;

export function inputPrice(value) {
  const text = value.trim();
  if (!/^(?:\d+(?:\.\d{0,2})?|\.\d{1,2})$/.test(text)) return null;
  const n = Number(text);
  return n >= 0.01 && n <= 999.99 ? n : null;
}

function requestFor(base, opening, bid) {
  return { ...base, orders: base.orders.map(order => {
    if (order.orderId === "OS" || order.orderId === "OB") return { ...order, price: opening };
    if (order.orderId === "CB") return { ...order, price: bid };
    return order;
  }) };
}

function closingEvidence(report) {
  const close = report?.auctions?.find(a => a.phase === "CLOSE" && a.instrument === "SIA")?.decision;
  const sim = report?.simulation;
  if (!close || !Object.hasOwn(reasons, close.reason) || !Array.isArray(close.candidates) ||
      !Array.isArray(sim?.executions) || !sim.closePrices || !sim.openPrices ||
      !(close.referencePrice === null || isPrice(close.referencePrice)) ||
      !(close.clearingPrice === null || isPrice(close.clearingPrice)) ||
      (sim.closePrices.SIA ?? null) !== close.clearingPrice ||
      !close.candidates.every(c => isPrice(c.price) &&
        [c.buyQuantity, c.sellQuantity, c.matchedQuantity, c.imbalance].every(isQuantity))) {
    throw new Error("The receipt does not contain a usable SIA closing decision.");
  }
  const selected = close.candidates.find(c => close.clearingPrice === c.price);
  if (close.clearingPrice !== null && !selected) throw new Error("The selected price is missing from the receipt.");
  return { close, selected, sim };
}

async function loadJson(fetcher, url, options) {
  const response = await fetcher(url, options);
  if (!response.ok) throw new Error("The server returned HTTP " + response.status + ".");
  return response.json();
}

export async function startLab(doc, fetcher = globalThis.fetch) {
  const ids = ["mode", "status", "presets", "editor", "controls", "opening", "bid", "run", "winner",
    "why", "rows", "reference", "result", "receipt", "mode-help"];
  const ui = Object.fromEntries(ids.map(id => [id, doc.getElementById(id)]));
  const buttons = [...ui.presets.querySelectorAll("button[data-preset]")];
  let latest = 0;
  let inFlight;
  let corpus, mode;
  let shown = "the previous receipt";

  function state(kind, message) {
    ui.result.dataset.state = kind;
    ui.status.textContent = message;
    ui.result.setAttribute("aria-busy", String(kind === "loading"));
  }
  function active(id) {
    for (const button of buttons) button.setAttribute("aria-pressed", String(button.dataset.preset === id));
  }
  function invalidate() {
    latest++;
    inFlight?.abort();
    inFlight = undefined;
    ui.run.disabled = mode !== "live";
  }
  function show(report, label) {
    const { close, selected, sim } = closingEvidence(report);
    const rows = close.candidates.map(c => {
      const row = doc.createElement("tr");
      row.dataset.selected = String(c === selected);
      for (const value of [price(c.price), c.buyQuantity, c.sellQuantity, c.matchedQuantity, c.imbalance,
        c === selected ? "Selected" : "Not selected"]) {
        const cell = doc.createElement("td");
        cell.textContent = String(value);
        row.append(cell);
      }
      return row;
    });
    if (!rows.length) {
      const row = doc.createElement("tr");
      const cell = doc.createElement("td");
      cell.colSpan = 6;
      cell.textContent = "No candidate limit prices.";
      row.append(cell);
      rows.push(row);
    }
    ui.rows.replaceChildren(...rows);
    ui.reference.textContent = price(close.referencePrice);
    ui.winner.textContent = selected ? price(close.clearingPrice) : "No closing price";
    const closingFills = sim.executions.filter(e => e.instrument === "SIA" && /^16:10(?::00)?$/.test(e.time)).length;
    const quantities = selected
      ? count(selected.matchedQuantity, "share") + " paired; " + selected.imbalance + " unpaired."
      : count(closingFills, "closing execution") + ". Session total: " + count(sim.executions.length, "execution") +
        ". Opening price: " + price(sim.openPrices.SIA) + ".";
    ui.why.textContent = reasons[close.reason] + " " + quantities;
    ui.receipt.textContent = JSON.stringify(report, null, 2);
    shown = label + " (opening " + price(inputPrice(ui.opening.value)) + ", closing bid " + price(inputPrice(ui.bid.value)) + ")";
    state("ready", "Showing " + shown + ".");
  }
  function edited() {
    invalidate();
    active(null);
    state("stale", "Inputs changed. Run to update; still showing " + shown + ".");
  }
  async function run() {
    if (mode !== "live") return;
    invalidate();
    const version = latest;
    const opening = inputPrice(ui.opening.value);
    const bid = inputPrice(ui.bid.value);
    if (opening === null || bid === null) {
      state("stale", "Enter prices from 0.01 to 999.99 with at most two decimal places. Still showing " + shown + ".");
      return;
    }
    inFlight = new AbortController();
    ui.run.disabled = true;
    state("loading", "Running the local Java engine. Until it finishes, the displayed result is " + shown + ".");
    try {
      const report = await loadJson(fetcher, "./run", {
        method: "POST", headers: { "Content-Type": "application/json" }, signal: inFlight.signal,
        body: JSON.stringify(requestFor(corpus.request, opening, bid))
      });
      if (version === latest) show(report, "a new local Java run");
    } catch (error) {
      if (version === latest) state("error", "Run failed: " + error.message + " Still showing " + shown + ". You can retry.");
    } finally {
      if (version === latest) {
        inFlight = undefined;
        ui.run.disabled = false;
      }
    }
  }
  function pick(id, initial = false) {
    const preset = corpus.presets.find(p => p.id === id);
    if (!preset) return;
    invalidate();
    ui.opening.value = preset.opening;
    ui.bid.value = preset.bid;
    active(id);
    if (mode === "live" && !initial) return run();
    show(preset.report, "the stored Java replay: " + id);
  }

  ui.editor.disabled = true;
  ui.run.disabled = true;
  for (const button of buttons) button.disabled = true;
  ui.controls.addEventListener("submit", event => { event.preventDefault(); void run(); });
  try {
    // Only the single-file export has an inline corpus. It never contacts a server.
    const embedded = doc.querySelector('script[type="application/json"]#offline-replay');
    const [config, examples] = embedded
      ? [{ mode: "replay" }, JSON.parse(embedded.textContent)]
      : await Promise.all([loadJson(fetcher, "./mode.json"), loadJson(fetcher, "./examples.json")]);
    if (!["live", "replay"].includes(config.mode)) throw new Error("Unknown lab mode.");
    const supported = ["baseline", "higher-open", "no-cross"];
    if (!Array.isArray(examples.request?.orders) || !Array.isArray(examples.presets)) throw new Error("Missing lab examples.");
    for (const id of supported) {
      const p = examples.presets.find(p => p.id === id);
      if (!p || inputPrice(p.opening) === null || inputPrice(p.bid) === null) throw new Error("Missing preset: " + id);
      closingEvidence(p.report);
    }
    mode = config.mode;
    corpus = examples;
    ui.mode.dataset.mode = mode;
    ui.mode.textContent = mode === "live" ? "Live · local Java" : "Replay · recorded Java";
    ui["mode-help"].textContent = mode === "live"
      ? "The baseline is a stored example. Edit a price and run, or choose a preset, to ask the local Java engine for a new receipt."
      : "Choose a verified preset to inspect its stored Java receipt. Custom prices require the local Java lab.";
    pick("baseline", true);
    ui.editor.disabled = mode !== "live";
    for (const button of buttons) {
      button.disabled = !supported.includes(button.dataset.preset);
      button.addEventListener("click", () => { void pick(button.dataset.preset); });
    }
    for (const input of [ui.opening, ui.bid]) input.addEventListener("input", edited);
  } catch (error) {
    mode = undefined;
    ui.editor.disabled = true;
    ui.run.disabled = true;
    for (const button of buttons) button.disabled = true;
    ui.mode.textContent = "Unavailable";
    ui.mode.dataset.mode = "unavailable";
    ui["mode-help"].textContent = "No live or replay result could be verified. Reload to retry.";
    state("error", "Lab unavailable: " + error.message);
  }
}

if (typeof document !== "undefined") void startLab(document);
