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
 * charm straight back, through the shell helper (only the shell may open an app
 * on the cover screen).
 *
 * It reads no window content; it only looks at which app's window is on top.
 * Enabled by install.sh (adb), switched off with ⚙ → Launcher.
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
        main.removeCallbacks(back)
        main.postDelayed(back, BACK_MS)
    }

    private fun isKeyboard(pkg: String) =
        pkg.contains("inputmethod") || pkg.contains("honeyboard") || pkg.contains("keyboard")

    private fun bringBack() {
        if (!Prefs.stayOnTop(this)) return
        if (!getSystemService(PowerManager::class.java).isInteractive) return
        // The charm itself asked for something on top (camera permission, unlock): leave it.
        if (CharmBus.activityVisibleSince > CharmBus.activityHiddenSince) return
        val cover = GadgetService.coverDisplayId(this) ?: return
        // Samsung moves a hidden charm to the (broken) inner display: close it there first.
        val live = CoverActivity.current
        if (live != null && live.display?.displayId != cover) live.finishAndRemoveTask()
        GadgetService.requestComeBack(this)
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val BACK_MS = 250L
    }
}
