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
  assert.match(html, /href="\/auction-lab\/index\.html"/);
  assert.match(html, /Schema v<!-- -->1/);
  assert.match(html, /7<!-- --> executions/);
  assert.doesNotMatch(html, /site-creator-vinext-starter|react-loading-skeleton/);
});

test("dashboard build includes the verified static replay, not the live server mode", async () => {
  for (const file of ["index.html", "lab.js", "style.css", "mode.json", "examples.json"]) {
    const source = await readFile(new URL("../public/auction-lab/" + file, import.meta.url));
    const built = await readFile(new URL("../dist/client/auction-lab/" + file, import.meta.url));
    assert.deepEqual(built, source, file);
    if (file === "mode.json") assert.equal(JSON.parse(built).mode, "replay");
  }
});
