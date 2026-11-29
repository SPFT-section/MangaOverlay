//! zcore.zig — คอร์ประมวลผลพิกเซลความเร็วสูง (พอร์ตจาก zcore.zig / JS เดิมของ Context Sequencer v6)
//!
//! ฟังก์ชันทั้งหมดเป็น C ABI ล้วน ไม่พึ่ง libc/std จึงคอมไพล์เป็น shared library
//! สำหรับ Android ได้โดยไม่ต้องใช้ NDK (ใช้แค่ jni.h ตอนทำ shim)
//!
//! หลักการ: ทุกฟังก์ชันรับบัฟเฟอร์ที่ฝั่ง Kotlin จัดสรรไว้แล้ว (IntArray/ByteArray/FloatArray)
//! จึงไม่มีการจัดสรรหน่วยความจำในคอร์เลย ไม่มี GC ไม่มี copy เกินจำเป็น

const FRINGE: usize = 1;

inline fn clampi(v: i32, lo: i32, hi: i32) i32 {
    return if (v < lo) lo else if (v > hi) hi else v;
}

/// แปลง ARGB (int) -> gray 8bit : (r*299 + g*587 + b*114) / 1000
pub export fn zGray(argb: [*]const u32, gray: [*]u8, n: usize) void {
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const c = argb[i];
        const r: u32 = (c >> 16) & 255;
        const g: u32 = (c >> 8) & 255;
        const b: u32 = c & 255;
        gray[i] = @intCast((r * 299 + g * 587 + b * 114) / 1000);
    }
}

inline fn addRow(gray: [*]const u8, w: usize, col: [*]f64, colSq: [*]f64, y: usize, sign: f64) void {
    var x: usize = 0;
    var i = y * w;
    while (x < w) : (x += 1) {
        const v: f64 = @floatFromInt(gray[i]);
        col[x] += sign * v;
        colSq[x] += sign * v * v;
        i += 1;
    }
}

/// Sauvola adaptive threshold แบบเลื่อนหน้าต่าง O(w) หน่วยความจำ
/// col = หน่วยความจำชั่วคราว 2*w (ครึ่งแรกผลรวม ครึ่งหลังผลรวมกำลังสอง)
pub export fn zAdaptive(
    gray: [*]const u8,
    w: usize,
    h: usize,
    win: usize,
    k: f64,
    minContrast: f64,
    wantD: bool,
    wantL: bool,
    dark: ?[*]u8,
    light: ?[*]u8,
    col: [*]f64,
) void {
    if (wantD) @memset(dark.?[0 .. w * h], 0);
    if (wantL) @memset(light.?[0 .. w * h], 0);
    const colSq = col + w;
    @memset(col[0 .. w * 2], 0);
    const r: usize = win >> 1;

    var y0: usize = 0;
    const top = if (r < h) r else h - 1;
    while (y0 <= top) : (y0 += 1) addRow(gray, w, col, colSq, y0, 1);

    var y: usize = 0;
    while (y < h) : (y += 1) {
        if (y > 0) {
            if (y + r < h) addRow(gray, w, col, colSq, y + r, 1);
            if (y >= r + 1) addRow(gray, w, col, colSq, y - r - 1, -1);
        }
        const hiY = if (y + r < h - 1) y + r else h - 1;
        const loY = if (y > r) y - r else 0;
        const rows: f64 = @floatFromInt(hiY - loY + 1);
        var s: f64 = 0;
        var sq: f64 = 0;
        var x0: usize = 0;
        const xTop = if (r < w) r else w - 1;
        while (x0 <= xTop) : (x0 += 1) {
            s += col[x0];
            sq += colSq[x0];
        }
        var i = y * w;
        var x: usize = 0;
        while (x < w) : (x += 1) {
            if (x > 0) {
                if (x + r < w) {
                    s += col[x + r];
                    sq += colSq[x + r];
                }
                if (x >= r + 1) {
                    s -= col[x - r - 1];
                    sq -= colSq[x - r - 1];
                }
            }
            const hiX = if (x + r < w - 1) x + r else w - 1;
            const loX = if (x > r) x - r else 0;
            const cnt: f64 = @floatFromInt(hiX - loX + 1);
            const nn = rows * cnt;
            const m = s / nn;
            var varv = sq / nn - m * m;
            if (varv < 0) varv = 0;
            const sd = @sqrt(varv);
            const f = 1 + k * (sd / 128 - 1);
            const v: f64 = @floatFromInt(gray[i]);
            if (wantD and v < m * f and m - v > minContrast) dark.?[i] = 1;
            if (wantL) {
                const iv = 255 - v;
                const im = 255 - m;
                if (iv < im * f and im - iv > minContrast) light.?[i] = 1;
            }
            i += 1;
        }
    }
}

