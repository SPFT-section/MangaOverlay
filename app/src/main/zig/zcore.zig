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

/// การกัดกร่อนแบบแยกแนวนอน/แนวตั้ง (คู่แฝดของ zDilate) — out คนละบัฟเฟอร์กับ m
/// พิกเซลใกล้ขอบในระยะ r จะเป็น 0 เสมอ (นอกภาพถือเป็น 0) ตรงกับความหมายมอร์โฟโลยีมาตรฐาน
/// run = IntArray(w) ชั่วคราวสำหรับสแกนแนวตั้ง
pub export fn zErode(m: [*]const u8, w: usize, h: usize, r: usize, out: [*]u8, run: [*]i32) void {
    const rr: i32 = @intCast(r);
    @memset(out[0 .. w * h], 0);
    // แนวนอน: ตั้งบิต 1 เมื่อหน้าต่างซ้ายสะอาด, บิต 2 เมื่อขวาสะอาด แล้วรวมเป็น 0/1
    var y: usize = 0;
    while (y < h) : (y += 1) {
        const row = y * w;
        var last: i32 = -1000000000;
        var x: usize = 0;
        while (x < w) : (x += 1) {
            if (m[row + x] == 0) last = @intCast(x);
            if (@as(i32, @intCast(x)) >= rr and @as(i32, @intCast(x)) - last > rr) out[row + x] |= 1;
        }
        var next: i32 = 1000000000;
        var x2: usize = w;
        while (x2 > 0) {
            x2 -= 1;
            if (m[row + x2] == 0) next = @intCast(x2);
            if (@as(i32, @intCast(x2)) + rr < @as(i32, @intCast(w)) and next - @as(i32, @intCast(x2)) > rr) out[row + x2] |= 2;
        }
        for (0..w) |x3| out[row + x3] = if (out[row + x3] == 3) 1 else 0;
    }
    // แนวตั้ง รอบลง: run[x] = แถวศูนย์ล่าสุดของผลแนวนอน, บันทึก downOk ไว้ในบิต 2 ของ out
    for (0..w) |x5| run[x5] = -1000000000;
    y = 0;
    var rowOff: usize = 0;
    while (y < h) : (y += 1) {
        for (0..w) |x| {
            if (out[rowOff + x] == 0) run[x] = @intCast(y);
            const downOk = @as(i32, @intCast(y)) >= rr and @as(i32, @intCast(y)) - run[x] > rr;
            // เก็บ downOk ไว้ในบิตสูง (out เดิม 0/1 -> กลายเป็น 2/3 ชั่วคราว)
            if (downOk) out[rowOff + x] |= 2;
        }
        rowOff += w;
    }
    // รอบขึ้น: nextZero[x] ใช้ run เป็นตัวเก็บระหว่างทาง — ต้องไม่ทำลาย downOk ที่บันทึกลง out
    // ใช้เทคนิคแยกสองเฟส: เฟสขึ้นอ่านศูนย์จากบิตต่ำสุดของ out (ยังอยู่) แล้วเขียนผลสุดท้าย
    for (0..w) |x6| run[x6] = 1000000000;
    var y2: usize = h;
    while (y2 > 0) {
        y2 -= 1;
        const row = y2 * w;
        for (0..w) |x| {
            if ((out[row + x] & 1) == 0) run[x] = @intCast(y2);
            const upOk = @as(i32, @intCast(y2)) + rr < @as(i32, @intCast(h)) and run[x] - @as(i32, @intCast(y2)) > rr;
            const downOk = (out[row + x] & 2) != 0;
            out[row + x] = if (downOk and upOk) 1 else 0;
        }
    }
}


inline fn addRowC(argb2: [*]const u32, w2: usize, cR: [*]i32, cG: [*]i32, cB: [*]i32, y2: usize, sign: i32) void {
    var x: usize = 0;
    var i = y2 * w2;
    while (x < w2) : (x += 1) {
        const c0 = argb2[i];
        cR[x] += sign * @as(i32, @intCast((c0 >> 16) & 255));
        cG[x] += sign * @as(i32, @intCast((c0 >> 8) & 255));
        cB[x] += sign * @as(i32, @intCast(c0 & 255));
        i += 1;
    }
}

