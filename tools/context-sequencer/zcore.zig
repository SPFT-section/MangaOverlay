// Context Sequencer: pixel kernels in Zig -> WebAssembly (wasm32-freestanding, no libc)
// Every kernel mirrors the original JS arithmetic order so results stay bit-identical.

extern var __heap_base: u8;
var heap_ptr: usize = 0;

inline fn U(x: i32) usize {
    return @intCast(x);
}
inline fn P(comptime T: type, p: usize) [*]T {
    return @ptrFromInt(p);
}

// ---------------- bump allocator (JS manages mark/release) ----------------
export fn mark() usize {
    if (heap_ptr == 0) heap_ptr = @intFromPtr(&__heap_base);
    return heap_ptr;
}
export fn release(p: usize) void {
    heap_ptr = p;
}
export fn alloc(n: usize) usize {
    if (heap_ptr == 0) heap_ptr = @intFromPtr(&__heap_base);
    const start = (heap_ptr + 15) & ~@as(usize, 15);
    const end = start + n;
    const have = @wasmMemorySize(0) * 65536;
    if (end > have) {
        const need: u32 = @intCast((end - have + 65535) / 65536);
        if (@wasmMemoryGrow(0, need) < 0) return 0;
    }
    heap_ptr = end;
    @memset(P(u8, start)[0..n], 0);
    return start;
}

// Uint8ClampedArray store semantics: clamp, round half to even
fn clampRound(v: f64) u8 {
    if (!(v > 0)) return 0;
    if (v >= 255) return 255;
    const f = @floor(v);
    const d = v - f;
    var r = f;
    if (d > 0.5) {
        r = f + 1;
    } else if (d == 0.5) {
        const fi: i32 = @intFromFloat(f);
        if ((fi & 1) != 0) r = f + 1;
    }
    return @intFromFloat(r);
}

// ---------------- gray / color mask ----------------
fn grayInto(rgba: [*]const u8, o: [*]u8, n: usize) void {
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const p = i * 4;
        const v = (@as(u32, rgba[p]) * 299 + @as(u32, rgba[p + 1]) * 587 + @as(u32, rgba[p + 2]) * 114) / 1000;
        o[i] = @intCast(v);
    }
}

export fn gray(rgba: usize, out: usize, n: usize) void {
    grayInto(P(u8, rgba), P(u8, out), n);
}

export fn colorMask(rgba: usize, mask: usize, n: usize, r: i32, g: i32, b: i32, t2: f64) void {
    const s = P(u8, rgba);
    const o = P(u8, mask);
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const p = i * 4;
        const dr = @as(i32, s[p]) - r;
        const dg = @as(i32, s[p + 1]) - g;
        const db = @as(i32, s[p + 2]) - b;
        const d2 = dr * dr + dg * dg + db * db;
        if (@as(f64, @floatFromInt(d2)) <= t2) o[i] = 1;
    }
}

// ---------------- Sauvola adaptive threshold (sliding window) ----------------
fn addRow(g: [*]const u8, col: [*]f64, colSq: [*]f64, y: i32, w: i32, sign: f64) void {
    var x: i32 = 0;
    var i: usize = U(y) * U(w);
    while (x < w) : ({
        x += 1;
        i += 1;
    }) {
        const v: f64 = @floatFromInt(g[i]);
        col[U(x)] += sign * v;
        colSq[U(x)] += sign * v * v;
    }
}

