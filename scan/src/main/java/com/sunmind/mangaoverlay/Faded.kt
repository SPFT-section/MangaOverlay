package com.sunmind.mangaoverlay

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * กู้ตัวอักษรที่จางลงใต้เงา/หมอก — พอร์ตจาก Context_Sequencer_v6 (extendFaded / recoverFadedBand / fadedMask)
 *
 * ใช้เกณฑ์ไวขึ้นเฉพาะแถบรอบบรรทัดที่เจอแล้ว แล้วต่อตัวอักษรขนาดเท่ากันออกซ้าย/ขวา
 * และซ่อมตัวที่หายกลางบรรทัด ไม่แตะตัวที่ชัดอยู่แล้ว
 * งานย่อยทั้งหมดทำบนภาพส่วนย่อยด้วยโค้ด Kotlin ล้วน (ไม่ผ่าน Native.buf เพื่อไม่ให้บัฟเฟอร์ขนาดเต็มจอถูกแทนที่)
 */
internal object Faded {
    private const val MIN_INK_CONTRAST = 8.0

    /** มัธยฐานจากฮิสโตแกรม 0-255 (นิยามเดียวกับ v6: ตำแหน่ง len>>1) */
    private fun medHist(hist: IntArray, len: Int): Int {
        if (len <= 0) return 0
        val idx = len shr 1
        var acc = 0
        for (v in 0 until 256) {
            acc += hist[v]
            if (acc > idx) return v
        }
        return 255
    }

    /** ค่าเฉลี่ยก้อนเทียบกับมัธยฐานพื้นรอบก้อน (วงแหวน 5px) มีเครื่องหมาย: ตัวสว่าง +1 ตัวเข้ม -1 ; ไม่มีพื้นให้เทียบ = ไม่ตัดทิ้ง */
    private fun ringContrast(
        gray: ByteArray, w: Int, mask: ByteArray, labels: IntArray, sw: Int, sh: Int,
        ox: Int, oy: Int, c: Comp, sign: Int
    ): Double {
        val ring = IntArray(256)
        var t = 0L
        var n = 0
        var rn = 0
        for (y in max(0, c.y0 - 5) until min(sh, c.y1 + 5)) {
            for (x in max(0, c.x0 - 5) until min(sw, c.x1 + 5)) {
                val gi = (y + oy) * w + x + ox
                if (labels[y * sw + x] == c.id) { t += gray[gi].toInt() and 255; n++ }
                else if (mask[gi] == 0.toByte()) { ring[gray[gi].toInt() and 255]++; rn++ }
            }
        }
        if (n == 0 || rn < 20) return Double.POSITIVE_INFINITY
        return sign * (t.toDouble() / n - medHist(ring, rn))
    }

    private fun overlapsGlyph(x0: Int, x1: Int, glyphs: List<Comp>): Boolean {
        val w = x1 - x0
        return glyphs.any { min(x1, it.x1) - max(x0, it.x0) > 0.4 * w }
    }

    /**
     * แก้ [mask] ตรงๆ (เติมพิกเซลตัวอักษรที่จาง)
     * คืนผลแยกก้อนของ mask เดิมถ้า mask ไม่เปลี่ยน (ใช้ซ้ำได้) ไม่งั้นคืน null
     */
    fun extend(
        gray: ByteArray, w: Int, h: Int, mask: ByteArray, eff: String, o: ScanOpts, maxH: Int, labels: IntArray
    ): Scan.CC? {
        // โหมด Kotlin ล้วนต้องใช้ label map ใหม่ที่เป็นศูนย์เสมอ ส่วน native ล้างให้เองทุกครั้ง
        val cc = Scan.connectedComponents(mask, w, h, eff, if (Native.ok) labels else IntArray(w * h))
        val cls = Scan.classify(cc.comps, o.minH, maxH)
        val dummy = Layer(mask, cc.labels, cc.comps.size, IntArray(0))
        val lines = Scan.buildLines(cls, eff, maxH, o.lineGap, dummy).filter { it.glyphs.size >= 4 }
        var added = 0
        val sign = if (eff == "light") 1 else -1

        for (L in lines) {
            val H = Scan.quantile(L.glyphs.map { it.h }, 0.5)
            if (H <= 0) continue
            val ext = (6.0 * H).roundToInt()
            val bx0 = max(0, L.x0 - ext)
            val bx1 = min(w, L.x1 + ext)
            val by0 = max(0, floor(L.y0 - 0.15 * H).toInt())
            val by1 = min(h, ceil(L.y1 + 0.15 * H).toInt())
            val sw = bx1 - bx0
            val sh = by1 - by0
            if (sw <= 0 || sh <= 0) continue
            val sub = ByteArray(sw * sh)
            for (y in 0 until sh) System.arraycopy(gray, (y + by0) * w + bx0, sub, y * sw, sw)

            val pair = Scan.adaptiveMasks(sub, sw, sh, (H * 1.5).roundToInt() or 1, 0.1, 5, eff, useNative = false)
            val m = (if (eff == "dark") pair.first else pair.second) ?: continue
            val sc = Scan.connectedComponents(m, sw, sh, eff, IntArray(sw * sh), useNative = false)
            // ต้องเรียงแนวเดียวกับบรรทัด
            val mt = Scan.quantile(L.glyphs.map { it.y0 }, 0.5) - by0
            val mb = Scan.quantile(L.glyphs.map { it.y1 }, 0.5) - by0
            val cands = sc.comps.filter { c ->
                abs(c.y0 - mt) <= 0.12 * H && abs(c.y1 - mb) <= 0.12 * H &&
                    c.h >= 0.7 * H && c.h <= 1.3 * H && c.w <= 1.3 * H && c.w >= 0.1 * H &&
                    c.area.toDouble() / (c.w * c.h) > 0.15
            }

            fun take(c: Comp) {
                for (y in c.y0 until c.y1) for (x in c.x0 until c.x1)
                    if (sc.labels[y * sw + x] == c.id) { mask[(y + by0) * w + x + bx0] = 1; added++ }
            }

            val good = cands.filter {
                ringContrast(gray, w, mask, sc.labels, sw, sh, bx0, by0, it, sign) >= MIN_INK_CONTRAST &&
                    !overlapsGlyph(it.x0 + bx0, it.x1 + bx0, L.glyphs)
            }
            var left = L.x0 - bx0
            var right = L.x1 - bx0
            for (c in good.sortedByDescending { it.x1 })
                if (c.x1 <= left + 0.5 * c.w && left - c.x1 <= 0.5 * H) { take(c); left = min(left, c.x0) }
            for (c in good.sortedBy { it.x0 })
                if (c.x0 >= right - 0.5 * c.w && c.x0 - right <= 0.5 * H) { take(c); right = max(right, c.x1) }

            added += recoverBand(gray, w, h, mask, eff, L, H, bx0, bx1, left + bx0, right + bx0)
        }
        return if (added > 0) null else cc
    }

