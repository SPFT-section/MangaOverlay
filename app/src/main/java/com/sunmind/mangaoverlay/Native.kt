package com.sunmind.mangaoverlay

/**
 * คอร์ประมวลผลพิกเซลที่เขียนด้วย Zig (libzcore.so) — เร็วเท่าโค้ด native เพราะไม่มี interpreter
 * ถ้าโหลดไม่ได้ (APK ไม่มี .so ของสถาปัตยกรรมนั้น) Scan.kt จะถอยไปใช้โค้ด Kotlin ล้วนให้อัตโนมัติ
 *
 * หลักการ: ทุกฟังก์ชันรับบัฟเฟอร์ที่จัดสรรฝั่ง Kotlin จึงไม่มี malloc/free ในคอร์เลย
 * (คอมไพล์แบบ -nostdlib ไม่พึ่ง libc/libc++ และไม่พึ่ง NDK)
 */
object Native {
    @JvmField
    val ok: Boolean = try {
        System.loadLibrary("zcore")
        true
    } catch (t: Throwable) {
        false
    }

    external fun gray(argb: IntArray, gray: ByteArray)

    external fun adaptive(
        gray: ByteArray, w: Int, h: Int, win: Int, k: Double, minContrast: Int,
        wantD: Boolean, wantL: Boolean, dark: ByteArray?, light: ByteArray?, col: DoubleArray
    )

    external fun colorMask(argb: IntArray, mask: ByteArray, r: Int, g: Int, b: Int, t2: Int)

    external fun ccl(
        mask: ByteArray, w: Int, h: Int, labels: IntArray, stats: IntArray,
        parent: IntArray, ids: IntArray, cap: Int
    ): Int

    external fun dilate(m: ByteArray, w: Int, h: Int, r: Int, out: ByteArray, run: IntArray)

    external fun inpaint(
        argb: IntArray, out: IntArray, changed: ByteArray, gray0: ByteArray?, w: Int, h: Int,
        passX: Boolean, passY: Boolean, darkT: Int, maxGap: Int, src: IntArray,
        gray2: ByteArray, occ: ByteArray
    )

    external fun fillMasked(argb: IntArray, w: Int, h: Int, m: ByteArray, acc: FloatArray, wt: FloatArray)

    external fun erode(m: ByteArray, w: Int, h: Int, r: Int, out: ByteArray, run: IntArray)

    /** หน้ากากระยะสีเฉพาะที่: col = IntArray(3*w) ผลรวม RGB รายคอลัมน์ (scratch จาก Buf) */
    external fun colorAdaptive(
        argb: IntArray, w: Int, h: Int, win: Int, minDist: Int, minLuma: Int,
        dark: ByteArray?, light: ByteArray?, col: IntArray, both: ByteArray?
    )

    /** เติมลบแบบฮาร์มอนิก: acc/acc2 = FloatArray(3n) สลับบัฟเฟอร์, dil = ByteArray(n), run = IntArray(w) */
    external fun fillHarmonic(
        argb: IntArray, w: Int, h: Int, m: ByteArray, acc: FloatArray, acc2: FloatArray,
        iters: Int, dil: ByteArray, run: IntArray
    )

    /** จับคู่แพตช์ SAD หยาบ->ละเอียด: คืนจำนวนจุดที่จับคู่ได้, เขียน dx/dy ลง outDx/outDy */
    external fun trackStep(
        prev: ByteArray, cur: ByteArray, w: Int, h: Int, cx: IntArray, cy: IntArray,
        nPts: Int, patchR: Int, search: Int, outDx: IntArray, outDy: IntArray
    ): Int

    external fun frameDiff(a: ByteArray, b: ByteArray): Double

    external fun grayDown(
        buffer: java.nio.ByteBuffer, rowStride: Int, pixStride: Int, w: Int, h: Int,
        q: Int, out: ByteArray, sw: Int, sh: Int
    )

    /**
     * บัฟเฟอร์ชั่วคราวของภาพหนึ่งขนาด ใช้ซ้ำทุกเฟรม (ภาพหน้าจอขนาดเดิมตลอด)
     * จึงไม่เกิด GC ของอาร์เรย์หลายเมกะไบต์ทุกครั้งที่สแกน
     */
    class Buf(val w: Int, val h: Int) {
        val n = w * h
        val gray = ByteArray(n)
        val dark = ByteArray(n)
        val light = ByteArray(n)
        val labelsA = IntArray(n)
        val labelsB = IntArray(n)
        val labelsC = IntArray(n)
        val maskC = ByteArray(n)
        val cclN = ((w + 1) shr 1) * ((h + 1) shr 1) + 2
        val parent = IntArray(cclN)
        val ids = IntArray(cclN)
        val stats = IntArray(CAP * 5)
        val col = DoubleArray(w * 2)
        val colC = IntArray(w * 3)
        val run = IntArray(w)

        companion object {
            /** จำนวนก้อนสูงสุดที่เก็บ (หน้าหนังสือจริงมีหลักพัน) เกินนี้ตัดทิ้งอย่างปลอดภัย */
            const val CAP = 32768
        }
    }

    /**
     * พูลบัฟเฟอร์รายขนาด: สแกนหนึ่งงานถือ Buf หนึ่งตัวตลอดงาน (รวมตอนวาด crop/สร้าง patch)
     * แล้วคืนตอนเสร็จ จึงเลิกต้องล็อก Mutex ทั่วทั้งการสแกน — งานถัดไปใช้ Buf ตัวใหม่/ตัวว่างได้ทันที
     * เก็บตัวว่างไว้สูงสุด 1 ตัวต่อขนาด (กันหน่วยความจำบวม: Buf เต็มจอ ≈ 34MB ที่ 1080x2400)
     */
    object Pool {
        private val idle = HashMap<Long, Buf>()

        private fun key(w: Int, h: Int): Long = (w.toLong() shl 32) or (h.toLong() and 0xffffffffL)

        @Synchronized
        fun acquire(w: Int, h: Int): Buf = idle.remove(key(w, h)) ?: Buf(w, h)

        @Synchronized
        fun release(b: Buf) {
            val k = key(b.w, b.h)
            if (!idle.containsKey(k)) idle[k] = b
        }
    }

    private var cached: Buf? = null

    /** บัฟเฟอร์ใช้ร่วมกันแบบทีละงาน (OverlayService สแกนทีละเฟรมอยู่แล้ว) */
    @Synchronized
    fun buf(w: Int, h: Int): Buf {
        val b = cached
        if (b != null && b.w == w && b.h == h) return b
        val nb = Buf(w, h)
        cached = nb
        return nb
    }

    /** ล็อกสำหรับกันสแกนซ้อนกัน (บัฟเฟอร์ใช้ร่วม) */
    val lock = Any()
}
