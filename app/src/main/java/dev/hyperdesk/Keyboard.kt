package dev.hyperdesk

import android.content.Context
import android.content.Intent
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.InputDevice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.hyperdesk.shell.ShellClient
import org.json.JSONObject
import java.util.Locale

data class ExternalKeyboard(
    val id: Int,
    val descriptor: String,
    val vendorId: Int,
    val productId: Int,
    val label: String,
    val layoutDescriptor: String,
    val layoutLabel: String,
    val layoutType: String,
    val criteria: Int,
) {
    /** True when the active layout was explicitly chosen by the user (`LAYOUT_SELECTION_CRITERIA_USER`). */
    val userSelected: Boolean get() = criteria == Keyboard.CRITERIA_USER

    val layoutDisplay: String
        get() {
            val base = layoutLabel.ifEmpty { Keyboard.formatDescriptorFallback(layoutDescriptor) }
            if (base.isEmpty()) return "Default"
            val tag = Keyboard.formatLayoutType(layoutType)
            return if (tag.isNotEmpty() && !base.contains(tag, ignoreCase = true)) "$base · $tag" else base
        }
}

data class KeyboardLayoutOption(
    val descriptor: String,
    val label: String,
    val layoutType: String,
    val collection: String,
    val locales: List<String>,
    val vendorId: Int = -1,
    val productId: Int = -1,
) {
    val typeTag: String get() = Keyboard.formatLayoutType(layoutType)

    val display: String
        get() = if (typeTag.isNotEmpty() && !label.contains(typeTag, ignoreCase = true)) "$label · $typeTag" else label

    private val searchIndex: String by lazy {
        buildString {
            append(label.lowercase(Locale.ROOT))
            if (typeTag.isNotEmpty()) append(' ').append(typeTag.lowercase(Locale.ROOT))
            if (layoutType.isNotEmpty()) append(' ').append(layoutType.lowercase(Locale.ROOT))
            if (collection.isNotEmpty()) append(' ').append(collection.lowercase(Locale.ROOT))
            for (tag in locales) {
                val loc = Locale.forLanguageTag(tag)
                append(' ').append(tag.lowercase(Locale.ROOT))
                append(' ').append(loc.language.lowercase(Locale.ROOT))
                append(' ').append(loc.getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.ROOT))
                append(' ').append(loc.getDisplayCountry(Locale.ENGLISH).lowercase(Locale.ROOT))
                append(' ').append(loc.getDisplayLanguage(loc).lowercase(Locale.ROOT))
                append(' ').append(loc.getDisplayCountry(loc).lowercase(Locale.ROOT))
                append(' ').append(loc.getDisplayName(Locale.getDefault()).lowercase(Locale.ROOT))
            }
        }
    }

    fun matches(query: String): Boolean {
        val q = query.trim().lowercase(Locale.ROOT)
        if (q.isEmpty()) return true
        return q.split(' ').filter { it.isNotEmpty() }.all { it in searchIndex }
    }

    fun compatibleWith(kbd: ExternalKeyboard): Boolean =
        (vendorId == -1 && productId == -1) || (vendorId == kbd.vendorId && productId == kbd.productId)
}

/** External physical keyboards and their active layouts. Switching runs through [ShellClient] (`SET_KEYBOARD_LAYOUT`). */
object Keyboard {
    /** `KeyboardLayoutSelectionResult.LAYOUT_SELECTION_CRITERIA_USER`. */
    const val CRITERIA_USER = 1

    private val main = Handler(Looper.getMainLooper())

    var keyboards by mutableStateOf<List<ExternalKeyboard>>(emptyList())
        private set

    var layouts by mutableStateOf<List<KeyboardLayoutOption>>(emptyList())
        private set

    var layoutsLoaded by mutableStateOf(false)
        private set

    /** False if the connected helper is an older build that does not implement keyboard layout commands. */
    var helperSupported by mutableStateOf(true)
        private set

    private var recentCache by mutableStateOf<List<String>?>(null)

    private fun recentLayouts(): List<String> =
        recentCache ?: Prefs.recentKeyboardLayouts.also { recentCache = it }