export fn adaptive(gray_p: usize, w: i32, h: i32, win: i32, k: f64, minc: f64, wantD: i32, wantL: i32, dark: usize, light: usize) void {
    const m0 = mark();
    const wu = U(w);
    const col = P(f64, alloc(wu * 8));
    const colSq = P(f64, alloc(wu * 8));
    const g = P(u8, gray_p);
    const dk = P(u8, dark);
    const lt = P(u8, light);
    const r = win >> 1;
    var y: i32 = 0;
    while (y <= @min(r, h - 1)) : (y += 1) addRow(g, col, colSq, y, w, 1);
    y = 0;
    while (y < h) : (y += 1) {
        if (y > 0) {
            if (y + r < h) addRow(g, col, colSq, y + r, w, 1);
            if (y - r - 1 >= 0) addRow(g, col, colSq, y - r - 1, w, -1);
        }
        const rows: i32 = @min(h - 1, y + r) - @max(0, y - r) + 1;
        var s: f64 = 0;
        var sq: f64 = 0;
        var x: i32 = 0;
        while (x <= @min(r, w - 1)) : (x += 1) {
            s += col[U(x)];
            sq += colSq[U(x)];
        }
        x = 0;
        while (x < w) : (x += 1) {
            if (x > 0) {
                if (x + r < w) {
                    s += col[U(x + r)];
                    sq += colSq[U(x + r)];
                }
                if (x - r - 1 >= 0) {
                    s -= col[U(x - r - 1)];
                    sq -= colSq[U(x - r - 1)];
                }
            }
            const cnt: f64 = @floatFromInt(rows * (@min(w - 1, x + r) - @max(0, x - r) + 1));
            const m = s / cnt;
            const sd = @sqrt(@max(0.0, sq / cnt - m * m));
            const f = 1 + k * (sd / 128 - 1);
            const i = U(y) * wu + U(x);
            const v: f64 = @floatFromInt(g[i]);
            if (wantD != 0 and v < m * f and m - v > minc) dk[i] = 1;
            if (wantL != 0) {
                const iv = 255 - v;
                const im = 255 - m;
                if (iv < im * f and im - iv > minc) lt[i] = 1;
            }
        }
    }
    release(m0);
}

// ---------------- connected components (8-neighbour, union-find) ----------------
var g_parent: [*]i32 = undefined;
var g_next: i32 = 1;

fn find(a0: i32) i32 {
    var a = a0;
    while (g_parent[U(a)] != a) {
        g_parent[U(a)] = g_parent[U(g_parent[U(a)])];
        a = g_parent[U(a)];
    }
    return a;
}
fn join(a0: i32, b0: i32) i32 {
    const a = find(a0);
    const b = find(b0);
    if (a < b) {
        g_parent[U(b)] = a;
    } else if (b < a) {
        g_parent[U(a)] = b;
    }
    return if (a < b) a else b;
}

// pass 1: provisional labels; returns number of components. Leaves parent table alive for ccl2.
export fn ccl1(mask: usize, w: i32, h: i32, labels_p: usize) i32 {
    const mk = P(u8, mask);
    const labels = P(i32, labels_p);
    const psz: usize = U((w + 1) >> 1) * U((h + 1) >> 1) + 2;
    g_parent = P(i32, alloc(psz * 4));
    g_next = 1;
    var y: i32 = 0;
    var i: usize = 0;
    while (y < h) : (y += 1) {
        var x: i32 = 0;
        while (x < w) : ({
            x += 1;
            i += 1;
        }) {
            if (mk[i] == 0) continue;
            var l: i32 = if (x > 0) labels[i - 1] else 0;
            if (y > 0) {
                const up = i - U(w);
                const nn = labels[up];
                if (nn != 0) {
                    l = if (l != 0) join(l, nn) else nn;
                } else {
                    const nw: i32 = if (x > 0) labels[up - 1] else 0;
                    const ne: i32 = if (x < w - 1) labels[up + 1] else 0;
                    if (nw != 0) l = if (l != 0) join(l, nw) else nw;
                    if (ne != 0) l = if (l != 0) join(l, ne) else ne;
                }
            }
            if (l == 0) {
                l = g_next;
                g_parent[U(g_next)] = g_next;
                g_next += 1;
            }
            labels[i] = l;
        }
    }
    var count: i32 = 0;
    var l: i32 = 1;
    while (l < g_next) : (l += 1) {
        if (g_parent[U(l)] == l) count += 1;
    }
    return count;
}

