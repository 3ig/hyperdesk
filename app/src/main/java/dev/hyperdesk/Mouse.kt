package dev.hyperdesk

import android.content.Context
import android.os.Build
import android.provider.Settings
import dev.hyperdesk.shell.ShellClient
import kotlin.math.abs

/**
 * Applies HyperDesk's mouse sensitivity (1–10) and pointer acceleration settings through the shell helper.
 *
 * Sensitivity maps 1..10 onto Android's `Settings.System.pointer_speed` (-7..+7, with 5 = 0 default).
 * Acceleration toggles `Settings.System.mouse_pointer_acceleration_enabled` (Android 16 QPR2+ / 17),
 * with a per-display `IInputManager.setMouseScalingEnabled` fallback in [dev.hyperdesk.shell.ShellServer]
 * for earlier Android 16 builds.
 */
object Mouse {
    const val MIN_SENSITIVITY = 1
    const val MAX_SENSITIVITY = 10
    const val DEFAULT_SENSITIVITY = 5

    // Monotonic 1..10 -> -7..+7 table; level 5 lands on Android's default speed (0).
    private val SPEED_MAP = intArrayOf(-7, -5, -3, -2, 0, 1, 3, 4, 6, 7)

    fun toSystemSpeed(level: Int): Int = SPEED_MAP[level.coerceIn(MIN_SENSITIVITY, MAX_SENSITIVITY) - 1]

    fun fromSystemSpeed(speed: Int): Int {
        val clamped = speed.coerceIn(-7, 7)
        var bestIdx = 0
        var bestDiff = Int.MAX_VALUE
        for (i in SPEED_MAP.indices) {
            val diff = abs(SPEED_MAP[i] - clamped)
            if (diff < bestDiff) {
                bestDiff = diff
                bestIdx = i
            }
        }
        return bestIdx + 1
    }

    /** Reads the current system pointer speed mapped to 1..10, or [DEFAULT_SENSITIVITY] if unavailable. */
    fun readSystemSensitivity(ctx: Context): Int = try {
        val raw = Settings.System.getInt(ctx.contentResolver, "pointer_speed", 0)
        fromSystemSpeed(raw)
    } catch (_: Throwable) {
        DEFAULT_SENSITIVITY
    }

    /** Reads the current system mouse pointer acceleration flag, defaulting to true. */
    fun readSystemAcceleration(ctx: Context): Boolean = try {
        Settings.System.getInt(ctx.contentResolver, "mouse_pointer_acceleration_enabled", 1) != 0
    } catch (_: Throwable) {
        true
    }

    /** True when the platform exposes the global mouse pointer acceleration toggle in InputSettings. */
    val systemAccelerationSupported: Boolean by lazy {
        if (Build.VERSION.SDK_INT >= 37) return@lazy true
        try {
            @Suppress("PrivateApi")
            val cls = Class.forName("android.hardware.input.InputSettings")
            cls.methods.any {
                it.name == "setMouseAccelerationEnabled" ||
                    it.name == "isMousePointerAccelerationEnabled"
            }
        } catch (_: Throwable) {
            false
        }
    }

    private val lock = Any()
    private var inFlight = false
    private var pendingDisplayId: Int? = null
    private val pendingCallbacks = ArrayList<(Boolean) -> Unit>()

    /**
     * Pushes [Prefs.mouseSensitivity] and [Prefs.mouseAcceleration] to the system.
     * Coalesces rapid changes (such as dragging the sensitivity slider) so only one update runs at a time
     * and the most recent values are always applied.
     */
    fun apply(displayId: Int = -1, onDone: ((Boolean) -> Unit)? = null) {
        if (!ShellClient.connected) {
            onDone?.invoke(false)
            return
        }
        val activeCallbacks: List<(Boolean) -> Unit>
        synchronized(lock) {
            if (inFlight) {
                pendingDisplayId = if (displayId > 0) displayId else (pendingDisplayId ?: displayId)
                if (onDone != null) pendingCallbacks.add(onDone)
                return
            }
            inFlight = true
            activeCallbacks = if (onDone != null) listOf(onDone) else emptyList()
        }
        send(displayId, activeCallbacks)
    }

    private fun send(displayId: Int, callbacks: List<(Boolean) -> Unit>) {
        val speed = toSystemSpeed(Prefs.mouseSensitivity)
        val accel = if (Prefs.mouseAcceleration) 1 else 0
        val finish: (Boolean) -> Unit = { ok ->
            val connected = ShellClient.connected
            val nextDisplay: Int?
            val nextCallbacks: List<(Boolean) -> Unit>
            val shouldRetry: Boolean
            synchronized(lock) {
                nextDisplay = pendingDisplayId
                pendingDisplayId = null
                nextCallbacks = ArrayList(pendingCallbacks)
                pendingCallbacks.clear()
                shouldRetry = nextDisplay != null && connected
                if (!shouldRetry) inFlight = false
            }
            callbacks.forEach { it(ok) }
            if (shouldRetry) {
                send(nextDisplay!!, nextCallbacks)
            } else {
                nextCallbacks.forEach { it(false) }
            }
        }

        ShellClient.request("mouse_cfg", speed, accel, displayId) { r ->
            if (r != null) {
                finish(true)
            } else if (ShellClient.connected) {
                // Connected helper is an older build without `mouse_cfg`: apply through `sh`.
                val cmd = "settings put system pointer_speed $speed; " +
                    "settings put system mouse_pointer_acceleration_enabled $accel"
                ShellClient.request("sh", cmd) { shRes -> finish(shRes != null) }
            } else {
                finish(false)
            }
        }
    }
}