/// หน้ากากสี: ระยะกำลังสองใน RGB <= tol^2
pub export fn zColorMask(argb: [*]const u32, mask: [*]u8, n: usize, cr: i32, cg: i32, cb: i32, t2: i32) void {
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const c = argb[i];
        const dr: i32 = @as(i32, @intCast((c >> 16) & 255)) - cr;
        const dg: i32 = @as(i32, @intCast((c >> 8) & 255)) - cg;
        const db: i32 = @as(i32, @intCast(c & 255)) - cb;
        if (dr * dr + dg * dg + db * db <= t2) mask[i] = 1;
    }
}

inline fn find(parent: [*]i32, a0: i32) i32 {
    var a = a0;
    while (parent[@intCast(a)] != a) {
        const p = parent[@intCast(a)];
        parent[@intCast(a)] = parent[@intCast(p)];
        a = parent[@intCast(a)];
    }
    return a;
}

inline fn join(parent: [*]i32, a0: i32, b0: i32) i32 {
    const a = find(parent, a0);
    const b = find(parent, b0);
    if (a < b) {
        parent[@intCast(b)] = a;
    } else if (b < a) {
        parent[@intCast(a)] = b;
    }
    if (a < b) return a;
    return b;
}

/// Connected components 8 ทิศ (two-pass union-find) — label เรียงตามพิกเซลแรก
/// stats = 5 ค่าต่อก้อน: area, x0, y0, x1( exclusive), y1(exclusive)
/// คืนจำนวนก้อน
pub export fn zCcl(
    mask: [*]const u8,
    w: usize,
    h: usize,
    labels: [*]i32,
    stats: [*]i32,
    parent: [*]i32,
    ids: [*]i32,
    cap: usize,
) usize {
    var next: i32 = 1;

    var y: usize = 0;
    var i: usize = 0;
    while (y < h) : (y += 1) {
        var x: usize = 0;
        while (x < w) : (x += 1) {
            defer i += 1;
            if (mask[i] == 0) {
                labels[i] = 0;
                continue;
            }
            var l: i32 = if (x > 0) labels[i - 1] else 0;
            if (y > 0) {
                const up = i - w;
                const nn = labels[up];
                if (nn != 0) {
                    l = if (l != 0) join(parent, l, nn) else nn;
                } else {
                    const nw: i32 = if (x > 0) labels[up - 1] else 0;
                    const ne: i32 = if (x + 1 < w) labels[up + 1] else 0;
                    if (nw != 0) l = if (l != 0) join(parent, l, nw) else nw;
                    if (ne != 0) l = if (l != 0) join(parent, l, ne) else ne;
                }
            }
            if (l == 0) {
                l = next;
                parent[@intCast(next)] = next;
                next += 1;
            }
            labels[i] = l;
        }
    }

    @memset(ids[0..@intCast(next)], 0);
    var cnt: usize = 0;
    y = 0;
    i = 0;
    while (y < h) : (y += 1) {
        var x: usize = 0;
        while (x < w) : (x += 1) {
            defer i += 1;
            const p = labels[i];
            if (p == 0) continue;
            const root = find(parent, p);
            var id = ids[@intCast(root)];
            if (id == 0) {
                if (cnt >= cap) {
                    labels[i] = 0;
                    continue;
                }
                cnt += 1;
                id = @intCast(cnt);
                ids[@intCast(root)] = id;
                const b = (cnt - 1) * 5;
                stats[b + 0] = 0;
                stats[b + 1] = @intCast(x);
                stats[b + 2] = @intCast(y);
                stats[b + 3] = @intCast(x);
                stats[b + 4] = @intCast(y);
            }
            labels[i] = id;
            const b = (@as(usize, @intCast(id)) - 1) * 5;
            stats[b + 0] += 1;
            if (x < @as(usize, @intCast(stats[b + 1]))) stats[b + 1] = @intCast(x);
            if (x > @as(usize, @intCast(stats[b + 3]))) stats[b + 3] = @intCast(x);
            stats[b + 4] = @intCast(y);
        }
    }
    var k: usize = 0;
    while (k < cnt) : (k += 1) {
        stats[k * 5 + 3] += 1;
        stats[k * 5 + 4] += 1;
    }
    return cnt;
}

