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

    fun wifiName(): String = ""

    /** Python: the Muse's avatar still is saved at [path] (new or unchanged). */
    fun onAvatar(path: String) = CharmBus.update { it.copy(avatar = path) }

    fun onClips(json: String) = CharmBus.update { it.copy(clips = parseClips(json)) }

    companion object {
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
