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

    /** ชดเชยความหน่วงของกรอบตอนเลื่อน 0-120 ms (มากไป = กรอบวิ่งนำหน้า น้อยไป = กรอบตามหลัง) */
    var lead: Int
        get() = if (::sp.isInitialized) sp.getInt("lead", 50).coerceIn(0, 120) else 50
        set(v) { sp.edit().putInt("lead", v.coerceIn(0, 120)).apply() }

    /** ขนาดตัวอักษรสูงสุดของคำแปล (sp) */
    var maxSp: Int
        get() = sp.getInt("maxsp", 28).coerceIn(16, 40)
        set(v) { sp.edit().putInt("maxsp", v.coerceIn(16, 40)).apply() }

    /** Context Sequencer (Seq.kt): หาข้อความที่ ML Kit มองไม่เห็น + เรียงลำดับอ่านทั้งหน้า */
    var useSeq: Boolean
        get() = if (::sp.isInitialized) sp.getBoolean("useseq", true) else true
        set(v) { sp.edit().putBoolean("useseq", v).apply() }

    /** Seq เป็นตัวหาข้อความหลัก (ML Kit เหลือหน้าที่อ่านตัวอักษรจากกล่องที่ Seq ตัดให้) ; ปิด = แบบเดิม ML Kit หากล่อง + Seq เสริม */
    var seqFirst: Boolean
        get() = if (::sp.isInitialized) sp.getBoolean("seqfirst", true) else true
        set(v) { sp.edit().putBoolean("seqfirst", v).apply() }

    /** อ่านจากขวาไปซ้าย (มังงะญี่ปุ่น) ; ปิด = เว็บตูน/มังฮวา อ่านซ้ายไปขวา */
    var rtl: Boolean
        get() = if (::sp.isInitialized) sp.getBoolean("rtl", false) else false
        set(v) { sp.edit().putBoolean("rtl", v).apply() }

    var glossary: String
        get() = if (::sp.isInitialized) sp.getString("glossary", "") ?: "" else ""
        set(v) { sp.edit().putString("glossary", v).apply() }

    /** ปรับสำนวนคำแปลให้เป็นภาษาพูดแบบมังงะ (วลีสำเร็จรูป + ตัดคำสุภาพ/ทางการที่เครื่องแปลใส่เกิน) */
    var mangaStyle: Boolean
        get() = sp.getBoolean("mstyle", true)
        set(v) { sp.edit().putBoolean("mstyle", v).apply() }

}