// pass 2: final ids in first-pixel scan order + per-component stats [area,x0,y0,x1,y1] (x1,y1 inclusive)
export fn ccl2(labels_p: usize, w: i32, h: i32, stats_p: usize) void {
    const labels = P(i32, labels_p);
    const st = P(i32, stats_p);
    const m0 = mark();
    const ids = P(i32, alloc(U(g_next) * 4));
    var ncomp: i32 = 0;
    var y: i32 = 0;
    var i: usize = 0;
    while (y < h) : (y += 1) {
        var x: i32 = 0;
        while (x < w) : ({
            x += 1;
            i += 1;
        }) {
            const p = labels[i];
            if (p == 0) continue;
            const r = find(p);
            var id = ids[U(r)];
            if (id == 0) {
                ncomp += 1;
                id = ncomp;
                ids[U(r)] = id;
                const b = U(id - 1) * 5;
                st[b] = 0;
                st[b + 1] = x;
                st[b + 2] = y;
                st[b + 3] = x;
                st[b + 4] = y;
            }
            labels[i] = id;
            const b = U(id - 1) * 5;
            st[b] += 1;
            if (x < st[b + 1]) st[b + 1] = x;
            if (x > st[b + 3]) st[b + 3] = x;
            st[b + 4] = y;
        }
    }
    release(m0);
}

// ---------------- dilate (separable, run-distance) ----------------
export fn dilate(m_p: usize, w: i32, h: i32, r: i32, o_p: usize) void {
    const m0 = mark();
    const n = U(w) * U(h);
    const t = P(u8, alloc(n));
    const run = P(i32, alloc(U(w) * 4));
    const m = P(u8, m_p);
    const o = P(u8, o_p);
    const NEG: i32 = -1000000000;
    const POS: i32 = 1000000000;
    var y: i32 = 0;
    while (y < h) : (y += 1) {
        const row = U(y) * U(w);
        var rn: i32 = NEG;
        var x: i32 = 0;
        while (x < w) : (x += 1) {
            if (m[row + U(x)] != 0) rn = x;
            if (x - rn <= r) t[row + U(x)] = 1;
        }
        rn = POS;
        x = w - 1;
        while (x >= 0) : (x -= 1) {
            if (m[row + U(x)] != 0) rn = x;
            if (rn - x <= r) t[row + U(x)] = 1;
        }
    }
    var x: usize = 0;
    while (x < U(w)) : (x += 1) run[x] = NEG;
    var i: usize = 0;
    y = 0;
    while (y < h) : (y += 1) {
        var xx: i32 = 0;
        while (xx < w) : ({
            xx += 1;
            i += 1;
        }) {
            if (t[i] != 0) run[U(xx)] = y;
            if (y - run[U(xx)] <= r) o[i] = 1;
        }
    }
    x = 0;
    while (x < U(w)) : (x += 1) run[x] = POS;
    y = h - 1;
    i = n;
    while (y >= 0) : (y -= 1) {
        var xx: i32 = w - 1;
        while (xx >= 0) : (xx -= 1) {
            i -= 1;
            if (t[i] != 0) run[U(xx)] = y;
            if (run[U(xx)] - y <= r) o[i] = 1;
        }
    }
    release(m0);
}

// ---------------- remove thin dark lines over light text (inpaint) ----------------
fn inpaintPass(out: [*]u8, src: [*]u8, gray_p: [*]const u8, changed: [*]u8, w: i32, h: i32, alongX: bool, darkT: f64, maxGap: f64) void {
    const outer: i32 = if (alongX) h else w;
    const inner: i32 = if (alongX) w else h;
    const occ = P(u8, alloc(U(inner)));
    var a: i32 = 0;
    while (a < outer) : (a += 1) {
        @memset(occ[0..U(inner)], 0);
        var b: i32 = 0;
        while (b < inner) : (b += 1) {
            const idx = if (alongX) U(a) * U(w) + U(b) else U(b) * U(w) + U(a);
            if (@as(f64, @floatFromInt(gray_p[idx])) < darkT) {
                const lo = @max(0, b - 1);
                const hi = @min(inner, b + 2);
                var q = lo;
                while (q < hi) : (q += 1) occ[U(q)] = 1;
            }
        }
        b = 0;
        while (b < inner) : (b += 1) {
            if (occ[U(b)] == 0) continue;
            var end = b;
            while (end < inner and occ[U(end)] != 0) end += 1;
            if (b > 0 and end < inner and @as(f64, @floatFromInt(end - b)) <= maxGap + 2) {
                const li = if (alongX) U(a) * U(w) + U(b - 1) else U(b - 1) * U(w) + U(a);
                const ri = if (alongX) U(a) * U(w) + U(end) else U(end) * U(w) + U(a);
                const left = li * 4;
                const right = ri * 4;
                var c = b;
                while (c < end) : (c += 1) {
                    const t: f64 = @as(f64, @floatFromInt(c - b + 1)) / @as(f64, @floatFromInt(end - b + 1));
                    const i = if (alongX) U(a) * U(w) + U(c) else U(c) * U(w) + U(a);
                    var k: usize = 0;
                    while (k < 3) : (k += 1) {
                        const lv: f64 = @floatFromInt(src[left + k]);
                        const rv: f64 = @floatFromInt(src[right + k]);
                        out[i * 4 + k] = clampRound(lv * (1 - t) + rv * t);
                    }
                    changed[i] = 1;
                }
            }
            b = end;
        }
    }
}

