package dev.hyperdesk

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import dev.hyperdesk.shell.ShellClient
import dev.hyperdesk.shell.ShellServer.Pointer
import java.lang.ref.WeakReference

/**
 * Turns the phone's screen into a touchpad and keyboard for the monitor.
 * One finger moves the pointer, tap clicks, double-tap-and-hold drags, two fingers scroll, two-finger tap right-clicks.
 */
class TouchpadActivity : Activity() {
    companion object {
        private const val BTN_LEFT = 272
        private const val BTN_RIGHT = 273

        @Volatile private var instance: WeakReference<TouchpadActivity>? = null

        /** Bring the touchpad to the front on the phone with its keyboard up. */
        fun showKeyboard(ctx: Context) {
            val a = instance?.get()
            if (a != null && a.resumed) a.setKeyboard(true) else open(ctx, keyboard = true)
        }

        fun hideKeyboard() { instance?.get()?.setKeyboard(false) }

        fun open(ctx: Context, keyboard: Boolean = false) {
            val i = Intent(ctx, TouchpadActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("keyboard", keyboard)
            val o = ActivityOptions.makeBasic()
            o.launchDisplayId = 0
            try { ctx.startActivity(i, o.toBundle()) } catch (_: Exception) {}
        }
    }

    private lateinit var typer: EditText
    private var padView: PadView? = null
    private val holdButtons = ArrayList<HoldButton>()
    private var status: TextView? = null
    private var dim = true
    private var resumed = false
    private var wantKeyboard = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("keyboard", false)) { wantKeyboard = true; if (resumed) setKeyboard(true) }
    }

    override fun onPause() {
        resumed = false
        padView?.release()
        holdButtons.forEach { it.release() }
        super.onPause()
    }

    override fun onDestroy() {
        if (instance?.get() === this) instance = null
        super.onDestroy()
    }

    fun setKeyboard(show: Boolean) {
        val imm = getSystemService(InputMethodManager::class.java)
        if (show) {
            typer.requestFocus()
            // The window may have only just gained focus; the keyboard request is ignored before that.
            typer.postDelayed({ imm.showSoftInput(typer, 0) }, 120)
        } else {
            imm.hideSoftInputFromWindow(typer.windowToken, 0)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density + 0.5f).toInt()
    private fun desk() = DeskService.instance?.desk

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        instance = WeakReference(this)
        wantKeyboard = intent.getBooleanExtra("keyboard", false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(0xFF000000.toInt())
        root.setPadding(dp(12), dp(12), dp(12), dp(12))

        val pad = PadView(this)
        padView = pad
        root.addView(pad, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val buttons = LinearLayout(this)
        buttons.orientation = LinearLayout.HORIZONTAL
        fun button(text: String, weight: Float, onTouch: ((Boolean) -> Unit)? = null, onClick: (() -> Unit)? = null): TextView {
            val b = if (onTouch != null) HoldButton(this, onTouch).also(holdButtons::add) else TextView(this)
            b.text = text
            b.gravity = Gravity.CENTER
            b.setTextColor(0xFFB8BDC6.toInt())
            b.textSize = 14f
            b.background = GradientDrawable().apply { setColor(0xFF15171B.toInt()); cornerRadius = dp(14).toFloat(); setStroke(dp(1), 0x24FFFFFF) }
            if (onClick != null) b.setOnClickListener { onClick() }
            val lp = LinearLayout.LayoutParams(0, dp(58), weight)
            lp.setMargins(dp(4), dp(10), dp(4), 0)
            buttons.addView(b, lp)
            return b
        }
        // Hold these for a drag or a held right button, like the buttons under a laptop touchpad.
        button("Left", 2f, onTouch = { down -> ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, if (down) 1 else 0) })
        button("Right", 2f, onTouch = { down -> ShellClient.pointer(Pointer.BUTTON, BTN_RIGHT, if (down) 1 else 0) })
        button("Keyboard", 1.6f, onClick = ::toggleKeyboard)
        button("Dim", 1f, onClick = { dim = !dim; applyDim() })
        root.addView(buttons)

        // Off-screen text field that only exists to bring up the phone's keyboard and catch what is typed.
        typer = EditText(this)
        typer.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        typer.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        typer.setText(" ")
        typer.setSelection(1)
        typer.addTextChangedListener(object : TextWatcher {
            private var busy = false
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable) {
                if (busy) return
                // The field always holds one space: shorter means backspace, longer means new characters.
                val d = desk()
                if (s.isEmpty()) d?.sendKey(KeyEvent.KEYCODE_DEL)
                else if (s.length > 1) {
                    for (part in s.substring(1).split('\n').withIndex()) {
                        if (part.index > 0) d?.sendKey(KeyEvent.KEYCODE_ENTER)
                        if (part.value.isNotEmpty()) d?.typeText(part.value)
                    }
                }
                busy = true
                s.replace(0, s.length, " ")
                typer.setSelection(1)
                busy = false
            }
        })
        typer.setOnEditorActionListener { _, _, _ -> desk()?.sendKey(KeyEvent.KEYCODE_ENTER); true }
        root.addView(typer, LinearLayout.LayoutParams(1, 1))

        val frame = FrameLayout(this)
        frame.addView(root)
        status = TextView(this).apply {
            setTextColor(0xFF6B7280.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            isClickable = false
        }
        frame.addView(status, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply { leftMargin = dp(40); rightMargin = dp(40); bottomMargin = dp(60) })
        setContentView(frame)
        // Keep clear of the status bar, the navigation buttons and the keyboard when it is up.
        frame.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }
        applyDim()
    }

    private fun applyDim() {
        val lp = window.attributes
        lp.screenBrightness = if (dim) 0.03f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun toggleKeyboard() =
        setKeyboard(window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) != true)

    override fun onResume() {
        super.onResume()
        resumed = true
        if (wantKeyboard) { wantKeyboard = false; setKeyboard(true) }
        val d = desk()
        when {
            d == null -> status?.setText(R.string.touchpad_connect_monitor)
            !ShellClient.connected -> status?.setText(R.string.touchpad_helper_not_running)
            else -> {
                status?.setText(R.string.touchpad_instructions)
                ShellClient.request("pointer_start", d.id) { r -> if (r == null) status?.setText(R.string.touchpad_mouse_error) }
            }
        }
    }

    private class HoldButton(ctx: Context, private val onHold: (Boolean) -> Unit) : TextView(ctx) {
        private var held = false

        fun release() {
            if (!held) return
            held = false
            alpha = 1f
            onHold(false)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> if (!held) { held = true; alpha = 0.6f; onHold(true) }
                MotionEvent.ACTION_UP -> { release(); performClick() }
                MotionEvent.ACTION_CANCEL -> release()
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }

    /** The touch surface. Relative motion with optional acceleration, using unbuffered touch dispatch for lower latency. */
    private inner class PadView(ctx: Context) : View(ctx) {
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x24FFFFFF; style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat() }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0B0C0E.toInt() }
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val moveThreshold = dp(3).toFloat()
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var downTime = 0L
        private var lastMoveTime = 0L
        private var smoothSpeed = 0f
        private var moved = false
        private var tapped = true
        private var fingers = 0
        private var maxFingers = 0
        private var lastTapUp = 0L
        private var dragging = false
        private var scrollX = 0f
        private var scrollY = 0f
        private var remX = 0f
        private var remY = 0f

        private val bounds = RectF()

        init {
            requestUnbufferedDispatch(android.view.InputDevice.SOURCE_CLASS_POINTER)
        }

        fun release() {
            if (dragging) {
                dragging = false
                ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 0)
            }
            fingers = 0
            smoothSpeed = 0f
        }

        override fun onDraw(c: Canvas) {
            bounds.set(0f, 0f, width.toFloat(), height.toFloat())
            c.drawRoundRect(bounds, dp(22).toFloat(), dp(22).toFloat(), fill)
            bounds.inset(dp(1).toFloat(), dp(1).toFloat())
            c.drawRoundRect(bounds, dp(22).toFloat(), dp(22).toFloat(), outline)
        }

        private fun centroid(e: MotionEvent): Pair<Float, Float> {
            var x = 0f; var y = 0f
            for (i in 0 until e.pointerCount) { x += e.getX(i); y += e.getY(i) }
            return x / e.pointerCount to y / e.pointerCount
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val now = SystemClock.uptimeMillis()
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.x; downY = e.y
                    lastX = e.x; lastY = e.y
                    downTime = now
                    lastMoveTime = e.eventTime
                    smoothSpeed = 0f
                    moved = false
                    tapped = true
                    fingers = 1; maxFingers = 1
                    remX = 0f; remY = 0f
                    // A second touch right after a tap starts a drag.
                    if (now - lastTapUp < 280) {
                        dragging = true
                        ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 1)
                    }
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    fingers = e.pointerCount - if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) 1 else 0
                    maxFingers = maxOf(maxFingers, e.pointerCount)
                    // Re-anchor so the pointer does not jump when the number of fingers changes.
                    val skip = if (e.actionMasked == MotionEvent.ACTION_POINTER_UP) e.actionIndex else -1
                    var x = 0f; var y = 0f; var n = 0
                    for (i in 0 until e.pointerCount) if (i != skip) { x += e.getX(i); y += e.getY(i); n++ }
                    if (n > 0) {
                        val cx = x / n
                        val cy = y / n
                        lastX = cx; lastY = cy
                        // Keep tap detection anchored to the current multi-finger centroid so two-finger taps work.
                        if (tapped) { downX = cx; downY = cy }
                    }
                    lastMoveTime = e.eventTime
                    smoothSpeed = 0f
                    scrollX = 0f; scrollY = 0f
                }
                MotionEvent.ACTION_MOVE -> {
                    val (x, y) = centroid(e)
                    val dx = x - lastX
                    val dy = y - lastY
                    if (tapped && kotlin.math.hypot(x - downX, y - downY) >= slop) tapped = false
                    if (e.pointerCount >= 2) {
                        // Ignore micro-jitter while a two-finger tap is still within touch slop.
                        if (tapped) return true
                        moved = true
                        lastX = x; lastY = y
                        lastMoveTime = e.eventTime
                        // Natural scrolling: content follows the fingers.
                        scrollX += dx; scrollY += dy
                        val step = dp(14).toFloat()
                        val v = (scrollY / step).toInt()
                        val h = (scrollX / step).toInt()
                        if (v != 0 || h != 0) {
                            ShellClient.pointer(Pointer.SCROLL, v, -h)
                            scrollY -= v * step
                            scrollX -= h * step
                        }
                    } else {
                        if (!moved && kotlin.math.hypot(dx, dy) < moveThreshold) return true
                        moved = true
                        lastX = x; lastY = y
                        val dt = (e.eventTime - lastMoveTime).coerceIn(2L, 50L)
                        lastMoveTime = e.eventTime
                        val gain = if (Prefs.mouseAcceleration) {
                            // Normalize by event interval so unbuffered high-rate touch events keep proper acceleration.
                            val instSpeed = (kotlin.math.hypot(dx, dy) / resources.displayMetrics.density) * (16.6f / dt)
                            smoothSpeed = if (smoothSpeed == 0f) instSpeed else smoothSpeed * 0.6f + instSpeed * 0.4f
                            (1.3f + smoothSpeed * 0.09f).coerceAtMost(4.2f)
                        } else {
                            1.5f
                        }
                        remX += dx * gain
                        remY += dy * gain
                        val ix = remX.toInt()
                        val iy = remY.toInt()
                        if (ix != 0 || iy != 0) {
                            ShellClient.pointer(Pointer.MOVE, ix, iy)
                            remX -= ix
                            remY -= iy
                        }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        ShellClient.pointer(Pointer.BUTTON, BTN_LEFT, 0)
                        // A quick second tap with no movement is a double-click: the press above plus this release was click two.
                        lastTapUp = 0
                    } else if (tapped && now - downTime < 260 && e.actionMasked == MotionEvent.ACTION_UP) {
                        performClick()
                        val button = if (maxFingers >= 2) BTN_RIGHT else BTN_LEFT
                        ShellClient.pointer(Pointer.BUTTON, button, 1)
                        ShellClient.pointer(Pointer.BUTTON, button, 0)
                        lastTapUp = if (maxFingers >= 2) 0 else now
                    }
                    fingers = 0
                    smoothSpeed = 0f
                }
            }
            return true
        }

        override fun performClick(): Boolean = super.performClick()
    }
}
