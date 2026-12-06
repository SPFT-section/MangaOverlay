package com.sunmind.mangaoverlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class Comp(
    val id: Int,
    val pol: String,
    var area: Int,
    var x0: Int,
    var y0: Int,
    var x1: Int,
    var y1: Int,
    var w: Int = 0,
    var h: Int = 0
)

class Layer(val mask: ByteArray, val labels: IntArray, val count: Int, val src: IntArray)

class GlyphSet(val glyphs: MutableList<Comp>, val marks: MutableList<Comp>)

class Line(
    var pol: String,
    val glyphs: MutableList<Comp>,
    val marks: MutableList<Comp>,
    var x0: Int,
    var y0: Int,
    var x1: Int,
    var y1: Int,
    var h: Int,
    val layer: Layer
)

class Block(
    var pol: String,
    val lines: MutableList<Line>,
    var x0: Int,
    var y0: Int,
    var x1: Int,
    var y1: Int,
    val layer: Layer
) {
    var text: String = ""
    var conf: Float = -1f
}

class ScanResult(val gray: ByteArray, val w: Int, val h: Int, val blocks: List<Block>)

data class ScanOpts(
    val polarity: String = "both",
    val k: Double = 0.2,
    val minH: Int = 8,
    val maxHp: Int = 12,
    val minParts: Int = 2,
    val minInk: Int = 40,
    val denoise: Boolean = true,
    val validate: Boolean = true,
    val repair: Boolean = true,
    val autoDark: Boolean = true,
    val textColor: Int = 0xFFFFFF,
    val tol: Int = 110,
    val darkT: Int = 95,
    val maxGap: Int = 14,
    val repairDir: String = "both",
    val lineGap: Double = 1.2,
    val blockGap: Double = 1.5,
    val order: String = "rows",
    val rtl: Boolean = true,
    /** ตัวหารความกว้างภาพเป็นหน้าต่าง Sauvola (ตัวใหญ่มากใช้ 8 = หน้าต่างกว้างขึ้น) */
    val winDiv: Int = 24,
    /** กู้ตัวอักษรที่จางใต้เงา/หมอกต่อจากบรรทัดที่เจอ */
    val faded: Boolean = true,
    /** เติมตัวอักษรที่ถูกวัตถุกว้างบัง ด้วยแม่แบบจากตัวอักษรอื่นในภาพ (เฉพาะโหมดตามสี) */
    val complete: Boolean = false
)

/** ภาพกรอบที่ลบตัวอักษรเดิมแล้ว + ตำแหน่ง/สีที่ใช้วางคำแปล */
class Built(val r: Rect, val text: String, val bg: Int, val ink: Int, val patch: Bitmap?, val pad: Int)