/// หน้ากากจับข้อความด้วยระยะสีจากค่าเฉลี่ยเฉพาะที่ (เลื่อนหน้าต่าง O(w) หน่วยความจำต่อแถว)
/// col = IntArray(3*w): ผลรวม R,G,B รายคอลัมน์
/// พิกเซลเป็นตัวอักษรเมื่อ dist2 > minDist^2 และ (luma ต่างจากค่าเฉลี่ยพื้น > minLuma หรือ dist2 > (2*minDist)^2)
/// ขั้ว: dark เมื่อ luma ต่ำกว่าพื้นเฉพาะที่, ไม่งั้น light (ข้อความไล่เฉดสีล้วนที่ luma เท่าพื้นจะตก light)
pub export fn zColorAdaptive(
    argb: [*]const u32,
    w: usize,
    h: usize,
    win: usize,
    minDist: i32,
    minLuma: i32,
    dark: ?[*]u8,
    light: ?[*]u8,
    col: [*]i32,
    merged: ?[*]u8,
) void {
    const n = w * h;
    if (dark) |d| @memset(d[0..n], 0);
    if (light) |l| @memset(l[0..n], 0);
    if (merged) |mm| @memset(mm[0..n], 0);
    @memset(col[0 .. 3 * w], 0);
    const colR = col;
    const colG = col + w;
    const colB = col + 2 * w;
    const r: usize = win >> 1;
    const d2min: i32 = minDist * minDist;
    const d2strong: i32 = 4 * d2min;


    var y0: usize = 0;
    const top = if (r < h) r else h - 1;
    while (y0 <= top) : (y0 += 1) addRowC(argb, w, colR, colG, colB, y0, 1);

    var y: usize = 0;
    while (y < h) : (y += 1) {
        if (y > 0) {
            if (y + r < h) addRowC(argb, w, colR, colG, colB, y + r, 1);
            if (y >= r + 1) addRowC(argb, w, colR, colG, colB, y - r - 1, -1);
        }
        const hiY = if (y + r < h - 1) y + r else h - 1;
        const loY = if (y > r) y - r else 0;
        const rows: i32 = @intCast(hiY - loY + 1);
        var sR: i32 = 0;
        var sG: i32 = 0;
        var sB: i32 = 0;
        var x0: usize = 0;
        const xTop = if (r < w) r else w - 1;
        while (x0 <= xTop) : (x0 += 1) {
            sR += colR[x0];
            sG += colG[x0];
            sB += colB[x0];
        }
        var i = y * w;
        var x: usize = 0;
        while (x < w) : (x += 1) {
            if (x > 0) {
                if (x + r < w) {
                    sR += colR[x + r];
                    sG += colG[x + r];
                    sB += colB[x + r];
                }
                if (x >= r + 1) {
                    sR -= colR[x - r - 1];
                    sG -= colG[x - r - 1];
                    sB -= colB[x - r - 1];
                }
            }
            const hiX = if (x + r < w - 1) x + r else w - 1;
            const loX = if (x > r) x - r else 0;
            const nn: i32 = rows * @as(i32, @intCast(hiX - loX + 1));
            const mr = @divTrunc(sR, nn);
            const mg = @divTrunc(sG, nn);
            const mb = @divTrunc(sB, nn);
            const c0 = argb[i];
            const pr: i32 = @intCast((c0 >> 16) & 255);
            const pg: i32 = @intCast((c0 >> 8) & 255);
            const pb: i32 = @intCast(c0 & 255);
            const dr = pr - mr;
            const dg = pg - mg;
            const db = pb - mb;
            const dist2 = dr * dr + dg * dg + db * db;
            if (dist2 > d2min) {
                const lm = @divTrunc(mr * 299 + mg * 587 + mb * 114, 1000);
                const lp = @divTrunc(pr * 299 + pg * 587 + pb * 114, 1000);
                const ld = lp - lm;
                const ald = if (ld < 0) -ld else ld;
                if (ald > minLuma or dist2 > d2strong) {
                    if (merged) |mm| {
                        mm[i] = 1;
                    } else if (lp < lm) {
                        if (dark) |d| d[i] = 1;
                    } else {
                        if (light) |l| l[i] = 1;
                    }
                }
            }
            i += 1;
        }
    }
}

