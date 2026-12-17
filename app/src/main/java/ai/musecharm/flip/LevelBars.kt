package ai.musecharm.flip

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlin.math.sin

/** Five amber bars that follow the microphone while recording (the clip has no ears of its own). */
class LevelBars(ctx: Context) : View(ctx) {
    var level = 0f
        set(v) { field = v.coerceIn(0f, 1f); postInvalidate() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFB347.toInt() }
    private val box = RectF()
    private val start = System.nanoTime()

    override fun onDraw(c: Canvas) {
        val n = 5
        val gap = width / (n * 2f + 1)
        val t = (System.nanoTime() - start) / 1e9f
        for (i in 0 until n) {
            // Each bar wobbles a little on its own so quiet speech still looks alive.
            val wobble = 0.25f + 0.2f * sin(t * 9f + i * 1.7f)
            val h = height * (0.18f + 0.82f * (level * (0.6f + 0.4f * wobble)).coerceIn(0f, 1f))
            val x = gap + i * gap * 2
            box.set(x, (height - h) / 2f, x + gap, (height + h) / 2f)
            c.drawRoundRect(box, gap / 2, gap / 2, paint)
        }
        if (visibility == VISIBLE) postInvalidateOnAnimation()
    }
}
