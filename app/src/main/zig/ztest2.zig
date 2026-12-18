// ztest2.zig — property tests สำหรับฟังก์ชันใหม่ของ zcore (รันบนเครื่อง host)
// สร้าง: zig build-exe tools/../app/src/main/zig/ztest2.zig -O ReleaseFast -femit-bin=/tmp/ztest2
// ผ่านทุกข้อพิมพ์ ALL OK และ exit 0; ข้อไหนพังพิมพ์ FAIL <ชื่อ> และ exit 1
const std = @import("std");
const z = @import("zcore.zig");

var rng: u32 = 987654321;
fn rnd() u32 {
    rng = (rng *% 1103515245 +% 12345) & 0x7fffffff;
    return rng;
}

fn fail(name: []const u8) noreturn {
    std.debug.print("FAIL {s}\n", .{name});
    std.process.exit(1);
}

fn alloc(n: usize) [*]u8 {
    const buf = std.heap.page_allocator.alloc(u8, n) catch fail("oom");
    return buf.ptr;
}

fn dealloc(p: [*]u8, n: usize) void {
    std.heap.page_allocator.free(p[0..n]);
}

fn testErodeVsBrute() void {
    const w: usize = 61;
    const h: usize = 47;
    const n = w * h;
    const m = alloc(n);
    const out = alloc(n);
    const run = alloc(w * 4);
    for (0..n) |i| m[i] = if (rnd() % 5 == 0) 1 else 0;
    z.zErode(m, w, h, 2, out, @ptrCast(@alignCast(run)));
    for (0..h) |y| {
        for (0..w) |x| {
            var exp: u8 = 1;
            var dy: i32 = -2;
            while (dy <= 2) : (dy += 1) {
                var dx: i32 = -2;
                while (dx <= 2) : (dx += 1) {
                    const xx: i32 = @intCast(x);
                    const yy: i32 = @intCast(y);
                    const nx = xx + dx;
                    const ny = yy + dy;
                    if (nx < 0 or ny < 0 or nx >= @as(i32, @intCast(w)) or ny >= @as(i32, @intCast(h)) or m[@intCast(ny * @as(i32, @intCast(w)) + nx)] == 0) exp = 0;
                }
            }
            if (out[y * w + x] != exp) fail("erode-vs-brute");
        }
    }
    dealloc(m, n);
    dealloc(out, n);
    dealloc(run, w * 4);
}

fn testClosingBridgesGap() void {
    const w: usize = 60;
    const h: usize = 30;
    const n = w * h;
    const m = alloc(n);
    const d = alloc(n);
    const e = alloc(n);
    const run = alloc(w * 4);
    @memset(m[0..n], 0);
    // สองก้อน ห่างกัน 3 พิกเซลตามแนวนอน
    for (10..20) |y| {
        for (10..26) |x| m[y * w + x] = 1;
        for (29..45) |x| m[y * w + x] = 1;
    }
    z.zDilate(m, w, h, 2, d, @ptrCast(@alignCast(run)));
    z.zErode(d, w, h, 2, e, @ptrCast(@alignCast(run)));
    for (10..20) |y| {
        for (26..29) |x| {
            if (e[y * w + x] == 0) fail("closing-bridges-3px-gap");
        }
    }
    dealloc(m, n);
    dealloc(d, n);
    dealloc(e, n);
    dealloc(run, w * 4);
}

