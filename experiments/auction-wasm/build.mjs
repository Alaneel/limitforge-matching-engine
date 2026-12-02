// Produces a standalone file, not a deployment. No npm registry or Wasm glue generator.
import { createHash } from 'node:crypto';
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

const here = dirname(fileURLToPath(import.meta.url));
const out = resolve(here, '../../target/auction-wasm');
await mkdir(out, { recursive: true });
const cargoOut = join(out, 'cargo');
execFileSync('cargo', ['+1.100.0', 'build', '--locked', '--offline', '--release',
  '--target', 'wasm32-unknown-unknown', '--manifest-path', join(here, 'Cargo.toml'),
  '--target-dir', cargoOut], { stdio: 'inherit' });
const wasm = await readFile(join(cargoOut, 'wasm32-unknown-unknown/release/limitforge_auction_spike.wasm'));
const module = await WebAssembly.compile(wasm);
if (WebAssembly.Module.imports(module).length !== 0) throw new Error('This experiment requires a host-import-free module.');
const hash = bytes => createHash('sha256').update(bytes).digest('hex');
const [template, bridge, receipt, ui] = await Promise.all(
  ['page.html', 'bridge.js', 'receipt.js', 'workbench.js'].map(file => readFile(join(here, file), 'utf8')));
const code = [bridge, receipt, ui].join('\n');
if (/<\/script|<!--/i.test(code)) throw new Error('Source cannot be safely inlined');
const tags = {
  '<!--INLINE_CODE-->': '<script>' + code + '</script>',
  '%SCRIPT_HASH%': createHash('sha256').update(code).digest('base64'),
  '%WASM_BYTES%': String(wasm.length),
  '%WASM_B64%': wasm.toString('base64')
};
for (const tag of Object.keys(tags)) {
  if (template.split(tag).length !== 2) throw new Error('Missing or repeated template marker: ' + tag);
}
const html = template.replace(/<!--INLINE_CODE-->|%SCRIPT_HASH%|%WASM_BYTES%|%WASM_B64%/g, tag => tags[tag]);
await writeFile(join(out, 'auction.wasm'), wasm);
await writeFile(join(out, 'index.html'), html);
console.log(JSON.stringify({ moduleBytes: wasm.length, htmlBytes: Buffer.byteLength(html),
  moduleSha256: hash(wasm), htmlSha256: hash(html), hostImports: 0, output: 'target/auction-wasm/index.html' }, null, 2));
