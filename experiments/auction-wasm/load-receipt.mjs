// Both offline CLIs accept exactly the same size-bounded v1 receipt format.
import { constants } from "node:fs";
import { open } from "node:fs/promises";
import "./bridge.js";
import "./receipt.js";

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

export async function loadReceipt(path) {
  const codec = globalThis.LimitForgeReceipt;
  return codec.decode(await readReceipt(path, codec.MAX_BYTES));
}
