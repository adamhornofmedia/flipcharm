package ai.musecharm.flip

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.widget.RemoteViews

/**
 * The Muse avatar as a widget, for Samsung's cover screen widgets (and the home screen).
 * Shown when Samsung's cover home has the screen; a tap brings the full charm up.
 */
class CharmWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = refresh(ctx, force = true)

    companion object {
        private var lastKey = ""

        fun refresh(ctx: Context, s: CharmState = CharmBus.state, force: Boolean = false) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, CharmWidget::class.java))
            if (ids.isEmpty()) return
            val status = when (s.mood) {
                Mood.OFFLINE -> ctx.getString(R.string.offline)
                Mood.LISTENING -> ctx.getString(R.string.listening)
                Mood.THINKING -> ctx.getString(R.string.thinking)
                Mood.SPEAKING -> ctx.getString(R.string.speaking)
                Mood.PAIRING -> ctx.getString(R.string.pairing)
                Mood.IDLE -> s.status.ifBlank { ctx.getString(R.string.connected) }
            }
            // Locked: the widget sits on the lock screen, so no reply text there.
            val text = if (LockGuard.locked(ctx)) ctx.getString(R.string.locked)
                       else s.text.ifBlank { ctx.getString(R.string.tap_to_ask) }
            val key = "$status|$text|${s.avatar}"
            if (key == lastKey && !force) return
            lastKey = key

            val v = RemoteViews(ctx.packageName, R.layout.widget_charm)
            val bmp = if (s.avatar.isNotEmpty()) runCatching {
                // Same cut-out avatar as the app, kept small (widget updates have a size limit).
                val full = removeWhiteBackdrop(BitmapFactory.decodeFile(s.avatar) ?: return@runCatching null)
                val k = 280f / maxOf(full.width, full.height)
                android.graphics.Bitmap.createScaledBitmap(full, (full.width * k).toInt(), (full.height * k).toInt(), true)
            }.getOrNull() else null
            if (bmp != null) v.setImageViewBitmap(R.id.w_avatar, bmp) else v.setImageViewResource(R.id.w_avatar, R.drawable.ic_charm)
            v.setTextViewText(R.id.w_status, status)
            v.setTextViewText(R.id.w_text, text)
            // Open the charm right where the widget is (the cover screen's widget host launches there).
            val open = Intent(ctx, CoverActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            v.setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(
                ctx, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            mgr.updateAppWidget(ids, v)
        }
    }
}