/// 膨胀แบบกล่อง (แยกแนวนอน/แนวตั้ง) — out ต้องคนละบัฟเฟอร์กับ m, run = IntArray(w)
pub export fn zDilate(m: [*]const u8, w: usize, h: usize, r: usize, out: [*]u8, run: [*]i32) void {
    const rr: i32 = @intCast(r);
    @memset(out[0 .. w * h], 0);
    // แนวนอน: อ่าน m เขียน out
    var y: usize = 0;
    var i: usize = 0;
    while (y < h) : (y += 1) {
        i = y * w;
        var last: i32 = -1000000000;
        var x: usize = 0;
        while (x < w) : (x += 1) {
            if (m[i] != 0) last = @intCast(x);
            if (@as(i32, @intCast(x)) - last <= rr) out[i] = 1;
            i += 1;
        }
        last = 1000000000;
        var x2: usize = w;
        while (x2 > 0) {
            x2 -= 1;
            i -= 1;
            if (m[i] != 0) last = @intCast(x2);
            if (last - @as(i32, @intCast(x2)) <= rr) out[i] = 1;
        }
    }
    // แนวตั้ง: ขยายลงแล้วขยายขึ้นในที่ (t⊕[0,r] แล้ว ⊕[-r,0] = t⊕[-r,r] เท่ากับ JS)
    var x: usize = 0;
    while (x < w) : (x += 1) run[x] = -1000000000;
    i = 0;
    y = 0;
    while (y < h) : (y += 1) {
        x = 0;
        while (x < w) : (x += 1) {
            if (out[i] != 0) run[x] = @intCast(y);
            if (@as(i32, @intCast(y)) - run[x] <= rr) out[i] = 1;
            i += 1;
        }
    }
    x = 0;
    while (x < w) : (x += 1) run[x] = 1000000000;
    i = w * h;
    y = h;
    while (y > 0) {
        y -= 1;
        x = w;
        while (x > 0) {
            x -= 1;
            i -= 1;
            if (out[i] != 0) run[x] = @intCast(y);
            if (run[x] - @as(i32, @intCast(y)) <= rr) out[i] = 1;
        }
    }
}

/// ลบเส้นเข้มบางที่ทับตัวอักษร (เกลี่ยสีสองข้าง) — เขียนผลลง out
/// src = IntArray(n) ชั่วคราว, gray2 = ByteArray(n) ชั่วคราว, occ = ByteArray(max(w,h))
pub export fn zInpaint(
    argb: [*]const u32,
    out: [*]u32,
    changed: [*]u8,
    gray0: ?[*]const u8,
    w: usize,
    h: usize,
    passX: bool,
    passY: bool,
    darkT: i32,
    maxGap: i32,
    src: [*]u32,
    gray2: [*]u8,
    occ: [*]u8,
) void {
    const n = w * h;
    var i: usize = 0;
    while (i < n) : (i += 1) out[i] = argb[i];

    var first = true;
    if (passX) inpaintPass(out, changed, gray0, w, h, true, darkT, maxGap, src, gray2, occ, &first);
    if (passY) inpaintPass(out, changed, gray0, w, h, false, darkT, maxGap, src, gray2, occ, &first);
}

