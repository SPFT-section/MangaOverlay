// ทดสอบคอร์ Zig เทียบกับ JS ต้นฉบับแบบไบต์ต่อไบต์ (รันบนเครื่องพัฒนาที่ไม่ใช่ Android)
// สร้าง: zig build-exe tools/ztest.zig -lc -O ReleaseFast -femit-bin=/tmp/ztest
const std = @import("std");
const z = @import("zcore.zig");
const c = @cImport({
    @cInclude("stdio.h");
    @cInclude("stdlib.h");
});

const W = 160;
const H = 120;

var rng: u32 = 123456789;

fn rnd() u32 {
    rng = (rng *% 1103515245 +% 12345) & 0x7fffffff;
    return rng;
}

fn toRgba(px: [*]const u32, dst: [*]u8, n: usize) void {
    var i: usize = 0;
    while (i < n) : (i += 1) {
        const c0 = px[i];
        dst[i * 4 + 0] = @intCast((c0 >> 16) & 255);
        dst[i * 4 + 1] = @intCast((c0 >> 8) & 255);
        dst[i * 4 + 2] = @intCast(c0 & 255);
        dst[i * 4 + 3] = 255;
    }
}

pub fn main() !void {
    const n = W * H;
    const rgba = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(rgba);
    const rp: [*]u32 = @ptrCast(@alignCast(rgba));

    var y: usize = 0;
    while (y < H) : (y += 1) {
        var x: usize = 0;
        while (x < W) : (x += 1) {
            const cell = ((x / 8) + (y / 8)) % 3;
            var v: u32 = if (cell == 0) 25 else if (cell == 1) 235 else 128;
            v = (v + (rnd() % 40)) & 255;
            const r = v;
            const g = (v + (rnd() % 20)) & 255;
            const b = (v + (rnd() % 20)) & 255;
            rp[y * W + x] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

    const out = c.fopen("/tmp/opencode/native.bin", "wb") orelse return error.Open;
    defer _ = c.fclose(out);

    const gray = c.malloc(n) orelse return error.Oom;
    defer c.free(gray);
    const dark = c.malloc(n) orelse return error.Oom;
    defer c.free(dark);
    const light = c.malloc(n) orelse return error.Oom;
    defer c.free(light);
    const cmask = c.malloc(n) orelse return error.Oom;
    defer c.free(cmask);
    const labels = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(labels);
    const dil = c.malloc(n) orelse return error.Oom;
    defer c.free(dil);

    const gu: [*]u8 = @ptrCast(gray);
    const du: [*]u8 = @ptrCast(dark);
    const lu: [*]u8 = @ptrCast(light);
    const cu: [*]u8 = @ptrCast(cmask);
    const li: [*]i32 = @ptrCast(@alignCast(labels));
    const dl: [*]u8 = @ptrCast(dil);

    z.zGray(rp, gu, n);
    _ = c.fwrite(gray, 1, n, out);

    const col = c.malloc(W * 2 * 8) orelse return error.Oom;
    defer c.free(col);
    z.zAdaptive(gu, W, H, 25, 0.2, 12, true, true, du, lu, @ptrCast(@alignCast(col)));
    _ = c.fwrite(dark, 1, n, out);
    _ = c.fwrite(light, 1, n, out);

    z.zColorMask(rp, cu, n, 230, 230, 230, 110 * 110);
    _ = c.fwrite(cmask, 1, n, out);

    const cap: usize = 200000;
    const stats = c.malloc(cap * 5 * 4) orelse return error.Oom;
    defer c.free(stats);
    const st: [*]i32 = @ptrCast(@alignCast(stats));
    const parent = c.malloc((((W + 1) >> 1) * ((H + 1) >> 1) + 2) * 4) orelse return error.Oom;
    defer c.free(parent);
    const pa: [*]i32 = @ptrCast(@alignCast(parent));
    const ids = c.malloc((((W + 1) >> 1) * ((H + 1) >> 1) + 2) * 4) orelse return error.Oom;
    defer c.free(ids);
    const id: [*]i32 = @ptrCast(@alignCast(ids));

    const cnt = z.zCcl(du, W, H, li, st, pa, id, cap);
    var cntBuf: [4]u8 = undefined;
    std.mem.writeInt(u32, &cntBuf, @intCast(cnt), .little);
    _ = c.fwrite(&cntBuf, 1, 4, out);
    _ = c.fwrite(labels, 4, n, out);
    _ = c.fwrite(stats, 4, cnt * 5, out);

    const run = c.malloc(W * 4) orelse return error.Oom;
    defer c.free(run);
    z.zDilate(du, W, H, 3, dl, @ptrCast(@alignCast(run)));
    _ = c.fwrite(dil, 1, n, out);

    // fillMasked: ใช้ dilate r=2 เป็นหน้ากาก
    const m2 = c.malloc(n) orelse return error.Oom;
    defer c.free(m2);
    z.zDilate(du, W, H, 2, @ptrCast(m2), @ptrCast(@alignCast(run)));
    const acc = c.malloc(n * 3 * 4) orelse return error.Oom;
    defer c.free(acc);
    const wt = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(wt);
    const copy = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(copy);
    @memcpy(@as([*]u8, @ptrCast(copy))[0 .. n * 4], @as([*]u8, @ptrCast(rgba))[0 .. n * 4]);
    z.zFillMasked(@ptrCast(@alignCast(copy)), W, H, @ptrCast(m2), @ptrCast(@alignCast(acc)), @ptrCast(@alignCast(wt)));
    const rgbaOut = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(rgbaOut);
    toRgba(@ptrCast(@alignCast(copy)), @ptrCast(rgbaOut), n);
    _ = c.fwrite(rgbaOut, 1, n * 4, out);

    // inpaint
    const outPx = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(outPx);
    const changed = c.malloc(n) orelse return error.Oom;
    defer c.free(changed);
    const src = c.malloc(n * 4) orelse return error.Oom;
    defer c.free(src);
    const g2 = c.malloc(n) orelse return error.Oom;
    defer c.free(g2);
    const occ = c.malloc(@max(W, H)) orelse return error.Oom;
    defer c.free(occ);
    z.zInpaint(rp, @ptrCast(@alignCast(outPx)), @ptrCast(changed), gu, W, H, true, true, 95, 14, @ptrCast(@alignCast(src)), @ptrCast(g2), @ptrCast(occ));
    toRgba(@ptrCast(@alignCast(outPx)), @ptrCast(rgbaOut), n);
    _ = c.fwrite(rgbaOut, 1, n * 4, out);

    std.debug.print("native.bin ok (comps={d})\n", .{cnt});
}
