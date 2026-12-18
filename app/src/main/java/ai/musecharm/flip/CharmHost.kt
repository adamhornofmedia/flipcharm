package ai.musecharm.flip

import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import org.json.JSONObject

/**
 * The object Python calls back into (charm_bridge._host). Method names are
 * part of that contract; Chaquopy calls them from Python's threads.
 */
class CharmHost(private val service: GadgetService) {

    fun onStatus(state: String, detail: String) {
        CharmBus.online = state == "online"
        CharmBus.update {
            when (state) {
                "online" -> it.copy(
                    mood = if (it.mood == Mood.OFFLINE) Mood.IDLE else it.mood,
                    status = tr(R.string.connected_to, detail),
                )
                "connecting" -> it.copy(status = tr(R.string.connecting))
                else -> it.copy(mood = if (it.mood == Mood.PAIRING) it.mood else Mood.OFFLINE,
                                status = tr(R.string.offline_retrying))
            }
        }
    }

    fun show(text: String, emoji: String) {
        service.wakeScreen()
        CharmBus.update { it.copy(text = text, emoji = emoji, mood = if (CharmBus.online) Mood.IDLE else it.mood) }
    }

    fun say(text: String) {
        service.wakeScreen()
        CharmBus.update { it.copy(text = text, emoji = "") }
        service.speak(text)
    }

    fun battery(): String {
        val i = service.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        return JSONObject().put("percent", pct).put("charging", plugged).toString()
    }

    /** charm.mood: a face for [seconds]; returns "" or why not. */
    fun mood(name: String, seconds: Int): String {
        val e = Expression.of(name) ?: return "unknown mood: $name"
        CharmBus.react(e, seconds.coerceIn(1, 60) * 1000L)
        return ""
    }

    /** charm.timer: start a countdown (0 cancels); returns when it ends (ms) or 0. */
    fun timer(seconds: Int, label: String): Long {
        val s = seconds.coerceIn(0, MAX_TIMER_S)
        android.os.Handler(android.os.Looper.getMainLooper()).post { service.startTimer(s, label) }
        return if (s == 0) 0L else System.currentTimeMillis() + s * 1000L
    }

    /** charm.brightness: 0..100 percent, or a negative number for the phone's own brightness. */
    fun brightness(percent: Int) = CharmBus.update {
        it.copy(brightness = if (percent < 0) -1f else percent.coerceIn(1, 100) / 100f)
    }

    /** charm.dnd: nothing spoken aloud for [minutes] (0 ends it). */
    fun dnd(minutes: Int): Long {
        val until = if (minutes <= 0) 0L else System.currentTimeMillis() + minutes.coerceAtMost(720) * 60_000L
        Prefs.setDndUntil(service, until)
        if (until > 0) service.stopSpeaking()
        return until
    }

    fun wifiName(): String = ""

    /** Python: the Muse's avatar still is saved at [path] (new or unchanged). */
    fun onAvatar(path: String) = CharmBus.update { it.copy(avatar = path) }

    fun onClips(json: String) = CharmBus.update { it.copy(clips = parseClips(json)) }

    companion object {
        const val MAX_TIMER_S = 6 * 3600
        fun parseClips(json: String): Map<String, String> = runCatching {
            val o = org.json.JSONObject(json)
            o.keys().asSequence().associateWith { o.getJSONObject(it).getString("file") }
        }.getOrDefault(emptyMap())
    }

    // -- BLE pairing transport (see BleSetupServer) --

    fun bleSend(packets: Array<ByteArray>) = service.ble?.send(packets) ?: Unit
    fun bleMtu(): Int = service.ble?.mtu ?: 23
    fun bleDisconnect(delay: Double) = service.ble?.disconnect((delay * 1000).toLong()) ?: Unit
    fun onPaired() = service.onPaired()

}
