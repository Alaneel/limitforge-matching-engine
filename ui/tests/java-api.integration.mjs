import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { readFile } from "node:fs/promises";
import { once } from "node:events";
import { fileURLToPath } from "node:url";
import test from "node:test";
import { recordedB2OneLotJson, scenarios } from "../lib/scenarios.ts";
import { parseSimulationResult } from "../lib/simulation.ts";

const repoRoot = fileURLToPath(new URL("../../", import.meta.url));

async function startJavaApi() {
  const child = spawn("java", [
    "-Dlogback.configurationFile=logback-container.xml",
    "-cp", "target/limitforge-engine-1.0.0.jar",
    "com.trading.api.SimulationServer", "0",
  ], { cwd: repoRoot, stdio: ["ignore", "pipe", "pipe"] });
  let output = "";
  const baseUrl = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      child.kill();
      reject(new Error(`Java API did not start: ${output}`));
    }, 15_000);
    function fail(error) {
      clearTimeout(timer);
      reject(error);
    }
    child.once("error", fail);
    child.once("exit", (code) => fail(new Error(`Java API exited (${code}): ${output}`)));
    function collect(chunk) {
      output = (output + chunk.toString()).slice(-8_192);
      const match = output.match(/listening on (http:\/\/127\.0\.0\.1:(\d+))/);
      if (match && Number(match[2]) > 0) {
        clearTimeout(timer);
        resolve(match[1]);
      }
    }
    child.stdout.on("data", collect);
    child.stderr.on("data", collect);
  });
  return { child, baseUrl };
}

async function stopJavaApi(child) {
  if (child.exitCode !== null || child.signalCode !== null) return;
  const exited = once(child, "exit");
  child.kill("SIGTERM");
  const timer = setTimeout(() => child.kill("SIGKILL"), 3_000);
  try { await exited; } finally { clearTimeout(timer); }
}