export fn inpaint(rgba: usize, out_p: usize, changed_p: usize, gray0: usize, w: i32, h: i32, doV: i32, doH: i32, darkT: f64, maxGap: f64) void {
    const m0 = mark();
    const n = U(w) * U(h);
    const out = P(u8, out_p);
    @memcpy(out[0 .. n * 4], P(u8, rgba)[0 .. n * 4]);
    var first = true;
    var pass: i32 = 0;
    while (pass < 2) : (pass += 1) {
        const alongX = pass == 0;
        if ((alongX and doV == 0) or (!alongX and doH == 0)) continue;
        const mk = mark();
        const src = P(u8, alloc(n * 4));
        @memcpy(src[0 .. n * 4], out[0 .. n * 4]);
        var gp: [*]const u8 = undefined;
        if (first and gray0 != 0) {
            gp = P(u8, gray0);
        } else {
            const gbuf = P(u8, alloc(n));
            grayInto(src, gbuf, n);
            gp = gbuf;
        }
        first = false;
        inpaintPass(out, src, gp, P(u8, changed_p), w, h, alongX, darkT, maxGap);
        release(mk);
    }
    release(m0);
}

// ---------------- fill erased pixels from both sides (overlay) ----------------
fn fillPass(acc: [*]f32, wt: [*]f32, rgba: [*]const u8, m: [*]const u8, w: i32, h: i32, alongX: bool) void {
    const outer: i32 = if (alongX) h else w;
    const inner: i32 = if (alongX) w else h;
    var a: i32 = 0;
    while (a < outer) : (a += 1) {
        var b: i32 = 0;
        while (b < inner) : (b += 1) {
            const bi = if (alongX) U(a) * U(w) + U(b) else U(b) * U(w) + U(a);
            if (m[bi] == 0) continue;
            var e = b;
            while (e < inner) {
                const ei = if (alongX) U(a) * U(w) + U(e) else U(e) * U(w) + U(a);
                if (m[ei] == 0) break;
                e += 1;
            }
            const len = e - b;
            const hasL = b > 0;
            const hasR = e < inner;
            if (hasL or hasR) {
                const Li: usize = if (!hasL) 0 else if (alongX) (U(a) * U(w) + U(b - 1)) * 4 else (U(b - 1) * U(w) + U(a)) * 4;
                const Ri: usize = if (!hasR) 0 else if (alongX) (U(a) * U(w) + U(e)) * 4 else (U(e) * U(w) + U(a)) * 4;
                const wg: f64 = 1.0 / @as(f64, @floatFromInt(len));
                var c = b;
                while (c < e) : (c += 1) {
                    const i = if (alongX) U(a) * U(w) + U(c) else U(c) * U(w) + U(a);
                    const t: f64 = @as(f64, @floatFromInt(c - b + 1)) / @as(f64, @floatFromInt(len + 1));
                    var k: usize = 0;
                    while (k < 3) : (k += 1) {
                        var val: f64 = undefined;
                        if (hasL and hasR) {
                            val = @as(f64, @floatFromInt(rgba[Li + k])) * (1 - t) + @as(f64, @floatFromInt(rgba[Ri + k])) * t;
                        } else if (hasL) {
                            val = @floatFromInt(rgba[Li + k]);
                        } else {
                            val = @floatFromInt(rgba[Ri + k]);
                        }
                        acc[i * 3 + k] = @floatCast(@as(f64, acc[i * 3 + k]) + val * wg);
                    }
                    wt[i] = @floatCast(@as(f64, wt[i]) + wg);
                }
            }
            b = e;
        }
    }
}