/// เติมพื้นที่ที่ลบด้วยฮาร์มอนิกอินเพนต์: เริ่มจาก fillMasked เดิม แล้วกระจายค่าเฉลี่ยเพื่อนบ้านซ้ำ ๆ
/// (Jacobi) เฉพาะในมาสก์ ทำให้ไล่เฉดพื้น/แผงโปร่งแสงเนียน ไม่มีรอยปาดตามแถว
/// acc, acc2 = FloatArray(3n) สลับกันเป็นบัฟเฟอร์ภาพลอยตัว, dil = ByteArray(n), run = IntArray(w)
pub export fn zFillHarmonic(
    argb: [*]u32,
    w: usize,
    h: usize,
    m: [*]const u8,
    acc: [*]f32,
    acc2: [*]f32,
    iters: usize,
    dil: [*]u8,
    run: [*]i32,
) void {
    const n = w * h;
    // ใช้ acc เป็นตัวสะสมแบบเติมเดิม โดยถือว่า wt อยู่ใน acc2[0..n] (ช่องเดียว) ก่อนแปลงเป็นภาพลอยตัวเต็ม
    @memset(acc[0 .. n * 3], 0);
    @memset(acc2[0..n], 0);
    fillPass(argb, w, h, m, acc, acc2, true);
    fillPass(argb, w, h, m, acc, acc2, false);
    // แปลงเป็นภาพลอยตัวเต็ม: ในมาสก์ = ค่าที่เกลี่ยแล้ว, นอกมาสก์ = สีเดิม
    var i: usize = 0;
    while (i < n) : (i += 1) {
        if (m[i] != 0) {
            const wv = @as(f64, acc2[i]);
            if (wv > 0) {
                acc[i * 3 + 0] = @floatCast(@as(f64, acc[i * 3 + 0]) / wv);
                acc[i * 3 + 1] = @floatCast(@as(f64, acc[i * 3 + 1]) / wv);
                acc[i * 3 + 2] = @floatCast(@as(f64, acc[i * 3 + 2]) / wv);
            }
        } else {
            const c0 = argb[i];
            acc[i * 3 + 0] = @floatFromInt((c0 >> 16) & 255);
            acc[i * 3 + 1] = @floatFromInt((c0 >> 8) & 255);
            acc[i * 3 + 2] = @floatFromInt(c0 & 255);
        }
    }
    @memcpy(acc2[0 .. n * 3], acc[0 .. n * 3]);
    // Gauss-Seidel + over-relaxation สลับทิศ: เร็วกว่า Jacobi มากสำหรับโหมดต่ำที่ค้างอยู่
    const omega: f32 = 1.6;
    var round: usize = 0;
    while (round < iters) : (round += 1) {
        const fwd = (round & 1) == 0;
        var yi: usize = 0;
        while (yi < h) : (yi += 1) {
            const y = if (fwd) yi else h - 1 - yi;
            const row = y * w;
            var xi: usize = 0;
            while (xi < w) : (xi += 1) {
                const x = if (fwd) xi else w - 1 - xi;
                const idx = row + x;
                if (m[idx] == 0) continue;
                var sr: f32 = 0;
                var sg: f32 = 0;
                var sb: f32 = 0;
                var cnt: f32 = 0;
                if (x > 0) { sr += acc[(idx - 1) * 3 + 0]; sg += acc[(idx - 1) * 3 + 1]; sb += acc[(idx - 1) * 3 + 2]; cnt += 1; }
                if (x + 1 < w) { sr += acc[(idx + 1) * 3 + 0]; sg += acc[(idx + 1) * 3 + 1]; sb += acc[(idx + 1) * 3 + 2]; cnt += 1; }
                if (y > 0) { sr += acc[(idx - w) * 3 + 0]; sg += acc[(idx - w) * 3 + 1]; sb += acc[(idx - w) * 3 + 2]; cnt += 1; }
                if (y + 1 < h) { sr += acc[(idx + w) * 3 + 0]; sg += acc[(idx + w) * 3 + 1]; sb += acc[(idx + w) * 3 + 2]; cnt += 1; }
                if (cnt == 0) continue;
                const inv = omega / cnt;
                const oR = acc[idx * 3 + 0];
                const oG = acc[idx * 3 + 1];
                const oB = acc[idx * 3 + 2];
                acc[idx * 3 + 0] = oR + (sr / cnt - oR) * omega;
                acc[idx * 3 + 1] = oG + (sg / cnt - oG) * omega;
                acc[idx * 3 + 2] = oB + (sb / cnt - oB) * omega;
                _ = inv;
            }
        }
    }
    const src: [*]f32 = acc;
    i = 0;
    while (i < n) : (i += 1) {
        if (m[i] == 0) continue;
        const a: u32 = argb[i] & 0xFF000000;
        argb[i] = a | (@as(u32, @intFromFloat(clampf(src[i * 3 + 0]))) << 16) |
            (@as(u32, @intFromFloat(clampf(src[i * 3 + 1]))) << 8) | @as(u32, @intFromFloat(clampf(src[i * 3 + 2])));
    }
    // แหวนขอบนอก 1 พิกเซล: ผสมสีเดิมกับค่าเฉลี่ยของภาพที่เติมแล้ว 50/50 ให้รอยต่อเนียน
    zDilate(m, w, h, 1, dil, run);
    var y: usize = 0;
    while (y < h) : (y += 1) {
        const row = y * w;
        var x: usize = 0;
        while (x < w) : (x += 1) {
            const idx = row + x;
            if (dil[idx] == 0 or m[idx] != 0) continue;
            var sr: f32 = 0;
            var sg: f32 = 0;
            var sb: f32 = 0;
            var cnt: f32 = 0;
            if (x > 0) { sr += src[(idx - 1) * 3 + 0]; sg += src[(idx - 1) * 3 + 1]; sb += src[(idx - 1) * 3 + 2]; cnt += 1; }
            if (x + 1 < w) { sr += src[(idx + 1) * 3 + 0]; sg += src[(idx + 1) * 3 + 1]; sb += src[(idx + 1) * 3 + 2]; cnt += 1; }
            if (y > 0) { sr += src[(idx - w) * 3 + 0]; sg += src[(idx - w) * 3 + 1]; sb += src[(idx - w) * 3 + 2]; cnt += 1; }
            if (y + 1 < h) { sr += src[(idx + w) * 3 + 0]; sg += src[(idx + w) * 3 + 1]; sb += src[(idx + w) * 3 + 2]; cnt += 1; }
            if (cnt == 0) continue;
            const c0 = argb[idx];
            const oR: f32 = @floatFromInt((c0 >> 16) & 255);
            const oG: f32 = @floatFromInt((c0 >> 8) & 255);
            const oB: f32 = @floatFromInt(c0 & 255);
            const inv = 1.0 / cnt;
            const nR = 0.5 * oR + 0.5 * sr * inv;
            const nG = 0.5 * oG + 0.5 * sg * inv;
            const nB = 0.5 * oB + 0.5 * sb * inv;
            argb[idx] = (c0 & 0xFF000000) | (@as(u32, @intFromFloat(clampf(nR))) << 16) |
                (@as(u32, @intFromFloat(clampf(nG))) << 8) | @as(u32, @intFromFloat(clampf(nB)));
        }
    }
}

