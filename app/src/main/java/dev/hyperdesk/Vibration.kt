package dev.hyperdesk

import android.content.Context
import android.provider.Settings
import dev.hyperdesk.shell.ShellClient

/**
 * Suppresses phone vibrations while a desktop monitor is connected and restores the user's exact
 * settings when undocked. Snapshots are persisted in [Prefs.vibSaved] so settings recover cleanly
 * even if HyperDesk or the shell helper restarts while docked.
 */
object Vibration {
    private data class Entry(val ns: String, val key: String, val off: String)

    // HyperOS 4 keeps VibrationSettings.vibrateOn=true even when system vibrate_on=0, so we also
    // zero each vibration intensity and flip Xiaomi's haptic_feedback_disable / vibrate_in_* flags.
    private val entries = listOf(
        Entry("system", "vibrate_on", "0"),
        Entry("system", "haptic_feedback_disable", "1"),
        Entry("system", "haptic_feedback_enabled", "0"),
        Entry("system", "keyboard_vibration_enabled", "0"),
        Entry("system", "vibrate_in_normal", "0"),
        Entry("system", "vibrate_in_silent", "0"),
        Entry("system", "vibrate_when_ringing", "0"),
        Entry("system", "alarm_vibration_intensity", "0"),
        Entry("system", "haptic_feedback_intensity", "0"),
        Entry("system", "hardware_haptic_feedback_intensity", "0"),
        Entry("system", "media_vibration_intensity", "0"),
        Entry("system", "notification_vibration_intensity", "0"),
        Entry("system", "ring_vibration_intensity", "0"),
        Entry("system", "gesture_input_vibration_intensity", "0"),
        Entry("system", "keyboard_vibration_intensity", "0"),
        Entry("secure", "charging_vibration_enabled", "0"),
    )

    private val safeKey = Regex("^[a-z0-9_]+$")
    private val safeVal = Regex("^[a-zA-Z0-9._-]+$")
    private var generation = 0

    private fun read(ctx: Context, e: Entry): String? = try {
        when (e.ns) {
            "system" -> Settings.System.getString(ctx.contentResolver, e.key)
            "secure" -> Settings.Secure.getString(ctx.contentResolver, e.key)
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    fun suppress(ctx: Context) {
        if (!ShellClient.connected) return
        val gen = ++generation
        val current = entries.map { it to read(ctx, it) }
        val toChange = current.filter { (e, v) -> v != e.off }
        val alreadySaved = Prefs.vibSaved.isNotEmpty()
        if (toChange.isEmpty() && !alreadySaved) {
            ShellClient.request("sh", "cmd vibrator_manager cancel")
            return
        }
        val snapshot = if (alreadySaved) {
            Prefs.vibSaved
        } else {
            toChange.joinToString("\n") { (e, v) ->
                if (v == null) "${e.ns}:${e.key}" else "${e.ns}:${e.key}=$v"
            }.also { Prefs.vibSaved = it }
        }
        val cmds = ArrayList<String>(toChange.size + 1)
        for ((e, _) in toChange) cmds += "settings put ${e.ns} ${e.key} ${e.off}"
        cmds += "cmd vibrator_manager cancel"
        ShellClient.request("sh", cmds.joinToString("; ")) { r ->
            if (r == null && !alreadySaved && generation == gen && Prefs.vibSaved == snapshot) {
                Prefs.vibSaved = ""
            }
        }
    }

    fun restore() {
        val saved = Prefs.vibSaved
        if (saved.isEmpty()) return
        if (!ShellClient.connected) return
        val gen = ++generation
        val cmds = ArrayList<String>()
        for (line in saved.lines()) {
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val ns = line.substring(0, colon)
            if (ns != "system" && ns != "secure") continue
            val rest = line.substring(colon + 1)
            val eq = rest.indexOf('=')
            if (eq < 0) {
                if (safeKey.matches(rest)) cmds += "settings delete $ns $rest"
            } else {
                val key = rest.substring(0, eq)
                val value = rest.substring(eq + 1)
                if (safeKey.matches(key) && safeVal.matches(value)) {
                    cmds += "settings put $ns $key $value"
                }
            }
        }
        if (cmds.isEmpty()) {
            Prefs.vibSaved = ""
            return
        }
        ShellClient.request("sh", cmds.joinToString("; ")) { r ->
            if (r != null && generation == gen && Prefs.vibSaved == saved) {
                Prefs.vibSaved = ""
            }
        }
    }
}
