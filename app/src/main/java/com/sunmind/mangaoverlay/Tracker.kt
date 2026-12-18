package com.sunmind.mangaoverlay

import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** ผลการตามหนึ่งเฟรม: เลื่อน (tx,ty) พิกเซลจริงบนหน้าจอ, สเกล s, ok=ตามได้, still=หน้าจอนิ่ง */
class Step(val s: Float, val tx: Float, val ty: Float, val ok: Boolean, val still: Boolean = false)

/**
 * ตามการเลื่อนหน้าจอแบบเขียนเองทั้งหมด (เลิกใช้ OpenCV):
 * จุดกริดความละเอียดคงที่ -> จับคู่แพตช์ SAD หยาบ->ละเอียดในคอร์ Zig -> มัธยฐาน+inlier แบบเดิม
 * ไม่พอก็ลองรอบแพตช์ใหญ่ (หน้าจอพื้นเรียบ/ขาว) ก่อนยอมหลงแบบเดิม
 * การซูม (similarity) ไม่รองรับในรอบนี้: หลง -> full() สแกนใหม่ตามทางเดิม
 */
class Tracker(private val sw: Int, private val sh: Int) {
    private var prev: ByteArray? = null
    private var gap = 0
    private val cxA = IntArray(MAXP)
    private val cyA = IntArray(MAXP)
    private val dxA = IntArray(MAXP)
    private val dyA = IntArray(MAXP)

    companion object {
        private const val MAXP = 256
    }

    @Synchronized fun reset() { prev = null; gap = 0 }

    /** คัดจุดกริดในเฟรมก่อนหน้า: ข้ามกรอบโอเวอร์เลย์และแพตช์ที่เรียบเกิน (stddev ต่ำ) */
    private fun buildPoints(p: ByteArray, mask: List<Rect>, cols: Int, rows: Int, margin: Int, patchR: Int, minStd: Double): Int {
        var n = 0
        val iw = sw - margin * 2
        val ih = sh - margin * 2
        if (iw <= 0 || ih <= 0) return 0
        for (gy in 0 until rows) {
            val y = margin + (if (rows == 1) ih / 2 else gy * ih / (rows - 1))
            for (gx in 0 until cols) {
                val x = margin + (if (cols == 1) iw / 2 else gx * iw / (cols - 1))
                if (n >= MAXP) return n
                // จุดในกรอบโอเวอร์เลย์ (แปลงพิกัดจอเต็ม -> พิกัดย่อ Q) ข้าม
                var inside = false
                for (r in mask) {
                    if (x * Q >= r.left - 12 && x * Q <= r.right + 12 && y * Q >= r.top - 12 && y * Q <= r.bottom + 12) { inside = true; break }
                }
                if (inside) continue
                // stddev ของแพตช์ (ก้าว 2)
                var sum = 0.0
                var nn = 0
                var oy = -patchR
                while (oy <= patchR) {
                    val row = (y + oy) * sw + x - patchR
                    var ox = 0
                    while (ox <= patchR * 2) {
                        sum += (p[row + ox].toInt() and 255)
                        nn++
                        ox += 2
                    }
                    oy += 2
                }
                if (nn == 0) continue
                val mean = sum / nn
                var varSum = 0.0
                oy = -patchR
                while (oy <= patchR) {
                    val row = (y + oy) * sw + x - patchR
                    var ox = 0
                    while (ox <= patchR * 2) {
                        val d = (p[row + ox].toInt() and 255) - mean
                        varSum += d * d
                        ox += 2
                    }
                    oy += 2
                }
                if (sqrt(varSum / nn) < minStd) continue
                cxA[n] = x; cyA[n] = y; n++
            }
        }
        return n
    }

    private fun stillCheck(p: ByteArray, cur: ByteArray, mask: List<Rect>): Boolean {
        var sum = 0.0
        var cnt = 0
        var y = 0
        while (y < sh) {
            var x = 0
            while (x < sw) {
                var inside = false
                for (r in mask) {
                    if (x * Q >= r.left - 8 && x * Q <= r.right + 8 && y * Q >= r.top - 8 && y * Q <= r.bottom + 8) { inside = true; break }
                }
                if (!inside) {
                    val i = y * sw + x
                    sum += abs((p[i].toInt() and 255) - (cur[i].toInt() and 255))
                    cnt++
                }
                x += 3
            }
            y += 3
        }
        return cnt > 0 && sum / cnt < 0.6
    }