/// จับคู่แพตช์รอบจุดที่กำหนดด้วย SAD แบบหยาบ->ละเอียด (สำหรับตัวติดตามการเลื่อน)
/// คืนจำนวนจุดที่จับคู่ได้; outDx/outDy[i] = การย้ายของเนื้อหา (พิกเซลในภาพต้นทาง)
pub export fn zTrackStep(
    prev: [*]const u8,
    cur: [*]const u8,
    w: usize,
    h: usize,
    cx: [*]const i32,
    cy: [*]const i32,
    nPts: usize,
    patchR: i32,
    search: i32,
    outDx: [*]i32,
    outDy: [*]i32,
) usize {
    const wi: i32 = @intCast(w);
    const hi: i32 = @intCast(h);
    var valid: usize = 0;
    for (0..nPts) |p| {
        const px = cx[p];
        const py = cy[p];
        if (px - patchR - search < 0 or py - patchR - search < 0 or px + patchR + search >= wi or py + patchR + search >= hi) {
            outDx[p] = 0;
            outDy[p] = 0;
            continue;
        }
        var bestDx: i32 = 0;
        var bestDy: i32 = 0;
        var best: i64 = 9223372036854775807;
        // หยาบ: ก้าว 4
        var dy: i32 = -search;
        while (dy <= search) : (dy += 4) {
            var dx: i32 = -search;
            while (dx <= search) : (dx += 4) {
                const s = sadPatch(prev, cur, wi, px, py, dx, dy, patchR, best);
                if (s < best) {
                    best = s;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
        // ละเอียด: รอบจุดที่ดีที่สุด ±4 ทีละ 1
        var dy2: i32 = bestDy - 4;
        while (dy2 <= bestDy + 4) : (dy2 += 1) {
            if (dy2 < -search - 4 or dy2 > search + 4) continue;
            var dx2: i32 = bestDx - 4;
            while (dx2 <= bestDx + 4) : (dx2 += 1) {
                if (dx2 < -search - 4 or dx2 > search + 4) continue;
                const nx = px + dx2;
                const ny = py + dy2;
                if (nx - patchR < 0 or ny - patchR < 0 or nx + patchR >= wi or ny + patchR >= hi) continue;
                const s = sadPatch(prev, cur, wi, px, py, dx2, dy2, patchR, best);
                if (s < best) {
                    best = s;
                    bestDx = dx2;
                    bestDy = dy2;
                }
            }
        }
        outDx[p] = bestDx;
        outDy[p] = bestDy;
        valid += 1;
    }
    return valid;
}

inline fn sadPatch(prev: [*]const u8, cur: [*]const u8, w: i32, px: i32, py: i32, dx: i32, dy: i32, pr: i32, limit: i64) i64 {
    var sum: i64 = 0;
    var oy: i32 = -pr;
    while (oy <= pr) : (oy += 2) {
        const rowP: usize = @intCast((py + oy) * w + (px - pr));
        const rowC: usize = @intCast((py + dy + oy) * w + (px + dx - pr));
        var ox: i32 = -pr;
        while (ox <= pr) : (ox += 2) {
            const a: i32 = prev[rowP + @as(usize, @intCast(ox + pr))];
            const b: i32 = cur[rowC + @as(usize, @intCast(ox + pr))];
            const d = a - b;
            sum += if (d < 0) -d else d;
            if (sum >= limit) return sum;
        }
    }
    return sum;
}

/// ค่าเฉลี่ยความต่างสัมบูรณ์ต่อพิกเซลของบัฟเฟอร์เทาสองก้อน (เช็คภาพนิ่ง)
pub export fn zFrameDiff(a: [*]const u8, b: [*]const u8, n: usize) f64 {
    if (n == 0) return 0;
    var s: f64 = 0;
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const d: i32 = @as(i32, a[i]) - @as(i32, b[i]);
        s += @floatFromInt(if (d < 0) -d else d);
    }
    return s / @as(f64, @floatFromInt(n));
}

/// ย่อภาพเทาจากบัฟเฟอร์ภาพ (RGBA) โดยเฉลี่ยบล็อก 2x2 ที่มุมซ้ายบนของแต่ละเซลล์ Q×Q
/// (ตรงกับสูตรเดิมใน Capture.kt ทุกประการ)
pub export fn zGrayDown(
    src: [*]const u8,
    rowStride: usize,
    pixStride: usize,
    w: usize,
    h: usize,
    q: usize,
    out: [*]u8,
    sw: usize,
    sh: usize,
) void {
    _ = w;
    _ = h;
    for (0..sh) |y| {
        for (0..sw) |x| {
            var sum: u32 = 0;
            for (0..2) |dy| {
                for (0..2) |dx| {
                    const idx0 = (y * q + dy) * rowStride + (x * q + dx) * pixStride;
                    sum += ((@as(u32, src[idx0]) * 77 + @as(u32, src[idx0 + 1]) * 150 + @as(u32, src[idx0 + 2]) * 29) >> 8);
                }
            }
            out[y * sw + x] = @intCast(sum >> 2);
        }
    }
}

/// จำนวนก้อนสูงสุดที่อาจเกิดขึ้น (ขนาด parent/ids ที่ฝั่ง Kotlin ต้องจัดสรร)
pub export fn zCclScratch(w: usize, h: usize) usize {
    return ((w + 1) >> 1) * ((h + 1) >> 1) + 2;
}