export fn fillMasked(rgba_p: usize, w: i32, h: i32, m_p: usize) void {
    const m0 = mark();
    const n = U(w) * U(h);
    const acc = P(f32, alloc(n * 12));
    const wt = P(f32, alloc(n * 4));
    const rgba = P(u8, rgba_p);
    const m = P(u8, m_p);
    // read from a snapshot: passes read original pixels only
    const snap = P(u8, alloc(n * 4));
    @memcpy(snap[0 .. n * 4], rgba[0 .. n * 4]);
    fillPass(acc, wt, snap, m, w, h, true);
    fillPass(acc, wt, snap, m, w, h, false);
    var i: usize = 0;
    while (i < n) : (i += 1) {
        if (m[i] != 0 and wt[i] != 0) {
            var k: usize = 0;
            while (k < 3) : (k += 1) {
                rgba[i * 4 + k] = clampRound(@as(f64, acc[i * 3 + k]) / @as(f64, wt[i]));
            }
        }
    }
    release(m0);
}

// ---------------- template matching for occluded glyph completion ----------------
// Scans ox in [oxLo,oxHi] x dj in {-1,0,1}; writes passing candidates as f64 records
// [ox, oy, score, iou, fill] in the original (ox outer, dj inner) order. Returns record count.
export fn tmatch(mask_p: usize, added_p: usize, occ_p: usize, core_p: usize, bits_p: usize, tw: i32, th: i32, ink: f64, w: i32, h: i32, oxLo: i32, oxHi: i32, baseY: i32, left: f64, right: f64, sp: f64, tol: f64, rec_p: usize, cap: i32) i32 {
    const mask = P(u8, mask_p);
    const added = P(u8, added_p);
    const occ = P(u8, occ_p);
    const core = P(u8, core_p);
    const bits = P(u8, bits_p);
    const rec = P(f64, rec_p);
    var nrec: i32 = 0;
    var ox = oxLo;
    while (ox <= oxHi) : (ox += 1) {
        var dj: i32 = -1;
        while (dj <= 1) : (dj += 1) {
            const oy = baseY + dj - th;
            if (oy < 0 or oy + th > h) continue;
            const fox: f64 = @floatFromInt(ox);
            const ftw: f64 = @floatFromInt(tw);
            if (!(@abs(fox - (left + sp)) <= tol or @abs(fox + ftw - (right - sp)) <= tol)) continue;
            var match: i32 = 0;
            var miss: i32 = 0;
            var extra: i32 = 0;
            var fill: i32 = 0;
            var ty: i32 = 0;
            while (ty < th) : (ty += 1) {
                const rowI = U(oy + ty) * U(w) + U(ox);
                const rowT = U(ty) * U(tw);
                var tx: usize = 0;
                while (tx < U(tw)) : (tx += 1) {
                    const i = rowI + tx;
                    const tb = bits[rowT + tx];
                    const mm = mask[i] | added[i];
                    if (occ[i] != 0 and mm == 0) {
                        if (tb != 0 and core[i] != 0) fill += 1;
                        continue;
                    }
                    if (tb != 0 and mm != 0) {
                        match += 1;
                    } else if (tb != 0) {
                        extra += 1;
                    } else if (mm != 0) {
                        miss += 1;
                    }
                }
            }
            const den = match + miss + extra;
            const iou: f64 = @as(f64, @floatFromInt(match)) / @as(f64, @floatFromInt(if (den != 0) den else 1));
            const fm: f64 = @floatFromInt(match);
            const ff: f64 = @floatFromInt(fill);
            if (iou < 0.78 or fm < 0.15 * ink or ff < 0.1 * ink) continue;
            if (nrec >= cap) return nrec;
            const b = U(nrec) * 5;
            rec[b] = fox;
            rec[b + 1] = @floatFromInt(oy);
            rec[b + 2] = fm - 1.5 * @as(f64, @floatFromInt(miss + extra));
            rec[b + 3] = iou;
            rec[b + 4] = ff;
            nrec += 1;
        }
    }
    return nrec;
}