    fun isExternalKeyboard(dev: InputDevice): Boolean =
        dev.isExternal && !dev.isVirtual && dev.isEnabled &&
            dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC &&
            dev.supportsSource(InputDevice.SOURCE_KEYBOARD) &&
            !dev.name.contains("HyperDesk")

    fun findLayout(descriptor: String): KeyboardLayoutOption? =
        descriptor.takeIf { it.isNotEmpty() }?.let { d -> layouts.firstOrNull { it.descriptor == d } }

    fun refresh(ctx: Context, onDone: ((List<ExternalKeyboard>) -> Unit)? = null) {
        val app = ctx.applicationContext
        if (ShellClient.connected) {
            ShellClient.request("kbd_list") { json ->
                val parsed = json?.let(::parse)
                helperSupported = parsed != null || !ShellClient.connected
                if (parsed != null) {
                    layouts = parsed.second
                    layoutsLoaded = true
                    keyboards = parsed.first
                } else {
                    keyboards = localKeyboards(app)
                }
                onDone?.invoke(keyboards)
            }
        } else {
            val list = localKeyboards(app)
            keyboards = list
            onDone?.invoke(list)
        }
    }

    fun select(
        ctx: Context,
        keyboard: ExternalKeyboard,
        layout: KeyboardLayoutOption,
        remember: Boolean = true,
        onDone: ((Boolean) -> Unit)? = null,
    ) {
        val app = ctx.applicationContext
        ShellClient.request("kbd_set", keyboard.descriptor, layout.descriptor) { r ->
            val ok = r != null
            if (ok) {
                if (remember) Prefs.setKeyboardLayout(keyboard.descriptor, layout.descriptor)
                recordRecent(layout.descriptor)
            }
            main.postDelayed({ refresh(app) { onDone?.invoke(ok) } }, if (ok) 80 else 0)
        }
    }

    fun recordRecent(descriptor: String) {
        if (descriptor.isEmpty()) return
        val next = (listOf(descriptor) + recentLayouts().filter { it != descriptor }).take(4)
        recentCache = next
        Prefs.recentKeyboardLayouts = next
    }

    /** Returns layouts compatible with [keyboard] (or generic layouts when null), split into quick-access (active + recent) and remaining alphabetical. */
    fun orderedLayouts(keyboard: ExternalKeyboard?, activeDescriptor: String): Pair<List<KeyboardLayoutOption>, List<KeyboardLayoutOption>> {
        val pool = if (keyboard != null) {
            layouts.filter { it.compatibleWith(keyboard) }
        } else {
            layouts.filter { it.vendorId == -1 && it.productId == -1 }
        }
        val byDesc = pool.associateBy { it.descriptor }
        val pinnedDescs = LinkedHashSet<String>()
        if (activeDescriptor.isNotEmpty() && activeDescriptor in byDesc) pinnedDescs.add(activeDescriptor)
        for (r in recentLayouts()) {
            if (r in byDesc) pinnedDescs.add(r)
        }
        val pinned = pinnedDescs.mapNotNull { byDesc[it] }
        val rest = pool.filter { it.descriptor !in pinnedDescs }
        return pinned to rest
    }

