package dev.homescreenreader

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.widget.RemoteViews
import java.util.concurrent.Executors

/**
 * The original audiobook widget and the shared provider for its three alternative layouts.
 * Playback changes and launcher updates refresh every pinned instance from the same saved place.
 */
open class UnisonWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, appWidgetIds: IntArray) = launcherRefresh(context)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: android.os.Bundle) = launcherRefresh(context)

    private fun launcherRefresh(context: Context) {
        val pending = goAsync()
        enqueueRefresh(context, false) { pending?.finish() }
    }

    companion object {
        const val ACTION_TOGGLE = "dev.homescreenreader.widget.TOGGLE"
        const val ACTION_BACK = "dev.homescreenreader.widget.BACK"
        const val ACTION_FORWARD = "dev.homescreenreader.widget.FORWARD"
        /** An extra on the intent that opens the app: the book whose player to open (without playing it). */
        const val EXTRA_PLAYER_BOOK = "player_book"

        /** One thread for everything that reads the library or decodes a cover: never the main thread. */
        val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "unison-widget").apply { isDaemon = true } }
        private const val COVER_MAX = 400
        private var coverKey = ""
        private var coverBitmap: Bitmap? = null
        /** What the last full build learned about the book it drew: enough to draw the widget again without loading the book. */
        private class Built(val id: String, val title: String, val duration: Long, val cover: Bitmap?, val chapters: List<Chapter>)
        private enum class Style(val provider: Class<out UnisonWidget>, val layout: Int) {
            ORIGINAL(UnisonWidget::class.java, R.layout.widget_unison),
            PIXEL(PixelPlayerWidget::class.java, R.layout.widget_pixel_player),
            COVER(CoverTileWidget::class.java, R.layout.widget_cover_tile),
            STRIP(ListeningStripWidget::class.java, R.layout.widget_listening_strip),
        }
        @Volatile private var built: Built? = null
        /** The progress (per mille) last sent, so a periodic call that would change nothing sends nothing. */
        @Volatile private var sentProgress = -1
        private var sentChapter = -1

        /** The book the widget stands for: the one the service has loaded, else the active one if it has audio; null when there is nothing to play. */
        fun bookId(context: Context): String? {
            val state = ReadingState(context)
            if (state.serverToken.isBlank() && !state.standalone) return null
            return PlaybackService.playingBook() ?: state.active.takeIf { it.isNotBlank() }
        }

        /** Rebuilds the widget. `progressOnly`: the periodic call while playing, which loads no book and sends nothing unless the line has moved. Returns at once. */
        fun refresh(context: Context, progressOnly: Boolean = false) = enqueueRefresh(context, progressOnly)

        private fun enqueueRefresh(context: Context, progressOnly: Boolean, finished: () -> Unit = {}) {
            val app = context.applicationContext
            worker.execute {
                try { build(app, progressOnly) }
                catch (e: Exception) { android.util.Log.w("UnisonWidget", "refresh failed", e) }
                finally { finished() }
            }
        }

        private fun build(context: Context, progressOnly: Boolean) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = Style.entries.associateWith { manager.getAppWidgetIds(ComponentName(context, it.provider)) }
                .filterValues { it.isNotEmpty() }
            if (ids.isEmpty()) return
            val state = ReadingState(context)
            val id = bookId(context)
            val known = built?.takeIf { it.id == id && it.duration > 0 }
            if (progressOnly && known != null) {
                // The saved place, which the service writes every second while it plays: the player itself belongs to the main thread.
                val at = state.audio(known.id)
                if (permille(at, known.duration) != sentProgress || known.chapters.indexOfLast { it.start <= at } != sentChapter)
                    draw(context, manager, ids, at, known)
                return
            }
            val book = id?.let { b -> val db = Library(context); try { db.load(b) } finally { db.close() } }?.takeIf { it.tracks.isNotEmpty() }
            val record = book?.let { Built(it.id, it.title, it.duration, coverOf(it), it.chapters) }
            built = record
            draw(context, manager, ids, record?.let { state.audio(it.id) } ?: 0L, record)
        }

        private fun permille(at: Long, duration: Long) = if (duration > 0) (at.coerceIn(0, duration) * 1000 / duration).toInt() else 0

        /** Sends the widget's views, one set per widget id (each can have its own size), drawn from the record; null is the tile with nothing to play. */
        private fun draw(context: Context, manager: AppWidgetManager, ids: Map<Style, IntArray>, at: Long, book: Built?) {
            val progress = book?.let { permille(at, it.duration) } ?: 0
            val chapter = book?.chapters?.indexOfLast { it.start <= at } ?: -1
            val playing = book != null && ((PlaybackService.playingBook() == book.id && PlaybackService.playing()) || PlaybackService.starting(book.id))
            for ((style, widgetIds) in ids) {
                fun fill(views: RemoteViews) {
                    if (book != null) {
                        fillPlayer(context, style, views, book, progress, chapter, playing)
                        return
                    }
                    views.setViewVisibility(R.id.widget_content, View.GONE)
                    views.setViewVisibility(R.id.widget_empty, View.VISIBLE)
                    views.setOnClickPendingIntent(R.id.widget_empty, open(context, null))
                }
                if (style == Style.ORIGINAL) {
                    for (id in widgetIds) manager.updateAppWidget(id, sized(context, manager, id, book?.cover, ::fill))
                } else {
                    manager.updateAppWidget(widgetIds, RemoteViews(context.packageName, style.layout).also(::fill))
                }
            }
            sentProgress = progress
            sentChapter = chapter
        }

        private fun fillPlayer(context: Context, style: Style, views: RemoteViews, book: Built, progress: Int, chapter: Int, playing: Boolean) {
            views.setViewVisibility(R.id.widget_content, View.VISIBLE)
            views.setViewVisibility(R.id.widget_empty, View.GONE)
            if (style == Style.ORIGINAL) {
                views.setImageViewBitmap(R.id.widget_cover, book.cover)
                views.setViewVisibility(R.id.widget_nocover, if (book.cover == null) View.VISIBLE else View.GONE)
            } else if (book.cover != null) {
                views.setImageViewBitmap(R.id.widget_cover, book.cover)
            } else {
                views.setImageViewResource(R.id.widget_cover, R.drawable.widget_missing_art)
            }
            val openTarget = if (style == Style.ORIGINAL) R.id.widget_cover else R.id.widget_open
            views.setContentDescription(openTarget, "Open ${book.title}")
            views.setOnClickPendingIntent(openTarget, open(context, book.id))
            val percent = "${progress / 10}%"
            if (style == Style.COVER) views.setTextViewText(R.id.widget_percent, percent)
            if (style == Style.PIXEL || style == Style.STRIP) {
                views.setTextViewText(R.id.widget_title, book.title)
                val meta = when {
                    style == Style.STRIP && chapter >= 0 -> "Ch. ${chapter + 1} · $percent complete"
                    style == Style.PIXEL && chapter >= 0 -> book.chapters[chapter].title.ifBlank { "Chapter ${chapter + 1}" }
                    else -> "$percent complete"
                }
                views.setTextViewText(R.id.widget_chapter, meta)
            }
            views.setImageViewResource(R.id.widget_play_icon, if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
            views.setContentDescription(R.id.widget_play, if (playing) "Pause audiobook" else "Play audiobook")
            views.setOnClickPendingIntent(R.id.widget_play, press(context, ACTION_TOGGLE))
            if (style != Style.STRIP) {
                views.setProgressBar(R.id.widget_progress, 1000, progress, false)
                views.setContentDescription(R.id.widget_back, "Back 15 seconds")
                views.setContentDescription(R.id.widget_forward, "Forward 30 seconds")
                views.setOnClickPendingIntent(R.id.widget_back, press(context, ACTION_BACK))
                views.setOnClickPendingIntent(R.id.widget_forward, press(context, ACTION_FORWARD))
            }
        }

        /** The strip's least height: the 3 dp progress line and the 54 dp controls. */
        private const val STRIP_DP = 57f

        /**
         * The widget's views for one id. When the launcher reports the widget's size, the cover box is as tall as the whole
         * cover is at the tile's width (at most what the strip leaves) and the strip takes the rest; one set of views for
         * portrait and one for landscape. With no size reported, the flexible layout: the box takes what a 57 dp strip leaves.
         * The cover is never cropped (`fitCenter`).
         */
        private fun sized(context: Context, manager: AppWidgetManager, id: Int, cover: Bitmap?, fill: (RemoteViews) -> Unit): RemoteViews {
            val o = manager.getAppWidgetOptions(id)
            val portrait = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0) to o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
            val landscape = o.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0) to o.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
            fun one(size: Pair<Int, Int>): RemoteViews {
                val views = RemoteViews(context.packageName, R.layout.widget_unison)
                fill(views)
                val (w, h) = size
                val room = h - STRIP_DP
                val whole = if (cover != null && cover.width > 0) w.toFloat() * cover.height / cover.width else room
                views.setViewLayoutHeight(R.id.widget_cover_box, minOf(whole, room).coerceAtLeast(0f), android.util.TypedValue.COMPLEX_UNIT_DIP)
                return views
            }
            if (portrait.first <= 0 || portrait.second <= 0 || landscape.first <= 0 || landscape.second <= 0) {
                return RemoteViews(context.packageName, R.layout.widget_unison_flex).also(fill)
            }
            return RemoteViews(one(landscape), one(portrait))
        }

        private fun press(context: Context, action: String) =
            PendingIntent.getBroadcast(context, 0, Intent(context, WidgetReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** Opens the app; with a book, on that book's player. A running app is reused (`onNewIntent`), never stacked. */
        private fun open(context: Context, book: String?) =
            PendingIntent.getActivity(
                context, if (book == null) 1 else 2,
                Intent(context, MainActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP).apply { if (book != null) putExtra(EXTRA_PLAYER_BOOK, book) },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        /** The cover scaled to at most [COVER_MAX] px, decoded here on the worker; the last one is kept so the periodic refresh does not decode again. */
        private fun coverOf(book: Book): Bitmap? {
            val path = book.listeningCover.takeIf { it.isNotBlank() } ?: return null
            val file = java.io.File(path)
            val key = path + file.lastModified()
            if (key == coverKey) return coverBitmap
            val bitmap = runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= COVER_MAX) sample *= 2
                val raw = BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return@runCatching null
                val big = maxOf(raw.width, raw.height)
                if (big <= COVER_MAX) raw else Bitmap.createScaledBitmap(raw, raw.width * COVER_MAX / big, raw.height * COVER_MAX / big, true).also { raw.recycle() }
            }.getOrNull()
            coverKey = key; coverBitmap = bitmap
            return bitmap
        }
    }
}

