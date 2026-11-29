#!/bin/sh
# คอมไพล์ zcore.zig -> zcore.wasm แล้วฝังลง index.html (แท็ก <script id="wasmB64">)
# ต้องมี Zig 0.17.x  (pip install ziglang==0.17.1)
set -e
cd "$(dirname "$0")"
python3 -m ziglang build-exe zcore.zig -target wasm32-freestanding -O ReleaseFast -fno-entry -rdynamic -fstrip -femit-bin=zcore.wasm
python3 - <<'PY'
import base64, re
b64 = base64.b64encode(open('zcore.wasm', 'rb').read()).decode()
h = open('index.html', encoding='utf-8').read()
h2, n = re.subn(r'(<script id="wasmB64" type="text/plain">)[^<]*(</script>)', lambda m: m.group(1) + b64 + m.group(2), h)
assert n == 1
open('index.html', 'w', encoding='utf-8').write(h2)
print('embedded', len(b64), 'bytes of base64')
PY
