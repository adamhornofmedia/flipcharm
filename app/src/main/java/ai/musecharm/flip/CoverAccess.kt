package ai.musecharm.flip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log

/**
 * What lets the charm hold the cover screen, kept in place by the app itself once
 * install.sh has granted WRITE_SECURE_SETTINGS over adb (that grant survives restarts):
 *
 * - Samsung opens an app on the cover screen only if it is on Good Lock MultiStar's cover
 *   list; anything else is moved to the main screen. The system reads that list from slot 26
 *   of the secure setting `multistar_setting_repository` ("pkg,userId;…"). Found by OpenCover
 *   (github.com/Shmubbier/OpenCover, CoverAllowList). Without MultiStar the setting doesn't
 *   exist, so it is created with only the charm in it.
 * - The launcher-mode accessibility service (CoverGuard), which Android switches off when the
 *   app is reinstalled.
 */
object CoverAccess {
    private const val KEY = "multistar_setting_repository"

    private val main = Handler(Looper.getMainLooper())
    private var watching = false

    fun granted(ctx: Context) =
        ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Put the charm on the cover list and switch the guard on (launcher mode), if allowed to. */
    fun ensure(ctx: Context) {
        if (!granted(ctx)) return
        val cr = ctx.contentResolver
        val me = "${ctx.packageName},0"
        runCatching {
            val next = withCharm(Settings.Secure.getString(cr, KEY), me)
            if (next != null) { Settings.Secure.putString(cr, KEY, next); Log.i(TAG, "added to the cover list") }
        }.onFailure { Log.w(TAG, "cover list: ${it.message}") }
        if (Prefs.stayOnTop(ctx)) runCatching { setGuard(ctx, true) }.onFailure { Log.w(TAG, "guard: ${it.message}") }
    }

    /** MultiStar may rewrite the list from its own copy (at boot): put the charm back. */
    fun watch(ctx: Context) {
        if (watching || !granted(ctx)) return
        watching = true
        val app = ctx.applicationContext
        val again = Runnable { ensure(app) }
        app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(KEY), false, object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) { main.removeCallbacks(again); main.postDelayed(again, 2_000) }
        })
    }

    /** Switch the CoverGuard accessibility service on or off, keeping any others the owner uses. */
    fun setGuard(ctx: Context, on: Boolean) {
        if (!granted(ctx)) return
        val cr = ctx.contentResolver
        val me = "${ctx.packageName}/${CoverGuard::class.java.name}"
        val now = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        val list = now.split(':').filter { it.isNotBlank() && it != "null" }
        val has = list.any { it == me || it == "${ctx.packageName}/.CoverGuard" }
        if (on == has) return
        val next = if (on) list + me else list.filter { it != me && it != "${ctx.packageName}/.CoverGuard" }
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":"))
        if (on) Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
    }

    private const val TAG = "MuseCharm"
}

/**
 * [repo] with [me] ("pkg,userId") in its cover-app slot; a fresh setting when there is none;
 * null when it is already there or the layout is unknown (then it is left alone).
 */
fun withCharm(repo: String?, me: String): String? {
    if (repo == null || repo == "null" || repo.isBlank()) {
        return List(SLOT_COUNT) { if (it == COVER_INDEX) me else "0" }.joinToString("/")
    }
    val slots = repo.split('/').toMutableList()
    if (slots.size <= COVER_INDEX) return null
    val list = slots[COVER_INDEX].split(';').filter { it.isNotEmpty() && it != "0" }
    if (list.any { !it.contains(',') }) return null
    if (me in list) return null
    slots[COVER_INDEX] = (list + me).joinToString(";")
    return slots.joinToString("/")
}

private const val SLOT_COUNT = 30
private const val COVER_INDEX = 25
