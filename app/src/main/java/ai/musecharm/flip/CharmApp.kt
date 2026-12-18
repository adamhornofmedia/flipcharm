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

/** A passing face over the mood: Muse's charm.mood, the charger, a finished timer. */
enum class Expression(val emoji: String) {
    NONE(""), HAPPY("😊"), CELEBRATE("🎉"), LOVE("❤️"), SURPRISED("😮"), SAD("😢"), SLEEPY("😴"), TIRED("🪫");
    companion object {
        fun of(name: String): Expression? = values().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) && it != NONE }
    }
}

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
    /** A passing face until [expressionUntil] (ms); [expressionSeq] bumps on every new one. */
    val expression: Expression = Expression.NONE,
    val expressionUntil: Long = 0L,
    val expressionSeq: Int = 0,
    /** Battery: percent (-1 unknown), on a charger, too low (tired face until charged). */
    val battery: Int = -1,
    val charging: Boolean = false,
    val lowBattery: Boolean = false,
    /** A running countdown (charm.timer, focus timer): start and end in ms, 0 = none. */
    val timerStart: Long = 0L,
    val timerEnd: Long = 0L,
    val timerLabel: String = "",
    /** Screen brightness Muse asked for (charm.brightness), 0..1, or -1 for the system's. */
    val brightness: Float = -1f,
    /** The last few things shown on the screen, newest first (swipe up to read them again). */
    val history: List<String> = emptyList(),
) {
    /** The expression if it is still showing. */
    fun face(now: Long = System.currentTimeMillis()): Expression =
        if (expression != Expression.NONE && now < expressionUntil) expression
        else if (lowBattery && !charging) Expression.TIRED else Expression.NONE
}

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
            val old = state
            var next = change(old)
            // Remember what was shown, to read it again later.
            if (next.text.isNotBlank() && next.text != old.text && next.mood != Mood.PAIRING && next.history.firstOrNull() != next.text) {
                next = next.copy(history = (listOf(next.text) + next.history).take(HISTORY))
            }
            state = next
            listeners.forEach { it(state) }
        }
    }

    fun listen(l: (CharmState) -> Unit) { listeners += l; l(state) }

    /** Show [e] for [ms] milliseconds. */
    fun react(e: Expression, ms: Long) = update {
        it.copy(expression = e, expressionUntil = System.currentTimeMillis() + ms, expressionSeq = it.expressionSeq + 1)
    }

    private const val HISTORY = 5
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
