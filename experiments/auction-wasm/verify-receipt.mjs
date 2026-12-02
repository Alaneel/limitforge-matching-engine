// Review a saved receipt against fresh Java output; no Wasm build is required.
import { constants } from "node:fs";
import { open } from "node:fs/promises";
import "./bridge.js";
import "./receipt.js";
import { corroborateBook, javaDecisions, requestFor, requireExactJsonSupport } from "./java-oracle.mjs";

async function readReceipt(path, maximum) {
  let file;
  try {
    // Nonblocking open lets us reject FIFOs/devices by fstat without reading them.
    file = await open(path, constants.O_RDONLY | (constants.O_NONBLOCK ?? 0));
    const info = await file.stat();
    if (!info.isFile()) throw new Error("/file: receipt must be a regular file");
    if (info.size > maximum) throw new Error("/file: receipt exceeds " + maximum + " bytes");
    const bytes = Buffer.alloc(maximum + 1);
    let length = 0;
    while (length < bytes.length) {
      const { bytesRead } = await file.read(bytes, length, bytes.length - length, null);
      if (!bytesRead) break;
      length += bytesRead;
    }
    if (length > maximum) throw new Error("/file: receipt exceeds " + maximum + " bytes");
    try { return new TextDecoder("utf-8", { fatal: true }).decode(bytes.subarray(0, length)); }
    catch { throw new Error("/file: receipt must be valid UTF-8"); }
  } catch (error) {
    if (error.message?.startsWith("/file:")) throw error;
    throw new Error("/file: unable to read receipt: " + error.message);
  } finally {
    await file?.close();
  }
}

async function main() {
  const args = process.argv.slice(2);
  if (args.length !== 1 || !args[0]) {
    console.error("Usage: node experiments/auction-wasm/verify-receipt.mjs FILE");
    process.exitCode = 2;
    return;
  }
  requireExactJsonSupport();
  const codec = globalThis.LimitForgeReceipt;
  const receipt = codec.decode(await readReceipt(args[0], codec.MAX_BYTES));
  const { request, books } = requestFor([{
    orders: receipt.book.orders, ref: receipt.book.referencePrice
  }]);
  const report = await javaDecisions(request);
  const corroboration = corroborateBook(report, books[0]);
  codec.assertDecision(receipt.decision, corroboration.decision);
  if (corroboration.kind === "omitted-empty-phase") {
    console.log("PASS: canonical empty receipt semantics matched; Java omitted empty phase " + corroboration.phase + ".");
    console.log("Java emitted no decision for that phase; target omission and " +
      (receipt.book.referencePrice === null ? "absence of a reference" : "the real opening reference fill") + " were checked.");
  } else {
    console.log("PASS: Java reproduced /decision for the declared " + corroboration.phase + " LIMIT book.");
  }
}

try { await main(); }
catch (error) {
  console.error("Receipt verification failed: " + error.message);
  process.exitCode = 1;
}
