package dev.hyperdesk

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Rect
import androidx.core.content.edit

object Prefs {
    private lateinit var sp: SharedPreferences
    lateinit var files: java.io.File
        private set

    fun init(ctx: Context) {
        if (!::sp.isInitialized) {
            sp = ctx.applicationContext.getSharedPreferences("hyperdesk", Context.MODE_PRIVATE)
            files = ctx.applicationContext.filesDir
            C.load()
        }
    }

    var pinned: List<String>
        get() = (sp.getString("pinned", null) ?: "com.android.chrome,com.android.settings,com.android.fileexplorer,com.mi.android.globalFileexplorer")
            .split(',').filter { it.isNotEmpty() }
        set(v) = sp.edit { putString("pinned", v.joinToString(",")) }

    /** Bind external mice and touchpads to the monitor while it is connected. */
    var autoMouse: Boolean
        get() = sp.getBoolean("autoMouse", true)
        set(v) = sp.edit { putBoolean("autoMouse", v) }

    /** Mouse sensitivity from 1 (slowest) to 10 (fastest); 5 matches Android's default pointer speed (0). */
    var mouseSensitivity: Int
        get() = sp.getInt("mouseSensitivity", Mouse.DEFAULT_SENSITIVITY).coerceIn(Mouse.MIN_SENSITIVITY, Mouse.MAX_SENSITIVITY)
        set(v) = sp.edit { putInt("mouseSensitivity", v.coerceIn(Mouse.MIN_SENSITIVITY, Mouse.MAX_SENSITIVITY)) }

    val hasMouseSensitivity: Boolean
        get() = sp.contains("mouseSensitivity")

    /** Pointer acceleration for mice (desktop default). */
    var mouseAcceleration: Boolean
        get() = sp.getBoolean("mouseAcceleration", true)
        set(v) = sp.edit { putBoolean("mouseAcceleration", v) }

    val hasMouseAcceleration: Boolean
        get() = sp.contains("mouseAcceleration")

    val hasMouseSettings: Boolean
        get() = hasMouseSensitivity || hasMouseAcceleration

    /** Force every new window on the monitor to 1:1 scale instead of Xiaomi's shrunken floating window. */
    var fullScale: Boolean
        get() = sp.getBoolean("fullScale", true)
        set(v) = sp.edit { putBoolean("fullScale", v) }

    /** Turn the phone panel off while the monitor is connected. */
    var panelOff: Boolean
        get() = sp.getBoolean("panelOff", false)
        set(v) = sp.edit { putBoolean("panelOff", v) }

    /** True while we are the ones holding Xiaomi's window dots off, so we know to turn them back on. */
    var dotsManaged: Boolean
        get() = sp.getBoolean("dotsManaged", false)
        set(v) = sp.edit { putBoolean("dotsManaged", v) }

    /** Interface size on the monitor, in percent of its native density. */
    var scale: Int
        get() = sp.getInt("scale", 100)
        set(v) = sp.edit { putInt("scale", v) }

    /** Show the phone's notifications on the monitor. */
    var notifications: Boolean
        get() = sp.getBoolean("notifications", true)
        set(v) = sp.edit { putBoolean("notifications", v) }

    /** Open the touchpad on the phone when a monitor is connected and no mouse is attached. */
    var autoTouchpad: Boolean
        get() = sp.getBoolean("autoTouchpad", true)
        set(v) = sp.edit { putBoolean("autoTouchpad", v) }

    /** Bring up the phone's keyboard when a text field is picked on the monitor and no keyboard is attached. */
    var autoKeyboard: Boolean
        get() = sp.getBoolean("autoKeyboard", false)
        set(v) = sp.edit { putBoolean("autoKeyboard", v) }

    /** HyperDesk has paired with the phone's Wireless debugging at least once. */
    var paired: Boolean
        get() = sp.getBoolean("paired", false)
        set(v) { if (paired != v) sp.edit { putBoolean("paired", v) } }

    /** The first-run setup guide has been finished or skipped. */
    var onboarded: Boolean
        get() = sp.getBoolean("onboarded", false)
        set(v) = sp.edit { putBoolean("onboarded", v) }

    var accent: Int
        get() = sp.getInt("accent", 0xFFFF6900.toInt())
        set(v) = sp.edit { putInt("accent", v) }

    var taskbarLeft: Boolean
        get() = sp.getBoolean("taskbarLeft", false)
        set(v) = sp.edit { putBoolean("taskbarLeft", v) }

    /** Switch the phone to do-not-disturb while a monitor is connected. */
    var dockDnd: Boolean
        get() = sp.getBoolean("dockDnd", false)
        set(v) = sp.edit { putBoolean("dockDnd", v) }

    /** Navigation settings as they were before full screen changed them ("" = nothing to restore). */
    var navSaved: String
        get() = sp.getString("navSaved", "") ?: ""
        set(v) = sp.edit { putString("navSaved", v) }

    var dndManaged: Boolean
        get() = sp.getBoolean("dndManaged", false)
        set(v) = sp.edit { putBoolean("dndManaged", v) }

    /** Suppress phone vibrations while a monitor is connected. */
    var suppressVibration: Boolean
        get() = sp.getBoolean("suppressVibration", true)
        set(v) = sp.edit { putBoolean("suppressVibration", v) }

    /** Vibration settings snapshot as they were before desktop mode silenced them ("" = nothing to restore). */
    var vibSaved: String
        get() = sp.getString("vibSaved", "") ?: ""
        set(v) = sp.edit { putString("vibSaved", v) }

    /** Automatically route media to a connected USB audio interface or headset while docked. */
    var preferUsbAudio: Boolean
        get() = sp.getBoolean("preferUsbAudio", true)
        set(v) = sp.edit { putBoolean("preferUsbAudio", v) }

    /** True while we set a preferred media output device, so we clear it when the monitor unplugs. */
    var audioManaged: Boolean
        get() = sp.getBoolean("audioManaged", false)
        set(v) = sp.edit { putBoolean("audioManaged", v) }

    /** Default layout descriptor applied automatically to newly attached external keyboards ("" = system default). */
    var defaultKeyboardLayout: String
        get() = sp.getString("defaultKeyboardLayout", "") ?: ""
        set(v) = sp.edit { putString("defaultKeyboardLayout", v) }

    /** Recently picked keyboard layout descriptors, most recent first. */
    var recentKeyboardLayouts: List<String>
        get() = (sp.getString("recentKeyboardLayouts", "") ?: "").split('\n').filter { it.isNotEmpty() }
        set(v) = sp.edit { putString("recentKeyboardLayouts", v.joinToString("\n")) }

    fun keyboardLayout(descriptor: String): String? = sp.getString("kl:$descriptor", null)?.takeIf { it.isNotEmpty() }
    fun setKeyboardLayout(descriptor: String, layout: String) = sp.edit { putString("kl:$descriptor", layout) }

    /** Apps the user last left maximized open maximized again. */
    fun maximized(pkg: String) = sp.getBoolean("m:$pkg", false)
    fun setMaximized(pkg: String, v: Boolean) { if (maximized(pkg) != v) sp.edit { putBoolean("m:$pkg", v) } }

    /** -1 = the user's own photo (stored as wallpaper.jpg), otherwise a built-in preset. */
    var wallpaper: Int
        get() = sp.getInt("wallpaper", 0)
        set(v) = sp.edit { putInt("wallpaper", v) }

    fun bounds(pkg: String): Rect? = sp.getString("b3:$pkg", null)?.let(Rect::unflattenFromString)

    fun saveBounds(pkg: String, r: Rect) = sp.edit { putString("b3:$pkg", r.flattenToString()) }
}
