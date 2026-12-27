package com.manish.dost

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.min

/**
 * Small floating दोस्त icon on the screen edge (v4.1).
 * Colourful glowing/pulsing light shows state at a glance:
 * gold-green pulse = listening, blue = speaking, grey = off/error.
 * Draggable; a tap (not a drag) opens the app. Needs the
 * "दूसरे app के ऊपर दिखाओ" (SYSTEM_ALERT_WINDOW) permission.
 */
class DostOverlay(private val context: Context) {

    enum class State { CALM, LISTENING, SPEAKING, OFF }

    @Volatile var state: State = State.OFF
        set(v) { field = v; view?.invalidate() }

    private val handler = Handler(Looper.getMainLooper())
    private var view: OverlayView? = null
    private var params: WindowManager.LayoutParams? = null
    private var pulse = 0f
    private var pulsing = false

    private val pulseRunnable = object : Runnable {
        override fun run() {
            if (!pulsing) return
            pulse = (pulse + 0.06f) % 1f
            view?.invalidate()
            handler.postDelayed(this, 50)
        }
    }

    // v5.4: overlay OFF by default, truly optional (Manish: system
    // keeps nagging "display over other apps off karo"). Only shown
    // if he enables it in Settings; states also show on Home +
    // notification, so overlay is never required for listening.
    fun enabledByUser(): Boolean = context
        .getSharedPreferences("jarvis_always_on", Context.MODE_PRIVATE)
        .getBoolean("overlay_enabled", false)

    fun canShow(): Boolean = enabledByUser() &&
        (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(context))

    fun show() {
        if (!canShow()) { if (view != null) hide(); return }
        if (view != null) return
        handler.post {
            if (view != null) return@post
            try {
                val size = (56 * context.resources.displayMetrics.density).toInt()
                // TYPE_APPLICATION_OVERLAY (26+) / TYPE_PHONE (older)
                val type = if (Build.VERSION.SDK_INT >= 26) 2038 else 2002
                val lp = WindowManager.LayoutParams(
                    size, size, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = context.resources.displayMetrics.widthPixels - size - 8
                    y = context.resources.displayMetrics.heightPixels / 3
                }
                params = lp
                val v = OverlayView(context)
                view = v
                attachTouch(v, lp)
                windowManager().addView(v, lp)
                pulsing = true
                handler.post(pulseRunnable)
            } catch (e: Exception) {
                view = null
            }
        }
    }

    fun hide() {
        pulsing = false
        handler.post {
            try { view?.let { windowManager().removeView(it) } }
            catch (e: Exception) {}
            view = null
        }
    }

    private fun windowManager(): WindowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun attachTouch(v: View, lp: WindowManager.LayoutParams) {
        var downX = 0f; var downY = 0f
        var startX = 0; var startY = 0
        var downAt = 0L
        v.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX; downY = event.rawY
                    startX = lp.x; startY = lp.y
                    downAt = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (event.rawX - downX).toInt()
                    lp.y = startY + (event.rawY - downY).toInt()
                    try { windowManager().updateViewLayout(v, lp) }
                    catch (e: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val moved = kotlin.math.abs(event.rawX - downX) +
                        kotlin.math.abs(event.rawY - downY)
                    if (moved < 24 &&
                        System.currentTimeMillis() - downAt < 400) {
                        try {
                            context.startActivity(
                                Intent(context, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        } catch (e: Exception) {}
                    }
                    true
                }
                else -> false
            }
        }
    }

    private inner class OverlayView(ctx: Context) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f; val cy = height / 2f
            val r = min(width, height) / 2f - 4f
            val (core, ring) = when (state) {
                // v5.3 unmistakable states (Manish): BLUE dim = code
                // word ka wait; GREEN bright = ab sun raha hai;
                // ORANGE = bol raha hai; GREY = band hai.
                State.CALM ->
                    Color.parseColor("#1D4ED8") to Color.parseColor("#1E40AF")
                State.LISTENING ->
                    Color.parseColor("#4ADE80") to Color.parseColor("#22C55E")
                State.SPEAKING ->
                    Color.parseColor("#FB923C") to Color.parseColor("#EA580C")
                State.OFF ->
                    Color.parseColor("#6B7280") to Color.parseColor("#374151")
            }
            // Pulsing glow halo (listening/speaking only).
            if (state == State.LISTENING || state == State.SPEAKING) {
                val glowR = r * (0.72f + 0.26f * pulse)
                paint.style = Paint.Style.FILL
                paint.color = Color.argb(
                    (90 * (1f - pulse)).toInt().coerceIn(0, 90),
                    Color.red(ring), Color.green(ring), Color.blue(ring))
                canvas.drawCircle(cx, cy, glowR, paint)
            }
            // Dark disc + coloured ring + glowing core.
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#020B18")
            canvas.drawCircle(cx, cy, r * 0.78f, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = r * 0.13f
            paint.color = ring
            canvas.drawCircle(cx, cy, r * 0.72f, paint)
            paint.style = Paint.Style.FILL
            paint.color = core
            canvas.drawCircle(cx, cy, r * 0.34f, paint)
            paint.color = Color.WHITE
            canvas.drawCircle(cx, cy, r * 0.15f, paint)
        }
    }
}
