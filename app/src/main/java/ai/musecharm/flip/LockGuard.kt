package ai.musecharm.flip

import android.app.Activity
import android.app.KeyguardManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Only the owner may use the charm. While the phone is locked the avatar still shows,
 * but talking, the camera, the menu and reply text are off; a tap asks for an unlock.
 * After a few idle minutes the charm locks the phone itself (it keeps the screen on,
 * so the system would otherwise never lock), when it has been made a device admin.
 */
object LockGuard {
    fun locked(ctx: Context): Boolean =
        ctx.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true

    /** A PIN, pattern, password or fingerprint is set, so locking means something. */
    fun secure(ctx: Context): Boolean =
        ctx.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true

    fun askUnlock(activity: Activity) {
        val km = activity.getSystemService(KeyguardManager::class.java) ?: return
        km.requestDismissKeyguard(activity, null)
    }

    private fun admin(ctx: Context) = ComponentName(ctx, LockAdmin::class.java)

    fun canLock(ctx: Context): Boolean =
        ctx.getSystemService(DevicePolicyManager::class.java)?.isAdminActive(admin(ctx)) == true

    /** Lock now (screen goes off; the service brings the locked charm back). */
    /** When the charm itself locked the phone (idle), so the screen may come back on; the power key never does. */
    @Volatile var selfLockAt = 0L

    fun lockNow(ctx: Context, self: Boolean = false): Boolean {
        if (!secure(ctx) || locked(ctx) || !canLock(ctx)) return false
        if (self) selfLockAt = System.currentTimeMillis()
        return runCatching { ctx.getSystemService(DevicePolicyManager::class.java).lockNow(); true }
            .onFailure { Log.w("MuseCharm", "lockNow: ${it.message}") }
            .getOrDefault(false)
    }
}

/** Device admin with the single "force lock" policy, enabled by install.sh (adb). */
class LockAdmin : DeviceAdminReceiver()
