package com.sunmind.mangaoverlay

import android.graphics.Bitmap
import android.graphics.Rect
import kotlinx.coroutines.Deferred

/**
 * patch = ภาพพื้นหลังของกล่องที่ลบตัวอักษรเดิมแล้ว (ขนาดเท่ากรอบที่วาง) ; null = ใช้สีพื้นทึบ bg
 * pad   = ระยะขอบในกรอบ (ตัวอักษรวางในพื้นที่ r ลบ pad รอบด้าน)
 */
class Item(
    val r: Rect, val text: String, val bg: Int, val ink: Int, val patch: Bitmap?, val pad: Int,
    /** แท็กสามมิติ: quad ของระนาบข้อความ normalize 0..1 เทียบกรอบ patch (TL,TR,BR,BL) */
    val quadNorm: FloatArray? = null,
    /** คะแนนเปอร์สเปกทีฟของบล็อก (0 = แบน) */
    val persp: Float = 0f
)

/** items = กรอบที่พร้อมวาง, tr = คำแปล (เริ่มแปลไปพร้อมกับการหากรอบ) */
class Found(
    val items: List<Item>,
    val tr: Deferred<Map<String, String?>>,
    /** y ขอบบนของบล็อกที่ขอบล่างภาพตัดอยู่ (-1 = ไม่มี) ; cutT = y ขอบล่างของบล็อกที่ขอบบนภาพตัดอยู่ */
    val cutB: Int = -1,
    val cutT: Int = -1
)
