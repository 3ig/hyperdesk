package dev.hyperdesk

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Full-screen pure black accessibility overlay on the phone's built-in display.
 * Prevents OLED burn-in when hardware panel power-off is unavailable (or if HyperOS wakes the panel
 * back up). Double-tap anywhere or press the power button twice (or unlock) to dismiss.
 */
class PhoneBlank(private val svc: DeskService, private val onWake: () -> Unit) {
    private val ui = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var hint: TextView? = null
    private var receiverRegistered = false
    private var sawScreenOff = false

    private val hideHint = Runnable {
        hint?.let { h ->
            h.animate().alpha(0f).setDuration(250).withEndAction { h.visibility = View.GONE }.start()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> sawScreenOff = true
                Intent.ACTION_SCREEN_ON -> if (sawScreenOff) onWake()
                Intent.ACTION_USER_PRESENT -> onWake()
            }
        }
    }

    fun show() {
        if (root != null) return
        val dm = svc.getSystemService(DisplayManager::class.java)
        val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val ctx = svc.createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
        val manager = ctx.getSystemService(WindowManager::class.java)

        val detector = GestureDetector(
            ctx,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    flashHint(1300)
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    onWake()
                    return true
                }
            },
        )

        val container = object : FrameLayout(ctx) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                detector.onTouchEvent(event)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }

            override fun performClick(): Boolean = super.performClick()
        }
        container.setBackgroundColor(Color.BLACK)

        val label = TextView(ctx).apply {
            setText(R.string.phone_blank_hint)
            setTextColor(0xFF4A4E57.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        container.addView(
            label,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE,
        )
        lp.setFitInsetsTypes(0)
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        // Minimum positive brightness override; combined with #000000 pixels the OLED emits no light.
        lp.screenBrightness = 0.001f
        lp.title = "HyperDesk blackout"
        lp.windowAnimations = 0

        try {
            manager.addView(container, lp)
            wm = manager
            root = container
            hint = label
            sawScreenOff = false
            registerReceiver()
            flashHint(1800)
        } catch (e: Exception) {
            android.util.Log.w("HyperDesk", "phone blackout failed", e)
        }
    }

    private fun flashHint(durationMs: Long) {
        val h = hint ?: return
        ui.removeCallbacks(hideHint)
        h.animate().cancel()
        h.alpha = 1f
        h.visibility = View.VISIBLE
        ui.postDelayed(hideHint, durationMs)
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            svc.registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
            receiverRegistered = true
        } catch (_: Exception) {
        }
    }

    fun hide() {
        ui.removeCallbacks(hideHint)
        if (receiverRegistered) {
            try { svc.unregisterReceiver(screenReceiver) } catch (_: Exception) {}
            receiverRegistered = false
        }
        sawScreenOff = false
        val v = root ?: return
        root = null
        hint = null
        try { wm?.removeViewImmediate(v) } catch (_: Exception) {}
        wm = null
    }
}