    private fun medianOf(a: IntArray, n: Int): Double {
        val v = DoubleArray(n) { a[it].toDouble() }
        v.sort()
        return v[n / 2]
    }

    /** จับคู่ด้วยคอร์ native (หรือ Kotlin สำรองเมื่อไม่มี .so) แล้วตัดสินด้วยมัธยฐาน/inlier แบบเดิม */
    private fun trackWith(p: ByteArray, cur: ByteArray, nPts: Int, patchR: Int, search: Int): Step? {
        if (nPts < 5) return null
        if (Native.ok) {
            Native.trackStep(p, cur, sw, sh, cxA, cyA, nPts, patchR, search, dxA, dyA)
        } else {
            trackKotlin(p, cur, nPts, patchR, search)
        }
        val mx = medianOf(dxA, nPts)
        val my = medianOf(dyA, nPts)
        var cnt = 0
        var sx = 0.0
        var sy = 0.0
        for (i in 0 until nPts) {
            val ddx = dxA[i] - mx
            val ddy = dyA[i] - my
            if (hypot(ddx, ddy) < 1.2) { cnt++; sx += dxA[i]; sy += dyA[i] }
        }
        if (cnt < 5 || cnt < 0.55 * nPts) return null
        return Step(1f, (sx / cnt * Q).toFloat(), (sy / cnt * Q).toFloat(), true)
    }

    /** สำรอง Kotlin ล้วนของ zTrackStep (หยาบก้าว 4 แล้วละเอียด ±4, สุ่มแพตช์ก้าว 2) */
    private fun trackKotlin(p: ByteArray, cur: ByteArray, nPts: Int, pr: Int, search: Int) {
        fun sad(px: Int, py: Int, dx: Int, dy: Int, limit: Int): Int {
            var s = 0
            var oy = -pr
            while (oy <= pr) {
                val rp = (py + oy) * sw + px - pr
                val rc = (py + dy + oy) * sw + px + dx - pr
                var ox = 0
                while (ox <= pr * 2) {
                    s += abs((p[rp + ox].toInt() and 255) - (cur[rc + ox].toInt() and 255))
                    if (s >= limit) return s
                    ox += 2
                }
                oy += 2
            }
            return s
        }
        for (i in 0 until nPts) {
            val px = cxA[i]; val py = cyA[i]
            var best = Int.MAX_VALUE; var bx = 0; var by = 0
            var dy = -search
            while (dy <= search) {
                var dx = -search
                while (dx <= search) {
                    // ต้องเช็กขอบก่อนคำนวณ SAD: รอบค้นหากว้างกว่า margin ของจุดกริดได้
                    val nx = px + dx; val ny = py + dy
                    if (nx - pr >= 0 && ny - pr >= 0 && nx + pr < sw && ny + pr < sh) {
                        val s = sad(px, py, dx, dy, best)
                        if (s < best) { best = s; bx = dx; by = dy }
                    }
                    dx += 4
                }
                dy += 4
            }
            var dy2 = by - 4
            while (dy2 <= by + 4) {
                var dx2 = bx - 4
                while (dx2 <= bx + 4) {
                    val nx = px + dx2; val ny = py + dy2
                    if (nx - pr >= 0 && ny - pr >= 0 && nx + pr < sw && ny + pr < sh) {
                        val s = sad(px, py, dx2, dy2, best)
                        if (s < best) { best = s; bx = dx2; by = dy2 }
                    }
                    dx2++
                }
                dy2++
            }
            dxA[i] = bx; dyA[i] = by
        }
    }

