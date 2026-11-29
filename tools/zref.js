// อ้างอิงผลลัพธ์จาก JS ต้นฉบับใน index.html (ตัวที่ WASM เรียกใช้) เพื่อเทียบคอร์ Zig แบบไบต์ต่อไบต์
const fs = require('fs');
const path = '/tmp/opencode/work/context-sequencer-v6-github-actions/site/index.html';
const html = fs.readFileSync(path, 'utf8');

function extract(name) {
  const at = html.indexOf('function ' + name + '(');
  if (at < 0) throw new Error('not found ' + name);
  let i = html.indexOf('{', at), depth = 0;
  for (let j = i; j < html.length; j++) {
    const ch = html[j];
    if (ch === '{') depth++;
    else if (ch === '}') { depth--; if (depth === 0) return html.slice(at, j + 1); }
  }
  throw new Error('unbalanced ' + name);
}

const names = ['toGrayJS', 'adaptiveMasksJS', 'colorMaskJS', 'connectedComponentsJS', 'dilateJS', 'fillMaskedJS', 'inpaintDarkLinesJS'];
const src = names.map(extract).join('\n');
const factory = new Function(src + `
  const toGray = (rgba, n) => toGrayJS(rgba, n);
  return { toGrayJS, adaptiveMasksJS, colorMaskJS, connectedComponentsJS, dilateJS, fillMaskedJS, inpaintDarkLinesJS };
`);
const J = factory();

const W = 160, H = 120, N = W * H;
let s = 123456789;
const rnd = () => { s = (Math.imul(s, 1103515245) + 12345) & 0x7fffffff; return s; };

const argb = new Uint32Array(N);
const rgba = new Uint8Array(N * 4);
for (let y = 0; y < H; y++) for (let x = 0; x < W; x++) {
  const cell = (((x / 8) | 0) + ((y / 8) | 0)) % 3;
  let v = cell === 0 ? 25 : cell === 1 ? 235 : 128;
  v = (v + (rnd() % 40)) & 255;
  const r = v, g = (v + (rnd() % 20)) & 255, b = (v + (rnd() % 20)) & 255;
  const i = y * W + x;
  argb[i] = (0xFF000000 | (r << 16) | (g << 8) | b) >>> 0;
  rgba[i * 4] = r; rgba[i * 4 + 1] = g; rgba[i * 4 + 2] = b; rgba[i * 4 + 3] = 255;
}

const parts = [];
const push = a => parts.push(Buffer.from(a.buffer, a.byteOffset, a.byteLength));

const gray = J.toGrayJS(rgba, N); push(gray);
const { dark, light } = J.adaptiveMasksJS(gray, W, H, 25, 0.2, 12, undefined);
push(dark); push(light);
push(J.colorMaskJS(rgba, N, [230, 230, 230], 110));
const cc = J.connectedComponentsJS(dark, W, H, 'color');
const head = Buffer.alloc(4); head.writeUInt32LE(cc.comps.length, 0); parts.push(head);
push(cc.labels);
const st = new Int32Array(cc.comps.length * 5);
cc.comps.forEach((c, k) => { const b = k * 5; st[b] = c.area; st[b + 1] = c.x0; st[b + 2] = c.y0; st[b + 3] = c.x1; st[b + 4] = c.y1; });
push(st);
const dil = J.dilateJS(dark, W, H, 3); push(dil);
const m2 = J.dilateJS(dark, W, H, 2);
const fm = rgba.slice(); J.fillMaskedJS(fm, W, H, m2); push(fm);
const ip = J.inpaintDarkLinesJS(rgba, W, H, { darkT: 95, maxGap: 14, repairDir: 'both' }, gray);
push(ip.rgba);

fs.writeFileSync('/tmp/opencode/ref.bin', Buffer.concat(parts));
console.log('ref.bin ok (comps=' + cc.comps.length + ')');
