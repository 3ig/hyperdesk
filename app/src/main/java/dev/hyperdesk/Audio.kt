package dev.hyperdesk

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.hyperdesk.shell.ShellClient
import org.json.JSONObject

data class AudioOutput(
    val id: Int,
    val type: Int,
    val label: String,
    val kind: String,
    val address: String,
    val active: Boolean,
    val preferred: Boolean,
) {
    val isUsb: Boolean
        get() = type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            type == AudioDeviceInfo.TYPE_USB_ACCESSORY
}

/** Media output devices (`STRATEGY_MEDIA`). Switching runs through [ShellClient] (`MODIFY_AUDIO_ROUTING`). */
object Audio {
    val MEDIA_TYPES = setOf(
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_HDMI,
        AudioDeviceInfo.TYPE_HDMI_ARC,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_DOCK,
        AudioDeviceInfo.TYPE_AUX_LINE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_HDMI_EARC,
        AudioDeviceInfo.TYPE_BLE_BROADCAST,
        AudioDeviceInfo.TYPE_DOCK_ANALOG,
    )

    private const val USB_SUBCLASS_AUDIO_STREAMING = 2

    private val main = Handler(Looper.getMainLooper())

    var outputs by mutableStateOf<List<AudioOutput>>(emptyList())
        private set

    /** True when AudioService currently has any preferred media device (even if currently unplugged). */
    var hasPreferred by mutableStateOf(false)
        private set

    /** False if the connected helper is an older build that does not implement audio routing commands. */
    var helperSupported by mutableStateOf(true)
        private set

    /** USB audio-output devices seen by UsbManager when Android's AudioManager has not registered any USB output. */
    var unregisteredUsb by mutableStateOf<List<String>>(emptyList())
        private set

    val active: AudioOutput?
        get() = outputs.firstOrNull { it.active } ?: outputs.firstOrNull { it.preferred }

    fun refresh(ctx: Context, onDone: ((List<AudioOutput>) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (ShellClient.connected) {
            ShellClient.request("audio_list") { json ->
                val parsed = json?.let(::parse)
                helperSupported = parsed != null || !ShellClient.connected
                val list = parsed?.first ?: localOutputs(app)
                outputs = list
                hasPreferred = parsed?.second ?: false
                unregisteredUsb = if (list.any { it.isUsb }) emptyList() else rawUsbAudioNames(app)
                onDone?.invoke(list)
            }
        } else {
            val list = localOutputs(app)
            outputs = list
            hasPreferred = false
            unregisteredUsb = if (list.any { it.isUsb }) emptyList() else rawUsbAudioNames(app)
            onDone?.invoke(list)
        }
    }

    fun select(ctx: Context, device: AudioOutput, onDone: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        ShellClient.request("audio_set", device.id) { r ->
            val ok = r != null
            if (ok) Prefs.audioManaged = true
            main.postDelayed({ refresh(app) { onDone?.invoke(ok) } }, if (ok) 80 else 0)
        }
    }

    fun clear(ctx: Context, onDone: ((Boolean) -> Unit)? = null) {
        val app = ctx.applicationContext
        ShellClient.request("audio_clear") { r ->
            val ok = r != null
            if (ok) Prefs.audioManaged = false
            main.postDelayed({ refresh(app) { onDone?.invoke(ok) } }, if (ok) 80 else 0)
        }
    }

    /** Developer options -> "Disable USB audio routing". When on, Android ignores USB DACs and interfaces. */
    fun usbRoutingDisabled(ctx: Context): Boolean =
        Settings.Secure.getInt(ctx.contentResolver, "usb_audio_automatic_routing_disabled", 0) != 0

    fun enableUsbRouting(ctx: Context, onDone: (() -> Unit)? = null) {
        val app = ctx.applicationContext
        try {
            Settings.Secure.putInt(app.contentResolver, "usb_audio_automatic_routing_disabled", 0)
            refresh(app) { onDone?.invoke() }
            return
        } catch (_: SecurityException) {
        }
        ShellClient.request("sh", "settings put secure usb_audio_automatic_routing_disabled 0") {
            refresh(app) { onDone?.invoke() }
        }
    }

    private fun parse(json: String): Pair<List<AudioOutput>, Boolean>? = try {
        val root = JSONObject(json)
        val arr = root.getJSONArray("devices")
        val raw = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Raw(
                id = o.getInt("id"),
                type = o.getInt("type"),
                name = o.optString("name"),
                address = o.optString("address"),
                active = o.optBoolean("active"),
                preferred = o.optBoolean("preferred"),
            )
        }
        format(raw) to root.optBoolean("hasPreferred", raw.any { it.preferred })
    } catch (_: Exception) {
        null
    }

