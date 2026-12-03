import assert from "node:assert/strict";
import test from "node:test";
import { shrinkReferenceWitness } from "./reference-witness.mjs";

// Synthetic oracles control which deletions pass; the CLI integration tests
// exercise the real engines. Use prices which collapse to one IEEE-754 value.
const refs = ["100.00", "100." + "0".repeat(29) + "1"];
const pair = (size, ok = true) => refs.map((referencePrice, i) => ({
  referencePrice, clearingPrice: refs[ok ? i : 0], reason: ["HIGHEST_PRICE", "NEAREST_REFERENCE"][i],
  candidates: [{ matchedQuantity: size }]
}));
const frozenOrders = ids => Object.freeze([...ids].map(id => Object.freeze({ id })));
function harness(f) {
  const batches = [];
  const evaluate = async books => {
    const keys = books.map(orders => orders.map(o => o.id).join(""));
    batches.push(keys);
    return keys.map(k => f(k));
  };
  return { evaluate, batches };
}
const shrink = (orders, evaluate) => shrinkReferenceWitness(orders, ...refs, evaluate);

test("directly probes two winners even when no single deletion works, in either order and reference direction", async () => {
  for (const [low, high] of [refs, ["9.99", "10.00"]]) {
    for (const reverse of [false, true]) {
      const orders = [
        { id: "A", side: "BUY", price: low, quantity: 7 }, { id: "B", side: "SELL", price: high, quantity: 3 },
        { id: "C", side: "BUY", price: high, quantity: 42 }, { id: "D", side: "SELL", price: low, quantity: 9 }
      ];
      if (reverse) orders.reverse();
      const whole = reverse ? "DCBA" : "ABCD", two = reverse ? "DC" : "CD";
      const { evaluate, batches } = harness(key => {
        const d = pair(key.length);
        const winners = reverse ? [high, low] : [low, high];
        for (let i = 0; i < 2; i++) d[i].clearingPrice = winners[key === whole || key === two ? i : 0];
        return d;
      });
      const result = await shrink(orders, evaluate);
      assert.deepEqual(result.keptPositions, reverse ? [1, 2] : [3, 4]);
      assert.deepEqual(result.orders.map(o => o.id).join(""), two);
      assert.deepEqual(batches, [[whole], [two], [two[1], two[0]]]);
    }
  }
});

test("non-crossing orders at the winning levels do not trigger a two-order probe", async () => {
  const orders = [
    { id: "A", side: "BUY", price: refs[0] }, { id: "B", side: "SELL", price: refs[1] },
    { id: "C", side: "BUY", price: "150.00" }, { id: "D", side: "SELL", price: "50.00" }
  ];
  const { evaluate, batches } = harness(key => pair(key.length, key === "ABCD"));
  assert.deepEqual((await shrink(orders, evaluate)).keptPositions, [1, 2, 3, 4]);
  assert.deepEqual(batches, [["ABCD"], ["BCD", "ACD", "ABD", "ABC"]]);
});

test("an apparently matching two-order price pair must retain the reasons too; otherwise fall back", async () => {
  const orders = [
    { id: "A", side: "BUY", price: refs[1] }, { id: "B", side: "SELL", price: refs[0] },
    { id: "C", side: "BUY", price: "150.00" }, { id: "D", side: "SELL", price: "50.00" }
  ];
  const { evaluate, batches } = harness(key => {
    const d = pair(key.length, ["ABCD", "ABC", "AB"].includes(key));
    if (key === "AB") d[1].reason = "HIGHEST_PRICE";
    return d;
  });
  assert.deepEqual((await shrink(orders, evaluate)).keptPositions, [1, 2, 3]);
  assert.deepEqual(batches[1], ["AB"]);
});

