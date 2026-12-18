package ai.musecharm.flip

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The cover-screen UI: the charm on top, Muse's latest words below.
 * Hold the charm to talk, release to send. Tap it to repeat (or stop) the reply.
 */
class CoverActivity : androidx.activity.ComponentActivity(), SensorEventListener {

    private val main = Handler(Looper.getMainLooper())
    private val asker = Executors.newSingleThreadExecutor()
    private lateinit var charm: CharmView
    private lateinit var clip: ClipPlayer
    private lateinit var status: TextView
    private lateinit var emoji: TextView
    private lateinit var reply: TextView
    private lateinit var hint: TextView
    private lateinit var menu: View
    private lateinit var bars: LevelBars
    private lateinit var typeRow: View
    private lateinit var typeField: EditText
    private lateinit var keys: TextView
    private lateinit var stage: FrameLayout
    private var thinkingSince = 0L
    private var lastCheer = -1
    private lateinit var replyBox: View
    private lateinit var camera: CameraMode
    private lateinit var cameraLayer: FrameLayout
    private var photo: ByteArray? = null
    private var lastTapAt = 0L
    private var recorder: VoiceRecorder? = null
    private var recording = false
    private var lastTouch = System.currentTimeMillis()
    private lateinit var timerChip: TextView
    private lateinit var badge: TextView
    private lateinit var history: View
    private lateinit var historyList: LinearLayout
    private lateinit var blackout: View
    private lateinit var diag: TextView
    private var lastSeq = -1
    private var lastContent = ""
    private val listener: (CharmState) -> Unit = { render(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setShowWhenLocked(true)
        buildUi()
        GadgetService.start(this)
        handleIntent(intent)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO,
                Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        main.post(dimmer)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    /** Extras for setup over adb: --es sdk_token mgst_… and/or --ez pair true. */
    private fun handleIntent(i: Intent?) {
        val token = i?.getStringExtra("sdk_token")
        if (!token.isNullOrBlank()) saveToken(token)
        if (i?.getBooleanExtra("pair", false) == true) GadgetService.start(this, GadgetService.ACTION_PAIR)
        // Debug builds only: --es demo idle|listening|thinking|speaking [--es text …] to preview the UI.
        // Debug builds only: --ei timer 20, --es face happy, --ez morning true (what Muse's commands do).
        if (i != null && (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            if (i.hasExtra("timer")) GadgetService.instance?.startTimer(i.getIntExtra("timer", 0), i.getStringExtra("label") ?: "")
            i.getStringExtra("face")?.let { f -> Expression.of(f)?.let { CharmBus.react(it, 6_000) } }
            if (i.getBooleanExtra("morning", false)) GadgetService.instance?.morningBriefing()
        }
        val demo = i?.getStringExtra("demo")
        if (demo != null && (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            val mood = Mood.valueOf(demo.uppercase())
            main.postDelayed({
                CharmBus.update { it.copy(mood = mood, status = getString(R.string.connected_to, "Muse"), text = i.getStringExtra("text") ?: "",
                                          avatar = i.getStringExtra("avatar") ?: it.avatar) }
                if (mood == Mood.LISTENING) { charm.mood = mood; charm.level = 0.7f }
            }, 300)
        }
    }

    override fun onStart() {
        super.onStart()
        main.removeCallbacks(lockWatch); main.post(lockWatch)
        CharmBus.activityVisibleSince = System.currentTimeMillis()
        // Remember the cover display: Samsung leaves it out of the display list while folded.
        display?.displayId?.let { if (it != android.view.Display.DEFAULT_DISPLAY) Prefs.setCoverDisplay(this, it) }
        CharmBus.listen(listener)
        hideSystemBars()
        getSystemService(SensorManager::class.java)?.let { sm ->
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
    }

    override fun onStop() {
        main.removeCallbacks(lockWatch)
        getSystemService(SensorManager::class.java)?.unregisterListener(this)
        if (faceDown) setFaceDown(false)
        if (::camera.isInitialized && camera.active) closeCamera()
        CharmBus.unlisten(listener)
        CharmBus.activityHiddenSince = System.currentTimeMillis()
        if (recording) stopTalking(send = false)
        if (!isChangingConfigurations && !isFinishing) GadgetService.instance?.onCharmHidden()
        super.onStop()
    }

    override fun onDestroy() {
        if (current === this) current = null
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // -- UI ----------------------------------------------------------------------

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        status = TextView(this).apply {
            setTextColor(0xFF9C948C.toInt()); textSize = 12f; gravity = Gravity.CENTER
            setPadding(dp(48f), dp(6f), dp(48f), 0)
        }
        charm = CharmView(this)
        emoji = TextView(this).apply { textSize = 28f; gravity = Gravity.CENTER; visibility = View.GONE }
        reply = TextView(this).apply {
            setTextColor(0xFFF2ECE6.toInt()); textSize = 19f; gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setLineSpacing(0f, 1.15f)
            setPadding(dp(18f), dp(12f), dp(18f), dp(14f))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF17140F.toInt()); cornerRadius = dp(18f).toFloat()
            }
        }
        hint = TextView(this).apply {
            text = getString(R.string.hold_and_talk); setTextColor(0xFF6E6862.toInt()); textSize = 14f; gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(14f))
        }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            setPadding(dp(14f), dp(6f), dp(14f), 0)
            addView(LinearLayout(this@CoverActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(emoji); addView(reply)
            })
        }
        column.addView(status, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // The Muse's animated avatar sits exactly over the drawn charm; touches still go to the charm.
        clip = ClipPlayer(this).apply { visibility = View.GONE; isClickable = false; isFocusable = false }
        bars = LevelBars(this).apply { visibility = View.GONE }
        stage = FrameLayout(this).apply {
            addView(charm, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(clip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(bars, FrameLayout.LayoutParams(dp(84f), dp(34f), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = dp(2f) })
            // A passing face for the Muse's clips (they can't change their own expression).
            badge = TextView(this@CoverActivity).apply { textSize = 34f; visibility = View.GONE }
            addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END).apply { rightMargin = dp(28f); topMargin = dp(4f) })
            // A running timer: big digits under the avatar; hold to cancel.
            timerChip = TextView(this@CoverActivity).apply {
                textSize = 22f; setTextColor(0xFFFFC86B.toInt()); gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(14f), dp(2f), dp(14f), dp(2f)); visibility = View.GONE
                background = android.graphics.drawable.GradientDrawable().apply {
                    setColor(0xCC17140F.toInt()); cornerRadius = dp(16f).toFloat()
                }
                setOnLongClickListener {
                    if (!LockGuard.locked(this@CoverActivity)) { GadgetService.instance?.startTimer(0, ""); buzz(20) }
                    true
                }
            }
            addView(timerChip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(4f) })
        }
        column.addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f))
        replyBox = scroll
        column.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(hint, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(column)

        val gear = TextView(this).apply {
            text = "⚙"; textSize = 22f; setTextColor(0xFF6E6862.toInt())
            setPadding(dp(14f), dp(6f), dp(14f), dp(14f))
            setOnClickListener { if (LockGuard.locked(this@CoverActivity)) LockGuard.askUnlock(this@CoverActivity) else toggleMenu(true) }
        }
        root.addView(gear, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END))

        // Keyboard mode: type a question instead of saying it (quiet places).
        keys = TextView(this).apply {
            text = "⌨"; textSize = 22f; setTextColor(0xFF6E6862.toInt())
            setPadding(dp(14f), dp(6f), dp(14f), dp(14f))
            setOnClickListener {
                if (LockGuard.locked(this@CoverActivity)) LockGuard.askUnlock(this@CoverActivity) else openTyping()
            }
        }
        root.addView(keys, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
        typeField = EditText(this).apply {
            hint = getString(R.string.type_hint); textSize = 17f
            setTextColor(Color.WHITE); setHintTextColor(0xFF6E6862.toInt())
            background = null; maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEND
            setHorizontallyScrolling(false)
            setOnEditorActionListener { _, action, _ ->
                if (action == android.view.inputmethod.EditorInfo.IME_ACTION_SEND) { sendTyped(); true } else false
            }
        }
        val send = TextView(this).apply {
            text = "➤"; textSize = 22f; setTextColor(0xFFFFB347.toInt()); gravity = Gravity.CENTER
            setPadding(dp(12f), 0, dp(12f), 0)
            setOnClickListener { sendTyped() }
        }
        typeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(16f), dp(4f), dp(4f), dp(4f))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF26221E.toInt()); cornerRadius = dp(22f).toFloat()
            }
            addView(typeField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(send, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        root.addView(typeRow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
            // At the top: the cover screen's keyboard covers the lower two thirds.
            leftMargin = dp(12f); rightMargin = dp(12f); topMargin = dp(40f)
        })

        menu = ScrollView(this).apply {
            setBackgroundColor(0xF5000000.toInt()); visibility = View.GONE; isClickable = true
            isVerticalScrollBarEnabled = false
            addView(buildMenu())
        }
        // Camera: the cover screen is the main cameras' viewfinder.
        val preview = androidx.camera.view.PreviewView(this).apply {
            scaleType = androidx.camera.view.PreviewView.ScaleType.FILL_CENTER
        }
        camera = CameraMode(this, this, preview)
        cameraLayer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(TextView(this@CoverActivity).apply {
                text = getString(R.string.camera_hint)
                setTextColor(Color.WHITE); textSize = 13f; gravity = Gravity.CENTER
                setBackgroundColor(0x99000000.toInt()); setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            setOnTouchListener { _, e -> onCameraTouch(e); true }
        }
        root.addView(cameraLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Swipe up on the avatar: the last few messages, to read a number or an address again.
        historyList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18f), dp(16f), dp(18f), dp(30f)) }
        history = ScrollView(this).apply {
            setBackgroundColor(0xF5000000.toInt()); visibility = View.GONE; isVerticalScrollBarEnabled = false
            addView(historyList)
            setOnClickListener { visibility = View.GONE }
        }
        historyList.setOnClickListener { history.visibility = View.GONE }
        root.addView(history, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        root.addView(menu, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Face down: all black until it is turned back.
        blackout = View(this).apply { setBackgroundColor(Color.BLACK); visibility = View.GONE; isClickable = true }
        root.addView(blackout, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        charm.setOnTouchListener { _, e -> onCharmTouch(e); true }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val cut = insets.getInsets(WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars())
            v.setPadding(cut.left, cut.top, cut.right, cut.bottom)
            insets
        }
        setContentView(root)
    }

    private fun buildMenu(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(26f), dp(14f), dp(26f), dp(40f))

        addView(TextView(this@CoverActivity).apply {
            text = getString(R.string.settings); textSize = 15f; setTextColor(0xFF9C948C.toInt())
            gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8f))
        })
        fun button(label: String, onClick: (Button) -> Unit) = Button(this@CoverActivity).apply {
            text = label; isAllCaps = false; textSize = 15f
            setTextColor(0xFFF2ECE6.toInt()); stateListAnimator = null
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF26221E.toInt()); cornerRadius = dp(14f).toFloat()
            }
            minHeight = dp(44f); minimumHeight = dp(44f)
            setOnClickListener { onClick(this) }
        }.also { addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(5f); bottomMargin = dp(5f) }) }

        button(getString(R.string.menu_pair)) {
            toggleMenu(false)
            GadgetService.start(this@CoverActivity, GadgetService.ACTION_PAIR)
        }
        val ownChat = runCatching { CharmApp.bridge().callAttr("own_chat").toBoolean() }.getOrDefault(true)
        button(if (ownChat) getString(R.string.own_chat_on) else getString(R.string.own_chat_off)) { b ->
            val on = !runCatching { CharmApp.bridge().callAttr("own_chat").toBoolean() }.getOrDefault(true)
            runCatching { CharmApp.bridge().callAttr("set_own_chat", on) }
            b.text = if (on) getString(R.string.own_chat_on) else getString(R.string.own_chat_off)
        }
        button(getString(R.string.new_chat)) {
            runCatching { CharmApp.bridge().callAttr("new_chat") }
            toggleMenu(false)
            CharmBus.update { it.copy(text = getString(R.string.new_chat_done), emoji = "") }
        }
        button(if (Prefs.voice(this@CoverActivity)) getString(R.string.voice_on) else getString(R.string.voice_off)) { b ->
            val on = !Prefs.voice(this@CoverActivity)
            Prefs.setVoice(this@CoverActivity, on)
            b.text = if (on) getString(R.string.voice_on) else getString(R.string.voice_off)
        }
        button(if (Prefs.alwaysOn(this@CoverActivity)) getString(R.string.screen_always_on) else getString(R.string.screen_may_sleep)) { b ->
            val on = !Prefs.alwaysOn(this@CoverActivity)
            Prefs.setAlwaysOn(this@CoverActivity, on)
            GadgetService.instance?.applyAlwaysOn()
            b.text = if (on) getString(R.string.screen_always_on) else getString(R.string.screen_may_sleep)
        }
        button(if (Prefs.museVoice(this@CoverActivity)) getString(R.string.voice_muse) else getString(R.string.voice_google)) { b ->
            val on = !Prefs.museVoice(this@CoverActivity)
            Prefs.setMuseVoice(this@CoverActivity, on)
            b.text = if (on) getString(R.string.voice_muse) else getString(R.string.voice_google)
        }
        button(if (Prefs.museAvatar(this@CoverActivity)) getString(R.string.avatar_muse) else getString(R.string.avatar_charm)) { b ->
            val on = !Prefs.museAvatar(this@CoverActivity)
            Prefs.setMuseAvatar(this@CoverActivity, on)
            b.text = if (on) getString(R.string.avatar_muse) else getString(R.string.avatar_charm)
            render(CharmBus.state)
        }
        button(if (Prefs.stayOnTop(this@CoverActivity)) getString(R.string.launcher_on) else getString(R.string.launcher_off)) { b ->
            val on = !Prefs.stayOnTop(this@CoverActivity)
            Prefs.setStayOnTop(this@CoverActivity, on)
            runCatching { CoverAccess.setGuard(this@CoverActivity, on) }
            b.text = if (on) getString(R.string.launcher_on) else getString(R.string.launcher_off)
        }
        fun quietLabel(): String {
            val from = Prefs.quietFrom(this@CoverActivity)
            return if (from < 0) getString(R.string.quiet_off) else getString(R.string.quiet_on, from, Prefs.quietTo(this@CoverActivity))
        }
        button(quietLabel()) { b ->
            // off → 22–7 → 23–7 → 0–8 → off
            val options = listOf(-1 to 7, 22 to 7, 23 to 7, 0 to 8)
            val now = options.indexOfFirst { it.first == Prefs.quietFrom(this@CoverActivity) && (it.first < 0 || it.second == Prefs.quietTo(this@CoverActivity)) }
            val next = options[(now + 1) % options.size]
            Prefs.setQuiet(this@CoverActivity, next.first, next.second)
            b.text = quietLabel()
        }
        fun morningLabel(): String {
            val at = Prefs.morningAt(this@CoverActivity)
            return if (at < 0) getString(R.string.morning_off) else getString(R.string.morning_on, at / 60, at % 60)
        }
        button(morningLabel()) { b ->
            val options = listOf(-1, 6 * 60 + 30, 7 * 60, 7 * 60 + 30, 8 * 60, 9 * 60)
            val now = options.indexOf(Prefs.morningAt(this@CoverActivity)).coerceAtLeast(0)
            Prefs.setMorningAt(this@CoverActivity, options[(now + 1) % options.size])
            b.text = morningLabel()
        }
        button(getString(R.string.focus_start, GadgetService.FOCUS_MIN)) {
            toggleMenu(false)
            GadgetService.instance?.startFocus()
        }
        val questionField = EditText(this@CoverActivity).apply {
            hint = getString(R.string.photo_question_hint); textSize = 14f
            setText(Prefs.photoQuestion(this@CoverActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setTextColor(Color.WHITE); setHintTextColor(0xFF6E6862.toInt())
        }
        addView(questionField)
        button(getString(R.string.photo_question_save)) { b ->
            Prefs.setPhotoQuestion(this@CoverActivity, questionField.text.toString())
            b.text = getString(R.string.saved)
            main.postDelayed({ b.text = getString(R.string.photo_question_save) }, 1500)
        }
        diag = TextView(this@CoverActivity).apply {
            textSize = 12f; setTextColor(0xFF9C948C.toInt()); gravity = Gravity.CENTER
            setPadding(0, dp(10f), 0, dp(4f))
        }
        addView(diag)
        button(getString(R.string.test_message)) {
            toggleMenu(false)
            CharmBus.update { it.copy(text = getString(R.string.test_message_text), emoji = "👋") }
            CharmBus.react(Expression.HAPPY, 3_000)
        }
        val tokenField = EditText(this@CoverActivity).apply {
            hint = getString(R.string.token_hint); textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE); setHintTextColor(0xFF6E6862.toInt())
        }
        addView(tokenField)
        button(getString(R.string.save_token)) { saveToken(tokenField.text.toString()); tokenField.setText("") }
        button(getString(R.string.close)) { toggleMenu(false) }
    }

    private fun toggleMenu(show: Boolean) {
        if (show) diag.text = diagnostics()
        menu.visibility = if (show) View.VISIBLE else View.GONE
        lastTouch = System.currentTimeMillis()
    }

    /** Version, link, battery, network: to see what's wrong without the inner display. */
    private fun diagnostics(): String {
        val s = CharmBus.state
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("?")
        val link = if (CharmBus.online) getString(R.string.diag_online) else getString(R.string.diag_offline)
        val temp = GadgetService.instance?.batteryTemp ?: 0f
        val cm = getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        val net = when {
            caps == null -> getString(R.string.diag_no_network)
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> getString(R.string.diag_mobile)
            else -> "?"
        }
        val battery = if (s.battery < 0) "?" else "${s.battery} %" + (if (s.charging) " ⚡" else "")
        return getString(R.string.diag_line, version, link, battery, "%.1f".format(temp), net)
    }

    private fun saveToken(token: String) {
        asker.execute {
            val err = runCatching { CharmApp.bridge().callAttr("set_sdk_token", token).toString() }
                .getOrElse { it.message ?: "chyba" }
            CharmBus.update { it.copy(status = if (err.isEmpty()) getString(R.string.token_saved) else if (err == "bad_token") getString(R.string.token_bad) else err) }
        }
    }

    private var shownLocked = false

    /** Which of the Muse's clips fits now. Long thinking moves on to its busier clips. */
    private fun clipKind(s: CharmState, locked: Boolean): String {
        if (locked) return "idle"
        if (!CharmBus.online && s.mood != Mood.PAIRING) return "connecting"
        if (s.mood == Mood.THINKING) {
            val t = if (thinkingSince == 0L) 0L else System.currentTimeMillis() - thinkingSince
            return when {
                t > 25_000 -> "waiting_for_subagents"
                t > 8_000 -> "making_something"
                else -> "working"
            }
        }
        return "idle"
    }

    /** "● Connected · Wally": the dot's colour says the state at a glance. */
    private fun statusLine(text: String, s: CharmState, locked: Boolean): CharSequence {
        if (locked) return text
        val color = when {
            s.mood == Mood.PAIRING -> 0xFF6FA8FF.toInt()
            !CharmBus.online -> 0xFF8A817A.toInt()
            s.mood == Mood.THINKING || s.mood == Mood.LISTENING -> 0xFFFFB347.toInt()
            else -> 0xFF5CCB7F.toInt()
        }
        val sp = android.text.SpannableString("●  $text")
        sp.setSpan(android.text.style.ForegroundColorSpan(color), 0, 1, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sp
    }

    /** Watch the lock state; redraw when it changes (unlock by fingerprint, lock by timeout). */
    private val lockWatch = object : Runnable {
        override fun run() {
            val nowLocked = LockGuard.locked(this@CoverActivity)
            if (nowLocked != shownLocked) {
                val unlocked = shownLocked && !nowLocked
                render(CharmBus.state)
                if (unlocked && clip.visibility == View.VISIBLE) clip.once("waking")
            } else if (thinkingSince != 0L && clip.visibility == View.VISIBLE) {
                clip.show(clipKind(CharmBus.state, nowLocked))
            }
            tick(CharmBus.state)
            main.postDelayed(this, 1_000)
        }
    }

    private fun render(s: CharmState) {
        val locked = LockGuard.locked(this)
        shownLocked = locked
        if (locked) {
            if (::typeRow.isInitialized && typeRow.visibility == View.VISIBLE) closeTyping()
            if (menu.visibility == View.VISIBLE) toggleMenu(false)
            if (::history.isInitialized) history.visibility = View.GONE
            if (::camera.isInitialized && camera.active) closeCamera()
        }
        if (!recording) charm.mood = s.mood
        tick(s)
        if (s.expressionSeq != lastSeq) {
            // A new face: the Muse's clips get a fitting one-shot.
            if (lastSeq >= 0 && clip.visibility == View.VISIBLE && !locked) when (s.expression) {
                Expression.CELEBRATE -> clip.once("milestone_level_up")
                Expression.HAPPY, Expression.SURPRISED, Expression.LOVE -> clip.once("waking")
                else -> {}
            }
            lastSeq = s.expressionSeq
        }
        charm.setAvatar(if (Prefs.museAvatar(this)) s.avatar else "")
        val animated = Prefs.museAvatar(this) && s.clips.containsKey("idle") && !(::camera.isInitialized && camera.active)
        clip.clips = if (Prefs.museAvatar(this)) s.clips else emptyMap()
        clip.visibility = if (animated) View.VISIBLE else View.GONE
        charm.alpha = if (animated) 0f else 1f
        if (s.mood == Mood.THINKING) { if (thinkingSince == 0L) thinkingSince = System.currentTimeMillis() } else thinkingSince = 0L
        if (animated) {
            clip.show(clipKind(s, locked))
            if (lastCheer >= 0 && s.cheer != lastCheer) clip.once("milestone_level_up")
        }
        lastCheer = s.cheer
        // Locked: no replies on screen, they can be personal.
        status.text = statusLine(if (locked) getString(R.string.locked) else s.status, s, locked)
        reply.text = if (locked) "" else s.text
        // Nothing to read: let the avatar have the whole screen.
        val showReply = !(locked || (s.text.isEmpty() && s.emoji.isEmpty()))
        replyBox.visibility = if (showReply) View.VISIBLE else View.GONE
        // The avatar takes the room the reply doesn't need.
        (stage.layoutParams as LinearLayout.LayoutParams).let { lp ->
            val w = if (showReply) 0.95f else 1.6f
            if (lp.weight != w) { lp.weight = w; stage.layoutParams = lp }
        }
        emoji.text = s.emoji
        emoji.visibility = if (s.emoji.isEmpty()) View.GONE else View.VISIBLE
        val typing = ::typeRow.isInitialized && typeRow.visibility == View.VISIBLE
        hint.visibility = if (s.mood == Mood.IDLE && !recording && !locked && !typing) View.VISIBLE else View.INVISIBLE
        if (::keys.isInitialized) keys.alpha = if (locked) 0.35f else 1f
        // Only something new to see wakes a dimmed screen (battery ticks don't).
        val content = "${s.mood}|${s.text}|${s.emoji}|${s.expressionSeq}|${s.timerEnd}|$locked"
        if (content != lastContent) {
            lastContent = content
            lastTouch = System.currentTimeMillis()
            applyDim(0f)
        } else applyDim(currentDim)
    }

    /** Every second and on each change: the timer's digits and ring, a face that runs out. */
    private fun tick(s: CharmState) {
        val now = System.currentTimeMillis()
        val face = s.face(now)
        charm.face = face
        val clipFace = clip.visibility == View.VISIBLE && face != Expression.NONE
        badge.text = face.emoji
        badge.visibility = if (clipFace) View.VISIBLE else View.GONE
        if (s.timerEnd > now) {
            val left = (s.timerEnd - now + 999) / 1000
            val clock = if (left >= 3600) "%d:%02d:%02d".format(left / 3600, left / 60 % 60, left % 60)
                        else "%d:%02d".format(left / 60, left % 60)
            val label = if (LockGuard.locked(this) || s.timerLabel.isBlank()) "" else "  ${s.timerLabel}"
            timerChip.text = "⏱ $clock$label"
            timerChip.visibility = View.VISIBLE
            charm.timerLeft = (s.timerEnd - now).toFloat() / (s.timerEnd - s.timerStart).coerceAtLeast(1)
        } else {
            timerChip.visibility = View.GONE
            charm.timerLeft = -1f
        }
    }

    private fun hideSystemBars() {
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** After 10 idle minutes the screen dims (OLED care), but never turns off. */
    private val dimmer = object : Runnable {
        override fun run() {
            val idle = System.currentTimeMillis() - lastTouch
            val night = Prefs.night(this@CoverActivity)
            val calm = charm.mood in setOf(Mood.IDLE, Mood.OFFLINE) && CharmBus.state.timerEnd == 0L
            applyDim(when {
                calm && night && idle > NIGHT_DIM_AFTER_MS -> 2f
                calm && idle > DIM_AFTER_MS -> 1f
                else -> 0f
            })
            if (idle > LOCK_AFTER_MS && !recording && charm.mood in setOf(Mood.IDLE, Mood.OFFLINE)) LockGuard.lockNow(this@CoverActivity, self = true)
            main.postDelayed(this, 15_000)
        }
    }

    private var currentDim = 0f

    /** 0 = awake, 1 = dimmed after idle, 2 = night: OLED minimum, pure black, muted text. */
    private fun applyDim(d: Float) {
        currentDim = d
        charm.dim = d.coerceAtMost(1f) * (if (d > 1f) 1.3f else 1f)
        clip.dim = when { d > 1f -> 0.45f; d > 0f -> 0.75f; else -> 1f }
        val a = when { d > 1f -> 0.18f; d > 0f -> 0.35f; else -> 1f }
        reply.alpha = a; emoji.alpha = a; hint.alpha = a
        status.alpha = if (d > 1f) 0f else a
        timerChip.alpha = if (d > 1f) 0.5f else 1f
        val asked = CharmBus.state.brightness
        window.attributes = window.attributes.apply {
            screenBrightness = when {
                faceDown -> 0f
                d > 1f -> 0.01f
                d > 0f -> 0.05f
                asked >= 0f -> asked
                else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
    }

    // -- Face down, lift to wake ----------------------------------------------------

    private var faceDown = false
    private var downSince = 0L
    /** Which way gravity points along z while the owner looks at the cover screen (learned from touches). */
    private var upSign = -1f
    private val grav = FloatArray(3)
    private var lastMoveWake = 0L

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]; val y = e.values[1]; val z = e.values[2]
        // Low-pass for gravity; the rest is movement.
        val moved = kotlin.math.abs(x - grav[0]) + kotlin.math.abs(y - grav[1]) + kotlin.math.abs(z - grav[2])
        for (i in 0..2) grav[i] = grav[i] * 0.8f + e.values[i] * 0.2f
        val now = System.currentTimeMillis()
        // Screen down: gravity along z, the other way than while in use, and lying still.
        val down = grav[2] * upSign < -8.3f && kotlin.math.abs(grav[0]) < 2.5f && kotlin.math.abs(grav[1]) < 2.5f
        if (down) {
            if (downSince == 0L) downSince = now
            if (!faceDown && now - downSince > FACE_DOWN_MS) setFaceDown(true)
        } else {
            downSince = 0L
            if (faceDown) setFaceDown(false)
            // Picked up from the table: a dimmed screen wakes.
            else if (currentDim > 0f && moved > 3.5f && now - lastMoveWake > 2_000) {
                lastMoveWake = now
                lastTouch = now
                applyDim(0f)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun setFaceDown(on: Boolean) {
        faceDown = on
        GadgetService.instance?.faceDown = on
        if (on) {
            GadgetService.instance?.stopSpeaking()
            if (recording) stopTalking(send = false)
        } else lastTouch = System.currentTimeMillis()
        blackout.visibility = if (on) View.VISIBLE else View.GONE
        applyDim(if (on) currentDim else 0f)
    }

    /** A touch means the cover screen faces the owner: remember which way is up. */
    private fun learnUp() {
        if (kotlin.math.abs(grav[2]) > 4f) upSign = if (grav[2] > 0) 1f else -1f
    }

    // -- Volume key: hold to talk, press to stop -----------------------------------

    private var keyTalking = false
    private val keyHold = Runnable {
        keyTalking = true
        if (camera.active) startPhotoQuestion.run() else startTalking()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN || LockGuard.locked(this) || faceDown) return super.dispatchKeyEvent(event)
        lastTouch = System.currentTimeMillis()
        applyDim(0f)
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                if (::typeRow.isInitialized && typeRow.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
                main.postDelayed(keyHold, KEY_HOLD_MS)
            }
            KeyEvent.ACTION_UP -> {
                main.removeCallbacks(keyHold)
                if (keyTalking) {
                    keyTalking = false
                    if (recording) stopTalking(send = true)
                } else if (CharmBus.state.mood == Mood.SPEAKING) {
                    GadgetService.instance?.stopSpeaking()
                } else {
                    // A short press is still a short press: turn the volume down.
                    getSystemService(AudioManager::class.java)?.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                }
            }
        }
        return true
    }

    // -- Recent messages -----------------------------------------------------------

    private fun showHistory() {
        val items = CharmBus.state.history
        historyList.removeAllViews()
        historyList.addView(TextView(this).apply {
            text = getString(R.string.recent); textSize = 13f; setTextColor(0xFF9C948C.toInt()); gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8f))
        })
        if (items.isEmpty()) historyList.addView(TextView(this).apply {
            text = getString(R.string.recent_empty); textSize = 16f; setTextColor(0xFF6E6862.toInt()); gravity = Gravity.CENTER
        })
        for (t in items) historyList.addView(TextView(this).apply {
            text = t; textSize = 16f; setTextColor(0xFFF2ECE6.toInt())
            setTextIsSelectable(false); setLineSpacing(0f, 1.1f)
            setPadding(dp(14f), dp(10f), dp(14f), dp(10f))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFF17140F.toInt()); cornerRadius = dp(14f).toFloat()
            }
            setOnClickListener { history.visibility = View.GONE }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8f) })
        history.visibility = View.VISIBLE
        buzz(10)
    }

    // -- Talking -------------------------------------------------------------------

    private var downAt = 0L
    private val startHold = Runnable { startTalking() }

    private var downY = 0f
    private var swiped = false

    private fun onCharmTouch(e: MotionEvent) {
        lastTouch = System.currentTimeMillis()
        applyDim(0f)
        learnUp()
        if (typeRow.visibility == View.VISIBLE) {      // a tap on the avatar puts the keyboard away
            if (e.actionMasked == MotionEvent.ACTION_UP) closeTyping()
            return
        }
        if (LockGuard.locked(this)) {
            // Locked: nothing to use, only ask the owner to unlock.
            main.removeCallbacks(startHold)
            if (recording) stopTalking(send = false)
            if (e.actionMasked == MotionEvent.ACTION_UP) LockGuard.askUnlock(this)
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downAt = System.currentTimeMillis(); downY = e.y; swiped = false
                main.postDelayed(startHold, HOLD_MS)
            }
            MotionEvent.ACTION_MOVE -> if (!recording && !swiped && downY - e.y > dp(60f)) {
                // Swipe up before the hold starts recording: the recent messages.
                swiped = true
                main.removeCallbacks(startHold)
                showHistory()
            } else if (!recording && kotlin.math.abs(downY - e.y) > dp(20f)) main.removeCallbacks(startHold)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(startHold)
                if (swiped) return
                if (recording) stopTalking(send = e.actionMasked == MotionEvent.ACTION_UP)
                else if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val now = System.currentTimeMillis()
                    if (now - lastTapAt < DOUBLE_TAP_MS) { main.removeCallbacks(singleTap); lastTapAt = 0; openCamera() }
                    else { lastTapAt = now; main.postDelayed(singleTap, DOUBLE_TAP_MS) }
                }
            }
        }
    }

    private val singleTap = Runnable { onTap() }

    // -- Camera ----------------------------------------------------------------

    private val cameraTimeout = Runnable { closeCamera() }

    private fun openCamera() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
            return
        }
        GadgetService.instance?.stopSpeaking()
        buzz(20)
        cameraLayer.visibility = View.VISIBLE
        clip.visibility = View.GONE; clip.stop()
        camera.start { why -> closeCamera(); CharmBus.update { it.copy(text = getString(R.string.camera_error, why)) } }
        main.removeCallbacks(cameraTimeout); main.postDelayed(cameraTimeout, CAMERA_IDLE_MS)
    }

    private fun closeCamera() {
        main.removeCallbacks(cameraTimeout)
        camera.stop()
        cameraLayer.visibility = View.GONE
        render(CharmBus.state)
    }

    private val startPhotoQuestion = Runnable {
        // Hold: freeze the picture now, then record the question about it.
        camera.takePhoto { jpeg -> photo = jpeg }
        startTalking()
    }

    private fun onCameraTouch(e: MotionEvent) {
        lastTouch = System.currentTimeMillis()
        learnUp()
        main.removeCallbacks(cameraTimeout); main.postDelayed(cameraTimeout, CAMERA_IDLE_MS)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { photo = null; main.postDelayed(startPhotoQuestion, HOLD_MS) }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                main.removeCallbacks(startPhotoQuestion)
                if (recording) { stopTalking(send = e.actionMasked == MotionEvent.ACTION_UP); return }
                if (e.actionMasked != MotionEvent.ACTION_UP) return
                val now = System.currentTimeMillis()
                if (now - lastTapAt < DOUBLE_TAP_MS) { main.removeCallbacks(quickPhoto); lastTapAt = 0; closeCamera() }
                else { lastTapAt = now; main.postDelayed(quickPhoto, DOUBLE_TAP_MS) }
            }
        }
    }

    /** Tap: photo with the default question. */
    private val quickPhoto = Runnable {
        buzz(15)
        camera.takePhoto { jpeg ->
            closeCamera()
            if (jpeg == null) CharmBus.update { it.copy(text = getString(R.string.photo_failed)) }
            else {
                val q = Prefs.photoQuestion(this)
                ask { voice -> CharmApp.bridge().callAttr("ask_image", jpeg, null, voice, java.util.Locale.getDefault().language, q) }
            }
        }
    }

    private fun onTap() {
        val svc = GadgetService.instance ?: return
        if (CharmBus.state.mood == Mood.SPEAKING) svc.stopSpeaking()
        else if (CharmBus.state.text.isNotBlank()) svc.speak(CharmBus.state.text, force = true)
    }

    private fun startTalking() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            CharmBus.update { it.copy(status = getString(R.string.no_mic)) }
            return
        }
        GadgetService.instance?.stopSpeaking()
        buzz(25)
        recording = true
        charm.mood = Mood.LISTENING
        hint.visibility = View.INVISIBLE
        bars.visibility = View.VISIBLE; bars.level = 0f
        if (clip.visibility == View.VISIBLE) clip.once("waking")
        recorder = VoiceRecorder { lvl ->
            charm.level = charm.level * 0.6f + lvl * 0.4f
            bars.level = charm.level
        }.also { it.start() }
    }

    private fun stopTalking(send: Boolean) {
        recording = false
        val wav = recorder?.stop()
        recorder = null
        charm.level = 0f
        bars.visibility = View.GONE
        if (!send || wav == null) {
            charm.mood = CharmBus.state.mood
            return
        }
        buzz(15)
        if (!CharmBus.online) {
            CharmBus.update { it.copy(text = getString(R.string.not_connected), emoji = "") }
            return
        }
        if (camera.active) {
            // Give the still a moment if the hold was very short, then send picture + question.
            main.postDelayed({
                val jpeg = photo
                closeCamera()
                if (jpeg == null) ask { voice -> CharmApp.bridge().callAttr("ask_voice", wav, voice) }
                else ask { voice -> CharmApp.bridge().callAttr("ask_image", jpeg, wav, voice, java.util.Locale.getDefault().language) }
            }, if (photo == null) 600L else 0L)
            return
        }
        ask { voice -> CharmApp.bridge().callAttr("ask_voice", wav, voice) }
    }

    // -- Keyboard mode ---------------------------------------------------------

    private fun openTyping() {
        GadgetService.instance?.stopSpeaking()
        typeRow.visibility = View.VISIBLE
        hint.visibility = View.INVISIBLE
        typeField.requestFocus()
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.showSoftInput(typeField, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        lastTouch = System.currentTimeMillis()
    }

    private fun closeTyping() {
        getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(typeField.windowToken, 0)
        typeField.clearFocus()
        typeRow.visibility = View.GONE
    }

    /** A typed question is answered on screen only: typing means a quiet place. */
    private fun sendTyped() {
        val text = typeField.text.toString().trim()
        typeField.setText("")
        closeTyping()
        if (text.isEmpty()) return
        ask(speakReply = false) { voice -> CharmApp.bridge().callAttr("ask_text", text, voice) }
    }

    /** Send something to Muse off the main thread, then show and speak the answer. */
    private fun ask(speakReply: Boolean = true, call: (Boolean) -> com.chaquo.python.PyObject) {
        if (!CharmBus.online) {
            CharmBus.update { it.copy(text = getString(R.string.not_connected), emoji = "") }
            return
        }
        CharmBus.update { it.copy(mood = Mood.THINKING, text = "", emoji = "") }
        asker.execute {
            val museVoice = speakReply && Prefs.voice(this) && Prefs.museVoice(this)
            val result = runCatching { JSONObject(call(museVoice).toString()) }
                .getOrElse { JSONObject().put("ok", false).put("error", it.message) }
            val text = result.optString("reply", "")
            if (result.optBoolean("ok") && text.isNotBlank()) {
                CharmBus.update { it.copy(mood = Mood.IDLE, text = text) }
                val audio = result.optString("audio", "")
                if (speakReply) main.post {
                    val svc = GadgetService.instance
                    if (audio.isNotEmpty()) svc?.playMuse(audio, text) else svc?.speak(text)
                }
            } else {
                val why = result.optString("detail").ifBlank { result.optString("error", getString(R.string.no_reply)) }
                CharmBus.update { it.copy(mood = if (CharmBus.online) Mood.IDLE else Mood.OFFLINE,
                                          text = getString(R.string.failed, why)) }
            }
        }
    }

    private fun buzz(ms: Long) {
        runCatching { getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(ms, 120)) }
    }

    companion object {
        /** The live instance, so the service can see which display it ended up on. */
        @Volatile var current: CoverActivity? = null
        private const val HOLD_MS = 220L
        private const val DOUBLE_TAP_MS = 300L
        private const val LOCK_AFTER_MS = 3 * 60_000L
        private const val CAMERA_IDLE_MS = 60_000L
        private const val DIM_AFTER_MS = 10 * 60_000L
        private const val NIGHT_DIM_AFTER_MS = 60_000L
        private const val FACE_DOWN_MS = 1_200L
        private const val KEY_HOLD_MS = 350L
    }
}
