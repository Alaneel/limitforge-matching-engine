// Exercise the public command, not its helper: a third party must be able to
// replay both reduced price decisions without trusting the shrinking logic.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import "./bridge.js";
import "./receipt.js";

const here = fileURLToPath(new URL("./", import.meta.url));
const root = resolve(here, "../..");
const example = join(here, "examples/reference-witness");
const fixture = join(example, "source-receipt.json");
const jar = resolve(process.env.AUCTION_JAR || join(root, "target/limitforge-engine-1.0.0.jar"));
const wasm = resolve(process.env.AUCTION_WASM || join(root, "target/auction-wasm/auction.wasm"));
const { instance } = await WebAssembly.instantiate(await readFile(wasm), {});
const codec = globalThis.LimitForgeReceipt;
const clear = (orders, ref) => globalThis.LimitForgeWasm.runAuction(instance.exports, orders, ref);
const below = "99.999999999999999999999999999999";
const above = "100.000000000000000000000000000001";

async function workspace(t) {
  const dir = await mkdtemp(join(tmpdir(), "auction-witness-test-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  return dir;
}

function cli(dir, name, args) {
  const result = spawnSync(process.execPath, [join(here, name + ".mjs"), ...args], {
    cwd: dir, env: { ...process.env, AUCTION_JAR: jar }, encoding: "utf8",
    timeout: 60_000, maxBuffer: 1024 * 1024
  });
  if (result.error) throw result.error;
  assert.equal(result.signal, null);
  return result;
}

function run(dir, file, ref) {
  return cli(dir, "find-reference-witness", [file, ref]);
}

function accepted(result) {
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stderr, "");
  return result.stdout;
}

function rejected(result, diagnostic) {
  assert.notEqual(result.status, 0, "unexpected success");
  assert.equal(result.stdout, "", "failures must not publish a partial witness");
  assert.match(result.stderr, diagnostic);
}

const signature = decisions => decisions.map(d => [d.clearingPrice, d.reason]);

function verifyWitness(witness, source, alt) {
  assert.equal(witness.format, "limitforge.reference-witness/v1");
  assert.equal(witness.sourceOrderCount, source.book.orders.length);
  const pos = witness.keptPositions;
  assert.ok(Array.isArray(pos) && pos.length >= 2);
  assert.ok(pos.every((p, i) => Number.isInteger(p) && p > (i ? pos[i - 1] : 0) && p <= witness.sourceOrderCount));
  const orders = pos.map(p => source.book.orders[p - 1]);
  const refs = [source.book.referencePrice, alt];
  const expected = signature(refs.map(r => clear(source.book.orders, r)));
  for (const [i, name] of ["original", "alternate"].entries()) {
    const receipt = codec.decode(JSON.stringify(witness.receipts[name]));
    assert.deepEqual(receipt.book, { orders, referencePrice: refs[i] });
    assert.deepEqual(receipt.decision, clear(orders, refs[i]), "actual Wasm must reproduce every candidate row");
    assert.deepEqual(signature([receipt.decision])[0], expected[i]);
  }
  assert.notEqual(expected[0][0], expected[1][0]);
  for (let drop = 0; drop < orders.length; drop++) {
    const shorter = orders.filter((_, i) => i !== drop);
    assert.notDeepEqual(signature(refs.map(r => clear(shorter, r))), expected,
      "deleting original position " + pos[drop] + " should lose the witness");
  }
}

test("the eight-order fixture shrinks reproducibly; both downloadable receipts replay in Wasm and Java", async t => {
  const dir = await workspace(t);
  const source = codec.decode(await readFile(fixture, "utf8"));
  assert.equal(Number(source.book.referencePrice), Number(below), "regression requires a binary64 collision");
  const output = accepted(run(dir, fixture, below));
  assert.equal(accepted(run(dir, fixture, below)), output, "same inputs should yield identical JSON bytes");
  const witness = JSON.parse(output);
  verifyWitness(witness, source, below);
  assert.deepEqual(witness.keptPositions, [2, 7]);
  const target = [["101.00", "HIGHEST_PRICE"], ["99.00", "NEAREST_REFERENCE"]];
  assert.deepEqual(signature([witness.receipts.original.decision, witness.receipts.alternate.decision]), target);
  // Check the guide's stronger, fixture-only claim over all 2^8 subsets.
  assert.equal(source.book.orders.length, 8);
  let matches = 0;
  for (let mask = 0; mask < 256; mask++) {
    const orders = source.book.orders.filter((_, i) => (mask & (1 << i)) !== 0);
    const decisions = [source.book.referencePrice, below].map(r => clear(orders, r));
    const containsBoth = (mask & 0b01000010) === 0b01000010;
    if (containsBoth) {
      assert.deepEqual(signature(decisions), target);
      matches++;
    } else {
      assert.notDeepEqual(signature(decisions), target);
    }
  }
  assert.equal(matches, 64);
  for (const name of ["original", "alternate"]) {
    assert.deepEqual(JSON.parse(await readFile(join(example, "reduced-" + name + ".json"), "utf8")), witness.receipts[name]);
    const file = join(dir, name + ".json");
    await writeFile(file, JSON.stringify(witness.receipts[name]), { flag: "wx" });
    assert.match(accepted(cli(dir, "verify-receipt", [file])), /Java reproduced/);
  }
});

test("a tampered losing row fails before an unchanged-winner result; invalid and opening references are not evidence", async t => {
  const dir = await workspace(t);
  const source = codec.decode(await readFile(fixture, "utf8"));
  source.decision.candidates[0].matchedQuantity++;
  await writeFile(join(dir, "tampered.json"), JSON.stringify(source));
  rejected(run(dir, "tampered.json", above), /\/decision\/candidates\/0\/matchedQuantity/);
  rejected(run(dir, fixture, "1e2"), /reference|price|decimal/i);
  rejected(run(dir, fixture, above), /no .*witness|different .*prices|same .*price/i);
  const orders = source.book.orders;
  await writeFile(join(dir, "opening.json"), codec.encode(orders, null, clear(orders, null)));
  rejected(run(dir, "opening.json", below), /closing|opening|reference/i);
});

async function fullBook(t, prices, ref, alt) {
  const dir = await workspace(t);
  // 31 buys, a sell, 31 sells, a buy. In both books, deleting any one of
  // the 64 original orders loses the observed pair of outcomes.
  const orders = Array.from({ length: 64 }, (_, i) => ({
    side: i < 31 || i === 63 ? "BUY" : "SELL",
    price: prices[i < 31 ? 0 : i === 31 ? 1 : i < 63 ? 2 : 3], quantity: 1_000_000
  }));
  const outcomes = book => signature([ref, alt].map(r => clear(book, r)));
  const target = outcomes(orders);
  for (let i = 0; i < orders.length; i++) {
    assert.notDeepEqual(outcomes(orders.filter((_, j) => j !== i)), target);
  }
  const text = codec.encode(orders, ref, clear(orders, ref));
  await writeFile(join(dir, "capacity.json"), text);
  const witness = JSON.parse(accepted(run(dir, "capacity.json", alt)));
  verifyWitness(witness, codec.decode(text), alt);
  return witness;
}

const precise = integer => integer + "." + "9".repeat(29) + "8";
const midpoint = (integer, lastDigit) => integer + ".4" + "9".repeat(28) + lastDigit;

test("the crossing pair at positions 32 and 64 survives even though all 64 single deletions fail", async t => {
  const lo = precise(998), hi = precise(999);
  const witness = await fullBook(t, [lo, lo, hi, hi], midpoint(999, 8), midpoint(999, 7));
  assert.deepEqual(witness.keptPositions, [32, 64], "only the low sell and high buy are needed together");
});

test("a 64-order four-level book handles large deletion batches without claiming a two-order witness", async t => {
  // At the winning prices the only orders are *low buys* and *high sells*:
  // they cannot cross. The outer sell and buy supply the executable volume.
  // A batch of all 64 one-deletion trials exceeds Java's 1 MiB input cap.
  const lo = precise(997), hi = precise(998);
  const witness = await fullBook(t, [lo, precise(996), hi, precise(999)], midpoint(998, 8), midpoint(998, 7));
  assert.deepEqual(signature([witness.receipts.original.decision, witness.receipts.alternate.decision]),
    [[hi, "HIGHEST_PRICE"], [lo, "NEAREST_REFERENCE"]]);
  assert.ok(witness.keptPositions.length >= 4 && witness.keptPositions.includes(32) && witness.keptPositions.includes(64),
    "both inner levels and both outer orders are necessary; there is no two-order shortcut");
});
