import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";

async function render() {
  const workerUrl = new URL("../dist/server/index.js", import.meta.url);
  workerUrl.searchParams.set("test", `${process.pid}-${Date.now()}`);
  const { default: worker } = await import(workerUrl.href);

  return worker.fetch(
    new Request("http://localhost/", {
      headers: { accept: "text/html" },
    }),
    {
      ASSETS: {
        fetch: async () => new Response("Not found", { status: 404 }),
      },
    },
    {
      waitUntil() {},
      passThroughOnException() {},
    },
  );
}

test("server-renders the LimitForge dashboard", async () => {
  const response = await render();
  assert.equal(response.status, 200);
  assert.match(response.headers.get("content-type") ?? "", /^text\/html\b/i);

  const html = await response.text();
  assert.match(html, /<title>LimitForge — Matching Engine Dashboard<\/title>/i);
  assert.match(html, /LimitForge/);
  assert.match(html, /Java order matching engine/);
  assert.match(html, /Order book/);
  assert.match(html, /Recent executions/);
  assert.match(html, /Client positions/);
  assert.match(html, /Engine export loaded/);
  assert.match(html, /Schema v<!-- -->1/);
  assert.match(html, /7<!-- --> executions/);
  assert.match(html, /Simulation Lab/);
  assert.match(html, /Executed prices from the engine export/);
  assert.match(html, /Illustrative depth/);
  assert.match(html, /Order-book depth is not included/);
  assert.match(html, /<title>#1 · 09:30:00 · 32\.10 · 1,000 units<\/title>/);
  assert.doesNotMatch(html, /site-creator-vinext-starter|react-loading-skeleton/);
  const session = JSON.parse(await readFile(new URL("../public/session.json", import.meta.url), "utf8"));
  assertChartMatchesExport(html, session.executions);
});

function assertChartMatchesExport(html, executions) {
  const svg = html.match(/<svg\b[^>]*aria-labelledby="execution-chart-title execution-chart-description"[\s\S]*?<\/svg>/)?.[0];
  assert.ok(svg, "missing recorded execution chart");
  const points = [...svg.matchAll(/<circle\b([^>]*)>\s*<title>([^<]*)<\/title>\s*<\/circle>/g)];
  assert.equal(points.length, executions.length, "plot one point for each recorded execution");
  const seconds = time => time.split(":").reduce((n, s, i) => n + Number(s) * [3600, 60, 1][i], 0);
  const coordinate = (attrs, name) => {
    const match = attrs.match(new RegExp('\\b' + name + '="([^"]+)"'));
    assert.ok(match && Number.isFinite(Number(match[1])), "missing chart coordinate " + name);
    return Number(match[1]);
  };
  points.forEach(([, , label], index) => {
    const { sequence, time, price, quantity } = executions[index];
    const displayTime = time.length === 5 ? time + ":00" : time;
    assert.equal(label, `#${sequence} · ${displayTime} · ${price.toFixed(2)} · ${quantity.toLocaleString("en-US")} units`);
  });
  // Test relative placement without tying the data to a particular viewport.
  for (const [field, source] of [
    ["cx", executions.map(e => seconds(e.time))],
    ["cy", executions.map(e => -e.price)],
  ]) {
    if (!source.length) continue;
    const pixels = points.map(([, attrs]) => coordinate(attrs, field));
    const min = Math.min(...source), span = Math.max(...source) - min;
    const left = Math.min(...pixels), width = Math.max(...pixels) - left;
    if (!span) { assert.equal(width, 0); continue; }
    assert.ok(width > 0, "distinct data values must not collapse");
    pixels.forEach((value, i) => assert.ok(
      Math.abs((value - left) / width - (source[i] - min) / span) < 1e-7,
      `execution ${executions[i].sequence}: ${field} does not match the export`
    ));
  }
}
