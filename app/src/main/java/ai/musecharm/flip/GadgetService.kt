package ai.musecharm.flip

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.media.RingtoneManager
import android.os.BatteryManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Runs all the time: keeps Python's gadget loop (the Muse link) alive, owns
 * text-to-speech and BLE pairing, and brings the cover-screen UI back if it
 * disappears.
 */
class GadgetService : Service() {

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    var ble: BleSetupServer? = null
        private set
    /** The phone lies screen down: say nothing until it is turned back. */
    @Volatile var faceDown = false
    /** Battery temperature in °C (for diagnostics and the heat warning). */
    @Volatile var batteryTemp = 0f
        private set
    private val briefer = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForeground(1, notification(getString(R.string.running)), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)

        val pm = getSystemService(PowerManager::class.java)
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "musecharm:link").apply {
            setReferenceCounted(false); acquire()
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "musecharm:wifi").apply {
            setReferenceCounted(false); acquire()
        }
        applyAlwaysOn()
        CharmBus.listen(widgetSync)
        registerReceiver(screenReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        })
        registerReceiver(batteryReceiver, android.content.IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED); addAction(Intent.ACTION_POWER_CONNECTED); addAction(Intent.ACTION_POWER_DISCONNECTED)
        })

        // Google's engine has neural Czech voices; Samsung's often has no Czech pack at all.
        val google = "com.google.android.tts"
        val engine = if (runCatching { packageManager.getPackageInfo(google, 0) }.isSuccess) google else null
        tts = TextToSpeech(this, { status ->
            if (status == TextToSpeech.SUCCESS) {
                pickVoice()
                ttsReady = true
            }
        }, engine)

        val host = CharmHost(this)
        worker.execute {
            try {
                CharmApp.bridge().callAttr("start", filesDir.absolutePath, host)
                val clips = CharmHost.parseClips(CharmApp.bridge().callAttr("cached_clips").toString())
                if (clips.isNotEmpty()) CharmBus.update { it.copy(clips = clips) }
                val cached = CharmApp.bridge().callAttr("cached_avatar").toString()
                if (cached.isNotEmpty()) CharmBus.update { it.copy(avatar = cached) }
                refreshSetupStatus()
            } catch (e: Exception) {
                Log.e(TAG, "python start failed", e)
                CharmBus.update { it.copy(status = "Chyba startu: ${e.message}") }
            }
        }
        main.postDelayed(watchdog, WATCHDOG_MS)
        main.postDelayed(clock, CLOCK_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAIR -> startPairing()
            ACTION_SHOW_UI -> showCoverUi(intent.getIntExtra(EXTRA_DISPLAY, -1))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        ble?.stop()
        tts?.shutdown()
        cpuLock?.release()
        wifiLock?.release()
        screenLock?.release()
        runCatching { unregisterReceiver(screenReceiver) }
        runCatching { unregisterReceiver(batteryReceiver) }
        CharmBus.unlisten(widgetSync)
        instance = null
        super.onDestroy()
    }

    // -- Status ----------------------------------------------------------------

    fun refreshSetupStatus() {
        val s = CharmApp.bridgeState()
        val msg = when {
            !s.optBoolean("has_token") -> getString(R.string.need_token)
            !s.optBoolean("paired") -> getString(R.string.not_paired)
            else -> null
        }
        if (msg != null) CharmBus.update { it.copy(status = msg, mood = Mood.OFFLINE) }
    }

    // -- Speech ----------------------------------------------------------------

    /**
     * Read [text] aloud. Quiet hours, do-not-disturb and a face-down phone keep it silent unless
     * the owner asked for it right now ([force]: a tap on the avatar). While locked nothing is read,
     * except what the owner set up to be heard ([whenLocked]: the morning briefing, a timer's end).
     */
    fun speak(text: String, force: Boolean = false, whenLocked: Boolean = false) {
        if (!ttsReady || !Prefs.voice(this)) return
        if (LockGuard.locked(this) && !whenLocked) return
        if (!force && (Prefs.quiet(this) || faceDown)) return
        CharmBus.update { it.copy(mood = Mood.SPEAKING) }
        val id = "r" + System.nanoTime()
        tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = back()
            @Deprecated("Deprecated in Java") override fun onError(utteranceId: String?) = back()
            private fun back() = CharmBus.update {
                it.copy(mood = if (CharmBus.online) Mood.IDLE else Mood.OFFLINE)
            }
        })
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
    }

    private var player: android.media.MediaPlayer? = null

    /** Play Muse's own voice for a reply; falls back to Google TTS reading [text]. */
    fun playMuse(path: String, text: String) {
        if (!Prefs.voice(this) || LockGuard.locked(this) || Prefs.quiet(this) || faceDown) return
        stopSpeaking()
        try {
            player = android.media.MediaPlayer().apply {
                setDataSource(path)
                setOnCompletionListener { done() }
                setOnErrorListener { _, _, _ -> done(); speak(text); true }
                prepare()
                start()
            }
            CharmBus.update { it.copy(mood = Mood.SPEAKING) }
        } catch (e: Exception) {
            Log.w(TAG, "Muse audio failed: ${e.message}")
            done(); speak(text)
        }
    }

    private fun done() {
        player?.release(); player = null
        CharmBus.update { it.copy(mood = if (CharmBus.online) Mood.IDLE else Mood.OFFLINE) }
    }

    fun stopSpeaking() {
        tts?.stop()
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
    }

    /** The best voice for the phone's language: highest quality, offline first (no lag, works without network). */
    private fun pickVoice() {
        val t = tts ?: return
        val lang = Locale.getDefault()
        val voices = runCatching { t.voices }.getOrNull().orEmpty()
            .filter { it.locale.language == lang.language && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        val best = voices.maxWithOrNull(compareBy({ it.quality }, { !it.isNetworkConnectionRequired }, { -it.latency }))
        if (best != null) t.voice = best else t.language = lang
        t.setSpeechRate(1.05f)
        Log.i(TAG, "tts engine=${t.defaultEngine} voice=${best?.name} quality=${best?.quality} " +
            "network=${best?.isNetworkConnectionRequired} voices for ${lang.language}=${voices.size}")
    }

    // -- Battery: charger and low-battery reactions, heat and charging warnings -----

    private var warnedLow = false
    private var warnedHotAt = 0L
    private var warnedNotCharging = false
    private var pluggedSince = 0L

    private val batteryReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_POWER_CONNECTED -> {
                    pluggedSince = System.currentTimeMillis(); warnedNotCharging = false
                    CharmBus.react(Expression.HAPPY, 3_500)
                }
                Intent.ACTION_POWER_DISCONNECTED -> { pluggedSince = 0L; CharmBus.react(Expression.SURPRISED, 2_000) }
                Intent.ACTION_BATTERY_CHANGED -> onBattery(i)
            }
        }
    }

    private fun onBattery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val status = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        batteryTemp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
        val now = System.currentTimeMillis()
        if (plugged && pluggedSince == 0L) pluggedSince = now
        if (!plugged) pluggedSince = 0L

        val low = !plugged && pct in 0..LOW_BATTERY
        if (low && !warnedLow) {
            warnedLow = true
            val plea = getString(R.string.battery_low, pct)
            CharmBus.update { it.copy(text = plea, emoji = "🪫") }
            speak(plea)
        }
        if (plugged || pct > LOW_BATTERY + 5) warnedLow = false

        if (plugged && batteryTemp >= HOT_C && now - warnedHotAt > HOT_REPEAT_MS) {
            warnedHotAt = now
            CharmBus.update { it.copy(text = getString(R.string.battery_hot, batteryTemp.toInt()), emoji = "🌡️") }
            CharmBus.react(Expression.SURPRISED, 4_000)
        }
        // On the charger for a minute and still discharging: a bad cable or charger.
        if (plugged && status == BatteryManager.BATTERY_STATUS_DISCHARGING && now - pluggedSince > 60_000 && !warnedNotCharging) {
            warnedNotCharging = true
            CharmBus.update { it.copy(text = getString(R.string.not_charging), emoji = "🔌") }
        }

        val s = CharmBus.state
        if (s.battery != pct || s.charging != plugged || s.lowBattery != low) {
            CharmBus.update { it.copy(battery = pct, charging = plugged, lowBattery = low) }
        }
    }

    // -- Timer (charm.timer) and the focus timer -----------------------------------

    /** 0 = a plain timer, 1 = focus (a break follows), 2 = the break. */
    private var focusPhase = 0

    fun startTimer(seconds: Int, label: String, phase: Int = 0) {
        main.removeCallbacks(timerDone)
        focusPhase = phase
        if (seconds <= 0) {
            CharmBus.update { it.copy(timerStart = 0L, timerEnd = 0L, timerLabel = "") }
            return
        }
        val now = System.currentTimeMillis()
        CharmBus.update { it.copy(timerStart = now, timerEnd = now + seconds * 1000L, timerLabel = label) }
        main.postDelayed(timerDone, seconds * 1000L)
    }

    fun startFocus() = startTimer(FOCUS_MIN * 60, getString(R.string.focus_label), phase = 1)

    private val timerDone = Runnable {
        val label = CharmBus.state.timerLabel
        val phase = focusPhase
        CharmBus.update { it.copy(timerStart = 0L, timerEnd = 0L, timerLabel = "") }
        val msg = when {
            phase == 1 -> getString(R.string.focus_done, BREAK_MIN)
            phase == 2 -> getString(R.string.break_done)
            label.isBlank() -> getString(R.string.timer_done)
            else -> getString(R.string.timer_done_label, label)
        }
        wakeScreen()
        CharmBus.update { it.copy(text = msg, emoji = "⏰") }
        CharmBus.react(if (phase == 1) Expression.CELEBRATE else Expression.SURPRISED, 5_000)
        alert()
        // A label can be personal: while locked only the plain "time's up" is heard.
        val spoken = if (LockGuard.locked(this)) getString(R.string.timer_done) else msg
        main.postDelayed({ speak(spoken, whenLocked = true) }, 1_200)
        if (phase == 1) startTimer(BREAK_MIN * 60, getString(R.string.break_label), phase = 2)
        else focusPhase = 0
    }

    private fun alert() {
        runCatching {
            getSystemService(Vibrator::class.java)?.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 180, 120, 180, 120, 320), -1))
        }
        if (!Prefs.quiet(this) && !faceDown) runCatching {
            RingtoneManager.getRingtone(this, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play()
        }
    }

    // -- Morning briefing ----------------------------------------------------------

    private val clock = object : Runnable {
        override fun run() {
            checkMorning()
            main.postDelayed(this, CLOCK_MS)
        }
    }

    private fun checkMorning() {
        val at = Prefs.morningAt(this)
        if (at < 0 || !CharmBus.online) return
        val cal = Calendar.getInstance()
        val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val day = "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.DAY_OF_YEAR)}"
        // Up to 90 minutes late (offline at the time), once a day.
        if (minute < at || minute > at + 90 || Prefs.morningDone(this) == day) return
        Prefs.setMorningDone(this, day)
        morningBriefing()
    }

    /** Ask Muse for a short spoken start of the day and read it aloud. */
    fun morningBriefing() {
        if (!CharmBus.online) return
        wakeScreen()
        CharmBus.update { it.copy(mood = Mood.THINKING, text = "", emoji = "") }
        briefer.execute {
            val result = runCatching {
                org.json.JSONObject(CharmApp.bridge().callAttr("ask_text", getString(R.string.morning_prompt), false).toString())
            }.getOrElse { org.json.JSONObject().put("ok", false) }
            val text = result.optString("reply", "")
            main.post {
                if (result.optBoolean("ok") && text.isNotBlank()) {
                    CharmBus.update { it.copy(mood = Mood.IDLE, text = text, emoji = "☀️") }
                    CharmBus.react(Expression.HAPPY, 4_000)
                    speak(text, whenLocked = true)
                } else {
                    CharmBus.update { it.copy(mood = if (CharmBus.online) Mood.IDLE else Mood.OFFLINE) }
                }
            }
        }
    }

    // -- Pairing ---------------------------------------------------------------

    fun startPairing() {
        if (ble != null) return
        worker.execute {
            val name = try {
                CharmApp.bridge().callAttr("pairing_open").toString()
            } catch (e: Exception) { Log.e(TAG, "pairing_open", e); "" }
            main.post {
                if (name.isEmpty()) {
                    CharmBus.update { it.copy(status = getString(R.string.token_first)) }
                    return@post
                }
                try {
                    ble = BleSetupServer(this, name).also { it.start() }
                    CharmBus.update {
                        it.copy(mood = Mood.PAIRING, status = getString(R.string.pairing_open),
                                text = getString(R.string.pairing_steps, name), emoji = "")
                    }
                    main.postDelayed(pairingTimeout, PAIRING_WINDOW_MS)
                } catch (e: Exception) {
                    Log.e(TAG, "ble", e)
                    stopPairing("Bluetooth nejde spustit: ${e.message}")
                }
            }
        }
    }

    private val pairingTimeout = Runnable { stopPairing(getString(R.string.pairing_expired)) }

    fun stopPairing(message: String) {
        main.removeCallbacks(pairingTimeout)
        ble?.stop()
        ble = null
        worker.execute { runCatching { CharmApp.bridge().callAttr("pairing_close") } }
        CharmBus.update { it.copy(mood = if (CharmBus.online) Mood.IDLE else Mood.OFFLINE, status = message, text = "") }
        worker.execute { refreshSetupStatus() }
    }

    /** Python: setup finished and the device tokens are saved. */
    fun onPaired() {
        CharmBus.update { it.copy(cheer = it.cheer + 1) }
        main.postDelayed({ stopPairing(getString(R.string.paired_connecting)) }, 1500)
    }

    // -- Keeping the cover UI up ------------------------------------------------

    private var screenLock: PowerManager.WakeLock? = null
    private val widgetSync: (CharmState) -> Unit = { st -> runCatching { CharmWidget.refresh(this, st) } }

    /**
     * 24/7: keep the screen from timing out whichever window is on top (Samsung's cover
     * home can take over), and when it goes off anyway (power key, lock) bring the charm back.
     */
    fun applyAlwaysOn() {
        if (Prefs.alwaysOn(this)) {
            if (screenLock == null) {
                @Suppress("DEPRECATION")
                screenLock = getSystemService(PowerManager::class.java).newWakeLock(
                    PowerManager.SCREEN_DIM_WAKE_LOCK, "musecharm:screen"
                ).apply { setReferenceCounted(false); acquire() }
            }
        } else {
            screenLock?.release(); screenLock = null
        }
    }

    /** Lock state changed: redraw (hides or shows replies and controls), refresh the widget. */
    private fun relock() = CharmBus.update { it.copy() }

    private val backOn = Runnable { if (Prefs.alwaysOn(this)) { applyAlwaysOn(); showCoverUi(-1) } }

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // The system locks only some seconds after the screen goes off, and the charm
                    // lights it again sooner: lock right away so the phone really is locked.
                    stopSpeaking(); LockGuard.lockNow(this@GadgetService); relock()
                    // Turned off with the power key: stay off. The wake lock comes back on SCREEN_ON.
                    screenLock?.release(); screenLock = null
                    main.removeCallbacks(backOn)
                    // Only the charm's own idle lock turns the screen back on (locked, for always-on).
                    if (System.currentTimeMillis() - LockGuard.selfLockAt < 2_000) {
                        LockGuard.selfLockAt = 0L
                        main.postDelayed({
                            @Suppress("DEPRECATION")
                            getSystemService(PowerManager::class.java).newWakeLock(
                                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "musecharm:back"
                            ).acquire(1_000)
                        }, 1_000)
                    }
                }
                Intent.ACTION_SCREEN_ON -> main.postDelayed({ applyAlwaysOn(); showCoverUi(-1); relock() }, 400)
                Intent.ACTION_USER_PRESENT -> relock()
            }
        }
    }

    private val watchdog = object : Runnable {
        override fun run() {
            val hidden = CharmBus.activityHiddenSince
            // With the screen off the charm is hidden on purpose: bringing it back would light it.
            val interactive = getSystemService(PowerManager::class.java).isInteractive
            if (interactive && (CharmBus.activityVisibleSince == 0L ||
                (hidden > CharmBus.activityVisibleSince && System.currentTimeMillis() - hidden > RELAUNCH_AFTER_MS))) {
                showCoverUi(-1)
            }
            main.postDelayed(this, WATCHDOG_MS)
        }
    }

    private val comeBack = Runnable {
        if (getSystemService(PowerManager::class.java).isInteractive &&
            CharmBus.activityHiddenSince >= CharmBus.activityVisibleSince) requestComeBack(this)
    }

    /** The charm left the screen (Home, Samsung's cover home, another app): in launcher mode, return. */
    fun onCharmHidden() {
        main.removeCallbacks(comeBack)
        if (Prefs.stayOnTop(this)) main.postDelayed(comeBack, COME_BACK_MS)
    }

    fun wakeScreen() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isInteractive) showCoverUi(-1)
    }

    /** Start the UI on the cover display (the smallest built-in one), or on [displayId]. */
    fun showCoverUi(displayId: Int) {
        val id = if (displayId >= 0) displayId else coverDisplayId(this)
        // Samsung moves the task to the (broken) inner display when the screen goes off.
        // A relaunch would just bring it forward there, so close it and start afresh on the cover.
        val live = CoverActivity.current
        val on = live?.display?.displayId
        if (live != null && id != null && on != null && on != id) {
            Log.i(TAG, "charm is on display $on, moving it back to $id")
            live.finishAndRemoveTask()
            main.postDelayed({ showCoverUi(id) }, 350)
            return
        }
        // Samsung drops our own request for the cover display; the shell helper's isn't dropped.
        if (displayId < 0 && helperAlive(this) &&
            runCatching { java.io.File(getExternalFilesDir(null), "come_back").writeText("1") }.isSuccess) return
        val intent = Intent(this, CoverActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        val opts = ActivityOptions.makeBasic()
        if (id != null) opts.launchDisplayId = id
        try {
            startActivity(intent, opts.toBundle())
        } catch (e: Exception) {
            Log.w(TAG, "launch on display $id failed: ${e.message}")
            if (id != null) runCatching { startActivity(intent) }
        }
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "no overlay permission: background launches may be blocked")
        }
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Muse Charm", NotificationManager.IMPORTANCE_MIN))
        val open = PendingIntent.getActivity(this, 0, Intent(this, CoverActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_charm)
            .setContentTitle("Muse Charm")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "MuseCharm"
        private const val CHANNEL = "charm"
        const val ACTION_PAIR = "ai.musecharm.flip.PAIR"
        const val ACTION_SHOW_UI = "ai.musecharm.flip.SHOW_UI"
        const val EXTRA_DISPLAY = "display"
        private const val WATCHDOG_MS = 30_000L
        private const val RELAUNCH_AFTER_MS = 15_000L
        private const val SCREEN_BACK_MS = 3_000L
        private const val PAIRING_WINDOW_MS = 600_000L
        private const val CLOCK_MS = 30_000L
        private const val COME_BACK_MS = 300L
        private const val LOW_BATTERY = 15
        private const val HOT_C = 43f
        private const val HOT_REPEAT_MS = 60 * 60_000L
        const val FOCUS_MIN = 25
        const val BREAK_MIN = 5

        @Volatile var instance: GadgetService? = null

        /**
         * Ask the cover helper to put the charm back on the cover screen. Samsung lets only the
         * shell user open an app there from the background, so install.sh leaves a tiny script
         * running as shell (charm-helper.sh) that watches for this file. Without the helper,
         * the old way is tried (works only while the app may start activities itself).
         */
        fun requestComeBack(ctx: Context) {
            val dir = ctx.getExternalFilesDir(null)
            val ok = dir != null && runCatching { java.io.File(dir, "come_back").writeText("${System.currentTimeMillis()}") }.isSuccess
            if (!ok || !helperAlive(ctx)) instance?.showCoverUi(-1)
        }

        /** The helper touches this file every few seconds while it runs. */
        fun helperAlive(ctx: Context): Boolean {
            val beat = ctx.getExternalFilesDir(null)?.let { java.io.File(it, "helper_alive") } ?: return false
            return beat.exists() && System.currentTimeMillis() - beat.lastModified() < 15_000
        }

        fun start(ctx: Context, action: String? = null) {
            val i = Intent(ctx, GadgetService::class.java)
            if (action != null) i.action = action
            ctx.startForegroundService(i)
        }

        /** The Flex Window: the smallest display that isn't the main one, if the phone reports one. */
        fun coverDisplayId(ctx: Context): Int? {
            val dm = ctx.getSystemService(DisplayManager::class.java)
            return dm.displays
                .filter { it.displayId != android.view.Display.DEFAULT_DISPLAY && it.isValid }
                .minByOrNull { d ->
                    val m = android.util.DisplayMetrics().also { @Suppress("DEPRECATION") d.getRealMetrics(it) }
                    m.widthPixels * m.heightPixels
                }?.displayId
        }
    }
}

object Prefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("charm", Context.MODE_PRIVATE)
    fun voice(ctx: Context) = p(ctx).getBoolean("voice", true)
    /** Speak replies in Muse's own voice (its TTS) instead of the phone's. */
    fun museVoice(ctx: Context) = p(ctx).getBoolean("muse_voice", false)
    fun setMuseVoice(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("muse_voice", on).apply()
    /** Show the Muse's own avatar (when synced) instead of the built-in charm. */
    fun museAvatar(ctx: Context) = p(ctx).getBoolean("muse_avatar", true)
    fun setMuseAvatar(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("muse_avatar", on).apply()
    /** Keep the cover screen on all the time (24/7 charm). */
    fun alwaysOn(ctx: Context) = p(ctx).getBoolean("always_on", true)
    fun setAlwaysOn(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("always_on", on).apply()
    fun setVoice(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("voice", on).apply()
    /** Launcher mode: whatever pushes the charm off the cover screen, it comes right back. */
    fun stayOnTop(ctx: Context) = p(ctx).getBoolean("stay_on_top", true)
    fun setStayOnTop(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("stay_on_top", on).apply()

    /** Quiet hours: from..to (hours, may wrap midnight); from = -1 means off. */
    fun quietFrom(ctx: Context) = p(ctx).getInt("quiet_from", 23)
    fun quietTo(ctx: Context) = p(ctx).getInt("quiet_to", 7)
    fun setQuiet(ctx: Context, from: Int, to: Int) = p(ctx).edit().putInt("quiet_from", from).putInt("quiet_to", to).apply()
    /** Muse's charm.dnd: quiet until this time (ms). */
    fun dndUntil(ctx: Context) = p(ctx).getLong("dnd_until", 0L)
    fun setDndUntil(ctx: Context, at: Long) = p(ctx).edit().putLong("dnd_until", at).apply()

    /** Inside the quiet hours (night): nothing is spoken aloud, the screen goes darker sooner. */
    fun night(ctx: Context, hour: Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)): Boolean {
        val from = quietFrom(ctx); val to = quietTo(ctx)
        if (from < 0 || from == to) return false
        return if (from < to) hour in from until to else hour >= from || hour < to
    }

    /** Nothing may be spoken now (night or do-not-disturb). */
    fun quiet(ctx: Context) = night(ctx) || System.currentTimeMillis() < dndUntil(ctx)

    /** The question sent with a quick photo; "" = the built-in "What's in the photo?". */
    fun photoQuestion(ctx: Context) = p(ctx).getString("photo_question", "") ?: ""
    fun setPhotoQuestion(ctx: Context, q: String) = p(ctx).edit().putString("photo_question", q.trim().take(200)).apply()

    /** Morning briefing time in minutes after midnight, -1 = off. */
    fun morningAt(ctx: Context) = p(ctx).getInt("morning_at", -1)
    fun setMorningAt(ctx: Context, m: Int) = p(ctx).edit().putInt("morning_at", m).apply()
    fun morningDone(ctx: Context) = p(ctx).getString("morning_done", "") ?: ""
    fun setMorningDone(ctx: Context, day: String) = p(ctx).edit().putString("morning_done", day).apply()
}
