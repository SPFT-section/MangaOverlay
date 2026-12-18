package com.sunmind.mangaoverlay

import android.animation.ValueAnimator
import android.app.*
import android.content.ComponentName
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.Icon
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.service.quicksettings.TileService
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.view.Choreographer
import android.util.TypedValue
import android.view.*
import android.view.WindowManager.LayoutParams as WLP
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.math.roundToInt
import kotlin.math.max
import kotlin.math.min

class OverlayService : Service() {
    private lateinit var wm: WindowManager
    private lateinit var layer: FrameLayout
    private lateinit var container: FrameLayout
    private lateinit var btn: TextView
    private var btnLp: WLP? = null
    private var proj: MediaProjection? = null
    private var projCb: MediaProjection.Callback? = null
    private var stopping = false
    private var capture: Capture? = null
    private lateinit var tracker: Tracker
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + CoroutineExceptionHandler { _, _ -> busy = false })
    private var W = 0; private var H = 0
    // transform ของ container (screen = sc*local + t)
    private var sc = 1f; private var tx = 0f; private var ty = 0f
    private var px = 0f; private var py = 0f          // ชดเชยความหน่วงของการจับภาพ (คาดการณ์ตามความเร็ว) ใช้เฉพาะตอนแสดงผล
    private var epoch = 0
    private val keeper = PoseKeeper()
    private var statTotal = 0; private var statDone = 0
    private var active = false; private var busy = false; private var lost = false
    // ประวัติท่า (เวลา, tx, ty) ไว้ถดถอยเส้นตรงเพื่อคาดการณ์ท่า ณ เวลาที่กรอบจะขึ้นจอจริง
    private val hT = LongArray(8); private val hX = FloatArray(8); private val hY = FloatArray(8)
    private var hN = 0; private var offMin = Long.MAX_VALUE; private var lastS = 1f
    private var frameQueued = false
    @Volatile private var pendingDisp: Disp? = null
    @Volatile private var dispQueued = false
    private val dispRun = Runnable {
        dispQueued = false
        val d = pendingDisp ?: return@Runnable
        pendingDisp = null
        applyStep(d)
    }
    private var pathSinceLock = 0f; private var lastTx = 0f; private var lastTy = 0f
    private val frameCb = Choreographer.FrameCallback { t -> frameQueued = false; drawFrame(t) }
    private var settleJob: Job? = null
    private var busyUi = false; private var peeking = false; private var rescanQ = false
    // ตำแหน่งบนจอ (ณ เฟรมของ OCR ครั้งล่าสุด) ของบล็อกที่ถูกขอบจอตัดอยู่: ขอบบนของบล็อกที่ถูกขอบล่างตัด / ขอบล่างของบล็อกที่ถูกขอบบนตัด (-1 = ไม่มี)
    private var pendB = -1; private var pendT = -1
    private var menu: LinearLayout? = null; private var menuLp: WLP? = null
    private var lastTap = 0L; private var tapRun: Runnable? = null; private var longFired = false
    private val dimRun = Runnable { if (::btn.isInitialized) btn.animate().alpha(0.55f).setDuration(300).start() }
    private val longRun = Runnable { longFired = true; haptic(HapticFeedbackConstants.LONG_PRESS); showMenu() }
    @Volatile private var mask: List<Rect> = emptyList()

    override fun onBind(i: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.sunmind.mangaoverlay.STOP"
        const val ACTION_TOGGLE = "com.sunmind.mangaoverlay.TOGGLE"
        const val ACTION_RESCAN = "com.sunmind.mangaoverlay.RESCAN"
        @Volatile var running = false
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        val fromUi = i?.hasExtra("data") == true
        // คำสั่งจากแจ้งเตือน/ไทล์ตอนไม่มีเซสชัน: ไม่มีอะไรให้ทำ และห้าม startForeground (ไม่มีสิทธิ์จับภาพ)
        if (!fromUi && capture == null) { stopSelf(); return START_NOT_STICKY }
        // startForegroundService() บังคับให้เรียก startForeground() ภายใน 5 วิ ทุกครั้ง ไม่งั้นแอปล้ม (รวมกรณีกด Start ซ้ำ)
        startFg()
        when (i?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_TOGGLE -> { toggle(); return START_NOT_STICKY }
            ACTION_RESCAN -> { rescan(); return START_NOT_STICKY }
        }
        if (i == null) { stopSelf(); return START_NOT_STICKY }
        if (capture != null) return START_NOT_STICKY
        try {
            Prefs.init(applicationContext)
            Translator.init(applicationContext)
            Translator.onStatus = { m -> main.post { toast(m) } }
            wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            W = dm.widthPixels; H = dm.heightPixels
            tracker = Tracker(W / Q, H / Q)
            val data = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra("data", Intent::class.java)
                       else @Suppress("DEPRECATION") i.getParcelableExtra("data")
            if (data == null) { toast("ไม่ได้รับสิทธิ์จับภาพหน้าจอ"); stopSelf(); return START_NOT_STICKY }
            val mp = getSystemService(MediaProjectionManager::class.java).getMediaProjection(i.getIntExtra("code", 0), data)
            proj = mp
            val cb = object : MediaProjection.Callback() { override fun onStop() { stopSelf() } }
            projCb = cb
            mp.registerCallback(cb, main)
            capture = Capture(mp, W, H, dm.densityDpi, keeper).also { c ->
                // รันบน thread ของ Capture: ตามการเลื่อน -> สะสมท่า (ครบทุกเฟรม) -> ส่งให้ UI วาด
                c.onGray = { g, ts -> tracker.step(g, mask)?.let { s ->
                    // ท่าถูกสะสมครบทุกเฟรมใน keeper แล้ว ส่วน UI ใช้ "ท่าล่าสุด" เท่านั้น
                    // ถ้า main thread ยังวาดไม่ทัน เฟรมกลางจะถูกทิ้ง ไม่ต่อคิว (เดิมคิวบวม -> กรอบตามหลัง กระตุก)
                    pendingDisp = keeper.update(s, ts)
                    if (!dispQueued) { dispQueued = true; main.post(dispRun) }
                } }
            }
            buildLayer(); buildButton()
            running = true; notifyTile()
            toast("แตะ=เปิด/ปิดแปล • แตะ 2 ครั้ง=สแกนใหม่ • กดค้าง=เมนู")
            scope.launch { Translator.warmUp() }
        } catch (e: Exception) {
            toast("เริ่มไม่ได้: ${e.javaClass.simpleName}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** หมุนจอ = ขนาดเฟรมไม่ตรงกับที่ตั้งไว้ ตำแหน่งคำแปลจะเพี้ยน จึงหยุดอย่างชัดเจนให้เริ่มใหม่ */
    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        if (capture == null || stopping) return
        val dm = DisplayMetrics(); @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
        if (dm.widthPixels != W || dm.heightPixels != H) {
            toast("หมุนจอแล้ว กรุณากดเริ่มใหม่อีกครั้ง"); stopSelf()
        }
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("m", "Manga Overlay", NotificationManager.IMPORTANCE_LOW))
        val n = buildNotif()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    private fun buildNotif(): Notification {
        val fl = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        fun svc(code: Int, action: String) =
            PendingIntent.getService(this, code, Intent(this, OverlayService::class.java).setAction(action), fl)
        fun act(label: String, pi: PendingIntent) =
            Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_tile), label, pi).build()
        val open = PendingIntent.getActivity(this, 9,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP), fl)
        return Notification.Builder(this, "m").setContentTitle("Manga Overlay")
            .setContentText(if (active) "กำลังแปลหน้านี้" else "พร้อมใช้งาน — แตะปุ่มลอยเพื่อเริ่มแปล")
            .setSmallIcon(R.drawable.ic_tile).setContentIntent(open)
            .addAction(act(if (active) "ปิดแปล" else "เปิดแปล", svc(1, ACTION_TOGGLE)))
            .addAction(act("สแกนใหม่", svc(2, ACTION_RESCAN)))
            .addAction(act("หยุด", svc(0, ACTION_STOP)))
            .setOngoing(true).build()
    }

    private fun updateNotif() {
        runCatching { getSystemService(NotificationManager::class.java).notify(1, buildNotif()) }
    }

    private fun notifyTile() {
        runCatching { TileService.requestListeningState(applicationContext, ComponentName(applicationContext, QsTile::class.java)) }
    }

    private fun haptic(t: Int = HapticFeedbackConstants.CONTEXT_CLICK) {
        if (Prefs.haptic && ::btn.isInitialized) btn.performHapticFeedback(t)
    }

    // ---------- windows ----------
    private fun buildLayer() {
        container = FrameLayout(this).apply { pivotX = 0f; pivotY = 0f; clipChildren = false; clipToPadding = false }
        layer = FrameLayout(this).apply { clipChildren = false }
        layer.addView(container, FrameLayout.LayoutParams(-1, -1))
        val lp = WLP(-1, -1, WLP.TYPE_APPLICATION_OVERLAY,
            WLP.FLAG_NOT_TOUCHABLE or WLP.FLAG_NOT_FOCUSABLE or WLP.FLAG_LAYOUT_IN_SCREEN or WLP.FLAG_LAYOUT_NO_LIMITS or WLP.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WLP.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm.addView(layer, lp)
        applyAlpha()
    }

    private fun buildButton() {
        val d = resources.displayMetrics.density
        val size = (52 * d).toInt(); val margin = (8 * d).toInt()
        btn = TextView(this).apply {
            text = "文"; textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xEE374151.toInt()); setStroke((2 * d).toInt(), 0x66FFFFFF) }
        }
        val lp = WLP(size, size, WLP.TYPE_APPLICATION_OVERLAY, WLP.FLAG_NOT_FOCUSABLE or WLP.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = W - size - margin; y = H / 3 }
        btnLp = lp
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false; var ignoreUp = false
        btn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false; longFired = false
                    main.removeCallbacks(dimRun); btn.animate().cancel(); btn.alpha = 1f
                    ignoreUp = menu != null; if (ignoreUp) dismissMenu()
                    main.postDelayed(longRun, 450)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && (abs(e.rawX - dx) > 12 || abs(e.rawY - dy) > 12)) { moved = true; main.removeCallbacks(longRun) }
                    if (moved) {
                        lp.x = (sx + (e.rawX - dx)).toInt().coerceIn(0, max(0, W - size))
                        lp.y = (sy + (e.rawY - dy)).toInt().coerceIn(0, max(0, H - size))
                        wm.updateViewLayout(btn, lp); updateMask()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(longRun)
                    if (moved) snapToEdge() else if (!longFired && !ignoreUp) onTap(e.eventTime)
                    main.postDelayed(dimRun, 2500)
                }
                MotionEvent.ACTION_CANCEL -> { main.removeCallbacks(longRun); main.postDelayed(dimRun, 2500) }
            }
            true
        }
        wm.addView(btn, lp)
        updateMask()
        main.postDelayed(dimRun, 4000)
    }

    /** ดูดปุ่มติดขอบจอซ้าย/ขวา */
    private fun snapToEdge() {
        val lp = btnLp ?: return
        val m = (8 * resources.displayMetrics.density).toInt()
        val target = if (lp.x + lp.width / 2 < W / 2) m else W - lp.width - m
        ValueAnimator.ofInt(lp.x, target).apply {
            duration = 180
            addUpdateListener { a ->
                lp.x = a.animatedValue as Int
                runCatching { wm.updateViewLayout(btn, lp) }
                updateMask()
            }
            start()
        }
    }

    /** แตะครั้งเดียว = เปิด/ปิด (รอ 300ms ดูว่าเป็นแตะสองครั้งหรือไม่) แตะสองครั้ง = สแกนใหม่ */
    private fun onTap(t: Long) {
        val pending = tapRun
        if (pending != null && t - lastTap < 300) {
            main.removeCallbacks(pending); tapRun = null; rescan(); return
        }
        lastTap = t
        val r = Runnable { tapRun = null; toggle() }
        tapRun = r; main.postDelayed(r, 300)
    }

    private fun refreshBtn() {
        if (!::btn.isInitialized) return
        val c = when { busyUi -> 0xEEF59E0B.toInt(); active -> 0xEE16A34A.toInt(); else -> 0xEE374151.toInt() }
        (btn.background as GradientDrawable).setColor(c)
        btn.text = if (busyUi) "…" else "文"
    }

    private fun applyAlpha() {
        if (::container.isInitialized) container.alpha = if (peeking) 0f else Prefs.opacity / 100f
    }

    private fun toggle() {
        if (!::btn.isInitialized) return
        active = !active
        if (!active) peeking = false
        applyAlpha(); refreshBtn(); haptic(); updateNotif()
        capture?.tracking = active
        if (active) scope.launch { while (busy) delay(50); full() } else { container.removeAllViews(); px = 0f; py = 0f; pendB = -1; pendT = -1; updateMask() }
    }

    /** สแกนหน้าปัจจุบันใหม่ทันที (ถ้ายังไม่เปิดแปล จะเปิดให้) */
    private fun rescan() {
        if (!::btn.isInitialized) return
        if (!active) { toggle(); return }
        if (rescanQ) return
        rescanQ = true; haptic()
        scope.launch { try { while (busy) delay(50); full() } finally { rescanQ = false } }
    }

    private fun togglePeek() {
        if (!active) { toast("เปิดการแปลก่อน"); return }
        peeking = !peeking; applyAlpha()
    }

    private fun openApp() {
        runCatching {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    // ---------- เมนูด่วน (กดค้างปุ่มลอย) ----------
    private fun showMenu() {
        if (menu != null || !::btn.isInitialized) return
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        fun item(label: String, color: Int, onClick: () -> Unit) = TextView(this@OverlayService).apply {
            text = label; textSize = 15f; setTextColor(color); gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, ColorDrawable(Color.WHITE))
            setOnClickListener { dismissMenu(); onClick() }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(0xF2171A21.toInt()); cornerRadius = dp(16).toFloat(); setStroke(dp(1), 0x33FFFFFF) }
            setPadding(dp(6), dp(6), dp(6), dp(6))
            addView(item("↻  สแกนใหม่", Color.WHITE) { rescan() })
            addView(item(if (peeking) "◐  แสดงคำแปล" else "◐  ดูต้นฉบับ", Color.WHITE) { togglePeek() })
            addView(item("✓  สถานะการแปล", Color.WHITE) { report() })
            addView(item("⚙  ตั้งค่า", Color.WHITE) { openApp() })
            addView(item("✕  ปิด Manga Overlay", 0xFFFCA5A5.toInt()) { toast("ปิด Manga Overlay"); stopSelf() })
            setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_OUTSIDE) dismissMenu(); false }
        }
        val w = dp(210)
        val bl = btnLp ?: return
        val lp = WLP(w, WLP.WRAP_CONTENT, WLP.TYPE_APPLICATION_OVERLAY,
            WLP.FLAG_NOT_FOCUSABLE or WLP.FLAG_NOT_TOUCH_MODAL or WLP.FLAG_WATCH_OUTSIDE_TOUCH or WLP.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        val onRight = bl.x + bl.width / 2 > W / 2
        lp.x = if (onRight) bl.x - w - dp(8) else bl.x + bl.width + dp(8)
        val estH = dp(5 * 42 + 12)
        lp.y = bl.y.coerceIn(dp(24), max(dp(24), H - estH - dp(24)))
        try { wm.addView(box, lp) } catch (e: Exception) { return }
        menu = box; menuLp = lp
        box.post { updateMask() }
    }

    private fun dismissMenu() {
        val m = menu ?: return
        menu = null; menuLp = null
        runCatching { wm.removeView(m) }
        updateMask()
    }

    // ---------- tracking ----------
    /**
     * ปรับท่าเรขาคณิตของทั้งเลเยอร์ (ขยับครั้งเดียวด้วย translation/scale ไม่ต้อง layout ลูกใหม่)
     * refreshMask=false ตอนวาดทุก vsync: หน้ากากอัปเดตเฉพาะตอนได้เฟรมใหม่ (applyStep) ก็แม่นพอ
     * ลดงานบน main thread ลงครึ่งหนึ่งบนจอ 120Hz
     */
    private fun applyTransform(refreshMask: Boolean = true) {
        container.scaleX = sc; container.scaleY = sc
        container.translationX = tx + px; container.translationY = ty + py
        if (refreshMask) updateMask()
    }

    private fun histClear() { hN = 0; offMin = Long.MAX_VALUE; lastS = 1f; lastTx = 0f; lastTy = 0f }

    private fun histPush(d: Disp) {
        val now = System.nanoTime()
        // ฐานเวลาของ timestamp เฟรมอาจต่างจาก nanoTime: ใช้ส่วนต่างที่น้อยที่สุด (ค่อย ๆ คลาย) แปลงเป็นเวลาในฐาน nanoTime
        val off = now - d.ts
        offMin = if (d.ts == 0L) 0L else if (offMin == Long.MAX_VALUE || off < offMin) off else offMin + 50_000L
        val t = if (d.ts == 0L) now else d.ts + offMin
        if (hN == hT.size) { for (i in 1 until hN) { hT[i - 1] = hT[i]; hX[i - 1] = hX[i]; hY[i - 1] = hY[i] }; hN-- }
        hT[hN] = t; hX[hN] = d.pose.tx; hY[hN] = d.pose.ty; hN++
    }

    /** ท่าที่คาดว่าหน้าจะอยู่ ณ เวลา target: ถดถอยเส้นตรงจากตัวอย่างล่าสุด ~70 ms (ทนเฟรมมาไม่สม่ำเสมอ) */
    private fun predict(target: Long, now: Long) {
        if (hN == 0) { px = 0f; py = 0f; return }
        val tl = hT[hN - 1]
        var k = hN - 1
        while (k > 0 && hT[k - 1] >= tl - 70_000_000L && hN - k < 6) k--
        var vx = 0f; var vy = 0f
        val n = hN - k
        if (n >= 2) {
            var mt = 0.0; var mx = 0.0; var my = 0.0
            for (i in k until hN) { mt += (hT[i] - tl) / 1e9; mx += hX[i]; my += hY[i] }
            mt /= n; mx /= n; my /= n
            var stt = 0.0; var stx = 0.0; var sty = 0.0
            for (i in k until hN) { val dt = (hT[i] - tl) / 1e9 - mt; stt += dt * dt; stx += dt * (hX[i] - mx); sty += dt * (hY[i] - my) }
            if (stt > 1e-9) { vx = (stx / stt).toFloat(); vy = (sty / stt).toFloat() }
        }
        val age = (now - tl) / 1e9f
        // ไม่มีเฟรมใหม่มานาน = หน้าหยุด/ช้าลงแล้ว ค่อย ๆ เลิกคาดการณ์ ไม่ให้เลยเป้า
        val fade = if (age > 0.04f) max(0f, 1f - (age - 0.04f) / 0.08f) else 1f
        val h = ((target - tl) / 1e9f).coerceIn(0f, 0.07f)
        px = vx * fade * h; py = vy * fade * h
        if (abs(px) < 0.4f && abs(py) < 0.4f) { px = 0f; py = 0f }
    }

    private fun drawFrame(frameNs: Long) {
        if (!::container.isInitialized || !active) return
        val target = frameNs + Prefs.lead * 1_000_000L
        predict(target, frameNs)
        applyTransform(false)
        // ยังมีเฟรมใหม่เข้ามาไม่นาน = วาดต่อทุก vsync (ท่าลื่นตามจอ ไม่กระตุกตามจังหวะเฟรมที่จับภาพ)
        if (hN > 0 && frameNs - hT[hN - 1] < 160_000_000L) queueFrame()
    }

    private fun queueFrame() {
        if (frameQueued) return
        frameQueued = true
        Choreographer.getInstance().postFrameCallback(frameCb)
    }

    private fun applyStep(d: Disp) {
        if (!active || d.pose.epoch != epoch) return   // ผลที่ตกค้างจากก่อนสแกนใหม่ ทิ้งไป
        val p = d.pose
        pathSinceLock += abs(p.tx - lastTx) + abs(p.ty - lastTy); lastTx = p.tx; lastTy = p.ty
        sc = p.s; tx = p.tx; ty = p.ty
        // ตามไม่ได้ชั่วคราว: ไม่เพิ่มตัวอย่าง (ท่าคงเดิม) ; ตามได้: เก็บตัวอย่างแล้วให้ drawFrame คาดการณ์ทุก vsync
        if (d.ok) histPush(d)
        if (abs(sc - lastS) > 0.002f) { hN = 0; lastS = sc; px = 0f; py = 0f }   // ซูม: ไม่คาดการณ์
        if (container.childCount == 0) {
            // หน้าแรกไม่พบข้อความ: พอเลื่อนไปหน้าที่มีข้อความแล้วหยุดนิ่ง ต้องสแกนใหม่เอง
            if (d.moved) {
                settleJob?.cancel()
                settleJob = scope.launch { delay(350); if (active && !busy && container.childCount == 0) full() }
            }
            return
        }
        // ตามไม่ได้ชั่วคราวไม่ซ่อนกรอบ (เดิมซ่อนทันทีแล้วสแกนใหม่ทั้งหน้า = กระพริบ) จะซ่อนก็ต่อเมื่อหลงตำแหน่งจริง
        // หลงตำแหน่ง: ไม่ซ่อนทั้งหน้าจอ (เดิมกระพริบ) ปล่อยกรอบเดิมค้างไว้จน full() สแกนใหม่เสร็จ
        // full() ซ่อนเฉพาะตอนจับเฟรมสะอาดไม่กี่มิลลิวินาที แล้วสลับกรอบใหม่ในเฟรมเดียว
        if (d.lost) lost = true
        else if (container.visibility != View.VISIBLE) container.visibility = View.VISIBLE
        if (d.still) { px = 0f; py = 0f; hN = 0; applyTransform() } else { predict(System.nanoTime() + Prefs.lead * 1_000_000L, System.nanoTime()); applyTransform(); queueFrame() }
        if (!lost && !busy && abs(p.acc) > H * 0.25f && abs(sc - 1f) <= 0.03f) scope.launch { strip() }
        settleJob?.cancel()
        settleJob = scope.launch { delay(150); scope.launch { onSettle() } }
    }

    // หน้ากากกันไม่ให้กรอบของเราถูกนับเป็นจุดติดตาม
    // เขียนสลับสองบัฟเฟอร์: ไม่มี allocate ใหม่ทุกเฟรม (เดิมสร้าง Rect ใหม่ทุกกรอบทุก vsync -> GC กระตุก)
    private var maskA = ArrayList<Rect>()
    private var maskB = ArrayList<Rect>()
    private var maskUseA = true
    private var maskKeyX = Float.NaN; private var maskKeyY = Float.NaN; private var maskKeyS = Float.NaN
    private var maskKeyN = -1; private var maskKeyBX = Int.MIN_VALUE; private var maskKeyBY = Int.MIN_VALUE

    private fun updateMask(force: Boolean = false) {
        val n = container.childCount
        val bl = btnLp
        val bx = bl?.x ?: Int.MIN_VALUE
        val by = bl?.y ?: Int.MIN_VALUE
        if (!force && n == maskKeyN && bx == maskKeyBX && by == maskKeyBY &&
            abs(tx - maskKeyX) < 1.2f && abs(ty - maskKeyY) < 1.2f && abs(sc - maskKeyS) < 0.001f) return
        maskKeyN = n; maskKeyX = tx; maskKeyY = ty; maskKeyS = sc; maskKeyBX = bx; maskKeyBY = by
        val dst = if (maskUseA) maskA else maskB
        var k = 0
        fun slot(): Rect {
            if (k == dst.size) dst.add(Rect())
            return dst[k++]
        }
        // เฟรมที่จับภาพล้าหลังตำแหน่งที่วาดอยู่ราว px/py: ขยายหน้ากากครอบช่วงนั้นด้วย
        val ex = 10 + abs(px).toInt(); val ey = 10 + abs(py).toInt()
        for (i in 0 until n) {
            val p = container.getChildAt(i).layoutParams as FrameLayout.LayoutParams
            slot().set((p.leftMargin * sc + tx + px).toInt() - ex, (p.topMargin * sc + ty + py).toInt() - ey,
                ((p.leftMargin + p.width) * sc + tx + px).toInt() + ex, ((p.topMargin + p.height) * sc + ty + py).toInt() + ey)
        }
        if (bl != null) slot().set(bl.x - 8, bl.y - 8, bl.x + bl.width + 8, bl.y + bl.height + 8)
        val m = menu; val ml = menuLp
        if (m != null && ml != null) slot().set(ml.x - 8, ml.y - 8, ml.x + max(m.width, ml.width) + 8, ml.y + max(m.height, 1) + 8)
        while (dst.size > k) dst.removeAt(dst.size - 1)
        maskUseA = !maskUseA
        mask = dst
    }

    // ---------- OCR + translate ----------
    private suspend fun full() {
        if (busy) return
        busy = true; ui(true); applyAlpha()
        try {
            val hide = container.visibility == View.VISIBLE && container.childCount > 0
            if (!hide) container.removeAllViews()
            tracker.reset(); pendB = -1; pendT = -1
            // ตั้งต้นท่าที่เฟรมของภาพที่จะ OCR พอดี: ถ้าผู้ใช้เลื่อนหน้าระหว่างรอ OCR/แปล กรอบจะเลื่อนตามไปถูกที่ ไม่เพี้ยน
            val snap = capture!!.snapshot(if (hide) listOf(container) else emptyList(), hide, resetPose = true)
            epoch = snap.pose.epoch
            if (hide) rebase()   // กรอบเดิมคงอยู่บนจอระหว่าง OCR (ย้ายพิกัดมาอยู่ในท่าตั้งต้นใหม่) แล้วค่อยสลับเมื่อได้กรอบใหม่ ไม่กระพริบ
            sc = 1f; tx = 0f; ty = 0f; px = 0f; py = 0f
            histClear(); pathSinceLock = 0f
            lost = false; container.visibility = View.VISIBLE
            applyTransform()
            val bmp = snap.bmp
            val found = Ocr.run(bmp, scope, (H * 0.04f).toInt())
            bmp.recycle()
            pendB = found.cutB; pendT = found.cutT
            if (found.items.isEmpty()) toast("ไม่พบข้อความในหน้านี้")
            // กรอบเดิมยังอยู่บนจอจนกว่าคำแปลใหม่จะพร้อม (ส่วนใหญ่มาจากแคช) แล้วสลับทีเดียว
            if (hide) { try { found.tr.await() } catch (e: CancellationException) { throw e } catch (e: Exception) { } }
            val old = List(container.childCount) { container.getChildAt(it) }
            addItems(found, 1f, 0f, 0f, true, old)
        } finally { busy = false; ui(false) }
    }

    /** แปลงพิกัดกรอบเดิมให้เป็นพิกัดหน้าจอ ณ ตอนนี้ (scale/translate ของ container -> 1/0) โดยกรอบไม่ขยับบนจอ */
    private fun rebase() {
        if (sc == 1f && tx == 0f && ty == 0f) return
        for (i in 0 until container.childCount) {
            val v = container.getChildAt(i); val p = v.layoutParams as FrameLayout.LayoutParams
            if (sc != 1f && v is TextView && v.textSize > 0f) v.setTextSize(TypedValue.COMPLEX_UNIT_PX, v.textSize * sc)
            val l = p.leftMargin * sc + tx; val t = p.topMargin * sc + ty
            p.width = max(1, (p.width * sc).toInt()); p.height = max(1, (p.height * sc).toInt())
            p.leftMargin = l.toInt(); p.topMargin = t.toInt()
            v.layoutParams = p
        }
    }

    private suspend fun onSettle() {
        if (!active) return
        if (busy) { settleJob = scope.launch { delay(250); onSettle() }; return }
        // ติดตามมาไกลแล้ว (>1.2 จอ) = ตำแหน่งอาจคลาดสะสม: สแกนใหม่เพื่อล็อกกรอบเข้ากับข้อความจริง
        if (lost || abs(sc - 1f) > 0.03f || pathSinceLock > H * 1.2f) { full(); return }
        if (abs(keeper.now().acc) >= H * 0.06f) strip() else prune()
    }

    /** OCR เฉพาะแถบใหม่ที่เลื่อนเข้ามา (ไม่ซ่อนโอเวอร์เลย์ เพราะแถบใหม่ยังไม่มีข้อความทับ) */
    private suspend fun strip() {
        if (busy || !active) return
        busy = true; ui(true)
        try {
            val snap = capture!!.snapshot(emptyList(), false)
            val ps = snap.pose
            if (ps.epoch != epoch) { snap.bmp.recycle(); return }
            val moved = ps.acc                       // ระยะเลื่อนสะสม ณ เฟรมของภาพนี้พอดี
            val margin = (H * 0.1f).toInt()
            var y0: Int; var y1: Int
            // บล็อกที่ OCR ครั้งก่อนเจอแต่ถูกขอบจอตัด: ตำแหน่งตอนนี้ = ตำแหน่งเดิม + ระยะเลื่อน ต้องให้แถบครอบทั้งก้อน
            // (เดิมใช้ margin คงที่ 10% ของจอ บล็อกที่โผล่เกินนั้นจะถูกขอบแถบตัดซ้ำ -> ไม่ถูกแปล หรือแปลได้ครึ่งเดียว)
            val pb = if (pendB >= 0) pendB + moved.toInt() else -1
            val pt = if (pendT >= 0) pendT + moved.toInt() else -1
            if (moved < 0) { y0 = max(0, H + moved.toInt() - margin); y1 = H; if (pb in 0 until H) y0 = min(y0, max(0, pb - 8)) }
            else { y0 = 0; y1 = min(H, moved.toInt() + margin); if (pt in 1..H) y1 = max(y1, min(H, pt + 8)) }
            if (y1 - y0 < 48) { snap.bmp.recycle(); return }
            val crop = Bitmap.createBitmap(snap.bmp, 0, y0, W, y1 - y0)
            // กรอบที่วางอยู่แล้ว (พิกัด ณ เฟรมที่จับ) แปลงเป็นพิกัดในแถบ แล้วให้ Ocr ข้าม
            // เดิมแถบใหม่ทับกรอบเก่า -> OCR อ่านข้อความไทยของเราเองแล้วสร้างกรอบซ้ำ
            val ex = ArrayList<Rect>()
            for (i in 0 until container.childCount) {
                val p = container.getChildAt(i).layoutParams as FrameLayout.LayoutParams
                val r = Rect((p.leftMargin * ps.s + ps.tx).toInt(), (p.topMargin * ps.s + ps.ty).toInt(),
                    ((p.leftMargin + p.width) * ps.s + ps.tx).toInt(), ((p.topMargin + p.height) * ps.s + ps.ty).toInt())
                r.offset(0, -y0)
                ex.add(r)
            }
            val found = Ocr.run(crop, scope, exclude = ex)
            crop.recycle(); snap.bmp.recycle()
            found.items.forEach { it.r.offset(0, y0) }
            // ขอบจอจริงเฉพาะด้านที่แถบครอบถึง ; ด้านที่ไม่ได้ครอบ ใช้ตำแหน่งที่เลื่อนตามมา
            pendB = if (y1 >= H) (if (found.cutB >= 0) y0 + found.cutB else -1) else (if (pb in 0 until H) pb else -1)
            pendT = if (y0 <= 0) found.cutT else (if (pt in 1..H) pt else -1)
            keeper.subAcc(moved)
            addItems(Found(found.items.filter { it.r.top >= H * 0.04f }, found.tr, found.cutB, found.cutT), ps.s, ps.tx, ps.ty, false)
            prune()
        } finally { busy = false; ui(false) }
    }

    /**
     * items อยู่ในพิกัดหน้าจอ ณ เวลา snapshot (s0,x0,y0) -> แปลงเป็น local; วางกรอบทันที แล้วเติมข้อความไทยเมื่อแปลเสร็จ
     *
     * กันกรอบซ้ำ: ข้อความต้นฉบับเดียวกัน + ทับกันแม้นิดเดียว / ทับกันเกินครึ่งของกรอบเล็ก / ซ้ำภายในชุดเดียวกัน
     */
    private suspend fun addItems(f: Found, s0: Float, x0: Float, y0: Float, whole: Boolean, replace: List<View>? = null) {
        val items = f.items
        if (whole) { statTotal = 0; statDone = 0 }
        if (!active || items.isEmpty()) { replace?.forEach { container.removeView(it) }; updateMask(true); return }
        val views = ArrayList<Pair<TextView, Item>>()
        val placed = ArrayList<RectF>()
        for (item in items) {
            val r = item.r
            val pd = item.pad
            val l = (r.left - pd - x0) / s0; val t = (r.top - pd - y0) / s0
            val w = (r.width() + 2 * pd) / s0; val h = (r.height() + 2 * pd) / s0
            if (w < 4f || h < 4f) continue
            val nr = RectF(l, t, l + w, t + h)
            val aNew = w * h
            var skip = false
            for (j in container.childCount - 1 downTo 0) {
                val cv = container.getChildAt(j)
                if (replace != null && replace.contains(cv)) continue   // กรอบเก่าที่กำลังจะถูกสลับออก ไม่นับเป็นตัวซ้อน
                val p = cv.layoutParams as FrameLayout.LayoutParams
                val er = RectF(p.leftMargin.toFloat(), p.topMargin.toFloat(), (p.leftMargin + p.width).toFloat(), (p.topMargin + p.height).toFloat())
                val ix = RectF(er)
                if (!ix.intersect(nr)) continue
                val ov = ix.width() * ix.height()
                val aOld = er.width() * er.height()
                // ข้อความต้นฉบับเดียวกัน + ทับกันนิดเดียว = กรอบเดิมที่ถูกสแกนซ้ำ (สาเหตุหลักของคำแปลซ้ำ)
                if (cv.tag == item.text && ov > 0.03f * min(aOld, aNew)) { skip = true; break }
                // ทับกันเกินครึ่งของกรอบเล็ก = กรอบเดียวกันแต่ตำแหน่งขยับ: แทนที่เมื่ออันใหม่ใหญ่กว่าเดิมชัด ๆ
                if (ov > 0.5f * min(aOld, aNew)) {
                    if (aNew > 1.25f * aOld) container.removeViewAt(j) else { skip = true; break }
                }
            }
            if (skip) continue
            for (pr in placed) {
                val ix = RectF(pr)
                if (!ix.intersect(nr)) continue
                if (ix.width() * ix.height() > 0.5f * min(pr.width() * pr.height(), aNew)) { skip = true; break }
            }
            if (skip) continue
            placed.add(nr)
            val persp3 = Prefs.perspective3d && item.persp > 0.10f && item.quadNorm != null
            val tv = makeTv(item.bg, item.ink, persp3)
            tv.tag = item.text
            applyPatch(tv, item.patch, w.toInt(), h.toInt())
            tv.visibility = View.INVISIBLE   // ยังไม่มีคำแปล: ไม่ให้กล่องเปล่าบังต้นฉบับ
            container.addView(tv, FrameLayout.LayoutParams(w.toInt(), h.toInt()).apply { leftMargin = l.toInt(); topMargin = t.toInt() })
            views.add(Pair(tv, item))
        }
        updateMask(true)
        statTotal += views.size
        // คำแปลเริ่มทำงานตั้งแต่ตอนหากรอบ ส่วนใหญ่จึงเสร็จแล้ว/ใกล้เสร็จตอนมาถึงตรงนี้
        val th = try { f.tr.await() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyMap<String, String?>() }
        val missing = ArrayList<Pair<TextView, Item>>()
        val ready = ArrayList<Triple<TextView, Item, String>>()
        for ((tv, item) in views) {
            val t = th[item.text]
            if (t.isNullOrBlank()) missing.add(Pair(tv, item)) else ready.add(Triple(tv, item, t))
        }
        // คำนวณขนาดตัวอักษรทุกกรอบพร้อมกันนอก main thread แล้ววางทีเดียว
        // whole = สลับทั้งหน้า: ไม่ต้อง fade-in (กรอบเก่าถูกเอาออกในเฟรมเดียวกัน ไม่งั้นเหมือนภาพกระพริบ)
        val fade = !whole
        val shown = coroutineScope { ready.map { (tv, item, t) -> async { place(tv, t, fade, item) } }.awaitAll() }
        statDone += shown.count { it }
        // สลับกรอบเก่าออกในเฟรมเดียวกับที่กรอบใหม่ขึ้น ไม่มีช่วงว่างให้เห็นต้นฉบับกะพริบ
        replace?.forEach { container.removeView(it) }
        updateMask(true)
        // งานที่ไม่ควรค้าง busy: ลองกรอบที่แปลไม่ได้ซ้ำ (ตัวแปลสำรอง) แล้วแทนที่
        scope.launch {
            if (missing.isNotEmpty()) {
                delay(1200)
                val again = Translator.translate(missing.map { it.second.text }.distinct(), strict = false, force = true)
                val map = missing.map { it.second.text }.distinct().zip(again).toMap()
                val fill = missing.mapNotNull { (tv, item) -> map[item.text]?.takeIf { it.isNotBlank() }?.let { Triple(tv, item, it) } }
                val got = coroutineScope { fill.map { (tv, item, t) -> async { place(tv, t, true, item) } }.awaitAll() }
                statDone += got.count { it }
            }
            // ยังไม่มีคำแปลจริง ๆ -> เอากรอบออกให้เห็นต้นฉบับ
            for ((tv, _) in views) if (tv.parent === container && tv.visibility != View.VISIBLE) container.removeView(tv)
            updateMask(true)
        }
    }

    private fun report() {
        val pct = if (statTotal == 0) 0 else statDone * 100 / statTotal
        toast("แปลแล้ว $statDone/$statTotal กรอบ ($pct%) • ตัวแปล: ${Translator.engine().ifEmpty { "-" }}")
    }

    /**
     * เขียนทับสามมิติ: เรนเดอร์คำแปลไทยลงภาพสี่เหลี่ยม แล้ว warp ผ่าน homography ผกผัน
     * ให้ตัวอักษรนอนบนระนาบเอียง/ลึกเดียวกับต้นฉบับ แล้วทับลงบนภาพ patch ที่ลบตัวเดิมแล้ว
     * คืน true ถ้าแสดงผลสำเร็จ (นับเป็นกรอบที่เพิ่งแสดงครั้งแรกเมื่อเดิมไม่ visible)
     */
    private suspend fun placePerspective(tv: TextView, item: Item, text: String, fade: Boolean, shownBefore: Boolean): Int {
        val lp = tv.layoutParams ?: return -1
        val w = lp.width; val h = lp.height
        if (w < 16 || h < 16) return -1
        val q = item.quadNorm ?: return -1
        fun qlen(a: Int, b: Int): Float {
            val dx = (q[b * 2] - q[a * 2]) * w; val dy = (q[b * 2 + 1] - q[a * 2 + 1]) * h
            return sqrt(dx * dx + dy * dy)
        }
        val rectW = (((qlen(0, 1) + qlen(3, 2)) / 2f).roundToInt()).coerceAtLeast(16)
        val rectH = (((qlen(0, 3) + qlen(1, 2)) / 2f).roundToInt()).coerceAtLeast(12)
        val ink = inkColor(item.bg, item.ink)
        val warped: Bitmap = withContext(Dispatchers.Default) {
            val dm = resources.displayMetrics
            val lo = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 6f, dm)
            val hi = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, Prefs.maxSp * Prefs.fontScale / 100f, dm)
            val fontPx = fitPx(text, rectW, rectH, Prefs.bold, lo, hi)
            val textBmp = Bitmap.createBitmap(rectW, rectH, Bitmap.Config.ARGB_8888)
            val tc = Canvas(textBmp)
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
            paint.textSize = fontPx
            if (Prefs.bold) paint.typeface = Typeface.DEFAULT_BOLD
            paint.color = ink
            if (Prefs.outline) paint.setShadowLayer(3.5f, 0f, 0f, if (luma(ink) < 128) Color.WHITE else Color.BLACK)
            val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, rectW - 8)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
            val dxOff = 4f
            val dyOff = ((rectH - layout.height) / 2).toFloat().coerceAtLeast(0f)
            tc.save()
            tc.translate(dxOff, dyOff)
            layout.draw(tc)
            tc.restore()
            val srcPx = IntArray(rectW * rectH)
            textBmp.getPixels(srcPx, 0, rectW, 0, 0, rectW, rectH)
            textBmp.recycle()
            // homography: พิกัด patch (normalize) -> พิกัดภาพตัวอักษร (unit)
            val unit = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
            val hinv = Scan.solveHomography(q, unit)
            val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val outPx = IntArray(w * h)
            for (oy in 0 until h) {
                val ny = (oy + 0.5) / h
                for (ox in 0 until w) {
                    val nx = (ox + 0.5) / w
                    val (uu, vv) = Scan.applyHomography(hinv, nx, ny)
                    val sx = uu * rectW - 0.5; val sy = vv * rectH - 0.5
                    val x0 = floor(sx).toInt(); val y0 = floor(sy).toInt()
                    val fx = (sx - x0).toFloat(); val fy = (sy - y0).toFloat()
                    var a = 0f; var r = 0f; var gg = 0f; var bb = 0f
                    for (dy in 0..1) for (dx in 0..1) {
                        val px = x0 + dx; val py = y0 + dy
                        if (px !in 0 until rectW || py !in 0 until rectH) continue
                        val wt = (if (dx == 0) 1f - fx else fx) * (if (dy == 0) 1f - fy else fy)
                        if (wt <= 0f) continue
                        val c = srcPx[py * rectW + px]
                        a += ((c shr 24) and 255) * wt
                        r += ((c shr 16) and 255) * wt
                        gg += ((c shr 8) and 255) * wt
                        bb += (c and 255) * wt
                    }
                    outPx[oy * w + ox] = (a.roundToInt().coerceIn(0, 255) shl 24) or
                        (r.roundToInt().coerceIn(0, 255) shl 16) or (gg.roundToInt().coerceIn(0, 255) shl 8) or bb.roundToInt().coerceIn(0, 255)
                }
            }
            outBmp.setPixels(outPx, 0, w, 0, 0, w, h)
            outBmp
        }
        if (tv.parent !== container) { warped.recycle(); return -1 }
        // ทับลงบนภาพพื้นหลังตั้งต้น (patch ที่ลบตัวอักษรแล้ว) — เก็บ base ไว้ที่ tag เพื่อไม่ให้รอบอัปเดตซ้อนทับข้อความเก่า
        val saved = tv.getTag(R.id.overlay_base) as? Bitmap
        val base = saved?.takeIf { !it.isRecycled } ?: (tv.background as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (base == null || base.isRecycled) { warped.recycle(); return -1 }
        if (saved == null) tv.setTag(R.id.overlay_base, base)
        val comp = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
        val cc = Canvas(comp)
        cc.drawBitmap(base, 0f, 0f, null)
        cc.drawBitmap(warped, null, Rect(0, 0, comp.width, comp.height), Paint(Paint.FILTER_BITMAP_FLAG))
        warped.recycle()
        tv.background = android.graphics.drawable.BitmapDrawable(resources, comp).apply { isFilterBitmap = false }
        tv.text = text
        if (shownBefore) return 0
        if (fade) {
            tv.alpha = 0f; tv.visibility = View.VISIBLE
            tv.animate().alpha(1f).setDuration(130).start()
        } else { tv.alpha = 1f; tv.visibility = View.VISIBLE }
        return 1
    }

    /** ขนาดตัวอักษร (px) ใหญ่ที่สุดที่ข้อความพอดีกรอบ w×h — ทำบน thread พื้นหลัง ไม่แตะ View */
    private fun fitPx(text: String, w: Int, h: Int, bold: Boolean, lo0: Float, hi0: Float): Float {
        val aw = max(1, w - 8); val ah = max(1, h - 4)   // หัก padding (4,2,4,2) ของ makeTv
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG)
        if (bold) p.typeface = Typeface.DEFAULT_BOLD
        fun fits(s: Float): Boolean {
            p.textSize = s
            val l = StaticLayout.Builder.obtain(text, 0, text.length, p, aw)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
            return l.height <= ah
        }
        if (fits(hi0)) return hi0
        if (!fits(lo0)) return lo0
        var lo = lo0; var hi = hi0
        while (hi - lo > 0.75f) { val m = (lo + hi) / 2f; if (fits(m)) lo = m else hi = m }
        return lo
    }

    /** ใส่คำแปลลงกรอบ: คำนวณขนาดนอก main thread แล้วค่อยตั้งค่า + fade-in นุ่ม ๆ ; คืน true ถ้ากรอบนี้เพิ่งถูกแสดงครั้งแรก
     *  บล็อกเปอร์สเปกทีฟ (persp>0.10) และเปิดโหมด 3 มิติ: warp คำแปลลงระนาบเดียวกับต้นฉบับแทนข้อความแบน */
    private suspend fun place(tv: TextView, text: String, fade: Boolean = true, item: Item? = null): Boolean {
        if (tv.parent !== container) return false
        val shown = tv.visibility == View.VISIBLE
        if (shown && tv.text.toString() == text) return false
        if (item != null && Prefs.perspective3d && item.persp > 0.10f && item.quadNorm != null) {
            val pr = placePerspective(tv, item, text, fade, shown)
            if (pr >= 0) return pr == 1
            // warp ไม่สำเร็จ -> คืนพื้นหลัง/สีข้อความปกติแล้วตกไปวางแบบแบนด้านล่าง (ไม่ให้ข้อความ warp เก่าซ้อนอยู่)
            val base = tv.getTag(R.id.overlay_base) as? Bitmap
            if (base != null && !base.isRecycled) {
                tv.background = android.graphics.drawable.BitmapDrawable(resources, base).apply { isFilterBitmap = false }
            }
            tv.setTextColor(inkColor(item.bg, item.ink))
        }
        val lp = tv.layoutParams; val w = lp.width; val h = lp.height; val bold = Prefs.bold
        val dm = resources.displayMetrics
        val lo = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 6f, dm)
        val hi = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, Prefs.maxSp * Prefs.fontScale / 100f, dm)
        val px = withContext(Dispatchers.Default) { fitPx(text, w, h, bold, lo, hi) }
        if (tv.parent !== container) return false
        tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, px)
        tv.text = text
        if (shown) return false
        if (fade) {
            tv.alpha = 0f; tv.visibility = View.VISIBLE
            tv.animate().alpha(1f).setDuration(130).start()
        } else { tv.alpha = 1f; tv.visibility = View.VISIBLE }
        return true
    }

    private fun luma(c: Int) = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)

    private fun inkColor(bg: Int, ink: Int): Int {
        val il = luma(ink); val bl = luma(bg)
        return if (abs(il - bl) < 45) (if (bl > 140) Color.BLACK else Color.WHITE) else ink
    }

    /**
     * พื้นหลัง: ถ้ามี patch (ภาพที่ลบตัวอักษรเดิมแล้ว) ใช้ภาพนั้น ไม่งั้นใช้สีพื้นทึบ bg
     * สีตัวอักษรใช้สีเดิมของต้นฉบับ + ขอบสีตรงข้าม เพื่อให้หน้าตาเหมือนหนังสือและอ่านง่ายบนพื้นลายการ์ตูน
     */
    private fun makeTv(bg: Int, ink: Int = 0, persp3: Boolean = false) = TextView(this).apply {
        gravity = Gravity.CENTER; setPadding(4, 2, 4, 2)
        val tc = inkColor(bg, ink)
        setTextColor(if (persp3) Color.TRANSPARENT else tc)
        if (Prefs.outline) setShadowLayer(3.5f, 0f, 0f, if (luma(tc) < 128) Color.WHITE else Color.BLACK)
        background = GradientDrawable().apply { setColor(Color.rgb(Color.red(bg), Color.green(bg), Color.blue(bg))); cornerRadius = 10f }
        breakStrategy = Layout.BREAK_STRATEGY_BALANCED       // ตัดบรรทัดให้สมดุลเหมือนในกรอบคำพูด
        hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE
        if (Prefs.bold) typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)   // ขนาดจริงคำนวณใน place()
    }

    /**
     * ย่อภาพพื้นหลังให้เท่าขนาดวิว "ครั้งเดียว" แล้ววาดแบบ 1:1
     * เดิม BitmapDrawable สเกลภาพใหม่ทุกเฟรมที่วาด (กรอบละหลายล้านพิกเซล) ทำให้เลื่อนแล้วสะดุด
     */
    private fun applyPatch(tv: TextView, patch: Bitmap?, w: Int, h: Int) {
        if (patch == null) return
        val pw = max(1, w); val ph = max(1, h)
        val bmp = if (patch.width != pw || patch.height != ph)
            Bitmap.createScaledBitmap(patch, pw, ph, true).also { patch.recycle() } else patch
        tv.background = android.graphics.drawable.BitmapDrawable(resources, bmp).apply { isFilterBitmap = false }
    }

    private fun prune() {
        for (i in container.childCount - 1 downTo 0) {
            val p = container.getChildAt(i).layoutParams as FrameLayout.LayoutParams
            val top = p.topMargin * sc + ty; val bot = top + p.height * sc
            if (bot < -H || top > 2 * H) container.removeViewAt(i)
        }
        updateMask()
    }

    private fun ui(b: Boolean) { busyUi = b; refreshBtn() }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        stopping = true
        running = false; notifyTile()
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        runCatching { dismissMenu() }
        Translator.close()
        capture?.release(); capture = null
        projCb?.let { cb -> runCatching { proj?.unregisterCallback(cb) } }
        runCatching { proj?.stop() }; proj = null
        runCatching { wm.removeView(layer) }; runCatching { wm.removeView(btn) }
        super.onDestroy()
    }
}
