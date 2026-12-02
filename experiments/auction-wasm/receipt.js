(function (root) {
  "use strict";

  const MAX_BYTES = 65536;
  const FORMAT = "limitforge.auction-receipt/v1";
  const SCALE = 10n ** 30n;
  const REASONS = ["NO_LIMIT_PRICE", "NO_CROSS", "ONLY_CANDIDATE", "MAX_VOLUME",
    "MIN_IMBALANCE", "NEAREST_REFERENCE", "HIGHEST_PRICE"];
  const readPrice = root.LimitForgeWasm?.readPrice;
  if (typeof readPrice !== "function") throw new Error("Load bridge.js before receipt.js");

  function fail(path, message) {
    throw new Error(message + " at " + path);
  }

  function pointer(key) {
    return String(key).replace(/~/g, "~0").replace(/\//g, "~1");
  }

  function fields(value, names, path) {
    if (!value || typeof value !== "object" || Array.isArray(value)) fail(path, "Expected an object");
    for (const name of names) {
      if (!Object.hasOwn(value, name)) fail(path + "/" + name, "Missing field");
    }
    for (const name of Reflect.ownKeys(value)) {
      if (typeof name !== "string" || !names.includes(name)) {
        fail(path + "/" + pointer(name), "Unknown field");
      }
    }
  }

  function price(value, path, nullable = false) {
    if (value === null && nullable) return null;
    let units;
    try {
      units = readPrice(value);
    } catch {
      fail(path, "Expected a positive plain decimal string below 1000 with at most 30 fractional digits");
    }
    const fraction = (units % SCALE).toString().padStart(30, "0").replace(/0+$/, "");
    return (units / SCALE).toString() + "." + fraction.padEnd(2, "0");
  }

  function quantity(value, path, minimum, maximum) {
    if (!Number.isSafeInteger(value) || Object.is(value, -0) || value < minimum || value > maximum) {
      fail(path, "Expected an integer from " + minimum + " to " + maximum);
    }
    return value;
  }

  function list(value, path, normalize) {
    if (!Array.isArray(value) || value.length > 64) fail(path, "Expected at most 64 entries");
    const result = [];
    for (let index = 0; index < value.length; index++) {
      result.push(normalize(value[index], path + "/" + index));
    }
    return result;
  }

  function order(value, path) {
    fields(value, ["side", "price", "quantity"], path);
    if (value.side !== "BUY" && value.side !== "SELL") fail(path + "/side", "Expected BUY or SELL");
    return { side: value.side, price: price(value.price, path + "/price"),
      quantity: quantity(value.quantity, path + "/quantity", 1, 1000000) };
  }

  function candidate(value, path) {
    const names = ["price", "buyQuantity", "sellQuantity", "matchedQuantity", "imbalance"];
    fields(value, names, path);
    return { price: price(value.price, path + "/price"),
      buyQuantity: quantity(value.buyQuantity, path + "/buyQuantity", 0, 64000000),
      sellQuantity: quantity(value.sellQuantity, path + "/sellQuantity", 0, 64000000),
      matchedQuantity: quantity(value.matchedQuantity, path + "/matchedQuantity", 0, 64000000),
      imbalance: quantity(value.imbalance, path + "/imbalance", 0, 64000000) };
  }

  function decision(value) {
    const path = "/decision";
    fields(value, ["referencePrice", "clearingPrice", "reason", "candidates"], path);
    if (!REASONS.includes(value.reason)) fail(path + "/reason", "Unknown auction reason");
    // These are structural bounds, not a local ranking or quantity oracle.
    // Claimed results must still be checked against a fresh kernel/Java run.
    return { referencePrice: price(value.referencePrice, path + "/referencePrice", true),
      clearingPrice: price(value.clearingPrice, path + "/clearingPrice", true),
      reason: value.reason, candidates: list(value.candidates, path + "/candidates", candidate) };
  }

  function envelope(value) {
    fields(value, ["format", "book", "decision"], "");
    if (value.format !== FORMAT) fail("/format", "Unsupported receipt format");
    fields(value.book, ["orders", "referencePrice"], "/book");
    return { format: FORMAT,
      book: { orders: list(value.book.orders, "/book/orders", order),
        referencePrice: price(value.book.referencePrice, "/book/referencePrice", true) },
      decision: decision(value.decision) };
  }

  function checkSize(text) {
    if (text.length > MAX_BYTES || new TextEncoder().encode(text).length > MAX_BYTES) {
      fail("/", "Receipt exceeds MAX_BYTES=" + MAX_BYTES);
    }
  }

  function encode(orders, referencePrice, expected) {
    // Normalize first: a legal price can contain many leading zeros, but its
    // canonical receipt must not inherit the size of that input spelling.
    const normalized = envelope({ format: FORMAT, book: { orders, referencePrice }, decision: expected });
    const text = JSON.stringify(normalized, null, 2) + "\n";
    checkSize(text);
    return text;
  }

  function checkTokens(text) {
    // Syntax is already valid. Preserve checks JSON.parse loses: duplicate
    // members and numeric spellings. Every v1 number is a share quantity,
    // so fractions, exponents and negative tokens (even -0) are forbidden.
    const stack = [];
    const tokens = /"(?:\\[\s\S]|[^"\\])*"|[{}\[\],]|-?(?:0|[1-9][0-9]*)(?:\.[0-9]+)?(?:[eE][+-]?[0-9]+)?/g;
    for (const match of text.matchAll(tokens)) {
      const token = match[0];
      if (/^[-0-9]/.test(token) && !/^(?:0|[1-9][0-9]*)$/.test(token)) {
        fail("/", "Receipt quantities require plain nonnegative integer JSON tokens");
      }
      if (token === "{") stack.push({ keys: new Set(), key: true });
      else if (token === "[") stack.push(null);
      else if (token === "}" || token === "]") stack.pop();
      else {
        const top = stack[stack.length - 1];
        if (token === "," && top) top.key = true;
        else if (token[0] === '"' && top?.key) {
          const key = JSON.parse(token);
          if (top.keys.has(key)) fail("/", "Duplicate JSON member: " + key);
          top.keys.add(key);
          top.key = false;
        }
      }
    }
  }

  function decode(text) {
    if (typeof text !== "string") fail("/", "Receipt text must be a string");
    checkSize(text);
    let value;
    try {
      value = JSON.parse(text);
    } catch {
      fail("/", "Invalid receipt JSON");
    }
    checkTokens(text);
    return envelope(value);
  }

  function compare(expected, actual, path) {
    if (Array.isArray(expected)) {
      for (let index = 0; index < Math.max(expected.length, actual.length); index++) {
        if (index >= expected.length || index >= actual.length) fail(path + "/" + index, "Decision mismatch");
        compare(expected[index], actual[index], path + "/" + index);
      }
    } else if (expected !== null && typeof expected === "object") {
      for (const key of Object.keys(expected)) compare(expected[key], actual[key], path + "/" + pointer(key));
    } else if (expected !== actual) fail(path, "Decision mismatch");
  }

  function assertDecision(expected, actual) {
    compare(decision(expected), decision(actual), "/decision");
  }

  root.LimitForgeReceipt = Object.freeze({ MAX_BYTES, encode, decode, assertDecision });
})(globalThis);
