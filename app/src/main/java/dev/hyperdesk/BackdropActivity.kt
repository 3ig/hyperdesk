package dev.hyperdesk

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.graphics.drawable.toDrawable
import java.lang.ref.WeakReference

/**
 * Invisible, non-focusable fullscreen activity sitting behind all app windows on the desktop display.
 *
 * [StageView] is click-through, so without a touchable window beneath it Android's input pipeline has no hover
 * target on empty desktop areas and leaves resize cursors stuck after `ACTION_HOVER_EXIT`. This backdrop catches
 * those hover events and restores the default arrow pointer without blocking app windows or stealing focus.
 */
class BackdropActivity : Activity() {
    companion object {
        private const val EXTRA_DISPLAY_ID = "displayId"
        private const val MODE_FULLSCREEN = 1

        @Volatile private var instance: WeakReference<BackdropActivity>? = null

        fun open(ctx: Context, displayId: Int, bounds: Rect) {
            if (displayId == Display.DEFAULT_DISPLAY || displayId == Display.INVALID_DISPLAY) return
            val existing = instance?.get()
            if (existing != null && !existing.isFinishing && !existing.isDestroyed) {
                if (existing.display?.displayId == displayId) return
                existing.finishAndRemoveTask()
            }
            val i = Intent(ctx, BackdropActivity::class.java)
                .addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
                )
                .putExtra(EXTRA_DISPLAY_ID, displayId)
            val opts = ActivityOptions.makeBasic()
            opts.launchDisplayId = displayId
            opts.launchBounds = bounds
            val bundle = opts.toBundle().apply { putInt("android.activity.windowingMode", MODE_FULLSCREEN) }
            try {
                ctx.startActivity(i, bundle)
            } catch (e: Exception) {
                android.util.Log.w("HyperDesk", "backdrop launch failed", e)
            }
        }

        fun close() {
            val a = instance?.get() ?: return
            instance = null
            a.runOnUiThread {
                if (!a.isFinishing && !a.isDestroyed) a.finishAndRemoveTask()
            }
        }
    }

    private var targetDisplayId = Display.INVALID_DISPLAY
    private val backCallback = OnBackInvokedCallback { /* Keep the desktop backdrop alive. */ }
    private var backRegistered = false

    private fun shouldClose(): Boolean {
        val cur = display?.displayId ?: Display.INVALID_DISPLAY
        val active = DeskService.instance?.desk?.id ?: Display.INVALID_DISPLAY
        return cur == Display.DEFAULT_DISPLAY ||
            cur == Display.INVALID_DISPLAY ||
            active == Display.INVALID_DISPLAY ||
            cur != active ||
            (targetDisplayId != Display.INVALID_DISPLAY && cur != targetDisplayId)
    }

    private fun closeIfMisplaced(): Boolean {
        if (!shouldClose()) return false
        if (!isFinishing) finishAndRemoveTask()
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
        overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        targetDisplayId = intent.getIntExtra(EXTRA_DISPLAY_ID, Display.INVALID_DISPLAY)
        if (closeIfMisplaced()) return
        instance = WeakReference(this)

        window.apply {
            setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            )
            attributes = attributes.apply {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                windowAnimations = 0
            }
        }

        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
        backRegistered = true

        val arrow = PointerIcon.getSystemIcon(this, PointerIcon.TYPE_ARROW)
        window.decorView.pointerIcon = arrow
        val root = object : View(this) {
            override fun onHoverEvent(event: MotionEvent): Boolean = true
            override fun onTouchEvent(event: MotionEvent): Boolean {
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
            override fun performClick(): Boolean = super.performClick()
        }.apply {
            pointerIcon = arrow
        }
        setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        targetDisplayId = intent.getIntExtra(EXTRA_DISPLAY_ID, targetDisplayId)
        closeIfMisplaced()
    }

    override fun onResume() {
        super.onResume()
        closeIfMisplaced()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        closeIfMisplaced()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        closeIfMisplaced()
    }

    override fun onDestroy() {
        if (backRegistered) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(backCallback)
            backRegistered = false
        }
        if (instance?.get() === this) instance = null
        super.onDestroy()
    }
}
