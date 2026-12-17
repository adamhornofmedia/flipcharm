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
 * sleeps. The whole drawing drifts a few pixels over minutes against OLED
 * burn-in, and the frame rate drops when nothing moves.
 */
class CharmView(ctx: Context) : View(ctx) {

    var mood: Mood = Mood.OFFLINE
        set(v) { if (field != v) { field = v; moodSince = now() }; invalidate() }

    /** 0..1 microphone level while listening. */
    var level = 0f
    /** 0..1: dims the charm after long idle (night). */
    var dim = 0f

    private var moodSince = now()
    private var nextBlink = now() + 3.0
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

    override fun onDraw(canvas: Canvas) {
        val t = now()
        val w = width.toFloat()
        val h = height.toFloat()
        val r = min(w, h) * 0.34f
        // Burn-in drift: a slow Lissajous of about ±6 px.
        val cx = w / 2 + 6f * sin(t / 97.0).toFloat()
        val cy = h / 2 + 6f * cos(t / 131.0).toFloat()
        val offline = mood == Mood.OFFLINE
        val alpha = ((1f - 0.6f * dim) * 255).toInt()

        // Breathing and voice reaction.
        val breathe = 1f + 0.018f * sin(t * 2 * PI / 4.2).toFloat()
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
            canvas.drawBitmap(still, null, oval, photo)
            drawThinking(canvas, t, cx, cy, rr, alpha)
            val busyStill = mood == Mood.LISTENING || mood == Mood.THINKING || mood == Mood.SPEAKING || mood == Mood.PAIRING
            postInvalidateDelayed(if (busyStill) 33L else if (offline) 500L else 66L)
            return
        }

        canvas.save()
        canvas.translate(cx, cy)
        disc.alpha = alpha
        canvas.drawCircle(0f, 0f, rr, disc)

        // Eyes.
        ink.alpha = alpha
        val lookUp = if (mood == Mood.THINKING) -rr * 0.10f else 0f
        val lookSide = if (mood == Mood.THINKING) rr * 0.06f * sin(t * 1.3).toFloat() else 0f
        val eyeX = rr * 0.30f
        val eyeY = -rr * 0.08f + lookUp
        val eyeW = rr * 0.13f
        var eyeH = rr * (if (mood == Mood.LISTENING) 0.26f else 0.21f)
        if (t > nextBlink) {
            val k = ((t - nextBlink) / 0.16).toFloat()
            if (k >= 1f) nextBlink = t + 2.5 + Math.random() * 4.5
            else eyeH *= max(0.08f, kotlin.math.abs(1f - 2f * k))
        }
        if (offline) eyeH = rr * 0.035f   // asleep: closed lids
        for (sx in floatArrayOf(-1f, 1f)) {
            oval.set(sx * eyeX - eyeW / 2 + lookSide, eyeY - eyeH / 2, sx * eyeX + eyeW / 2 + lookSide, eyeY + eyeH / 2)
            canvas.drawRoundRect(oval, eyeW / 2, eyeW / 2, ink)
        }

        // Mouth while speaking; a small smile otherwise.
        if (mood == Mood.SPEAKING) {
            val open = 0.35f + 0.65f * kotlin.math.abs(sin(t * 2 * PI * 2.7).toFloat())
            val mw = rr * 0.22f
            val mh = rr * 0.16f * open
            oval.set(-mw / 2, rr * 0.30f - mh / 2, mw / 2, rr * 0.30f + mh / 2)
            canvas.drawOval(oval, ink)
        } else if (!offline) {
            ring.color = INK; ring.alpha = alpha; ring.strokeWidth = rr * 0.045f
            ring.strokeCap = Paint.Cap.ROUND
            oval.set(-rr * 0.14f, rr * 0.16f, rr * 0.14f, rr * 0.36f)
            canvas.drawArc(oval, 20f, 140f, false, ring)
        }
        canvas.restore()

        drawThinking(canvas, t, cx, cy, rr, alpha)

        // Frame pacing: smooth while something moves, slow while idle.
        val busy = mood == Mood.LISTENING || mood == Mood.THINKING || mood == Mood.SPEAKING || mood == Mood.PAIRING
        postInvalidateDelayed(if (busy) 33L else if (offline) 500L else 66L)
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