    /**
     * กู้ตัวอักษรจางมากใต้เงา/หมอก: ประมาณพื้นหลังของแถบบรรทัดจากแถวเหนือและใต้บรรทัด (ข้ามพิกเซลที่เป็นตัวอักษรแล้ว)
     * เกณฑ์ปรับตามสัญญาณรบกวนของพื้นในแถบ รับเฉพาะก้อนที่หน้าตาเหมือนตัวอักษร (สูงเท่าบรรทัด เรียงแนวเดียวกัน)
     */
    private fun recoverBand(
        gray: ByteArray, w: Int, h: Int, mask: ByteArray, eff: String, L: Line, H: Int,
        from: Int, to: Int, x0: Int, x1: Int
    ): Int {
        val top = Scan.quantile(L.glyphs.map { it.y0 }, 0.5)
        val bot = Scan.quantile(L.glyphs.map { it.y1 }, 0.5)
        val Hc = bot - top
        if (Hc < 6) return 0
        // ใช้กับบรรทัดที่เป็นข้อความจริงเท่านั้น (ตัวอักษรหลายตัว เรียงแนวบน/ล่างเดียวกัน)
        if (L.glyphs.size < 5 || L.marks.size > L.glyphs.size) return 0
        val tol = 0.12 * Hc
        if (L.glyphs.count { abs(it.y0 - top) <= tol || abs(it.y1 - bot) <= tol } < 0.8 * L.glyphs.size) return 0

        val sign = if (eff == "light") 1 else -1
        val margin = max(2, (0.25 * H).roundToInt())
        val gapA = max(2, (0.08 * Hc).roundToInt())
        val span = max(4, (0.15 * Hc).roundToInt())
        val xa = max(0, from)
        val xb = min(w, to)
        val sw = xb - xa
        val ya = max(0, top - margin)
        val yb = min(h, bot + margin)
        val sh = yb - ya
        if (sw < 8 || sh < 4) return 0

        // พื้นหลังต่อคอลัมน์: มัธยฐานของแถวเหนือ/ใต้บรรทัดที่ไม่ใช่ตัวอักษร
        val up = FloatArray(sw) { Float.NaN }
        val dn = FloatArray(sw) { Float.NaN }
        val tmp = IntArray(span + 2)
        val devs = IntArray(256)
        var devN = 0

        fun sample(x: Int, y0: Int, y1: Int): Float {
            var n = 0
            for (y in max(0, y0) until min(h, y1)) {
                val i = y * w + x
                if (mask[i] == 0.toByte() && n < tmp.size) tmp[n++] = gray[i].toInt() and 255
            }
            if (n < 2) return Float.NaN
            java.util.Arrays.sort(tmp, 0, n)
            val m = tmp[n shr 1]
            for (k in 0 until n) { devs[abs(tmp[k] - m)]++; devN++ }
            return m.toFloat()
        }

        for (x in 0 until sw) {
            up[x] = sample(xa + x, top - gapA - span, top - gapA)
            dn[x] = sample(xa + x, bot + gapA, bot + gapA + span)
        }
        // ช่องที่ไม่มีค่า ใช้ค่าจากคอลัมน์ใกล้เคียง
        var lastGood = -1
        for (x in 0 until sw) {
            if (!up[x].isNaN() || !dn[x].isNaN()) lastGood = x
            else if (lastGood >= 0) { up[x] = up[lastGood]; dn[x] = dn[lastGood] }
        }
        lastGood = -1
        for (x in sw - 1 downTo 0) {
            if (!up[x].isNaN() || !dn[x].isNaN()) lastGood = x
            else if (lastGood >= 0) { up[x] = up[lastGood]; dn[x] = dn[lastGood] }
        }

        if (devN < 50) return 0
        val T = max(10.0, 3 * 1.4826 * medHist(devs, devN))
        val wm = fadedMask(gray, w, up, dn, sw, sh, xa, ya, top, bot, sign, T)
        val sc = Scan.connectedComponents(wm, sw, sh, eff, IntArray(sw * sh), useNative = false)
        val mt = top - ya
        val mb = bot - ya
        val cands = sc.comps.filter { c ->
            abs(c.y0 - mt) <= 0.2 * Hc && abs(c.y1 - mb) <= 0.2 * Hc &&
                c.h >= 0.7 * Hc && c.h <= 1.35 * Hc && c.w <= 1.3 * Hc && c.w >= 0.1 * Hc &&
                c.area.toDouble() / (c.w * c.h) > 0.15 && c.area.toDouble() / c.h >= 0.1 * Hc
        }
        if (cands.isEmpty()) return 0

        // ก้อนที่ซ้อนกับตัวอักษรที่เจอแล้วเกินครึ่ง = ชัดอยู่แล้ว ไม่ต้องกู้ (แต่ยังใช้เป็นตัวต่อโซ่ได้)
        val fresh = HashSet<Comp>()
        val bad = HashSet<Comp>()
        for (c in cands) {
            var ov = 0
            for (y in c.y0 until c.y1) for (x in c.x0 until c.x1)
                if (sc.labels[y * sw + x] == c.id && mask[(y + ya) * w + x + xa] != 0.toByte()) ov++
            if (ov <= 0.5 * c.area) fresh.add(c)
            // ก้อนที่ไม่เด่นกว่าพื้นรอบตัวเอง หรือซ้อนบนตัวอักษรเดิม ไม่ใช่ตัวอักษรที่หายไป ไม่ใช้ต่อโซ่ด้วย
            if (ringContrast(gray, w, mask, sc.labels, sw, sh, xa, ya, c, sign) < MIN_INK_CONTRAST ||
                overlapsGlyph(c.x0 + xa, c.x1 + xa, L.glyphs)) bad.add(c)
        }
        val live = cands.filter { it !in bad }
        var added = 0

        fun take(c: Comp) {
            if (c !in fresh) return
            for (y in c.y0 until c.y1) for (x in c.x0 until c.x1) {
                val gi = (y + ya) * w + x + xa
                if (sc.labels[y * sw + x] == c.id && mask[gi] == 0.toByte()) { mask[gi] = 1; added++ }
            }
        }

        var left = x0 - xa
        var right = x1 - xa
        // ซ่อมตัวที่หายกลางบรรทัด
        val inside = live.filter { it.x0 >= left && it.x1 <= right }
        for (c in inside) take(c)
        val rest = live.filter { it !in inside }
        for (c in rest.sortedByDescending { it.x1 })
            if (c.x1 <= left + 0.5 * c.w && left - c.x1 <= 0.5 * Hc) { take(c); left = min(left, c.x0) }
        for (c in rest.sortedBy { it.x0 })
            if (c.x0 >= right - 0.5 * c.w && c.x0 - right <= 0.5 * Hc) { take(c); right = max(right, c.x1) }
        return added
    }

    /** ส่วนต่างระหว่างภาพกับพื้นที่ประมาณ (เส้นตรงจากพื้นเหนือบรรทัดไปพื้นใต้บรรทัด) ที่เกินเกณฑ์ T */
    private fun fadedMask(
        gray: ByteArray, w: Int, up: FloatArray, dn: FloatArray, sw: Int, sh: Int,
        xa: Int, ya: Int, top: Int, bot: Int, sign: Int, T: Double
    ): ByteArray {
        val wm = ByteArray(sw * sh)
        val yOff = ya - top
        val span = max(1, bot - top)
        for (y in 0 until sh) {
            val t = ((y + yOff).toDouble() / span).coerceIn(0.0, 1.0)
            val row = (y + ya) * w + xa
            for (x in 0 until sw) {
                var u = up[x]
                var d = dn[x]
                if (u.isNaN() && d.isNaN()) continue
                if (u.isNaN()) u = d else if (d.isNaN()) d = u
                val diff = sign * ((gray[row + x].toInt() and 255) - (u * (1 - t) + d * t))
                if (diff >= T) wm[y * sw + x] = 1
            }
        }
        return wm
    }
}
