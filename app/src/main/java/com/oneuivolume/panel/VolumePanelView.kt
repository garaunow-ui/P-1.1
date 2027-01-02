package com.oneuivolume.panel

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.Toast
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.roundToInt

/**
 * Panel volume compact: [bar utama] + tombol perluas di bawahnya.
 * Saat diperluas: semua bar keluar, dan tombol DND muncul di samping tombol perluas.
 * 4 style x 5 tema warna x 8 animasi buka. Ukuran mengikuti layar (tegak / miring terpisah).
 * Layar miring: bar mendatar bertumpuk (bisa dipilih tetap tegak di pengaturan).
 * Tidak memanggil sistem audio di thread UI.
 */
class VolumePanelView(
    context: Context,
    private val streams: List<StreamDef>,
    private val right: Boolean,
    private val prefs: Prefs,
    private val screenW: Int,
    private val screenH: Int,
    val slim: Boolean,                  // bar ramping (muncul dari tombol volume fisik)
    private val request: (stream: Int, level: Int) -> Unit
) : FrameLayout(context) {

    var onActivity: (() -> Unit)? = null
    var onTouching: ((Boolean) -> Unit)? = null
    var onDismissRequest: (() -> Unit)? = null
    var onReconcile: (() -> Unit)? = null           // minta service membaca ulang level (di thread lain)
    var onExpandRequest: (() -> Unit)? = null       // panel ramping minta diganti panel penuh
    val primaryStream: Int get() = streams[0].stream
    var isLeaving = false
        private set

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val nm = context.getSystemService(NotificationManager::class.java)
    private val style = Styles.get(prefs.style)
    private val theme = Themes.resolve(prefs)
    private val glassCard = theme.glass && style.cardVisible
    private val lite = Power.lite(prefs)
    private val opacity = (prefs.panelOpacityPct / 100f).coerceIn(0.3f, 1f)
    // bar ramping terlalu sempit untuk angka persen
    private val showPct = !slim && when (prefs.percentMode) { 1 -> true; 2 -> false; else -> style.percent }
    private val clickOn = prefs.clickSound

    // ---- ukuran adaptif (mengikuti layar) ----
    private val dm = context.resources.displayMetrics
    private val landscape = screenW > screenH
    private val shortDp = minOf(screenW, screenH) / dm.density
    // skala dasar mengikuti sisi pendek layar, lalu dikali pengaturan user (tegak / miring terpisah)
    private val ui = (shortDp / 360f).coerceIn(0.85f, 1.3f) *
        ((if (landscape) prefs.panelScaleLandPct else prefs.panelScalePct) / 100f)
    private val capFrac = if (landscape) 0.74f else 0.62f      // batas tinggi panel terhadap tinggi layar
    private fun u(v: Float): Int = (v * dm.density * ui).roundToInt()

    private val n = streams.size
    private val pad = u(if (slim) minOf(style.pad, 5f) else style.pad)
    private val gap = u(style.gap)
    private val edgeM = u(6f)
    private val vM = u(8f)
    private val overshoot = u(18f)
    private val btnSize = u(if (slim) 22f else 30f)
    private val btnGap = u(4f)
    private val bottomPad = u(4f)

    // ---- orientasi: miring = bar mendatar, tegak = bar berdiri ----
    private val horizontal = landscape && prefs.landLayout == 0

    // ukuran sisi pendek bar: semua bar harus muat di layar
    private val barW = if (slim) {
        u(style.barW * 0.45f).coerceAtLeast(u(14f))
    } else if (horizontal) {
        minOf(u(style.barW), ((screenH * 0.9f).toInt() - 2 * vM - 2 * pad - (n - 1) * gap) / n)
            .coerceAtLeast(u(22f))
    } else {
        minOf(u(style.barW), (screenW - edgeM - overshoot - 2 * pad - (n - 1) * gap) / n)
            .coerceAtLeast(u(22f))
    }
    // ukuran sisi panjang bar dibatasi terhadap layar
    private val barH = if (horizontal) {
        minOf(u(style.barH * 1.35f), (screenW * 0.4f).toInt()).coerceAtLeast(u(120f))
    } else {
        minOf(
            u(style.barH),
            (screenH * capFrac).toInt() - (2 * vM + pad + btnGap + btnSize + bottomPad)
        ).coerceAtLeast(u(72f))
    }
    private val barTop = vM + pad

    private val stackW = 2 * pad + n * barW + (n - 1) * gap                 // bar berjejer / bertumpuk
    private val collapsedW = if (horizontal) pad + barH + btnGap + btnSize + bottomPad else 2 * pad + barW
    private val expandedW = if (horizontal || slim) collapsedW else stackW
    private val collapsedH = if (horizontal) 2 * pad + barW else pad + barH + btnGap + btnSize + bottomPad
    private val cardH = if (horizontal && !slim) stackW else collapsedH              // tinggi kartu saat penuh
    val panelWidth = expandedW + edgeM + overshoot
    val panelHeight = cardH + 2 * vM
    private val cardLeft = if (right) panelWidth - edgeM - collapsedW else edgeM
    private val primaryX = when {
        horizontal -> if (right) cardLeft + bottomPad + btnSize + btnGap else cardLeft + pad
        right -> panelWidth - edgeM - pad - barW
        else -> edgeM + pad
    }
    private fun barX(i: Int) = if (right) primaryX - i * (barW + gap) else primaryX + i * (barW + gap)
    private fun barY(i: Int) = barTop + i * (barW + gap)                    // hanya mode mendatar
    private val radius = minOf(u(style.cardRadius).toFloat(), minOf(collapsedW, collapsedH) / 2f)

    // ---- cat kartu (dibuat sekali, tanpa alokasi di onDraw) ----
    private val aa = Paint.ANTI_ALIAS_FLAG
    private val basePaint = Paint(aa).apply { color = theme.card }
    private val cardR = RectF()

    // ---- efek Liquid Glass ----
    private val glowPaint = Paint(aa)
    private val sheenPaint = Paint(aa)
    private val shadePaint = Paint(aa)
    private val sheenMatrix = Matrix()
    private var sheenShader: LinearGradient? = null

    private val bars: List<VolumeBar> = streams.map {
        VolumeBar(context, it, theme, style, showPct, horizontal, slim).apply { haptic = prefs.haptic }
    }
    private val more = MoreButton(
        context, theme, !style.cardVisible, style.chevron,
        // panah menunjuk ke arah panel akan melebar (bawah saat mendatar)
        when { !style.chevron -> 0f; horizontal -> -90f; right -> 0f; else -> 180f }
    )
    private val dndBtn = DndButton(
        context, theme, if (style.moon) R.drawable.ic_moon else R.drawable.ic_dnd, theme.glass || style.glassBars
    )
    private val maxVol = IntArray(n) {
        val s = streams[it].stream
        if (s in 0..5 && AudioState.max[s] > 0) AudioState.max[s] else audio.getStreamMaxVolume(s)
    }
    private val lastReq = IntArray(n) { -1 }
    private val lastReqTime = LongArray(n)
    private val savedVolume = HashMap<Int, Int>()

    private var touchCount = 0
    private var refreshPending = false
    private var lastWarn = 0L
    private var dndOn = false

    var expanded = false
        private set
    private var expandP = 0f
    private var appear = 0f
    private var outAnim: ValueAnimator? = null

    private val expandSpring = SpringAnimation(FloatValueHolder(0f))
        .setSpring(SpringForce().setStiffness(style.expandStiffness).setDampingRatio(style.expandDamping))
        .also {
            it.addUpdateListener { _, v, _ -> applyExpand(v / 1000f) }
            it.addEndListener { _, canceled, _, _ ->
                if (!canceled) bars.forEach { b -> b.setLayerType(LAYER_TYPE_NONE, null) }
            }
        }

    // ---- animasi buka kartu: 0 Pegas, 1 Fade lembut, 2 Geser, 3 Pop, 4 Cair, 5 Halus, 6 Susun, 7 Lentur, 8 Jatuh, 9 Ayun, 10 Zoom ----
    private val animType = prefs.openAnim.coerceIn(0, 10)
    private val aStiff = when (animType) {
        1 -> 520f; 2 -> 430f; 3 -> 380f; 4 -> 300f; 5 -> 320f; 6 -> 240f; 7 -> 360f; 8 -> 340f; 9 -> 300f; 10 -> 420f; else -> style.appearStiffness
    }
    private val aDamp = when (animType) {
        1 -> 1.0f; 2 -> 0.95f; 3 -> 0.56f; 4 -> 0.62f; 5 -> 1.0f; 6 -> 0.9f; 7 -> 0.62f; 8 -> 0.6f; 9 -> 0.55f; 10 -> 0.88f; else -> style.appearDamping
    }

    private val appearHolder = FloatValueHolder(0f)
    private val appearSpring = SpringAnimation(appearHolder)
        .setSpring(SpringForce().setStiffness(aStiff).setDampingRatio(aDamp))
        .also { it.addUpdateListener { _, v, _ -> applyAppear(v / 1000f) } }

    /**
     * Fade tanpa buffer offscreen per frame: geser / skala / alpha cukup diolah GPU
     * dari gambar yang sudah direkam (lebih mulus dan lebih irit).
     */
    override fun hasOverlappingRendering() = false

    private fun pressFx(v: View) {
        v.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.86f).scaleY(0.86f).setDuration(90).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    view.animate().scaleX(1f).scaleY(1f).setDuration(180).start()
            }
            false
        }
    }

    init {
        setWillNotDraw(false)
        clipChildren = false

        if (glassCard) {
            val w = panelWidth.toFloat()
            val h = panelHeight.toFloat()
            // pantulan diagonal (digeser saat animasi -> terasa "cair")
            sheenShader = LinearGradient(
                -w, 0f, w * 2f, h,
                intArrayOf(0x00FFFFFF, 0x00FFFFFF, 0x44FFFFFF, 0x00FFFFFF, 0x1CFFFFFF, 0x00FFFFFF),
                floatArrayOf(0f, 0.30f, 0.42f, 0.55f, 0.72f, 1f), Shader.TileMode.CLAMP
            )
            sheenPaint.shader = sheenShader
            glowPaint.shader = RadialGradient(
                w * 0.28f, h * 0.06f, w * 0.95f,
                intArrayOf(0x55FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 1f), Shader.TileMode.CLAMP
            )
            shadePaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x00000000, 0x00000000, 0x30000000), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
            )
        }

        bars.forEachIndexed { i, b ->
            b.onUserChange = { lvl -> requestVol(i, lvl); onActivity?.invoke() }
            b.onIconTap = { if (clickOn) Click.play(); toggleMute(i); onActivity?.invoke() }
            b.onHold = { toggleMute(i); onActivity?.invoke() }
            b.onTouching = { t ->
                touchCount = (touchCount + if (t) 1 else -1).coerceAtLeast(0)
                onTouching?.invoke(touchCount > 0)
                if (!t && touchCount == 0) refreshSoon(260)
            }
            addView(b)
        }

        more.setOnClickListener {
            if (clickOn) Click.play()
            if (slim) onExpandRequest?.invoke() else toggleExpand()
        }
        pressFx(more)
        addView(more)

        dndBtn.setOnClickListener { toggleDnd() }
        dndBtn.setOnLongClickListener { toggleVibrate(); true }
        more.setOnLongClickListener { openSettings(); true }
        pressFx(dndBtn)
        addView(dndBtn)

        applyExpand(0f)
        applyAppear(0f)
    }

    // ---- layout manual ----
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val long = MeasureSpec.makeMeasureSpec(barH, MeasureSpec.EXACTLY)
        val short = MeasureSpec.makeMeasureSpec(barW, MeasureSpec.EXACTLY)
        bars.forEach { if (horizontal) it.measure(long, short) else it.measure(short, long) }
        val b = MeasureSpec.makeMeasureSpec(btnSize, MeasureSpec.EXACTLY)
        more.measure(b, b)
        dndBtn.measure(b, b)
        setMeasuredDimension(panelWidth, panelHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (horizontal) {
            bars.forEachIndexed { i, bar -> val y = barY(i); bar.layout(primaryX, y, primaryX + barH, y + barW) }
            // tombol di ujung bar yang menghadap tengah layar; DND di baris kedua
            val bx = if (right) cardLeft + bottomPad else primaryX + barH + btnGap
            val my = barTop + (barW - btnSize) / 2
            more.layout(bx, my, bx + btnSize, my + btnSize)
            val dy = barY(1) + (barW - btnSize) / 2
            dndBtn.layout(bx, dy, bx + btnSize, dy + btnSize)
        } else {
            bars.forEachIndexed { i, bar -> val x = barX(i); bar.layout(x, barTop, x + barW, barTop + barH) }
            val by = barTop + barH + btnGap
            val mx = primaryX + (barW - btnSize) / 2
            more.layout(mx, by, mx + btnSize, by + btnSize)
            val dx = barX(1) + (barW - btnSize) / 2
            dndBtn.layout(dx, by, dx + btnSize, by + btnSize)
        }
        // Pop dan Susun membesar dari tengah kartu; animasi lain dari sisi layar
        val centered = animType == 3 || animType == 6 || animType == 7 || animType == 10
        pivotX = when {
            centered -> if (right) panelWidth - edgeM - collapsedW / 2f else edgeM + collapsedW / 2f
            right -> panelWidth.toFloat()
            else -> 0f
        }
        pivotY = if (horizontal) vM + collapsedH / 2f else panelHeight / 2f
    }

    private fun cardRect(p: Float, out: RectF) {
        val cw = collapsedW + (expandedW - collapsedW) * p
        val ch = collapsedH + (cardH - collapsedH) * p
        val top = vM.toFloat()
        if (right) out.set(panelWidth - edgeM - cw, top, (panelWidth - edgeM).toFloat(), top + ch)
        else out.set(edgeM.toFloat(), top, edgeM + cw, top + ch)
    }

    override fun onDraw(canvas: Canvas) {
        if (!style.cardVisible) return          // gaya iOS: tiap bar berdiri sendiri
        cardRect(expandP.coerceAtLeast(0f), cardR)
        canvas.drawRoundRect(cardR, radius, radius, basePaint)
        if (glassCard) {
            canvas.drawRoundRect(cardR, radius, radius, glowPaint)
            canvas.drawRoundRect(cardR, radius, radius, sheenPaint)
            canvas.drawRoundRect(cardR, radius, radius, shadePaint)
        }
    }

    // ---- animasi ----
    private fun updateSheen() {
        val sh = sheenShader ?: return
        if (lite) return
        val dx = expandP.coerceIn(0f, 1f) * 0.5f * panelWidth * (if (right) -1f else 1f)
        sheenMatrix.setTranslate(dx, 0f)
        sh.setLocalMatrix(sheenMatrix)
        sheenPaint.shader = sh
    }

    private fun applyExpand(p: Float) {
        expandP = p
        val denom = 1f - (n - 2) * 0.04f
        for (i in 1 until n) {
            val b = bars[i]
            val t = ((p - (i - 1) * 0.04f) / denom).coerceIn(0f, 1f)
            b.alpha = t
            val vis = if (t < 0.01f) View.INVISIBLE else View.VISIBLE
            if (b.visibility != vis) b.visibility = vis
            val grow = 0.82f + 0.18f * p.coerceIn(0f, 1f)
            if (horizontal) {
                b.translationY = (barTop - barY(i)) * (1f - p)
                b.scaleX = grow
            } else {
                b.translationX = (primaryX - barX(i)) * (1f - p)
                b.scaleY = grow
            }
        }
        // tombol DND hanya terlihat saat panel diperluas (tampilan ringkas tetap bersih)
        val dt = ((p - 0.12f) / 0.8f).coerceIn(0f, 1f)
        dndBtn.alpha = dt
        val dv = if (dt < 0.01f) View.INVISIBLE else View.VISIBLE
        if (dndBtn.visibility != dv) dndBtn.visibility = dv
        if (horizontal) dndBtn.translationY = (barTop - barY(1)) * (1f - p)
        else dndBtn.translationX = (primaryX - barX(1)) * (1f - p)

        more.setProgress(p)
        if (animType == 6) stagger(appear)
        updateSheen()
        invalidate()
    }

    /** Animasi Susun: isi kartu menyusul satu per satu setelah kartunya muncul. */
    private fun stagger(a: Float) {
        val rise = u(30f).toFloat()
        fun part(v: View, order: Int, base: Float) {
            val delay = 0.07f * order
            val t = ((a - delay) / (1f - delay)).coerceAtMost(1.05f)
            v.translationY = base + (1f - t) * rise
        }
        bars.forEachIndexed { i, b ->
            part(b, i, if (horizontal) (barTop - barY(i)) * (1f - expandP) else 0f)
        }
        part(more, 2, 0f)
        part(dndBtn, 3, if (horizontal) (barTop - barY(1)) * (1f - expandP) else 0f)
    }

    private fun applyAppear(a: Float) {
        appear = a
        val dir = if (right) 1 else -1
        var al: Float
        var tx = 0f
        var sx = 1f
        var sy = 1f
        var ty = 0f
        var rot = 0f
        when (animType) {
            1 -> { al = a; sx = 0.96f + 0.04f * a; sy = sx }                                   // Fade lembut
            2 -> { al = a * 3f; tx = (1f - a) * panelWidth * 0.5f * dir }                        // Geser dari tepi layar
            3 -> { al = a * 2f; sx = 0.55f + 0.45f * a; sy = sx }                                // Pop (membal dari tengah)
            4 -> { al = a * 1.8f; tx = (1f - a) * u(18f) * dir; sx = 0.35f + 0.65f * a; sy = 0.9f + 0.1f * a }   // Cair
            5 -> { al = a * 2f; tx = (1f - a) * u(72f) * dir; sx = 0.94f + 0.06f * a; sy = sx }     // Halus
            6 -> { al = a * 2.2f; sx = 0.92f + 0.08f * a; sy = 0.86f + 0.14f * a }                   // Susun
            7 -> { al = a * 2f; tx = (1f - a) * u(24f) * dir; sx = 1.18f - 0.18f * a; sy = 0.6f + 0.4f * a }   // Lentur
            8 -> { al = a * 2.5f; ty = (a - 1f) * u(90f) }                                            // Jatuh dari atas
            9 -> { al = a * 2f; tx = (1f - a) * u(40f) * dir; rot = (1f - a) * 14f * dir }             // Ayun
            10 -> { al = a * 1.8f; sx = 1.3f - 0.3f * a; sy = sx }                                    // Zoom mengecil
            else -> { al = a * 1.6f; tx = (1f - a) * u(48f) * dir; sx = 0.88f + 0.12f * a; sy = sx }            // Pegas
        }
        alpha = al.coerceIn(0f, 1f) * opacity
        translationX = tx
        translationY = ty
        rotation = rot
        scaleX = sx; scaleY = sy
        if (animType == 6) stagger(a)
    }

    private fun springIn(from: Float) {
        appearSpring.cancel()
        appearHolder.value = from * 1000f
        appearSpring.spring.setStiffness(aStiff).setDampingRatio(aDamp)
        appearSpring.animateToFinalPosition(1000f)
    }

    /** Tampil penuh tanpa animasi buka (dipakai saat panel ramping berubah jadi panel penuh). */
    fun showImmediately() {
        appearSpring.cancel()
        appearHolder.value = 1000f
        applyAppear(1f)
    }

    fun animateIn() {
        applyAppear(0f)
        springIn(0f)
        if (prefs.openFill) bars.forEach { it.replayFill() }   // isi bar naik saat dibuka
    }

    /** Keluar dengan animasi singkat yang pasti selesai (tanpa loncatan / frame sisa). */
    fun animateOut(onDone: () -> Unit) {
        if (isLeaving) return
        isLeaving = true
        appearSpring.cancel()
        val from = appear.coerceAtLeast(0f)
        var cancelled = false
        outAnim = ValueAnimator.ofFloat(from, 0f).apply {
            duration = (160 + 60 * from.coerceAtMost(1f)).toLong()
            interpolator = PathInterpolator(0.4f, 0f, 1f, 1f)
            addUpdateListener { applyAppear(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        this@VolumePanelView.visibility = View.INVISIBLE
                        onDone()
                    }
                }
            })
            start()
        }
    }

    /** Dipicu lagi saat sedang menghilang: balik masuk dari posisi sekarang. */
    fun cancelLeave() {
        if (!isLeaving) return
        outAnim?.cancel(); outAnim = null
        isLeaving = false
        springIn(appear)
    }

    /** Kembalikan keadaan diperluas tanpa animasi (dipakai setelah layar diputar). */
    fun expandNow() {
        expanded = true
        applyExpand(1f)
        // posisi awal pegas disamakan supaya menutupnya tetap beranimasi
        expandSpring.setStartValue(1000f)
    }

    fun toggleExpand() {
        expanded = !expanded
        bars.forEach { it.setLayerType(LAYER_TYPE_HARDWARE, null) }
        expandSpring.animateToFinalPosition(if (expanded) 1000f else 0f)
        onActivity?.invoke()
    }

    // ---- DND ----
    private fun syncDnd(animate: Boolean) {
        val on = AudioState.dnd
        if (on != dndOn) { dndOn = on; dndBtn.setActive(on, animate) }
    }

    private fun toggleDnd() {
        onActivity?.invoke()
        if (!nm.isNotificationPolicyAccessGranted) {
            Toast.makeText(context, "Beri akses Jangan Ganggu dulu untuk app ini", Toast.LENGTH_LONG).show()
            try {
                context.startActivity(
                    Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) { }
            onDismissRequest?.invoke()
            return
        }
        val turnOn = !dndOn
        dndOn = turnOn
        AudioState.dnd = turnOn
        dndBtn.setActive(turnOn, true)
        val filter = if (turnOn) NotificationManager.INTERRUPTION_FILTER_PRIORITY
        else NotificationManager.INTERRUPTION_FILTER_ALL
        // urutan diatur supaya bunyi klik tidak ikut dibungkam oleh DND
        if (turnOn) {
            if (clickOn) Click.play()
            postDelayed({ setFilter(filter) }, 140)
        } else {
            setFilter(filter)
            if (clickOn) postDelayed({ Click.play() }, 120)
        }
        refreshSoon(450)
    }

    private fun setFilter(f: Int) {
        try { nm.setInterruptionFilter(f) } catch (e: SecurityException) { }
    }

    // ---- volume ----
    /** Terapkan level dari cache AudioState (tanpa panggilan ke sistem audio). */
    fun applyState(animate: Boolean) {
        syncDnd(animate)
        if (touchCount > 0) return
        val now = SystemClock.uptimeMillis()
        bars.forEachIndexed { i, b ->
            if (now - lastReqTime[i] < 300) return@forEachIndexed   // baru saja diubah user, tunggu hasil penulisan
            val s = streams[i].stream
            var lv = if (s in 0..5) AudioState.levels[s] else -1
            if (lv < 0) {                                           // belum ada di cache (jarang)
                lv = audio.getStreamVolume(s)
                if (s in 0..5) AudioState.levels[s] = lv
            }
            b.setLevel(lv, maxVol[i], animate)
        }
    }

    /** Update satu bar dari nilai yang sudah diketahui. */
    fun updateStream(stream: Int, level: Int) {
        val i = streams.indexOfFirst { it.stream == stream }
        if (i < 0 || bars[i].isDragging) return
        if (SystemClock.uptimeMillis() - lastReqTime[i] < 350) return
        bars[i].setLevel(level, maxVol[i])
    }

    /** Gabungkan banyak pemicu sinkronisasi jadi satu (dikerjakan service di thread lain). */
    fun refreshSoon(delayMs: Long = 60) {
        if (refreshPending) return
        refreshPending = true
        postDelayed({ refreshPending = false; onReconcile?.invoke() }, delayMs)
    }

    private fun requestVol(i: Int, lvl: Int) {
        lastReq[i] = lvl
        lastReqTime[i] = SystemClock.uptimeMillis()
        request(streams[i].stream, lvl)
    }

    /** Hasil penulisan dari thread penulis. */
    fun onWriteResult(stream: Int, res: Int, req: Int) {
        val i = streams.indexOfFirst { it.stream == stream }
        if (i < 0 || req != lastReq[i]) return          // hasil lama, abaikan
        lastReqTime[i] = 0L
        val bar = bars[i]
        if (!bar.isDragging) bar.setLevel(res, maxVol[i])
        if (stream != AudioManager.STREAM_VOICE_CALL && res != req.coerceIn(0, maxVol[i])) {
            val now = SystemClock.uptimeMillis()
            if (now - lastWarn > 2500) {
                lastWarn = now
                Toast.makeText(context, "Sistem menolak ubah volume ini. Coba beri akses Jangan Ganggu di app.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Tekan lama tombol DND: pindah Getar <-> Dering. */
    private fun toggleVibrate() {
        onActivity?.invoke()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        try {
            val vib = am.ringerMode != android.media.AudioManager.RINGER_MODE_VIBRATE
            am.ringerMode = if (vib) android.media.AudioManager.RINGER_MODE_VIBRATE
            else android.media.AudioManager.RINGER_MODE_NORMAL
            Toast.makeText(context, if (vib) "Mode getar" else "Mode dering", Toast.LENGTH_SHORT).show()
            refreshSoon(200)
        } catch (e: SecurityException) {
            Toast.makeText(context, "Beri akses Jangan Ganggu dulu untuk app ini", Toast.LENGTH_LONG).show()
        }
    }

    /** Tekan lama tombol titik tiga / panah: buka pengaturan app. */
    private fun openSettings() {
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        onDismissRequest?.invoke()
    }

    private fun toggleMute(i: Int) {
        val stream = streams[i].stream
        val cur = bars[i].level
        val target = if (cur > 0) {
            savedVolume[stream] = cur; 0
        } else {
            savedVolume[stream] ?: (maxVol[i] / 2).coerceAtLeast(1)
        }
        bars[i].setLevel(target, maxVol[i])
        requestVol(i, target)
    }

    // ---- sentuhan di area kosong = tutup ----
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_OUTSIDE -> onDismissRequest?.invoke()
            MotionEvent.ACTION_DOWN -> {
                cardRect(expandP.coerceAtLeast(0f), cardR)
                if (!cardR.contains(e.x, e.y)) onDismissRequest?.invoke()
                else onActivity?.invoke()
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        expandSpring.cancel(); appearSpring.cancel(); outAnim?.cancel()
        super.onDetachedFromWindow()
    }
}
