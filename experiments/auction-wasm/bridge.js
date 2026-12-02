(function (root) {
  "use strict";

  const SCALE = 10n ** 30n;
  const LIMIT = 1000n * SCALE;
  const REASONS = ["NO_LIMIT_PRICE", "NO_CROSS", "ONLY_CANDIDATE", "MAX_VOLUME",
    "MIN_IMBALANCE", "NEAREST_REFERENCE", "HIGHEST_PRICE"];
  const FUNCTIONS = ["reset", "add_order", "evaluate", "winner_index", "reason_code",
    "price_hi", "price_lo", "buy_qty", "sell_qty"];

  function readPrice(text) {
    if (typeof text !== "string") throw new TypeError("Price must be a decimal string");
    const match = /^([0-9]+)(?:\.([0-9]{1,30}))?$/.exec(text);
    // JavaScript's $ may match before a final newline; require the whole input.
    if (!match || match[0] !== text) {
      throw new RangeError("Price needs an integer part and at most 30 fractional digits; no whitespace or exponent");
    }
    const integer = match[1].replace(/^0+(?=[0-9])/, "");
    if (integer.length > 3) throw new RangeError("Price must be positive and less than 1000");
    const value = BigInt(integer) * SCALE + BigInt((match[2] || "").padEnd(30, "0"));
    if (value <= 0n || value >= LIMIT) throw new RangeError("Price must be positive and less than 1000");
    return value;
  }

  function textPrice(value) {
    const fraction = (value % SCALE).toString().padStart(30, "0").replace(/0+$/, "");
    return (value / SCALE).toString() + "." + fraction.padEnd(2, "0");
  }

  function limbs(value) {
    return [BigInt.asIntN(64, value >> 64n), BigInt.asIntN(64, value)];
  }

  function runAuction(exports, orders, reference = null) {
    if (!Array.isArray(orders) || orders.length > 64) throw new RangeError("Orders must be an array of at most 64 entries");
    const parsed = [];
    let totalBuy = 0;
    let totalSell = 0;
    // Validate the entire request before touching the stateful WASM instance.
    // An indexed loop also rejects sparse arrays instead of skipping their holes.
    for (let index = 0; index < orders.length; index++) {
      const order = orders[index];
      if (!order || typeof order !== "object" || Array.isArray(order) ||
          (order.side !== "BUY" && order.side !== "SELL")) {
        throw new TypeError("Each order must have side BUY or SELL");
      }
      if (!Number.isInteger(order.quantity) || order.quantity < 1 || order.quantity > 1000000) {
        throw new RangeError("Order quantity must be an integer from 1 to 1000000");
      }
      const side = order.side === "BUY" ? 0 : 1;
      parsed.push({ side, price: readPrice(order.price), quantity: order.quantity });
      if (side === 0) totalBuy += order.quantity;
      else totalSell += order.quantity;
    }
    const ref = reference === null ? 0n : readPrice(reference);
    if (!exports || FUNCTIONS.some(name => typeof exports[name] !== "function")) {
      throw new TypeError("WASM auction exports are incomplete");
    }
    exports.reset();
    for (const order of parsed) {
      if (exports.add_order(order.side, ...limbs(order.price), order.quantity) !== 0) {
        throw new Error("WASM rejected a validated order");
      }
    }
    const count = exports.evaluate(...limbs(ref));
    const winner = exports.winner_index();
    const reason = exports.reason_code();
    if (!Number.isInteger(count) || count < 0 || count > parsed.length ||
        !Number.isInteger(winner) || winner < -1 || winner >= count ||
        !Number.isInteger(reason) || reason < 0 || reason >= REASONS.length ||
        ((reason < 2) !== (winner === -1)) || ((count === 0) !== (reason === 0))) {
      throw new Error("WASM returned an invalid decision header");
    }
    const candidates = [];
    let previous = 0n;
    for (let index = 0; index < count; index++) {
      // WebAssembly i64 results appear signed in JS, including unsigned low limbs.
      const value = (BigInt.asUintN(64, exports.price_hi(index)) << 64n) |
        BigInt.asUintN(64, exports.price_lo(index));
      const buy = exports.buy_qty(index);
      const sell = exports.sell_qty(index);
      if (value <= previous || value >= LIMIT ||
          !Number.isInteger(buy) || buy < 0 || buy > totalBuy ||
          !Number.isInteger(sell) || sell < 0 || sell > totalSell) {
        throw new Error("WASM returned an invalid candidate row");
      }
      candidates.push({ price: textPrice(value), buyQuantity: buy, sellQuantity: sell,
        matchedQuantity: Math.min(buy, sell), imbalance: Math.abs(buy - sell) });
      previous = value;
    }
    // Selection and reason are exclusively the kernel's, not a JavaScript matcher.
    return { referencePrice: ref === 0n ? null : textPrice(ref),
      clearingPrice: winner === -1 ? null : candidates[winner].price,
      reason: REASONS[reason], candidates };
  }

  root.LimitForgeWasm = Object.freeze({ readPrice, runAuction });
})(globalThis);
