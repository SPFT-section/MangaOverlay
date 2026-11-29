// libseq.so : ตัวสแกนตัวอักษรของ Context Sequencer เวอร์ชัน Android (Zig, ไม่พึ่ง libc)
// เรียกจาก Kotlin (Seq.kt) ผ่าน JNI โดยส่ง direct ByteBuffer เป็นพื้นที่ทำงานก้อนเดียว (arena)
//
// เลย์เอาต์ของ arena:
//   [0 .. n*4)                 พิกเซล ARGB (Int little-endian = ไบต์ B,G,R,A) ที่ Kotlin เขียนไว้
//   [OUT .. OUT+16)            header: i32 nDark, i32 nLight
//   [OUT+16 .. )               ก้อนตัวอักษรชั้นเข้ม แล้วชั้นสว่าง (maxOut ก้อนต่อชั้น) ก้อนละ 5 x i32:
//                              area, x0, y0, x1, y1 (x1,y1 เป็นขอบแบบ inclusive)
//   ที่เหลือ = พื้นที่ชั่วคราว (gray, mask, labels, parent, ...)
// ค่าที่คืน: 0 = สำเร็จ, -1 = พื้นที่ไม่พอ, -2 = ก้อนมากเกิน maxOut, -3 = พารามิเตอร์ผิด

var base: usize = 0;
var top: usize = 0;
var limit: usize = 0;

inline fn U(x: i32) usize {
    return @intCast(x);
}
inline fn P(comptime T: type, p: usize) [*]T {
    return @ptrFromInt(p);
}

fn alloc(n: usize) ?usize {
    const start = (top + 15) & ~@as(usize, 15);
    if (start + n > limit) return null;
    top = start + n;
    @memset(P(u8, start)[0..n], 0);
    return start;
}

// ---------------- Sauvola (หน้าต่างเลื่อน) ----------------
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

fn adaptive(g: [*]const u8, w: i32, h: i32, win: i32, k: f64, minc: f64, wantD: bool, wantL: bool, dk: [*]u8, lt: [*]u8) bool {
    const mk = top;
    const wu = U(w);
    const colA = alloc(wu * 8) orelse return false;
    const sqA = alloc(wu * 8) orelse return false;
    const col = P(f64, colA);
    const colSq = P(f64, sqA);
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
            if (wantD and v < m * f and m - v > minc) dk[i] = 1;
            if (wantL) {
                const iv = 255 - v;
                const im = 255 - m;
                if (iv < im * f and im - iv > minc) lt[i] = 1;
            }
        }
    }
    top = mk;
    return true;
}

// ---------------- connected components (8 ทิศ, union-find) ----------------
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

fn ccl1(mk: [*]const u8, w: i32, h: i32, labels: [*]i32) i32 {
    var y: i32 = 0;
    var i: usize = 0;
    g_next = 1;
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

fn ccl2(labels: [*]i32, w: i32, h: i32, st: [*]i32, ids: [*]i32) void {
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
                const b0 = U(id - 1) * 5;
                st[b0] = 0;
                st[b0 + 1] = x;
                st[b0 + 2] = y;
                st[b0 + 3] = x;
                st[b0 + 4] = y;
            }
            const b = U(id - 1) * 5;
            st[b] += 1;
            if (x < st[b + 1]) st[b + 1] = x;
            if (x > st[b + 3]) st[b + 3] = x;
            st[b + 4] = y;
        }
    }
}