fn testColorAdaptive() void {
    const w: usize = 200;
    const h: usize = 120;
    const n = w * h;
    const pxb = alloc(n * 4);
    const px: [*]u32 = @ptrCast(@alignCast(pxb));
    const dark = alloc(n);
    const light = alloc(n);
    const col = alloc(3 * w * 4);
    // ซ้าย: พื้นเหลืองทอง ตัวขาว / ขวา: พื้นเทา ตัว teal (ไล่เฉด)
    for (0..h) |y| {
        for (0..w) |x| {
            var r: u32 = undefined;
            var g: u32 = undefined;
            var b: u32 = undefined;
            if (x < 100) {
                r = 240; g = 190; b = 40;
            } else {
                r = 150; g = 150; b = 150;
            }
            px[y * w + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }
    // แถบตัวอักษรจำลอง: กว้าง 8 สูง 20 ทุก 16 พิกเซล
    var bars = [_][4]usize{ .{ 0, 0, 0, 0 }, .{ 0, 0, 0, 0 }, .{ 0, 0, 0, 0 }, .{ 0, 0, 0, 0 }, .{ 0, 0, 0, 0 }, .{ 0, 0, 0, 0 } };
    _ = &bars;
    var nb: usize = 0;
    var bx: usize = 6;
    while (bx + 8 < w) : (bx += 16) {
        const inkR: u32 = if (bx < 100) 255 else 0;
        const inkG: u32 = if (bx < 100) 255 else 160;
        const inkB: u32 = if (bx < 100) 255 else 170;
        for (20..40) |y| {
            for (bx..bx + 8) |x| px[y * w + x] = 0xFF000000 | (inkR << 16) | (inkG << 8) | inkB;
        }
        nb += 1;
    }
    z.zColorAdaptive(px, w, h, 25, 48, 14, dark, light, @ptrCast(@alignCast(col)), null);
    var hit: usize = 0;
    var tot: usize = 0;
    var fp: usize = 0;
    var bgTot: usize = 0;
    for (22..38) |y| {
        var x: usize = 6;
        while (x + 8 < w) : (x += 16) {
            for (x + 2..x + 6) |xx| {
                tot += 1;
                if (dark[y * w + xx] != 0 or light[y * w + xx] != 0) hit += 1;
            }
        }
    }
    for (60..100) |y| {
        for (0..w) |x| {
            bgTot += 1;
            if (dark[y * w + x] != 0 or light[y * w + x] != 0) fp += 1;
        }
    }
    if (tot == 0 or hit * 100 < tot * 90) fail("color-adaptive-recall");
    if (bgTot > 0 and fp * 100 > bgTot * 5) fail("color-adaptive-falsepos");
    dealloc(pxb, n * 4);
    dealloc(dark, n);
    dealloc(light, n);
    dealloc(col, 3 * w * 4);
}

fn mseInMask(px: [*]const u32, truth: [*]const u32, m: [*]const u8, n: usize) f64 {
    var s: f64 = 0;
    var cnt: f64 = 0;
    for (0..n) |i| {
        if (m[i] == 0) continue;
        const a = px[i];
        const b = truth[i];
        const dr: f64 = @floatFromInt(@as(i32, @intCast((a >> 16) & 255)) - @as(i32, @intCast((b >> 16) & 255)));
        const dg: f64 = @floatFromInt(@as(i32, @intCast((a >> 8) & 255)) - @as(i32, @intCast((b >> 8) & 255)));
        const db: f64 = @floatFromInt(@as(i32, @intCast(a & 255)) - @as(i32, @intCast(b & 255)));
        s += dr * dr + dg * dg + db * db;
        cnt += 1;
    }
    return s / @max(cnt, 1);
}

fn testFillHarmonic() void {
    const w: usize = 80;
    const h: usize = 60;
    const n = w * h;
    const baseb = alloc(n * 4);
    const truthb = alloc(n * 4);
    const oldb = alloc(n * 4);
    const newb = alloc(n * 4);
    const mask = alloc(n);
    const base: [*]u32 = @ptrCast(@alignCast(baseb));
    const truth: [*]u32 = @ptrCast(@alignCast(truthb));
    const oldp: [*]u32 = @ptrCast(@alignCast(oldb));
    const newp: [*]u32 = @ptrCast(@alignCast(newb));
    // ไล่เฉดเรียบ + นอยส์ขอบเขต ±18 (ค่าจริงในมาสก์คือขยะดำ)
    for (0..h) |y| {
        for (0..w) |x| {
            const gr: i32 = @intCast(40 + x * 180 / @max(w - 1, 1) + y * 40 / @max(h - 1, 1));
            const noise: i32 = @as(i32, @intCast(rnd() % 37)) - 18;
            const cv: i32 = @min(255, @max(0, gr + noise));
            const c0: u32 = @intCast(cv & 255);
            const pix = 0xFF000000 | (c0 << 16) | ((c0 * 3 / 4) << 8) | (255 - c0);
            base[y * w + x] = pix;
            const t: u32 = @intCast(gr & 255);
            truth[y * w + x] = 0xFF000000 | (t << 16) | ((t * 3 / 4) << 8) | (255 - t);
            mask[y * w + x] = if (x >= 25 and x < 55 and y >= 20 and y < 40) 1 else 0;
            if (mask[y * w + x] != 0) base[y * w + x] = 0xFF000000;
        }
    }
    @memcpy(oldb[0 .. n * 4], baseb[0 .. n * 4]);
    @memcpy(newb[0 .. n * 4], baseb[0 .. n * 4]);
    const acc = alloc(n * 3 * 4);
    const wt = alloc(n * 4);
    z.zFillMasked(oldp, w, h, mask, @ptrCast(@alignCast(acc)), @ptrCast(@alignCast(wt)));
    const acc1 = alloc(n * 3 * 4);
    const acc2 = alloc(n * 3 * 4);
    const dil = alloc(n);
    const run = alloc(w * 4);
    z.zFillHarmonic(newp, w, h, mask, @ptrCast(@alignCast(acc1)), @ptrCast(@alignCast(acc2)), 40, dil, @ptrCast(@alignCast(run)));
    const mOld = mseInMask(oldp, truth, mask, n);
    const mNew = mseInMask(newp, truth, mask, n);
    std.debug.print("fill mse old={d:.1} harmonic={d:.1}\n", .{ mOld, mNew });
    if (!(mNew < mOld * 0.85)) fail("harmonic-beats-old-fill");
    dealloc(baseb, n * 4); dealloc(truthb, n * 4); dealloc(oldb, n * 4); dealloc(newb, n * 4); dealloc(mask, n);
    dealloc(acc, n * 3 * 4); dealloc(wt, n * 4); dealloc(acc1, n * 3 * 4); dealloc(acc2, n * 3 * 4); dealloc(dil, n); dealloc(run, w * 4);
}

fn testTrackStep() void {
    const w: usize = 240;
    const h: usize = 180;
    const n = w * h;
    const prev = alloc(n);
    const cur = alloc(n);
    // ภาพมีโครงสร้างแบบภาพจริง: บล็อกสุ่มเซลล์ 6x6 + ไล่เฉด (จับคู่หยาบ->ละเอียดทำงานได้)
    for (0..h) |y| {
        for (0..w) |x| {
            const cx6: i32 = @intCast(x / 6);
            const cy6: i32 = @intCast(y / 6);
            const hv: i32 = @intCast((@as(u32, @intCast(cx6 * 73 + cy6 * 149 + cx6 * cy6 * 31)) * 2654435761 >> 24) % 200);
            prev[y * w + x] = @intCast(@min(255, 20 + hv + @as(i32, @intCast(x / 8)) + @divTrunc(@as(i32, @intCast(y / 10)), 2)));
        }
    }
    // เนื้อหาย้าย (+7,-5): cur[y][x] = prev[y+5][x-7]
    for (0..h) |y| {
        for (0..w) |x| {
            const sx: i32 = @intCast(x);
            const sy: i32 = @intCast(y);
            const px0 = sx - 7;
            const py0 = sy + 5;
            cur[y * w + x] = if (px0 >= 0 and px0 < @as(i32, @intCast(w)) and py0 >= 0 and py0 < @as(i32, @intCast(h)))
                prev[@intCast(py0 * @as(i32, @intCast(w)) + px0)]
            else
                0;
        }
    }
    const cxb = alloc(16 * 4);
    const cyb = alloc(16 * 4);
    const dxb = alloc(16 * 4);
    const dyb = alloc(16 * 4);
    const cx: [*]i32 = @ptrCast(@alignCast(cxb));
    const cy: [*]i32 = @ptrCast(@alignCast(cyb));
    const dx: [*]i32 = @ptrCast(@alignCast(dxb));
    const dy: [*]i32 = @ptrCast(@alignCast(dyb));
    var np: usize = 0;
    for (0..4) |gy| {
        for (0..4) |gx| {
            cx[np] = @intCast(40 + gx * 50);
            cy[np] = @intCast(35 + gy * 40);
            np += 1;
        }
    }
    _ = z.zTrackStep(prev, cur, w, h, cx, cy, np, 8, 16, dx, dy);
    var good: usize = 0;
    for (0..np) |i| {
        if (dx[i] == 7 and dy[i] >= -6 and dy[i] <= -4) good += 1;
    }
    if (good * 100 < np * 90) fail("trackstep-recovers-translation");
    dealloc(prev, n); dealloc(cur, n); dealloc(cxb, 16 * 4); dealloc(cyb, 16 * 4); dealloc(dxb, 16 * 4); dealloc(dyb, 16 * 4);
}

fn testGrayDown() void {
    const w: usize = 30;
    const h: usize = 21;
    const q: usize = 3;
    const sw = w / q;
    const sh = h / q;
    const rs = w * 4;
    const src = alloc(rs * h);
    const out = alloc(sw * sh);
    for (0..rs * h) |i| src[i] = @intCast((i * 37 + 11) % 256);
    z.zGrayDown(src, rs, 4, w, h, q, out, sw, sh);
    for (0..sh) |y| {
        for (0..sw) |x| {
            var sum: u32 = 0;
            for (0..2) |dy| {
                for (0..2) |dx| {
                    const idx0 = (y * q + dy) * rs + (x * q + dx) * 4;
                    sum += ((@as(u32, src[idx0]) * 77 + @as(u32, src[idx0 + 1]) * 150 + @as(u32, src[idx0 + 2]) * 29) >> 8);
                }
            }
            if (out[y * sw + x] != @as(u8, @intCast(sum >> 2))) fail("graydown-matches-kotlin");
        }
    }
    dealloc(src, rs * h);
    dealloc(out, sw * sh);
}

pub fn main() void {
    testErodeVsBrute();
    testClosingBridgesGap();
    testColorAdaptive();
    testFillHarmonic();
    testTrackStep();
    testGrayDown();
    std.debug.print("ALL OK\n", .{});
}
