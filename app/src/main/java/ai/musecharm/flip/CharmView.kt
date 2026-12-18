package ai.musecharm.flip

import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * The charm: an amber disc with two eyes. It breathes when idle, opens a ring
 * to the voice level while listening, glances up with orbiting dots while
 * thinking, and moves its mouth while speaking. Offline it greys out and
 * sleeps. When nothing happens it now and then looks around, blinks twice or
 * hops; in the evening it gets sleepy and yawns, at night its eyes stay half
 * shut. A passing [face] (Muse's charm.mood, the charger, a timer) changes the
 * eyes and mouth for a while. The whole drawing drifts a few pixels over
 * minutes against OLED burn-in, and the frame rate drops when nothing moves.
 */
class CharmView(ctx: Context) : View(ctx) {

    var mood: Mood = Mood.OFFLINE
        set(v) { if (field != v) { field = v; moodSince = now() }; invalidate() }

    /** 0..1 microphone level while listening. */
    var level = 0f
    /** 0..1: dims the charm after long idle (night). */
    var dim = 0f
    /** A passing expression over the mood. */
    var face: Expression = Expression.NONE
        set(v) { if (field != v) { field = v; faceSince = now() }; invalidate() }
    /** Share of a running timer still left (1..0), or -1 without a timer. */
    var timerLeft = -1f

    private var moodSince = now()
    private var faceSince = now()
    private var nextBlink = now() + 3.0
    private var idleAct = IdleAct.NONE
    private var idleActAt = 0.0
    private var idleSide = 1f
    private var nextIdleAct = now() + 8.0
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = INK }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private var gradientFor = -1f
    private var gradientOffline = false
    private val oval = RectF()
    private var avatar: Bitmap? = null
    private var avatarPath = ""
    private val photo = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val grey = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })

    private enum class IdleAct(val seconds: Double) { NONE(0.0), LOOK(1.6), DOUBLE_BLINK(0.6), HOP(0.7), YAWN(2.4) }

    /** Show the Muse's own avatar still from [path] ("" = the built-in charm). */
    fun setAvatar(path: String) {
        if (path == avatarPath) return
        avatarPath = path
        avatar = if (path.isEmpty()) null else runCatching {
            val raw = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 })
            removeWhiteBackdrop(raw)
        }.getOrNull()
        invalidate()
    }

    private fun now() = System.nanoTime() / 1e9

    /** 0 by day, a bit in the evening, more at night (from the clock). */
    private fun drowsiness(): Float {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return when (h) {
            in 7..19 -> 0f
            in 20..21 -> 0.25f
            22 -> 0.45f
            else -> 0.65f
        }
    }

    /** 0..1..0 over an act's length. */
    private fun envelope(t: Double): Float {
        val k = ((t - idleActAt) / idleAct.seconds).toFloat().coerceIn(0f, 1f)
        return sin(k * PI).toFloat()
    }

    /** Now and then, while idle, a small movement so the charm feels alive. */
    private fun pickIdleAct(t: Double, drowsy: Float) {
        if (idleAct != IdleAct.NONE && t - idleActAt > idleAct.seconds) idleAct = IdleAct.NONE
        if (mood != Mood.IDLE || face != Expression.NONE) { idleAct = IdleAct.NONE; return }
        if (idleAct != IdleAct.NONE || t < nextIdleAct) return
        val r = Math.random()
        idleAct = when {
            drowsy > 0.2f && r < 0.35 -> IdleAct.YAWN
            r < 0.55 -> IdleAct.LOOK
            r < 0.8 -> IdleAct.DOUBLE_BLINK
            else -> IdleAct.HOP
        }
        idleActAt = t
        idleSide = if (Math.random() < 0.5) -1f else 1f
        // Sleepier means calmer: longer pauses between movements.
        nextIdleAct = t + (7.0 + Math.random() * 16.0) * (1.0 + drowsy * 1.5)
    }

    override fun onDraw(canvas: Canvas) {
        val t = now()
        val w = width.toFloat()
        val h = height.toFloat()
        val r = min(w, h) * 0.34f
        val offline = mood == Mood.OFFLINE
        val drowsy = if (face == Expression.NONE) drowsiness() else 0f
        pickIdleAct(t, drowsy)
        val act = idleAct
        val actK = if (act == IdleAct.NONE) 0f else envelope(t)
        val faceK = ((t - faceSince) / 0.35).toFloat().coerceIn(0f, 1f)   // eases a new face in

        // Burn-in drift: a slow Lissajous of about ±6 px; a hop lifts it a little.
        val hop = when {
            act == IdleAct.HOP -> r * 0.09f * actK
            face == Expression.CELEBRATE -> r * 0.07f * kotlin.math.abs(sin(t * 2 * PI * 1.6).toFloat())
            face == Expression.HAPPY && t - faceSince < 0.8 -> r * 0.06f * sin((t - faceSince) / 0.8 * PI).toFloat()
            else -> 0f
        }
        val cx = w / 2 + 6f * sin(t / 97.0).toFloat()
        val cy = h / 2 + 6f * cos(t / 131.0).toFloat() - hop
        val alpha = ((1f - 0.6f * dim) * 255).toInt()

        // Breathing (slower when sleepy) and voice reaction.
        val breathPeriod = 4.2 * (1.0 + drowsy) * (if (face == Expression.TIRED) 1.5 else 1.0)
        val breathe = 1f + 0.018f * sin(t * 2 * PI / breathPeriod).toFloat()
        val scale = when (mood) {
            Mood.LISTENING -> 1f + 0.06f * level
            Mood.SPEAKING -> 1f + 0.012f * sin(t * 2 * PI * 3).toFloat()
            else -> breathe
        }
        val rr = r * scale

        if (gradientFor != rr || gradientOffline != offline) {
            disc.shader = RadialGradient(0f, -rr * 0.35f, rr * 1.35f,
                if (offline) intArrayOf(0xFF8A8580.toInt(), 0xFF4A4642.toInt())
                else intArrayOf(AMBER_LIGHT, AMBER_DEEP),
                null, Shader.TileMode.CLAMP)
            gradientFor = rr; gradientOffline = offline
        }

        // Listening ring and pairing pulse.
        if (mood == Mood.LISTENING || mood == Mood.PAIRING) {
            val phase = ((t - moodSince) % 1.6 / 1.6).toFloat()
            ring.strokeWidth = r * 0.05f
            ring.color = if (mood == Mood.PAIRING) PAIR_BLUE else AMBER_LIGHT
            val reach = if (mood == Mood.LISTENING) 0.25f + 0.45f * level else 0.5f
            ring.alpha = ((1f - phase) * 200 * (1f - 0.6f * dim)).toInt()
            canvas.drawCircle(cx, cy, rr * (1.08f + reach * phase), ring)
        }
        drawTimer(canvas, cx, cy, r, alpha)

        val still = avatar
        if (still != null) {
            // The Muse's own still: drawn on black like the screen, greyed while offline.
            val side = min(w, h) * 0.92f
            val k = side / max(still.width, still.height)
            val bw = still.width * k
            val bh = still.height * k
            oval.set(cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2)
            photo.alpha = if (offline) alpha / 2 else alpha
            photo.colorFilter = if (offline) grey else null
            canvas.save()
            if (act == IdleAct.LOOK) canvas.rotate(4f * idleSide * actK, cx, cy + bh / 2)
            canvas.drawBitmap(still, null, oval, photo)
            canvas.restore()
            drawThinking(canvas, t, cx, cy, rr, alpha)
            drawSparkles(canvas, t, cx, cy, rr, alpha)
            schedule(offline, act)
            return
        }

        canvas.save()
        canvas.translate(cx, cy)
        disc.alpha = alpha
        canvas.drawCircle(0f, 0f, rr, disc)

        // Eyes.
        ink.alpha = alpha
        val lookUp = if (mood == Mood.THINKING) -rr * 0.10f else 0f
        var lookSide = if (mood == Mood.THINKING) rr * 0.06f * sin(t * 1.3).toFloat() else 0f
        if (act == IdleAct.LOOK) lookSide = rr * 0.10f * idleSide * actK
        val eyeX = rr * 0.30f
        val eyeY = -rr * 0.08f + lookUp
        var eyeW = rr * 0.13f
        var eyeH = rr * (if (mood == Mood.LISTENING) 0.26f else 0.21f)
        // Sleepy: heavier lids in the evening and at night.
        eyeH *= 1f - 0.55f * drowsy
        when (face) {
            Expression.SURPRISED -> { eyeW *= 1f + 0.35f * faceK; eyeH *= 1f + 0.35f * faceK }
            Expression.SLEEPY, Expression.TIRED -> eyeH *= 1f - 0.6f * faceK
            Expression.SAD -> eyeH *= 0.85f
            else -> {}
        }
        if (t > nextBlink) {
            val k = ((t - nextBlink) / 0.16).toFloat()
            if (k >= 1f) nextBlink = t + 2.5 + Math.random() * 4.5
            else eyeH *= max(0.08f, kotlin.math.abs(1f - 2f * k))
        }
        if (act == IdleAct.DOUBLE_BLINK) {
            val k = ((t - idleActAt) / act.seconds).toFloat()
            val pulse = kotlin.math.abs(sin(k * 2 * PI).toFloat())
            eyeH *= max(0.08f, 1f - pulse)
        }
        if (act == IdleAct.YAWN) eyeH *= 1f - 0.85f * actK
        if (offline) eyeH = rr * 0.035f   // asleep: closed lids
        val smiling = !offline && (face == Expression.HAPPY || face == Expression.CELEBRATE || face == Expression.LOVE)
        for (sx in floatArrayOf(-1f, 1f)) {
            val ex = sx * eyeX + lookSide
            if (smiling) {
                // Happy eyes: little upturned arcs (^ ^), pink for love.
                ring.color = if (face == Expression.LOVE) LOVE_PINK else INK
                ring.alpha = alpha; ring.strokeWidth = rr * 0.05f; ring.strokeCap = Paint.Cap.ROUND
                oval.set(ex - eyeW, eyeY - eyeW * 0.6f, ex + eyeW, eyeY + eyeW * 1.4f)
                canvas.drawArc(oval, 200f, 140f, false, ring)
            } else {
                oval.set(ex - eyeW / 2, eyeY - eyeH / 2, ex + eyeW / 2, eyeY + eyeH / 2)
                canvas.drawRoundRect(oval, eyeW / 2, eyeW / 2, ink)
            }
        }

        // Mouth: moving while speaking, an O when yawning or surprised, a frown when sad,
        // a big smile when happy, a small smile otherwise.
        ring.color = INK; ring.alpha = alpha; ring.strokeCap = Paint.Cap.ROUND
        when {
            mood == Mood.SPEAKING -> {
                val open = 0.35f + 0.65f * kotlin.math.abs(sin(t * 2 * PI * 2.7).toFloat())
                val mw = rr * 0.22f
                val mh = rr * 0.16f * open
                oval.set(-mw / 2, rr * 0.30f - mh / 2, mw / 2, rr * 0.30f + mh / 2)
                canvas.drawOval(oval, ink)
            }
            offline -> {}
            act == IdleAct.YAWN || face == Expression.SURPRISED -> {
                val k = if (act == IdleAct.YAWN) actK else faceK
                val mw = rr * (0.14f + 0.08f * k)
                val mh = rr * (0.06f + 0.20f * k)
                oval.set(-mw / 2, rr * 0.30f - mh / 2, mw / 2, rr * 0.30f + mh / 2)
                canvas.drawOval(oval, ink)
            }
            face == Expression.SAD || face == Expression.TIRED -> {
                ring.strokeWidth = rr * 0.045f
                oval.set(-rr * 0.13f, rr * 0.30f, rr * 0.13f, rr * 0.48f)
                canvas.drawArc(oval, 200f, 140f, false, ring)
            }
            smiling -> {
                ring.strokeWidth = rr * 0.055f
                oval.set(-rr * 0.20f, rr * 0.08f, rr * 0.20f, rr * 0.40f)
                canvas.drawArc(oval, 15f, 150f, false, ring)
            }
            else -> {
                ring.strokeWidth = rr * 0.045f
                oval.set(-rr * 0.14f, rr * 0.16f, rr * 0.14f, rr * 0.36f)
                canvas.drawArc(oval, 20f, 140f, false, ring)
            }
        }
        canvas.restore()

        drawThinking(canvas, t, cx, cy, rr, alpha)
        drawSparkles(canvas, t, cx, cy, rr, alpha)
        if (face == Expression.SLEEPY || (face == Expression.NONE && drowsy > 0.6f && mood == Mood.IDLE)) drawZzz(canvas, t, cx, cy, rr, alpha)
        schedule(offline, act)
    }

    /** Frame pacing: smooth while something moves, slow while idle. */
    private fun schedule(offline: Boolean, act: IdleAct) {
        val busy = mood == Mood.LISTENING || mood == Mood.THINKING || mood == Mood.SPEAKING || mood == Mood.PAIRING ||
            act != IdleAct.NONE || face != Expression.NONE || timerLeft >= 0f
        postInvalidateDelayed(if (busy) 33L else if (offline) 500L else 66L)
    }

    /** A running timer: a thin arc around the charm that shrinks as time runs out. */
    private fun drawTimer(canvas: Canvas, cx: Float, cy: Float, r: Float, alpha: Int) {
        if (timerLeft < 0f) return
        val rad = r * 1.22f
        ring.strokeCap = Paint.Cap.ROUND
        ring.strokeWidth = r * 0.035f
        ring.color = 0xFF3A322B.toInt(); ring.alpha = alpha
        canvas.drawCircle(cx, cy, rad, ring)
        ring.color = AMBER_LIGHT; ring.alpha = alpha
        oval.set(cx - rad, cy - rad, cx + rad, cy + rad)
        canvas.drawArc(oval, -90f, 360f * timerLeft.coerceIn(0f, 1f), false, ring)
    }

    /** Celebrating: a few sparks rising around the charm. */
    private fun drawSparkles(canvas: Canvas, t: Double, cx: Float, cy: Float, rr: Float, alpha: Int) {
        if (face != Expression.CELEBRATE && face != Expression.LOVE) return
        for (i in 0 until 6) {
            val k = ((t * 0.6 + i / 6.0) % 1.0).toFloat()
            val a = i * PI / 3 + 0.4
            dot.color = if (face == Expression.LOVE) LOVE_PINK else AMBER_LIGHT
            dot.alpha = ((1f - k) * alpha).toInt()
            canvas.drawCircle(cx + (rr * (1.05f + 0.35f * k) * cos(a)).toFloat(),
                cy + (rr * (1.05f + 0.35f * k) * sin(a)).toFloat() - rr * 0.3f * k, rr * 0.045f * (1f - k * 0.5f), dot)
        }
    }

    /** Sleepy: small z's drifting up beside the charm. */
    private fun drawZzz(canvas: Canvas, t: Double, cx: Float, cy: Float, rr: Float, alpha: Int) {
        dot.color = 0xFF9C948C.toInt()
        dot.textSize = rr * 0.22f
        for (i in 0 until 2) {
            val k = ((t * 0.25 + i * 0.5) % 1.0).toFloat()
            dot.alpha = (sin(k * PI).toFloat() * alpha * 0.8f).toInt()
            canvas.drawText("z", cx + rr * (0.85f + 0.25f * k), cy - rr * (0.7f + 0.5f * k), dot)
        }
    }

    /** Thinking: three dots orbiting above. */
    private fun drawThinking(canvas: Canvas, t: Double, cx: Float, cy: Float, rr: Float, alpha: Int) {
        if (mood == Mood.THINKING) {
            for (i in 0 until 3) {
                val a = t * 2.2 + i * 2 * PI / 3
                dot.color = AMBER_LIGHT
                dot.alpha = ((0.45f + 0.55f * ((sin(a) + 1) / 2).toFloat()) * alpha).toInt()
                canvas.drawCircle(cx + (rr * 1.18f * cos(a)).toFloat(),
                    cy + (rr * 1.18f * sin(a) * 0.35f).toFloat() - rr * 1.05f, rr * 0.06f, dot)
            }
        }
    }

    companion object {
        private val AMBER_LIGHT = Color.rgb(0xFF, 0xC8, 0x6B)
        private val AMBER_DEEP = Color.rgb(0xE8, 0x6A, 0x1F)
        private val INK = Color.rgb(0x2A, 0x16, 0x08)
        private val PAIR_BLUE = Color.rgb(0x7F, 0xB8, 0xFF)
        private val LOVE_PINK = Color.rgb(0xE0, 0x3E, 0x6A)
    }
}