test("retests previously indispensable orders after a later deletion; returns the fresh final pair", async () => {
  const orders = frozenOrders("ABCDE");
  const accepts = new Set(["ABCDE", "ACDE", "CDE", "CE"]);
  const { evaluate, batches } = harness(key => pair(key.length, accepts.has(key)));
  const result = await shrink(orders, evaluate);
  assert.deepEqual(result, { keptPositions: [3, 5], orders: [orders[2], orders[4]], decisions: pair(2) });
  assert.deepEqual(batches[1], ["BCDE", "ACDE", "ABDE", "ABCE", "ABCD"]);
  assert.deepEqual(batches[2], ["CDE", "ADE", "ACE", "ACD"]);
  assert.deepEqual(batches.at(-1), ["E", "C"]); // Both final one-order deletions actually ran.
});

test("surviving prices and both reasons must be exactly the original ordered pair", async () => {
  const orders = frozenOrders("ABCD");
  const { evaluate } = harness(key => {
    const result = pair(key.length, key.length >= 3);
    if (key === "BCD") result[0].reason = "MAX_VOLUME";
    if (key === "ACD") result[1].reason = "HIGHEST_PRICE";
    if (key === "ABD") [result[0].clearingPrice, result[1].clearingPrice] = refs.toReversed();
    return result;
  });
  assert.deepEqual((await shrink(orders, evaluate)).keptPositions, [1, 2, 3]);
});

test("chooses the same earliest passing deletion; one-deletion minimal does not imply shortest", async () => {
  const orders = frozenOrders("ABCDEF");
  const accepts = new Set(["ABCDEF", "BCDEF", "ACDEF", "CE"]);
  const { evaluate, batches } = harness(key => pair(key.length, accepts.has(key)));
  const a = await shrink(orders, evaluate);
  const b = await shrink(orders, evaluate);
  assert.deepEqual(a, b);
  assert.deepEqual(a.keptPositions, [2, 3, 4, 5, 6]);
  assert.ok(batches.at(-1).every(key => !accepts.has(key)));
  // CE is a shorter valid subsequence of even the result; only multi-order
  // deletions can reach it. The public guarantee deliberately does not claim it.
  assert.equal(accepts.has(a.orders.filter(o => "CE".includes(o.id)).map(o => o.id).join("")), true);
});

test("chunk removal handles the 64-order limit without a long sequence of single removals", async () => {
  const orders = Object.freeze(Array.from({ length: 64 }, (_, i) => Object.freeze({ id: i })));
  let calls = 0;
  const result = await shrink(orders, async books => {
    calls++;
    return books.map(book => pair(book.length, book.some(o => o.id === 62) && book.some(o => o.id === 63)));
  });
  assert.deepEqual(result.keptPositions, [63, 64]);
  assert.ok(calls < 20);
});

test("equal-valued duplicate orders keep separate original positions, including with no initial reference", async () => {
  const bid = Object.freeze({ side: "BUY" }), ask = Object.freeze({ side: "SELL" });
  const orders = Object.freeze([bid, bid, ask]);
  const result = await shrinkReferenceWitness(orders, null, refs[1], async books => books.map(book => {
    const d = pair(book.length, book.includes(bid) && book.includes(ask));
    d[0].referencePrice = null;
    return d;
  }));
  assert.deepEqual(result.keptPositions, [2, 3]);
  assert.deepEqual(result.orders, [bid, ask]);
  assert.equal(result.decisions[0].referencePrice, null);
});

test("rejects equal references, no witness, malformed oracle output and books beyond the receipt limit", async () => {
  const orders = frozenOrders("AB");
  const never = () => assert.fail("oracle must not be called");
  await assert.rejects(shrinkReferenceWitness(orders, refs[0], refs[0], never), /distinct/);
  await assert.rejects(shrink(Array(65).fill(orders[0]), never), /64/);
  await assert.rejects(shrink(orders, async () => [pair(2, false)]), /different non-null clearing prices/);
  const noTrade = pair(2);
  noTrade[0].clearingPrice = null;
  await assert.rejects(shrink(orders, async () => [noTrade]), /different non-null clearing prices/);
  await assert.rejects(shrink(orders, async () => []), /wrong number/);
  await assert.rejects(shrink(orders, async () => [[pair(2)[0]]]), /omitted/);
  await assert.rejects(shrink(orders, async () => [pair(2).reverse()]), /does not match/);
  await assert.rejects(shrink(orders, async () => { throw new Error("Java unavailable"); }), /Java unavailable/);
});
