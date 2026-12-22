// node tools/build-shrink.mjs : compiles tools/shrink.c and puts it in apps/camera/index.html.
// The object file is already a module with imported memory: it only needs an export for the function.
import { execFileSync } from 'node:child_process'; import { readFileSync, writeFileSync, rmSync } from 'node:fs'; import { tmpdir } from 'node:os';
const dir = new URL('.', import.meta.url).pathname, o = `${tmpdir()}/shrink.o`, page = dir + '../apps/camera/index.html';
execFileSync('clang', ['--target=wasm32', '-msimd128', '-O3', '-ffreestanding', '-nostdlib', '-c', dir + 'shrink.c', '-o', o]);
const b = readFileSync(o); rmSync(o);
let p = 8; const leb = () => { let r = 0, s = 0, x; do { x = b[p++]; r |= (x & 127) << s; s += 7; } while (x & 128); return r; };
const out = [b.subarray(0, 8)], name = Buffer.from('shrink'), exp = Buffer.concat([Buffer.from([7, name.length + 4, 1, name.length]), name, Buffer.from([0, 0])]);
let done = false;
while (p < b.length) { const at = p, id = b[p++], n = leb(), end = p + n;
  if (id === 0) { p = end; continue; }                       // linking, relocation and producer notes
  if (id > 7 && !done) { out.push(exp); done = true; }
  out.push(b.subarray(at, end)); p = end; }
const w = Buffer.concat(out); if (!WebAssembly.validate(w)) throw new Error('not valid');
const s = readFileSync(page, 'utf8'), n = s.replace(/const SHRINK = '[^']*'/, `const SHRINK = '${w.toString('base64')}'`);
if (n === s && !s.includes(w.toString('base64'))) throw new Error('no SHRINK in the page');
writeFileSync(page, n); console.log('shrink:', w.length, 'bytes');