test("built dashboard Worker forwards isolated batches to the real Java API", { timeout: 30_000 }, async t => {
  const { child, baseUrl } = await startJavaApi();
  try {
    const { default: worker } = await import(new URL("../dist/server/index.js", import.meta.url));
    const scenario = await readFile(new URL("../../examples/simulation-request.json", import.meta.url), "utf8");
    const context = { waitUntil() {}, passThroughOnException() {} };
    const environment = {
      ASSETS: { fetch: async () => new Response("Not found", { status: 404 }) },
      SIMULATION_API_URL: baseUrl,
    };
    const run = (body, origin = "http://localhost", env = environment) => worker.fetch(
      new Request("http://localhost/api/simulations", {
        method: "POST", headers: { "Content-Type": "application/json", Origin: origin }, body,
      }), env, context,
    );

    const first = await run(scenario);
    assert.equal(first.status, 200);
    const result = await first.json();
    assert.deepEqual(result.executions, [{
      time: "10:00:01", instrument: "SIA", price: 32.1, quantity: 100,
      seller: "SELLER", buyer: "BUYER", sellOrderId: "S1", buyOrderId: "B1",
    }]);
    assert.deepEqual(result.positions, [
      { clientId: "BUYER", instrument: "SIA", netPosition: 100 },
      { clientId: "SELLER", instrument: "SIA", netPosition: -100 },
    ]);
    assert.deepEqual(result.rejections, []);
    assert.deepEqual(await (await run(scenario)).json(), result);

    const empty = JSON.parse(scenario);
    empty.orders = [];
    const emptyBatch = await run(JSON.stringify(empty));
    assert.equal(emptyBatch.status, 400);
    assert.equal((await emptyBatch.json()).error.code, "INVALID_REQUEST");
    const noFills = await run(scenarios.find((scenario) => scenario.id === "no-fill").json);
    assert.equal(noFills.status, 200);
    assert.deepEqual((await noFills.json()).executions, []);

    const auctionResponse = await run(scenarios.find((scenario) => scenario.id === "auction").json);
    assert.equal(auctionResponse.status, 200);
    const auction = parseSimulationResult(await auctionResponse.text());
    assert.deepEqual(auction.executions.map(({ time, price, sellOrderId, buyOrderId }) => [time, price, sellOrderId, buyOrderId]), [
      ["09:30", "32.2", "OPEN-S", "OPEN-B"], ["16:10", "32.1", "CLOSE-S", "CLOSE-B"],
    ]);
    assert.deepEqual(auction.openPrices, { SIA: "32.2" });
    assert.deepEqual(auction.closePrices, { SIA: "32.1" });

    const riskResponse = await run(scenarios.find((scenario) => scenario.id === "risk").json);
    assert.equal(riskResponse.status, 200);
    const risk = parseSimulationResult(await riskResponse.text());
    assert.equal(risk.executions.length, 1);
    assert.deepEqual(risk.rejections, [
      { orderId: "BAD-LOT", reason: "REJECTED-INVALID LOT SIZE" },
      { orderId: "OVERSELL", reason: "REJECTED-POSITION CHECK FAILED" },
    ]);
    assert.deepEqual(risk.positions, [{ clientId: "BUYER", instrument: "SIA", netPosition: "100" }]);

    await t.test("the recorded B2 exercise reproduces the CSV session and runs its one-lot edit", async () => {
      const exported = JSON.parse(await readFile(new URL("../public/session.json", import.meta.url), "utf8"));
      const { id, openPrice, closePrice } = exported.instrument;
      const baselineResponse = await run(scenarios.find(preset => preset.id === "recorded-b2").json);
      assert.equal(baselineResponse.status, 200);
      const baseline = await baselineResponse.json();
      assert.deepEqual(baseline, {
        executions: exported.executions.map(({ sequence, ...fill }, i) => {
          assert.equal(sequence, i + 1);
          return fill;
        }),
        rejections: exported.rejections,
        positions: exported.positions,
        openPrices: openPrice === null ? {} : { [id]: openPrice },
        closePrices: closePrice === null ? {} : { [id]: closePrice },
      });
      const oneLotResponse = await run(recordedB2OneLotJson);
      assert.equal(oneLotResponse.status, 200);
      const rawOneLot = await oneLotResponse.text();
      const oneLot = JSON.parse(rawOneLot);
      const published = await readFile(new URL("../../examples/results/recorded-b2-one-lot.json", import.meta.url), "utf8");
      assert.deepEqual(JSON.parse(published), oneLot, "the no-setup example must contain the complete Java response");
      assert.deepEqual(parseSimulationResult(published), parseSimulationResult(rawOneLot), "numeric literals in the example must keep their precision");
      const morning = baseline.executions.filter(fill => fill.time === "10:50");
      assert.deepEqual(morning.map(fill => [fill.sellOrderId, fill.buyOrderId, fill.quantity, fill.price]),
        [["B1", "C3", 4000, 32.1], ["B3", "C3", 200, 32.2]]);
      assert.ok(baseline.executions.every(fill => fill.sellOrderId !== "B2" && fill.buyOrderId !== "B2"));
      // Same clients, instrument and time: it is the order IDs that prove which fill changed.
      assert.deepEqual(oneLot, {
        ...baseline,
        rejections: baseline.rejections.filter(row => row.orderId !== "B2"),
        executions: baseline.executions.flatMap(fill => fill !== morning[1] ? [fill] : [
          { ...fill, sellOrderId: "B2", quantity: 100, price: 32.1 }, { ...fill, quantity: 100 },
        ]),
      });
      const totals = result => result.executions.reduce(([shares, cents], fill) =>
        [shares + fill.quantity, cents + Math.round(fill.price * 100) * fill.quantity], [0, 0]);
      assert.deepEqual(totals(baseline), [6800, 21_809_000]);
      assert.deepEqual(totals(oneLot), [6800, 21_808_000]);
    });

    const invalid = await run('{"clients":[],"clients":[]}');
    assert.equal(invalid.status, 400);
    assert.equal((await invalid.json()).error.code, "INVALID_JSON");
    assert.equal((await run(scenario, "https://other.example")).status, 403);
    const unconfigured = await run(scenario, "http://localhost", { ASSETS: environment.ASSETS });
    assert.equal(unconfigured.status, 503);
    assert.equal((await unconfigured.json()).error.code, "SIMULATION_BACKEND_UNCONFIGURED");
  } finally {
    await stopJavaApi(child);
  }
});