class PixelPlayerWidget : UnisonWidget()
class CoverTileWidget : UnisonWidget()
class ListeningStripWidget : UnisonWidget()

/**
 * The widget's buttons. A widget press can arrive with the app in the background or its process not running, so the
 * press is not sent straight to the service as a command in every case:
 * - Play / pause goes to the service as `toggle` (`PlaybackService.send`), which starts it as a foreground service at
 *   once (a widget press is allowed to start one) and keeps every start behaviour: the server's newer place first,
 *   the book's speed, the sleep timer.
 * - Back / forward go to a running service that holds the book (the same seek as its own `back` / `forward`); with no
 *   service they move the saved place, the state the service starts from, and nothing is started: a paused book skipped
 *   from the home screen needs no foreground service and no notification.
 */
class WidgetReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = UnisonWidget.bookId(context) ?: return
        when (intent.action) {
            UnisonWidget.ACTION_TOGGLE -> {
                PlaybackService.send(context, "toggle", id)
                UnisonWidget.refresh(context)
            }
            UnisonWidget.ACTION_BACK, UnisonWidget.ACTION_FORWARD -> {
                val by = if (intent.action == UnisonWidget.ACTION_BACK) -15000L else 30000L
                if (PlaybackService.skip(by)) return
                val pending = goAsync()
                UnisonWidget.worker.execute {
                    try { skipSaved(context.applicationContext, id, by); UnisonWidget.refresh(context) } finally { pending.finish() }
                }
            }
        }
    }

    /** No service holds the book: its saved place moves, as the service would have moved and saved it. */
    private fun skipSaved(context: Context, id: String, by: Long) {
        val db = Library(context)
        try {
            val book = db.load(id)?.takeIf { it.tracks.isNotEmpty() } ?: return
            val state = ReadingState(context)
            val to = (state.audio(id) + by).coerceIn(0, (book.duration - 1).coerceAtLeast(0))
            state.audio(id, to, db.atTime(id, to)?.passage)
        } finally { db.close() }
    }
}
