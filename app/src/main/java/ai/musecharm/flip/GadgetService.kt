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
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Log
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

    fun speak(text: String) {
        if (!ttsReady || !Prefs.voice(this) || LockGuard.locked(this)) return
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
        if (!Prefs.voice(this) || LockGuard.locked(this)) return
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

        @Volatile var instance: GadgetService? = null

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
}
