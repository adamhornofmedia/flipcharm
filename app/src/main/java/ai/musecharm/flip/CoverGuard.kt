package ai.musecharm.flip

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.accessibility.AccessibilityEvent

/**
 * Launcher mode, the hard way. Samsung keeps the cover screen's home for its own
 * SystemUI and no app may replace it without root. This accessibility service sees
 * every window that comes up on the cover screen: when something other than the
 * charm takes it (Samsung's cover home after Home, a swipe, a widget), it puts the
 * charm straight back. Samsung lets it open there only while the app is on the
 * cover list (see CoverAccess).
 *
 * It reads no window content; it only looks at which app's window is on top.
 * Switched on by the app itself (CoverAccess), off with ⚙ → Launcher.
 */
class CoverGuard : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())
    private val back = Runnable { bringBack() }

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        if (pkg == packageName) { main.removeCallbacks(back); return }
        val cover = GadgetService.coverDisplayId(this) ?: return
        if (e.displayId != cover) return
        // Quick panel, keyboard, volume and other system pop-ups pass by; a whole screen doesn't.
        val cls = e.className?.toString() ?: ""
        val takesOver = pkg == "com.android.systemui" && cls.contains("SubHome") ||
            (pkg != "com.android.systemui" && pkg != "android" && !cls.contains("Dialog") && !isKeyboard(pkg))
        if (!takesOver) return
        android.util.Log.i("MuseCharm", "guard: $pkg/$cls took display ${e.displayId}")
        main.removeCallbacks(back)
        main.postDelayed(back, BACK_MS)
    }

    private fun isKeyboard(pkg: String) =
        pkg.contains("inputmethod") || pkg.contains("honeyboard") || pkg.contains("keyboard")

    private fun bringBack() {
        val interactive = getSystemService(PowerManager::class.java).isInteractive
        val shown = CharmBus.activityVisibleSince > CharmBus.activityHiddenSince
        android.util.Log.i("MuseCharm", "guard: bring back? on=${Prefs.stayOnTop(this)} interactive=$interactive shown=$shown")
        if (!Prefs.stayOnTop(this) || !interactive) return
        // The charm itself asked for something on top (camera permission, unlock): leave it.
        if (shown) return
        val cover = GadgetService.coverDisplayId(this) ?: return
        // Samsung moves a hidden charm to the (broken) inner display: close it there first.
        val live = CoverActivity.current
        if (live != null && live.display?.displayId != cover) {
            live.finishAndRemoveTask()
            main.postDelayed({ launch() }, 300)
        } else launch()
    }

    /** Open the charm on the cover display; started from an accessibility service, Android lets it through. */
    fun launch() {
        val cover = GadgetService.coverDisplayId(this)
        android.util.Log.i("MuseCharm", "guard: launch on $cover")
        if (cover == null) return
        val i = android.content.Intent(this, CoverActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        runCatching { startActivity(i, android.app.ActivityOptions.makeBasic().setLaunchDisplayId(cover).toBundle()) }
            .onFailure { android.util.Log.w("MuseCharm", "guard: launch on $cover failed: ${it.message}") }
    }

    override fun onServiceConnected() { instance = this }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        @Volatile var instance: CoverGuard? = null
        private const val BACK_MS = 250L
    }
}
