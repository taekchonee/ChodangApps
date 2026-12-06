package com.chodang.scout

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent

class ScoutAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: ScoutAccessibilityService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var store: ScoutStore
    private lateinit var overlay: ScoutOverlay

    @Volatile
    private var lastWindowClass: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        store = ScoutStore(this)
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        overlay = ScoutOverlay(this, wm, store) { lastWindowClass }

        if (store.pendingAutoScout) {
            store.pendingAutoScout = false
            main.postDelayed({ overlay.show() }, 400L)
        }
    }

    override fun onDestroy() {
        runCatching { overlay.hide() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString().orEmpty()
            if (pkg.isNotEmpty() && pkg != packageName) {
                lastWindowClass = event.className?.toString().orEmpty()
                if (::overlay.isInitialized) {
                    overlay.onExternalWindowChanged(pkg, lastWindowClass)
                }
            }
        }
    }

    fun showOverlay() {
        main.post { overlay.show() }
    }

    fun hideOverlay() {
        main.post { overlay.hide() }
    }
}