    @Synchronized
    fun step(g: ByteArray, mask: List<Rect>): Step? {
        if (g.size < sw * sh) return null
        val cur = g
        val p = prev
        if (p == null) { prev = cur; return null }
        var res: Step? = null
        try {
            if (stillCheck(p, cur, mask)) {
                res = Step(1f, 0f, 0f, true, true)
            } else {
                val n1 = buildPoints(p, mask, 12, 16, 34, 8, 7.0)
                res = trackWith(p, cur, n1, 8, 24)
                if (res == null) {
                    // หน้าพื้นเรียบ/ขาว: ลองแพตช์ใหญ่ค้นกว้างอีกครั้ง (margin ต้อง >= patchR 18 + search 32)
                    val n2 = buildPoints(p, mask, 6, 4, 56, 18, 3.0)
                    res = trackWith(p, cur, n2, 18, 32)
                }
            }
        } catch (e: Exception) {
            res = null
        }
        if (res != null && res.ok) { prev = cur; gap = 0 }
        else {
            // ตามไม่ได้: เก็บเฟรมอ้างอิงเดิมไว้เทียบข้ามช่วง (สูงสุด 12 เฟรม) แบบเดิม
            if (++gap > 12) { prev = cur; gap = 0 }
        }
        return res ?: Step(1f, 0f, 0f, false)
    }
}

/** ท่า (pose) สะสมของหน้า: screen = s*local + t ; epoch เพิ่มทุกครั้งที่ตั้งต้นใหม่ (ใช้ทิ้งผลเก่าที่ตกค้างในคิว) */
class Pose(val s: Float, val tx: Float, val ty: Float, val acc: Float, val epoch: Int)

/** ข้อมูลที่ส่งให้ UI ต่อหนึ่งเฟรม: ท่าที่แน่นอน + ความเร็ว (พิกเซล/มิลลิวินาที) สำหรับชดเชยความหน่วง */
class Disp(val pose: Pose, val vx: Float, val vy: Float, val ok: Boolean, val still: Boolean, val lost: Boolean, val moved: Boolean, val ts: Long = 0L)

/**
 * เก็บท่าสะสมบน thread ของ Capture (ทุกเฟรมนับครบ ไม่ขึ้นกับว่า UI ว่างหรือไม่) แล้วให้ snapshot อ่านท่า "ของเฟรมนั้นพอดี"
 * ทำให้กรอบที่เพิ่มจาก OCR วางตรงตำแหน่งแม้ผู้ใช้เลื่อนหน้าระหว่างรอ OCR/แปล
 */
class PoseKeeper {
    private var s = 1f; private var tx = 0f; private var ty = 0f; private var acc = 0f
    private var vx = 0f; private var vy = 0f
    private var epoch = 0
    private var tGood = 0L
    private var tLast = 0L
    private var failSince = 0L
    private var lost = false

    @Synchronized fun reset(): Pose {
        s = 1f; tx = 0f; ty = 0f; acc = 0f; vx = 0f; vy = 0f; lost = false; failSince = 0L; tGood = 0L
        epoch++
        return Pose(s, tx, ty, acc, epoch)
    }

    @Synchronized fun now() = Pose(s, tx, ty, acc, epoch)

    @Synchronized fun subAcc(v: Float) { acc -= v }

    @Synchronized fun update(st: Step, ts: Long): Disp {
        var moved = false
        if (st.ok) {
            val dt = if (tGood == 0L) 16f else ((ts - tGood) / 1_000_000f).coerceIn(4f, 120f)
            if (!st.still) {
                tx = st.s * tx + st.tx; ty = st.s * ty + st.ty; s *= st.s; acc += st.ty
                moved = abs(st.tx) > 1.5f || abs(st.ty) > 1.5f
                vx = 0.5f * vx + 0.5f * (st.tx / dt); vy = 0.5f * vy + 0.5f * (st.ty / dt)
            } else { vx *= 0.3f; vy *= 0.3f }
            tGood = ts; failSince = 0L; lost = false
        } else {
            if (failSince == 0L) failSince = ts
            moved = true
            vx *= 0.8f; vy *= 0.8f
            if ((ts - failSince) / 1_000_000L > 350) lost = true
        }
        tLast = ts
        return Disp(Pose(s, tx, ty, acc, epoch), vx, vy, st.ok, st.still, lost, moved, ts)
    }
}
