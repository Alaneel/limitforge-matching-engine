import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdtemp, readFile, readdir, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

test("the optional D1 example generates a migration without a database", async t => {
  const directory = await mkdtemp(join(tmpdir(), "limitforge-notes-"));
  t.after(() => rm(directory, { recursive: true, force: true }));
  const out = join(directory, "drizzle");
  const bin = fileURLToPath(new URL("../node_modules/drizzle-kit/bin.cjs", import.meta.url));
  const schema = fileURLToPath(new URL("../examples/d1/db/schema.ts", import.meta.url));
  const generate = () => execFileSync(process.execPath, [bin, "generate", "--dialect", "sqlite",
    "--schema", schema, "--out", "./drizzle", "--name", "notes"], {
    cwd: directory, encoding: "utf8", timeout: 30_000
  });
  generate();
  const sqlFiles = async () => (await readdir(out)).filter(path => path.endsWith(".sql"));
  const files = await sqlFiles();
  assert.equal(files.length, 1);
  const sql = await readFile(join(out, files[0]), "utf8");
  assert.match(sql, /CREATE TABLE `notes`/);
  assert.match(sql, /`created_at` text/);
  assert.match(generate(), /No schema changes/i);
  assert.deepEqual(await sqlFiles(), files);
});