fn inpaintPass(
    out: [*]u32,
    changed: [*]u8,
    gray0: ?[*]const u8,
    w: usize,
    h: usize,
    alongX: bool,
    darkT: i32,
    maxGap: i32,
    src: [*]u32,
    gray2: [*]u8,
    occ: [*]u8,
    first: *bool,
) void {
    const n = w * h;
    var i: usize = 0;
    while (i < n) : (i += 1) src[i] = out[i];
    const g: [*]const u8 = if (first.* and gray0 != null) gray0.? else blk: {
        var k: usize = 0;
        while (k < n) : (k += 1) {
            const c = src[k];
            const r: u32 = (c >> 16) & 255;
            const gg: u32 = (c >> 8) & 255;
            const b: u32 = c & 255;
            gray2[k] = @intCast((r * 299 + gg * 587 + b * 114) / 1000);
        }
        break :blk gray2;
    };
    first.* = false;

    const outer = if (alongX) h else w;
    const inner = if (alongX) w else h;
    const limit: i32 = maxGap + 2;

    var a: usize = 0;
    while (a < outer) : (a += 1) {
        @memset(occ[0..inner], 0);
        var b: usize = 0;
        while (b < inner) : (b += 1) {
            const idx = if (alongX) a * w + b else b * w + a;
            if (@as(i32, @intCast(g[idx])) < darkT) {
                const from: usize = if (b < FRINGE) 0 else b - FRINGE;
                const to: usize = @min(inner, b + FRINGE + 1);
                @memset(occ[from..to], 1);
            }
        }
        b = 0;
        while (b < inner) {
            if (occ[b] == 0) {
                b += 1;
                continue;
            }
            var e = b;
            while (e < inner and occ[e] != 0) e += 1;
            const len: i32 = @intCast(e - b);
            if (b > 0 and e < inner and len <= limit) {
                const leftIdx = if (alongX) a * w + (b - 1) else (b - 1) * w + a;
                const rightIdx = if (alongX) a * w + e else e * w + a;
                const lc = src[leftIdx];
                const rc = src[rightIdx];
                const denom: f64 = @floatFromInt(len + 1);
                var c: usize = b;
                while (c < e) : (c += 1) {
                    const t = @as(f64, @floatFromInt(c - b + 1)) / denom;
                    const idx = if (alongX) a * w + c else c * w + a;
                    const r: f64 = @as(f64, @floatFromInt((lc >> 16) & 255)) * (1 - t) + @as(f64, @floatFromInt((rc >> 16) & 255)) * t;
                    const gg: f64 = @as(f64, @floatFromInt((lc >> 8) & 255)) * (1 - t) + @as(f64, @floatFromInt((rc >> 8) & 255)) * t;
                    const bb: f64 = @as(f64, @floatFromInt(lc & 255)) * (1 - t) + @as(f64, @floatFromInt(rc & 255)) * t;
                    out[idx] = 0xFF000000 | (@as(u32, @intFromFloat(clampf(r))) << 16) |
                        (@as(u32, @intFromFloat(clampf(gg))) << 8) | @as(u32, @intFromFloat(clampf(bb)));
                    changed[idx] = 1;
                }
            }
            b = e;
        }
    }
}

inline fn clampf(v: f64) f64 {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return v;
}

