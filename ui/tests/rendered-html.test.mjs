import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import test from "node:test";
import { createTestHarness } from "wrangler";

test("serves the rendered dashboard and its static share image in the local Workers runtime", async t => {
  const server = createTestHarness({ workers: [{ configPath: "./dist/server/wrangler.json" }] });
  t.after(() => server.close());
  await server.listen();
  const response = await server.fetch("/", { headers: { accept: "text/html" } });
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
  assert.doesNotMatch(html, /site-creator-vinext-starter|react-loading-skeleton/);
  assert.match(html, /<meta[^>]+property="og:image"[^>]+content="[^"]*\/og\.png"/);
  const png = await server.fetch("/og.png");
  assert.equal(png.status, 200);
  assert.match(png.headers.get("content-type") ?? "", /^image\/png\b/);
  assert.deepEqual(Buffer.from(await png.arrayBuffer()), await readFile(new URL("../public/og.png", import.meta.url)));
});
