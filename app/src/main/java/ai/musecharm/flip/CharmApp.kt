package ai.musecharm.flip

import android.app.Application
import android.os.Handler
import android.os.Looper
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/** What the cover screen shows. The service and Python update it; the activity draws it. */
enum class Mood { OFFLINE, IDLE, LISTENING, THINKING, SPEAKING, PAIRING }

data class CharmState(
    val mood: Mood = Mood.OFFLINE,
    val status: String = tr(R.string.starting),
    val text: String = "",
    val emoji: String = "",
    /** File of the Muse's own avatar still, synced from the Gadget API, or "". */
    val avatar: String = "",
    /** The avatar's animation clips: kind (idle, working, …) to MP4 file. */
    val clips: Map<String, String> = emptyMap(),
    /** Bumped for a celebration (pairing done): the avatar plays its milestone clip once. */
    val cheer: Int = 0,
)

/** Process-wide state with listeners on the main thread. */
object CharmBus {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(CharmState) -> Unit>()

    @Volatile var state = CharmState()
        private set

    /** True while the Muse link is registered. */
    @Volatile var online = false

    @Volatile var activityVisibleSince = 0L
    @Volatile var activityHiddenSince = 0L

    fun update(change: (CharmState) -> CharmState) {
        main.post {
            state = change(state)
            listeners.forEach { it(state) }
        }
    }

    fun listen(l: (CharmState) -> Unit) { listeners += l; l(state) }
    fun unlisten(l: (CharmState) -> Unit) { listeners -= l }
}

/** A UI string in the phone's language (English, or Czech on a Czech phone). */
fun tr(id: Int, vararg args: Any): String = CharmApp.context.getString(id, *args)

class CharmApp : Application() {
    override fun onCreate() {
        super.onCreate()
        context = this
        if (!Python.isStarted()) Python.start(AndroidPlatform(this))
    }

    companion object {
        lateinit var context: Application
            private set

        fun bridge(): PyObject = Python.getInstance().getModule("charm_bridge")

        fun bridgeState(): JSONObject = try {
            JSONObject(bridge().callAttr("state").toString())
        } catch (e: Exception) {
            JSONObject()
        }
    }
}
