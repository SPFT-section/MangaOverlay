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
        val cclN = ((w + 1) shr 1) * ((h + 1) shr 1) + 2
        val parent = IntArray(cclN)
        val ids = IntArray(cclN)
        val stats = IntArray(CAP * 5)
        val col = DoubleArray(w * 2)
        val run = IntArray(w)

        companion object {
            /** จำนวนก้อนสูงสุดที่เก็บ (หน้าหนังสือจริงมีหลักพัน) เกินนี้ตัดทิ้งอย่างปลอดภัย */
            const val CAP = 32768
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