// สกัดก้อน (area >= 4) ของ mask หนึ่งชั้นลง out ; คืนจำนวนก้อน หรือค่าลบเมื่อผิดพลาด
fn components(mask: [*]const u8, w: i32, h: i32, out: [*]i32, maxOut: i32) i32 {
    const mk = top;
    defer top = mk;
    const n = U(w) * U(h);
    const labels = P(i32, alloc(n * 4) orelse return -1);
    const psz: usize = U((w + 1) >> 1) * U((h + 1) >> 1) + 2;
    g_parent = P(i32, alloc(psz * 4) orelse return -1);
    const cnt = ccl1(mask, w, h, labels);
    const st = P(i32, alloc(@max(1, U(cnt)) * 20) orelse return -1);
    const ids = P(i32, alloc(U(g_next) * 4) orelse return -1);
    ccl2(labels, w, h, st, ids);
    var kept: i32 = 0;
    var c: usize = 0;
    while (c < U(cnt)) : (c += 1) {
        const b = c * 5;
        if (st[b] < 4) continue;
        if (kept >= maxOut) return -2;
        const o = U(kept) * 5;
        out[o] = st[b];
        out[o + 1] = st[b + 1];
        out[o + 2] = st[b + 2];
        out[o + 3] = st[b + 3];
        out[o + 4] = st[b + 4];
        kept += 1;
    }
    return kept;
}

fn scanCore(addr: usize, cap: usize, w: i32, h: i32, win: i32, k: f64, wantD: bool, wantL: bool, maxOut: i32) i32 {
    if (w < 8 or h < 8 or maxOut < 1 or cap < U(w) * U(h) * 4 + 64) return -3;
    base = addr;
    limit = addr + cap;
    const n = U(w) * U(h);
    const outOff = (n * 4 + 15) & ~@as(usize, 15);
    const hdr = P(i32, addr + outOff);
    const darkOut = P(i32, addr + outOff + 16);
    const lightOut = P(i32, addr + outOff + 16 + U(maxOut) * 20);
    top = addr + outOff + 16 + U(maxOut) * 40;
    if (top > limit) return -1;
    hdr[0] = 0;
    hdr[1] = 0;

    // gray (น้ำหนักเดียวกับเวอร์ชันเว็บ) จาก ARGB little-endian = B,G,R,A
    const px = P(u8, addr);
    const gray = P(u8, alloc(n) orelse return -1);
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const p = i * 4;
        gray[i] = @intCast((@as(u32, px[p + 2]) * 299 + @as(u32, px[p + 1]) * 587 + @as(u32, px[p]) * 114) / 1000);
    }
    const dk = P(u8, alloc(n) orelse return -1);
    const lt = P(u8, alloc(n) orelse return -1);
    if (!adaptive(gray, w, h, win, k, 12, wantD, wantL, dk, lt)) return -1;
    if (wantD) {
        const c = components(dk, w, h, darkOut, maxOut);
        if (c < 0) return c;
        hdr[0] = c;
    }
    if (wantL) {
        const c = components(lt, w, h, lightOut, maxOut);
        if (c < 0) return c;
        hdr[1] = c;
    }
    return 0;
}

// ---------------- JNI ----------------
const Env = *const [*]const usize;

// JNIEnv function table: GetDirectBufferAddress = index 230
fn bufAddr(env: Env, buf: usize) usize {
    const f: *const fn (Env, usize) callconv(.c) usize = @ptrFromInt(env.*[230]);
    return f(env, buf);
}

export fn Java_com_sunmind_mangaoverlay_Seq_nScan(env: Env, cls: usize, buf: usize, cap: i64, w: i32, h: i32, win: i32, k: f64, wantD: i32, wantL: i32, maxOut: i32) i32 {
    _ = cls;
    const a = bufAddr(env, buf);
    if (a == 0 or cap <= 0) return -3;
    return scanCore(a, @intCast(cap), w, h, win, k, wantD != 0, wantL != 0, maxOut);
}

// ใช้ทดสอบบนเครื่องพัฒนา (ไม่ผ่าน JNI)
export fn seq_scan_raw(addr: usize, cap: usize, w: i32, h: i32, win: i32, k: f64, wantD: i32, wantL: i32, maxOut: i32) i32 {
    return scanCore(addr, cap, w, h, win, k, wantD != 0, wantL != 0, maxOut);
}
