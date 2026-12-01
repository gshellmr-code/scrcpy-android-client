package tech.devline.scropy_ui

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** One pairing dialog capture: address/port shown by the system plus its 6-digit code. */
data class SelfPairInfo(
    /** IP:port shown in the dialog, when present (may be null — caller falls back to loopback). */
    val host: String?,
    val pairPort: Int,
    val code: String,
)

/**
 * Shizuku-style self-pairing helper.
 *
 * Watches the system "Pair device with pairing code" dialog and reads the
 * pairing port + 6-digit code straight from the UI, so this app can pair the
 * host with *itself* (wireless debugging on this very device) without the user
 * typing anything. Purely reads accessibility nodes — no shell, no root.
 */
class SelfPairAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: SelfPairAccessibilityService? = null
            private set

        /** Set while a screen waits for a fresh pairing-dialog capture. */
        @Volatile
        var listener: ((SelfPairInfo) -> Unit)? = null

        /** Last capture, kept so a screen that opens late still gets it. */
        @Volatile
        var lastCapture: SelfPairInfo? = null
            private set

        val isEnabled: Boolean get() = instance != null

        private val ADDR_RE = Regex("""\b(\d{1,3}(?:\.\d{1,3}){3}):(\d{1,5})\b""")
        private val PORT_RE = Regex("""(?i)\bport\b[^0-9]{0,24}(\d{2,5})""")
        private val CODE_LABELED_RE = Regex("""(?i)\bcode\b[^0-9]{0,40}(\d{6})""")
        private val CODE_RE = Regex("""(?<!\d)(\d{6})(?!\d)""")

        // Pairing dialogs live in Settings / Shell / SystemUI depending on OEM.
        private val DIALOG_PKGS = setOf(
            "com.android.settings",
            "com.android.shell",
            "com.android.systemui",
            "com.android.devsettings",
        )
    }

    override fun onServiceConnected() {
        instance = this
        super.onServiceConnected()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg !in DIALOG_PKGS) return
        val info = extract(rootInActiveWindow ?: return) ?: return
        lastCapture = info
        listener?.invoke(info)
    }

    override fun onInterrupt() = Unit

    /** Re-scan the window right now — used when the pairing dialog is already open. */
    fun captureNow(): SelfPairInfo? {
        val root = rootInActiveWindow ?: return null
        return extract(root)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** Walk the visible window and pull the pairing port + code out of its text nodes. */
    private fun extract(root: AccessibilityNodeInfo): SelfPairInfo? {
        val texts = mutableListOf<String>()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        if (texts.isEmpty()) return null
        val all = texts.joinToString("\n")

        val code = CODE_LABELED_RE.find(all)?.groupValues?.get(1)
            ?: CODE_RE.find(all)?.groupValues?.get(1)
            ?: return null

        val addr = ADDR_RE.find(all)
        val host = addr?.groupValues?.get(1)
        val pairPort = addr?.groupValues?.get(2)?.toIntOrNull()
            ?: PORT_RE.find(all)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        if (pairPort !in 1..65535) return null

        return SelfPairInfo(host = host, pairPort = pairPort, code = code)
    }
}
