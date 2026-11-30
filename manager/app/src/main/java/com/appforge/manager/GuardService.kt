package com.appforge.manager

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager

/**
 * 1) App lock: when a protected app comes to the front, shows LockActivity on top of it.
 * 2) Cache cleaner: opens each app's info screen and presses "Clear cache" (never "Clear data").
 */
class GuardService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: GuardService? = null

        private val allowed = HashSet<String>()
        fun allow(pkg: String) = synchronized(allowed) { allowed.add(pkg); Unit }
        private fun isAllowed(pkg: String) = synchronized(allowed) { allowed.contains(pkg) }
        private fun keepOnly(pkg: String) = synchronized(allowed) { allowed.retainAll(setOf(pkg)); Unit }
        private fun clearAllowed() = synchronized(allowed) { allowed.clear() }

        private val CACHE = listOf(
            "clear cache", "clear app cache",
            "مسح ذاكرة التخزين المؤقت", "مسح الذاكرة المؤقتة", "مسح التخزين المؤقت",
            "캐시 삭제", "캐시 지우기",
            "очистить кэш", "очистить кеш"
        )
        private val STORAGE = listOf("storage", "التخزين", "저장", "хранилище", "память")
        // words that mean "delete data / manage" – a row containing any of these is NEVER clicked as "Storage"
        private val BAD = listOf(
            "clear", "مسح", "삭제", "지우", "очист", "удал", "delete",
            "data", "بيانات", "데이터", "данные", "manage", "إدارة", "uninstall"
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var current: String? = null

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            clearAllowed()
            current = null
        }
    }

    // cleaner state
    @Volatile private var cleaning = false
    private var queue: List<Pair<String, String>> = emptyList()
    private var idx = 0
    private var tries = 0
    private var openedStorage = false
    private var onProgress: ((Int, Int, String) -> Unit)? = null
    private var onDone: (() -> Unit)? = null

    override fun onServiceConnected() {
        instance = this
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        cleaning = false
        try { unregisterReceiver(screenOff) } catch (_: Exception) {}
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {}

    // ---------------- lock ----------------
    private fun isIme(pkg: String): Boolean {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.any { it.packageName == pkg }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (cleaning) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg == "com.android.systemui" || isIme(pkg)) return

        if (pkg != current) {
            keepOnly(pkg)
            current = pkg
        }
        if (Locks.has(this, pkg) && !isAllowed(pkg)) {
            startActivity(
                Intent(this, LockActivity::class.java)
                    .putExtra("pkg", pkg)
                    .addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
            )
        }
    }

    // ---------------- cleaner ----------------
    fun startClean(list: List<Pair<String, String>>, p: (Int, Int, String) -> Unit, d: () -> Unit) {
        if (cleaning) return
        queue = list
        idx = 0
        onProgress = p
        onDone = d
        cleaning = true
        handler.post { begin() }
    }

    fun stopClean() {
        cleaning = false
        handler.removeCallbacksAndMessages(null)
    }

    private fun begin() {
        if (!cleaning) return
        if (idx >= queue.size) {
            finishClean()
            return
        }
        val (pkg, name) = queue[idx]
        onProgress?.invoke(idx, queue.size, name)
        tries = 0
        openedStorage = false
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
        } catch (_: Exception) {
            next()
            return
        }
        handler.postDelayed({ tick() }, 1300)
    }

    private fun next() {
        idx++
        handler.postDelayed({ begin() }, 400)
    }

    private fun tick() {
        if (!cleaning) return
        val root = rootInActiveWindow
        tries++
        if (root == null || root.packageName == packageName) {
            if (tries > 12) next() else handler.postDelayed({ tick() }, 600)
            return
        }

        val clear = find(root, CACHE, null)
        if (clear != null) {
            if (clear.isEnabled) clear.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            handler.postDelayed({ next() }, 800)
            return
        }

        if (!openedStorage) {
            val st = find(root, STORAGE, BAD)
            if (st != null) {
                st.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                openedStorage = true
                tries = 0
                handler.postDelayed({ tick() }, 900)
                return
            }
        }

        if (tries > 14) {
            next()
            return
        }
        scrollable(root)?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        handler.postDelayed({ tick() }, 700)
    }

    private fun finishClean() {
        cleaning = false
        performGlobalAction(GLOBAL_ACTION_HOME)
        handler.postDelayed({
            try {
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            } catch (_: Exception) {}
            onDone?.invoke()
        }, 500)
    }

    private fun find(root: AccessibilityNodeInfo, keys: List<String>, bad: List<String>?): AccessibilityNodeInfo? {
        for (k in keys) {
            val nodes = root.findAccessibilityNodeInfosByText(k) ?: continue
            for (n in nodes) {
                val txt = (n.text ?: n.contentDescription)?.toString()?.lowercase() ?: continue
                if (bad != null && bad.any { txt.contains(it) }) continue
                var c: AccessibilityNodeInfo? = n
                var d = 0
                while (c != null && !c.isClickable && d < 5) {
                    c = c.parent
                    d++
                }
                if (c != null && c.isClickable) return c
            }
        }
        return null
    }

    private fun scrollable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (root.isScrollable) return root
        for (i in 0 until root.childCount) {
            val c = root.getChild(i) ?: continue
            scrollable(c)?.let { return it }
        }
        return null
    }
}