/// เติมพิกเซลที่ถูกลบด้วยการเกลี่ยสีจากสองข้าง (แนวนอน + แนวตั้ง)
/// acc = FloatArray(n*3), wt = FloatArray(n) ใช้เป็นหน่วยความจำชั่วคราว
pub export fn zFillMasked(
    argb: [*]u32,
    w: usize,
    h: usize,
    m: [*]const u8,
    acc: [*]f32,
    wt: [*]f32,
) void {
    const n = w * h;
    @memset(acc[0 .. n * 3], 0);
    @memset(wt[0..n], 0);
    fillPass(argb, w, h, m, acc, wt, true);
    fillPass(argb, w, h, m, acc, wt, false);
    var i: usize = 0;
    while (i < n) : (i += 1) {
        if (m[i] == 0 or wt[i] == 0) continue;
        const c = argb[i];
        const a: u32 = c & 0xFF000000;
        // คำนวณเป็น f64 เหมือน JS แล้วตัดทศนิยม (ให้ผลไบต์ต่อไบต์ตรงกับต้นฉบับ)
        const r = @as(f64, acc[i * 3 + 0]) / @as(f64, wt[i]);
        const g = @as(f64, acc[i * 3 + 1]) / @as(f64, wt[i]);
        const b = @as(f64, acc[i * 3 + 2]) / @as(f64, wt[i]);
        argb[i] = a | (@as(u32, @intFromFloat(clampf(r))) << 16) |
            (@as(u32, @intFromFloat(clampf(g))) << 8) | @as(u32, @intFromFloat(clampf(b)));
    }
}

fn fillPass(
    argb: [*]const u32,
    w: usize,
    h: usize,
    m: [*]const u8,
    acc: [*]f32,
    wt: [*]f32,
    alongX: bool,
) void {
    const outer = if (alongX) h else w;
    const inner = if (alongX) w else h;
    var a: usize = 0;
    while (a < outer) : (a += 1) {
        var b: usize = 0;
        while (b < inner) {
            const idx0 = if (alongX) a * w + b else b * w + a;
            if (m[idx0] == 0) {
                b += 1;
                continue;
            }
            var e = b;
            while (e < inner) {
                const idx = if (alongX) a * w + e else e * w + a;
                if (m[idx] == 0) break;
                e += 1;
            }
            const len: usize = e - b;
            const hasL = b > 0;
            const hasR = e < inner;
            if (hasL or hasR) {
                const lc = argb[if (alongX) a * w + (b - 1) else (b - 1) * w + a];
                const rc = if (hasR) argb[if (alongX) a * w + e else e * w + a] else 0;
                const wg: f64 = 1.0 / @as(f64, @floatFromInt(len));
                var c: usize = b;
                while (c < e) : (c += 1) {
                    const idx = if (alongX) a * w + c else c * w + a;
                    const t: f64 = @as(f64, @floatFromInt(c - b + 1)) / @as(f64, @floatFromInt(len + 1));
                    const lr: f64 = @floatFromInt((lc >> 16) & 255);
                    const lg: f64 = @floatFromInt((lc >> 8) & 255);
                    const lb: f64 = @floatFromInt(lc & 255);
                    const rr: f64 = @floatFromInt((rc >> 16) & 255);
                    const rg: f64 = @floatFromInt((rc >> 8) & 255);
                    const rb: f64 = @floatFromInt(rc & 255);
                    var vr: f64 = undefined;
                    var vg: f64 = undefined;
                    var vb: f64 = undefined;
                    if (hasL and hasR) {
                        vr = lr * (1 - t) + rr * t;
                        vg = lg * (1 - t) + rg * t;
                        vb = lb * (1 - t) + rb * t;
                    } else if (hasL) {
                        vr = lr;
                        vg = lg;
                        vb = lb;
                    } else {
                        vr = rr;
                        vg = rg;
                        vb = rb;
                    }
                    // JS เก็บลง Float32Array: บวกเป็น f64 แล้วปัดเป็น f32 ตอนเก็บ
                    acc[idx * 3 + 0] = @floatCast(@as(f64, acc[idx * 3 + 0]) + vr * wg);
                    acc[idx * 3 + 1] = @floatCast(@as(f64, acc[idx * 3 + 1]) + vg * wg);
                    acc[idx * 3 + 2] = @floatCast(@as(f64, acc[idx * 3 + 2]) + vb * wg);
                    wt[idx] = @floatCast(@as(f64, wt[idx]) + wg);
                }
            }
            b = e;
        }
    }
}

/// จำนวนก้อนสูงสุดที่อาจเกิดขึ้น (ขนาด parent/ids ที่ฝั่ง Kotlin ต้องจัดสรร)
pub export fn zCclScratch(w: usize, h: usize) usize {
    return ((w + 1) >> 1) * ((h + 1) >> 1) + 2;
}
