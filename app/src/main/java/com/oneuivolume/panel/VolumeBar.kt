package com.oneuivolume.panel

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Satu bar volume (tegak, atau mendatar saat layar miring). Bentuk mengikuti [PanelStyle], warna mengikuti [PanelTheme].
 * Digambar tanpa saveLayer/clipPath (ringan untuk Android 8) dan tidak memanggil
 * sistem audio di thread UI saat digeser.
 */
class VolumeBar(
    context: Context,
    val def: StreamDef,
    private val theme: PanelTheme,
    private val style: PanelStyle,
    private val showPercent: Boolean,
    private val horizontal: Boolean = false,
    private val slim: Boolean = false
) : View(context) {

    var onUserChange: ((Int) -> Unit)? = null
    var onIconTap: (() -> Unit)? = null
    var onTouching: ((Boolean) -> Unit)? = null
    var haptic = true
    var onHold: (() -> Unit)? = null    // tekan lama = bisukan / bunyikan
    private var held = false
    private val holdRunnable = Runnable {
        held = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        onHold?.invoke()
    }

    var level = 0
        private set
    private var maxLevel = 15
    private var shown = 0f              // 0..1 yang ditampilkan
    private var pctText = "0"

    val isDragging: Boolean get() = dragging

    private val glassy = theme.glass || style.glassBars

    private val aa = Paint.ANTI_ALIAS_FLAG
    private val trackPaint = Paint(aa).apply { color = theme.track }
    private val trackShade = Paint(aa)
    private val fillPaint = Paint(aa).apply { color = theme.fillTop }
    private val hlPaint = Paint(aa)
    private val meniscus = Paint(aa).apply { color = 0xCCFFFFFF.toInt() }
    private val textPaint = Paint(aa).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val rect = RectF()
    private val fillRect = RectF()
    private var corner = 0f
    private var fillCorner = 0f
    private var tapZone = 0
    private var textY = 0f
    private val meniscusH = context.dpf(1.6f).coerceAtLeast(1.5f)

    private fun tinted(res: Int, color: Int): Drawable =
        ContextCompat.getDrawable(context, res)!!.mutate().also { it.setTint(color) }

    private val iconTrack = tinted(def.icon, theme.iconOnTrack)
    private val iconFill = tinted(def.icon, theme.iconOnFill)
    private val muteTrack = tinted(R.drawable.ic_mute, theme.iconOnTrack)
    private val muteFill = tinted(R.drawable.ic_mute, theme.iconOnFill)

    private val holder = FloatValueHolder(0f)
    private val spring = SpringAnimation(holder)
        .setSpring(SpringForce().setStiffness(600f).setDampingRatio(0.95f))
        .also { it.addUpdateListener { _, v, _ -> shown = v / 1000f; invalidate() } }

    private var dragging = false
    private var downY = 0f
    private var downX = 0f
    private var textX = 0f
    private var lastHaptic = 0L
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val wf = w.toFloat()
        val hf = h.toFloat()
        rect.set(0f, 0f, wf, hf)
        val thick = minOf(wf, hf)                     // sisi pendek bar
        corner = thick * style.barCorner
        fillRect.set(0.5f, 0.5f, wf - 0.5f, hf - 0.5f)
        fillCorner = (corner - 0.5f).coerceAtLeast(0f)

        // gradasi isi bar (juga berlaku untuk tema Custom yang warna atas != bawah)
        if (theme.fillTop != theme.fillBottom || glassy) {
            fillPaint.shader = LinearGradient(0f, 0f, 0f, hf, theme.fillTop, theme.fillBottom, Shader.TileMode.CLAMP)
        }
        if (glassy) {
            trackShade.shader = LinearGradient(0f, 0f, 0f, hf, 0x30FFFFFF, 0x06FFFFFF, Shader.TileMode.CLAMP)
            hlPaint.shader = LinearGradient(
                0f, 0f, if (horizontal) 0f else wf, if (horizontal) hf else 0f,
                intArrayOf(0x70FFFFFF, 0x00FFFFFF, 0x00FFFFFF, 0x26FFFFFF),
                floatArrayOf(0f, 0.32f, 0.7f, 1f), Shader.TileMode.CLAMP
            )
        }

        val size = (thick * if (slim) 0.7f else 0.5f).toInt()
        val padI = (thick * 0.28f).toInt()
        val l: Int
        val t: Int
        if (horizontal) {                             // ikon di kiri, persen di kanan
            l = padI
            t = (h - size) / 2
        } else {
            l = (w - size) / 2
            t = if (style.iconTop) padI else h - size - padI
        }
        listOf(iconTrack, iconFill, muteTrack, muteFill).forEach { it.setBounds(l, t, l + size, t + size) }
        tapZone = size + padI * 2

        textPaint.textSize = thick * 0.30f
        if (horizontal) {
            textX = wf - padI - textPaint.textSize
            textY = hf / 2f + textPaint.textSize * 0.36f
        } else {
            textX = wf / 2f
            textY = if (style.iconTop) hf - padI * 0.8f else padI * 0.8f + textPaint.textSize * 0.8f
        }
    }

    /** Isi bar naik dari 0 ke level sekarang (animasi saat panel dibuka). */
    fun replayFill() {
        if (dragging) return
        spring.cancel()
        holder.value = 0f
        shown = 0f
        spring.animateToFinalPosition(1000f * level / maxLevel)
        invalidate()
    }

    private fun updatePct() {
        if (showPercent) pctText = (level * 100f / maxLevel).roundToInt().toString()
    }

    fun setLevel(l: Int, max: Int, animate: Boolean = true) {
        maxLevel = max.coerceAtLeast(1)
        if (dragging) return                    // jari sedang pegang: jangan diganggu
        // tidak ada perubahan -> tidak perlu animasi / gambar ulang (hemat baterai)
        if (l == level && !spring.isRunning && abs(shown - l.toFloat() / maxLevel) < 0.001f) return
        // pegas sudah menuju nilai yang sama (tombol + broadcast sistem datang beruntun)
        if (animate && l == level && spring.isRunning && spring.spring.finalPosition == 1000f * l / maxLevel) return
        level = l
        updatePct()
        val t = 1000f * l / maxLevel
        if (animate) spring.animateToFinalPosition(t)
        else { spring.cancel(); holder.value = t; shown = t / 1000f }
        invalidate()
    }

    private fun drawContent(c: Canvas, onFill: Boolean, muted: Boolean) {
        val d = if (muted) (if (onFill) muteFill else muteTrack) else (if (onFill) iconFill else iconTrack)
        d.draw(c)
        if (showPercent) {
            textPaint.color = if (onFill) theme.iconOnFill else theme.iconOnTrack
            c.drawText(pctText, textX, textY, textPaint)
        }
    }

    /** Batasi gambar ke bagian isi (filled = true) atau bagian kosong dari bar. */
    private fun clipPart(c: Canvas, filled: Boolean, edge: Float, w: Float, h: Float) {
        if (horizontal) {
            if (filled) c.clipRect(0f, 0f, edge, h) else c.clipRect(edge, 0f, w, h)
        } else {
            if (filled) c.clipRect(0f, edge, w, h) else c.clipRect(0f, 0f, w, edge)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val v = shown.coerceIn(0f, 1f)
        val edge = if (horizontal) w * v else h * (1f - v)   // batas antara isi dan track
        val filled = v > 0f
        val muted = level == 0

        canvas.drawRoundRect(rect, corner, corner, trackPaint)
        if (glassy) canvas.drawRoundRect(rect, corner, corner, trackShade)

        if (filled) {
            val s = canvas.save()
            clipPart(canvas, true, edge, w, h)
            canvas.drawRoundRect(fillRect, fillCorner, fillCorner, fillPaint)
            if (glassy) {
                canvas.drawRoundRect(fillRect, fillCorner, fillCorner, hlPaint)
                // permukaan "cairan" di ujung isi bar
                if (horizontal) {
                    if (edge < w - 1f) canvas.drawRect(edge - meniscusH, h * 0.14f, edge, h * 0.86f, meniscus)
                } else {
                    if (edge > 1f) canvas.drawRect(w * 0.14f, edge, w * 0.86f, edge + meniscusH, meniscus)
                }
            }
            canvas.restoreToCount(s)
        }

        // ikon / persen: di luar isi pakai warna track, di dalam isi pakai warna isi
        var s = canvas.save()
        clipPart(canvas, false, edge, w, h)
        drawContent(canvas, false, muted)
        canvas.restoreToCount(s)

        s = canvas.save()
        clipPart(canvas, true, edge, w, h)
        drawContent(canvas, true, muted)
        canvas.restoreToCount(s)

    }

    private fun press(p: Boolean) {
        val s = if (p) 1.07f else 1f
        val a = animate().setDuration(160)
        if (horizontal) a.scaleY(s) else a.scaleX(s)      // menebal di sisi pendek
        a.start()
    }

    private fun fromTouch(x: Float, y: Float, animate: Boolean) {
        val frac = (if (horizontal) x / width else 1f - y / height).coerceIn(0f, 1f)
        val nl = (frac * maxLevel).roundToInt()
        if (!animate && nl == level && frac == shown) return    // mis. jari sudah mentok di ujung
        if (animate) {
            spring.animateToFinalPosition(1000f * nl / maxLevel)
        } else {
            spring.cancel(); holder.value = frac * 1000f; shown = frac
        }
        if (nl != level) {
            level = nl
            updatePct()
            if (haptic) {
                val now = SystemClock.uptimeMillis()
                if (now - lastHaptic > 40) {          // batasi: panggilan haptic itu IPC
                    lastHaptic = now
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            onUserChange?.invoke(nl)            // hanya mengirim permintaan; penulisan di thread lain
        }
        invalidate()
    }

    private fun finish() {
        removeCallbacks(holdRunnable)
        if (dragging) spring.animateToFinalPosition(1000f * level / maxLevel)
        dragging = false
        press(false)
        onTouching?.invoke(false)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                requestUnbufferedDispatch(e)
                downX = e.x; downY = e.y; dragging = false; held = false
                postDelayed(holdRunnable, 500)
                press(true); onTouching?.invoke(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val moved = if (horizontal) abs(e.x - downX) else abs(e.y - downY)
                if (!held && !dragging && moved > slop) { removeCallbacks(holdRunnable); dragging = true; spring.cancel() }
                if (dragging) fromTouch(e.x, e.y, false)
            }
            MotionEvent.ACTION_UP -> {
                if (!dragging && !held) {
                    val onIcon = when {
                        horizontal -> downX < tapZone
                        style.iconTop -> downY < tapZone
                        else -> downY > height - tapZone
                    }
                    if (onIcon) onIconTap?.invoke() else fromTouch(e.x, e.y, true)
                }
                finish()
            }
            MotionEvent.ACTION_CANCEL -> finish()
        }
        return true
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(holdRunnable)
        spring.cancel()
        super.onDetachedFromWindow()
    }
}