/**
 * Muse's "light" still sits on white. Make the white connected to the image border transparent
 * (a flood fill, like the ESP32 SDK's white matte), with a soft edge, so the character stands on black.
 */
internal fun removeWhiteBackdrop(src: Bitmap): Bitmap {
    val scale = minOf(1f, 640f / max(src.width, src.height))
    val bmp = Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
        .copy(Bitmap.Config.ARGB_8888, true)
    val w = bmp.width; val h = bmp.height
    val px = IntArray(w * h).also { bmp.getPixels(it, 0, w, 0, 0, w, h) }
    fun whiteness(c: Int): Int {          // 0..255: how close to a neutral white
        val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
        val lo = minOf(r, g, b); val hi = maxOf(r, g, b)
        return if (hi - lo > 28) 0 else lo
    }
    val bg = BooleanArray(w * h)
    val queue = IntArray(w * h); var head = 0; var tail = 0
    fun seed(i: Int) { if (!bg[i] && whiteness(px[i]) >= 232) { bg[i] = true; queue[tail++] = i } }
    for (x in 0 until w) { seed(x); seed((h - 1) * w + x) }
    for (y in 0 until h) { seed(y * w); seed(y * w + w - 1) }
    // Of the corners' white, how much is backdrop at all? Skip pictures that aren't on white.
    if (tail < (2 * (w + h)) / 3) return src
    while (head < tail) {
        val i = queue[head++]; val x = i % w; val y = i / w
        if (x > 0) seed(i - 1); if (x < w - 1) seed(i + 1)
        if (y > 0) seed(i - w); if (y < h - 1) seed(i + w)
    }
    for (i in px.indices) {
        if (bg[i]) { px[i] = 0; continue }
        // Soft edge: a light pixel touching the backdrop fades by its whiteness.
        val x = i % w; val y = i / w
        val edge = (x > 0 && bg[i - 1]) || (x < w - 1 && bg[i + 1]) || (y > 0 && bg[i - w]) || (y < h - 1 && bg[i + w])
        if (edge) {
            val wh = whiteness(px[i])
            if (wh > 170) {
                val a = ((255 - wh) * 255 / 85).coerceIn(0, 255)
                px[i] = (a shl 24) or (px[i] and 0xFFFFFF)
            }
        }
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    return bmp
}
