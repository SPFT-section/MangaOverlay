package com.sunmind.mangaoverlay

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) sp = ctx.applicationContext.getSharedPreferences("cfg", Context.MODE_PRIVATE)
    }

    var merge: Boolean
        get() = sp.getBoolean("merge", true)
        set(v) { sp.edit().putBoolean("merge", v).apply() }

    var fit: Boolean
        get() = sp.getBoolean("fit", true)
        set(v) { sp.edit().putBoolean("fit", v).apply() }

    var bold: Boolean
        get() = sp.getBoolean("bold", false)
        set(v) { sp.edit().putBoolean("bold", v).apply() }

    /** สั่นเบา ๆ เมื่อแตะ/กดค้างปุ่มลอย */
    var haptic: Boolean
        get() = sp.getBoolean("haptic", true)
        set(v) { sp.edit().putBoolean("haptic", v).apply() }

    /** ความทึบของกล่องคำแปล 40-100 (%) */
    var opacity: Int
        get() = sp.getInt("opacity", 100).coerceIn(40, 100)
        set(v) { sp.edit().putInt("opacity", v.coerceIn(40, 100)).apply() }

    /** ชดเชยความหน่วงของกรอบตอนเลื่อน 0-120 ms */
    var lead: Int
        get() = if (::sp.isInitialized) sp.getInt("lead", 50).coerceIn(0, 120) else 50
        set(v) { sp.edit().putInt("lead", v.coerceIn(0, 120)).apply() }

    /** ขนาดตัวอักษรสูงสุดของคำแปล (sp) */
    var maxSp: Int
        get() = sp.getInt("maxsp", 28).coerceIn(16, 40)
        set(v) { sp.edit().putInt("maxsp", v.coerceIn(16, 40)).apply() }

    var glossary: String
        get() = if (::sp.isInitialized) sp.getString("glossary", "") ?: "" else ""
        set(v) { sp.edit().putString("glossary", v).apply() }

    /** ปรับสำนวนคำแปลให้เป็นภาษาพูดแบบมังงะ */
    var mangaStyle: Boolean
        get() = sp.getBoolean("mstyle", true)
        set(v) { sp.edit().putBoolean("mstyle", v).apply() }

    // ---------------------------------------------------------------- ตัวแยกตัวอักษร (Context Sequencer)

    /** auto = ตัวเข้ม+ตัวสว่างในรอบเดียว, dark = ตัวเข้มบนพื้นสว่าง, light = ตัวสว่างบนพื้นเข้ม, color = ตามสีที่เลือก */
    var polarity: String
        get() = sp.getString("polarity", "auto") ?: "auto"
        set(v) { sp.edit().putString("polarity", v).apply() }

    /** ความไว Sauvola (k x 100) 10-40 */
    var sens: Int
        get() = sp.getInt("sens", 20).coerceIn(5, 60)
        set(v) { sp.edit().putInt("sens", v.coerceIn(5, 60)).apply() }

    /** ความสูงตัวอักษรต่ำสุด (px) */
    var minH: Int
        get() = sp.getInt("minh", 8).coerceIn(4, 40)
        set(v) { sp.edit().putInt("minh", v.coerceIn(4, 40)).apply() }

    /** ความสูงตัวอักษรสูงสุด (% ของความกว้างภาพ) */
    var maxHp: Int
        get() = sp.getInt("maxhp", 20).coerceIn(5, 40)
        set(v) { sp.edit().putInt("maxhp", v.coerceIn(5, 40)).apply() }

    var minParts: Int
        get() = sp.getInt("minparts", 2).coerceIn(1, 10)
        set(v) { sp.edit().putInt("minparts", v.coerceIn(1, 10)).apply() }

    /** คอนทราสต์ต่ำสุดของตัวอักษรกับพื้น */
    var minInk: Int
        get() = sp.getInt("minink", 40).coerceIn(0, 120)
        set(v) { sp.edit().putInt("minink", v.coerceIn(0, 120)).apply() }

    var denoise: Boolean
        get() = sp.getBoolean("denoise", true)
        set(v) { sp.edit().putBoolean("denoise", v).apply() }

    var validate: Boolean
        get() = sp.getBoolean("validate", true)
        set(v) { sp.edit().putBoolean("validate", v).apply() }

    /** ลบเส้นเข้มที่ทับตัวอักษร (เฉพาะโหมด color) */
    var repair: Boolean
        get() = sp.getBoolean("repair", false)
        set(v) { sp.edit().putBoolean("repair", v).apply() }

    /** สีตัวอักษรสำหรับโหมด color */
    var textColor: Int
        get() = sp.getInt("textcolor", 0xFFFFFF)
        set(v) { sp.edit().putInt("textcolor", v).apply() }

    /** ความต่างสีที่ยอมรับ (0-255) */
    var tol: Int
        get() = sp.getInt("tol", 110).coerceIn(20, 255)
        set(v) { sp.edit().putInt("tol", v.coerceIn(20, 255)).apply() }

    var fixIL: Boolean
        get() = sp.getBoolean("fixil", true)
        set(v) { sp.edit().putBoolean("fixil", v).apply() }

    var dropGarbage: Boolean
        get() = sp.getBoolean("dropgarbage", true)
        set(v) { sp.edit().putBoolean("dropgarbage", v).apply() }

    // ---------------------------------------------------------------- การลบตัวอักษรเดิม / วางคำแปล

    /** text = ลบเฉพาะพิกเซลตัวอักษร, box = ลบทั้งกรอบ */
    var eraseMode: String
        get() = sp.getString("erasemode", "text") ?: "text"
        set(v) { sp.edit().putString("erasemode", v).apply() }

    /** ขยายหน้ากากลบอีกกี่พิกเซล (กลบขอบเบลอ) */
    var eraseR: Int
        get() = sp.getInt("eraser", 3).coerceIn(0, 12)
        set(v) { sp.edit().putInt("eraser", v.coerceIn(0, 12)).apply() }

    /** ระยะขอบกรอบคำแปล (% ของกล่อง) */
    var boxPad: Int
        get() = sp.getInt("boxpad", 12).coerceIn(0, 40)
        set(v) { sp.edit().putInt("boxpad", v.coerceIn(0, 40)).apply() }

    /** ขนาดตัวอักษรคำแปล (%) */
    var fontScale: Int
        get() = sp.getInt("fontscale", 100).coerceIn(60, 160)
        set(v) { sp.edit().putInt("fontscale", v.coerceIn(60, 160)).apply() }

    /** ขอบตัวอักษรสีตรงข้าม ช่วยให้อ่านง่ายบนพื้นลายการ์ตูน */
    var outline: Boolean
        get() = sp.getBoolean("outline", true)
        set(v) { sp.edit().putBoolean("outline", v).apply() }

    /** rows = ทีละแถว, columns = ทีละคอลัมน์ */
    var order: String
        get() = sp.getString("order", "rows") ?: "rows"
        set(v) { sp.edit().putString("order", v).apply() }

    var rtl: Boolean
        get() = sp.getBoolean("rtl", false)
        set(v) { sp.edit().putBoolean("rtl", v).apply() }

    /** ชั้นระยะสี: จับข้อความไล่เฉด/สีล้วน (โหมด auto) */
    var colorLayer: Boolean
        get() = sp.getBoolean("colorlayer", true)
        set(v) { sp.edit().putBoolean("colorlayer", v).apply() }

    /** แกะข้อความเอียงรายกลุ่ม (deskew) */
    var deskew: Boolean
        get() = sp.getBoolean("deskew", true)
        set(v) { sp.edit().putBoolean("deskew", v).apply() }

    /** เขียนทับไร้รอยต่อแบบฮาร์มอนิก */
    var seamless: Boolean
        get() = sp.getBoolean("seamless", true)
        set(v) { sp.edit().putBoolean("seamless", v).apply() }

    /** เขียนทับสามมิติ: warp คำแปลลงระนาบเอียง/ลึกของข้อความต้นฉบับ */
    var perspective3d: Boolean
        get() = sp.getBoolean("persp3d", true)
        set(v) { sp.edit().putBoolean("persp3d", v).apply() }
}