    private fun localOutputs(ctx: Context): List<AudioOutput> {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return emptyList()
        val raw = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in MEDIA_TYPES }
            .distinctBy { d ->
                if (d.address.isNotEmpty()) "${d.type}:a:${d.address}" else "${d.type}:n:${d.productName}"
            }
            .map {
                Raw(
                    id = it.id,
                    type = it.type,
                    name = it.productName?.toString().orEmpty(),
                    address = it.address,
                    active = false,
                    preferred = false,
                )
            }
        return format(raw)
    }

    private data class Raw(
        val id: Int,
        val type: Int,
        val name: String,
        val address: String,
        val active: Boolean,
        val preferred: Boolean,
    )

    private fun format(raw: List<Raw>): List<AudioOutput> {
        val sorted = raw.sortedWith(compareBy<Raw>({ orderOf(it.type) }, { baseLabel(it.type, it.name).lowercase() }, { it.id }))
        val counts = sorted.groupingBy { baseLabel(it.type, it.name) }.eachCount()
        val seen = HashMap<String, Int>()
        return sorted.map { r ->
            val base = baseLabel(r.type, r.name)
            val label = if ((counts[base] ?: 0) > 1) {
                val n = (seen[base] ?: 0) + 1
                seen[base] = n
                val card = Regex("card=(\\d+);device=(\\d+)").find(r.address)
                    ?.let { "card ${it.groupValues[1]}:${it.groupValues[2]}" }
                "$base (${card ?: n})"
            } else {
                base
            }
            AudioOutput(r.id, r.type, label, kindOf(r.type), r.address, r.active, r.preferred)
        }
    }

    private fun cleanProductName(raw: String): String {
        val trimmed = raw.trim()
            .removePrefix("USB-Audio - ")
            .removePrefix("USB Audio - ")
            .trim()
        if (trimmed.isEmpty() || trimmed.equals(Build.MODEL, ignoreCase = true)) return ""
        return trimmed
    }

    private fun baseLabel(type: Int, rawName: String): String {
        val name = cleanProductName(rawName)
        return when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> name.ifEmpty { "USB audio" }
            AudioDeviceInfo.TYPE_USB_HEADSET -> name.ifEmpty { "USB headset" }
            AudioDeviceInfo.TYPE_HDMI -> name.ifEmpty { "Monitor (HDMI / DP)" }
            AudioDeviceInfo.TYPE_HDMI_ARC -> name.ifEmpty { "HDMI ARC" }
            AudioDeviceInfo.TYPE_HDMI_EARC -> name.ifEmpty { "HDMI eARC" }
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> name.ifEmpty { "Wired headset" }
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> name.ifEmpty { "Wired headphones" }
            AudioDeviceInfo.TYPE_LINE_ANALOG -> name.ifEmpty { "Line out" }
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> name.ifEmpty { "Digital out" }
            AudioDeviceInfo.TYPE_AUX_LINE -> name.ifEmpty { "AUX out" }
            AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> name.ifEmpty { "Dock audio" }
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> name.ifEmpty { "Bluetooth" }
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST ->
                name.ifEmpty { "Bluetooth LE Audio" }
            AudioDeviceInfo.TYPE_HEARING_AID -> name.ifEmpty { "Hearing aid" }
            else -> name.ifEmpty { "Audio output" }
        }
    }

    private fun kindOf(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST -> "Bluetooth"
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> "Wired"
        AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> "Dock"
        AudioDeviceInfo.TYPE_HEARING_AID -> "Hearing aid"
        else -> "Phone"
    }

    /** Dedicated USB audio interfaces/DACs rank ahead of built-in dock headset jacks. */
    private fun orderOf(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE -> 0
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> 1
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_AUX_LINE -> 2
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_BROADCAST, AudioDeviceInfo.TYPE_HEARING_AID -> 3
        AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC,
        AudioDeviceInfo.TYPE_DOCK, AudioDeviceInfo.TYPE_DOCK_ANALOG -> 4
        else -> 5
    }

    /** Only match USB AudioStreaming interfaces with an isochronous OUT endpoint (excludes mics, webcams and MIDI). */
    private fun rawUsbAudioNames(ctx: Context): List<String> = try {
        val um = ctx.getSystemService(UsbManager::class.java) ?: return emptyList()
        um.deviceList.values.filter { dev ->
            (0 until dev.interfaceCount).any { i ->
                val intf = dev.getInterface(i)
                intf.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                    intf.interfaceSubclass == USB_SUBCLASS_AUDIO_STREAMING &&
                    (0 until intf.endpointCount).any { e ->
                        val ep = intf.getEndpoint(e)
                        ep.direction == UsbConstants.USB_DIR_OUT && ep.type == UsbConstants.USB_ENDPOINT_XFER_ISOC
                    }
            }
        }.map { dev ->
            listOfNotNull(dev.manufacturerName?.trim()?.takeIf { it.isNotEmpty() }, dev.productName?.trim()?.takeIf { it.isNotEmpty() })
                .distinct()
                .joinToString(" ")
                .ifEmpty { "USB audio (%04x:%04x)".format(dev.vendorId, dev.productId) }
        }
    } catch (_: Exception) {
        emptyList()
    }
}