// ---------------- small mask helpers ----------------
// dst |= src ; returns 1 if any bit of src was set
export fn orMask(dst_p: usize, src_p: usize, n: usize) i32 {
    const dst = P(u8, dst_p);
    const src = P(u8, src_p);
    var any: i32 = 0;
    var i: usize = 0;
    while (i < n) : (i += 1) {
        if (src[i] != 0) {
            dst[i] = 1;
            any = 1;
        }
    }
    return any;
}

// out[i] = mask[i] && (fixed[i] || comp[i]); returns the number of set pixels. fixed/comp may be 0 (absent)
export fn repairedMask(mask_p: usize, fixed_p: usize, comp_p: usize, out_p: usize, n: usize) i32 {
    const mask = P(u8, mask_p);
    const out = P(u8, out_p);
    var cnt: i32 = 0;
    var i: usize = 0;
    while (i < n) : (i += 1) {
        if (mask[i] == 0) continue;
        const f = fixed_p != 0 and P(u8, fixed_p)[i] != 0;
        const c = comp_p != 0 and P(u8, comp_p)[i] != 0;
        if (f or c) {
            out[i] = 1;
            cnt += 1;
        }
    }
    return cnt;
}

// occluder map for glyph completion: pixels far from the background colour that are not text
export fn occCore(rgba_p: usize, mask_p: usize, near1_p: usize, n: usize, bg0: i32, bg1: i32, bg2: i32, t2: i32, occ_p: usize, core_p: usize) void {
    const rgba = P(u8, rgba_p);
    const mask = P(u8, mask_p);
    const near1 = P(u8, near1_p);
    const occ = P(u8, occ_p);
    const core = P(u8, core_p);
    var i: usize = 0;
    while (i < n) : (i += 1) {
        if (mask[i] != 0) continue;
        const p = i * 4;
        const dr = @as(i32, rgba[p]) - bg0;
        const dg = @as(i32, rgba[p + 1]) - bg1;
        const db = @as(i32, rgba[p + 2]) - bg2;
        if (dr * dr + dg * dg + db * db > t2) {
            occ[i] = 1;
            if (near1[i] == 0) core[i] = 1;
        }
    }
}

// ---------------- faded-text recovery: background-subtracted threshold mask ----------------
// sub: sw*sh gray patch; up/dn: per-column background above/below the line (f32, NaN = unknown)
export fn fadedMask(sub_p: usize, up_p: usize, dn_p: usize, sw: i32, sh: i32, yOff: i32, span: i32, sign: f64, thr: f64, out_p: usize) void {
    const sub = P(u8, sub_p);
    const up = P(f32, up_p);
    const dn = P(f32, dn_p);
    const out = P(u8, out_p);
    const fspan: f64 = @floatFromInt(span);
    var y: i32 = 0;
    while (y < sh) : (y += 1) {
        const t = @min(1.0, @max(0.0, @as(f64, @floatFromInt(y + yOff)) / fspan));
        const row = U(y) * U(sw);
        var x: usize = 0;
        while (x < U(sw)) : (x += 1) {
            var u: f64 = up[x];
            var d: f64 = dn[x];
            const un = u != u;
            const dnn = d != d;
            if (un and dnn) continue;
            if (un) {
                u = d;
            } else if (dnn) {
                d = u;
            }
            const val = sign * (@as(f64, @floatFromInt(sub[row + x])) - (u * (1 - t) + d * t));
            const v32: f32 = @floatCast(val);
            if (@as(f64, v32) >= thr) out[row + x] = 1;
        }
    }
}