    fun openSystemSettings(ctx: Context) {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK
        try {
            ctx.startActivity(Intent(Settings.ACTION_HARD_KEYBOARD_SETTINGS).addFlags(flags))
        } catch (_: Exception) {
            try {
                ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS).addFlags(flags))
            } catch (_: Exception) {
            }
        }
    }

    fun formatLayoutType(raw: String): String = when (raw.lowercase(Locale.ROOT)) {
        "qwerty" -> "QWERTY"
        "qwertz" -> "QWERTZ"
        "azerty" -> "AZERTY"
        "dvorak" -> "Dvorak"
        "colemak" -> "Colemak"
        "workman" -> "Workman"
        "turkish_q" -> "Turkish Q"
        "turkish_f" -> "Turkish F"
        else -> ""
    }

    fun formatDescriptorFallback(descriptor: String): String {
        if (descriptor.isEmpty()) return ""
        return descriptor.substringAfterLast('/')
            .removePrefix("keyboard_layout_")
            .split('_')
            .filter { it.isNotEmpty() }
            .joinToString(" ") { w ->
                if (w.length <= 2) w.uppercase(Locale.ROOT)
                else w.replaceFirstChar { it.titlecase(Locale.getDefault()) }
            }
    }

    private fun parse(json: String): Pair<List<ExternalKeyboard>, List<KeyboardLayoutOption>>? = try {
        val root = JSONObject(json)
        val layoutArr = root.getJSONArray("layouts")
        val parsedLayouts = (0 until layoutArr.length()).map { i ->
            val o = layoutArr.getJSONObject(i)
            val locales = o.optString("locales")
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            KeyboardLayoutOption(
                descriptor = o.getString("descriptor"),
                label = o.optString("label").ifEmpty { formatDescriptorFallback(o.getString("descriptor")) },
                layoutType = o.optString("layoutType"),
                collection = o.optString("collection"),
                locales = locales,
                vendorId = o.optInt("vendorId", -1),
                productId = o.optInt("productId", -1),
            )
        }.distinctBy { it.descriptor }
            .sortedWith(compareBy({ it.label.lowercase(Locale.getDefault()) }, { it.descriptor }))

        val byDesc = parsedLayouts.associateBy { it.descriptor }
        val kbdArr = root.getJSONArray("keyboards")
        val rawKbds = (0 until kbdArr.length()).map { i ->
            val o = kbdArr.getJSONObject(i)
            val lDesc = o.optString("layout")
            val opt = byDesc[lDesc]
            RawKeyboard(
                id = o.getInt("id"),
                descriptor = o.getString("descriptor"),
                vendorId = o.optInt("vendorId", 0),
                productId = o.optInt("productId", 0),
                name = o.optString("name"),
                layoutDescriptor = lDesc,
                layoutLabel = o.optString("layoutLabel").ifEmpty { opt?.label.orEmpty() },
                layoutType = opt?.layoutType.orEmpty(),
                criteria = o.optInt("criteria", 0),
            )
        }
        formatKeyboards(rawKbds) to parsedLayouts
    } catch (_: Exception) {
        null
    }

    private fun localKeyboards(ctx: Context): List<ExternalKeyboard> {
        val im = ctx.getSystemService(InputManager::class.java) ?: return emptyList()
        val seen = HashSet<String>()
        val raw = im.inputDeviceIds.asList().mapNotNull { id ->
            val dev = im.getInputDevice(id) ?: return@mapNotNull null
            if (!isExternalKeyboard(dev) || !seen.add(dev.descriptor)) return@mapNotNull null
            val saved = Prefs.keyboardLayout(dev.descriptor).orEmpty()
            val opt = findLayout(saved)
            RawKeyboard(
                id = dev.id,
                descriptor = dev.descriptor,
                vendorId = dev.vendorId,
                productId = dev.productId,
                name = dev.name,
                layoutDescriptor = saved,
                layoutLabel = opt?.label.orEmpty(),
                layoutType = opt?.layoutType.orEmpty(),
                criteria = if (saved.isNotEmpty()) CRITERIA_USER else 0,
            )
        }
        return formatKeyboards(raw)
    }

    private data class RawKeyboard(
        val id: Int,
        val descriptor: String,
        val vendorId: Int,
        val productId: Int,
        val name: String,
        val layoutDescriptor: String,
        val layoutLabel: String,
        val layoutType: String,
        val criteria: Int,
    )

    private fun formatKeyboards(raw: List<RawKeyboard>): List<ExternalKeyboard> {
        val sorted = raw.sortedWith(compareBy({ cleanName(it.name).lowercase(Locale.ROOT) }, { it.id }))
        val counts = sorted.groupingBy { cleanName(it.name) }.eachCount()
        val seen = HashMap<String, Int>()
        return sorted.map { r ->
            val base = cleanName(r.name)
            val label = if ((counts[base] ?: 0) > 1) {
                val n = (seen[base] ?: 0) + 1
                seen[base] = n
                "$base ($n)"
            } else {
                base
            }
            ExternalKeyboard(
                id = r.id,
                descriptor = r.descriptor,
                vendorId = r.vendorId,
                productId = r.productId,
                label = label,
                layoutDescriptor = r.layoutDescriptor,
                layoutLabel = r.layoutLabel,
                layoutType = r.layoutType,
                criteria = r.criteria,
            )
        }
    }

    private fun cleanName(raw: String): String = raw.trim().ifEmpty { "External keyboard" }
}
