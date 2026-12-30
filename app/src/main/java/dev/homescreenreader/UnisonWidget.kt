package dev.homescreenreader

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.widget.RemoteViews
import java.util.Locale
import java.util.concurrent.Executors

/**
 * The original audiobook widget and the shared provider for all alternative widget styles.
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
        private var coverPalette: WidgetArt.CoverPalette = WidgetArt.defaultPalette

        /** What the last full build learned about the book it drew: enough to draw every widget again without reloading the book. */
        private class Built(
            val id: String,
            val title: String,
            val author: String,
            val duration: Long,
            val cover: Bitmap?,
            val palette: WidgetArt.CoverPalette,
            val chapters: List<Chapter>,
        ) {
            var ambientBackdrop: Bitmap? = null
            var barBackdrop: Bitmap? = null
            var auraBackdrop: Bitmap? = null
        }

        private enum class Style(val provider: Class<out UnisonWidget>, val layout: Int) {
            ORIGINAL(UnisonWidget::class.java, R.layout.widget_unison),
            PIXEL(PixelPlayerWidget::class.java, R.layout.widget_pixel_player),
            COVER(CoverTileWidget::class.java, R.layout.widget_cover_tile),
            STRIP(ListeningStripWidget::class.java, R.layout.widget_listening_strip),
            AMBIENT(AmbientPosterWidget::class.java, R.layout.widget_ambient_poster),
            AURA(AuraDialWidget::class.java, R.layout.widget_aura_dial),
            GLASS_BAR(LiquidGlassBarWidget::class.java, R.layout.widget_liquid_glass_bar),
            CINEMA(CinemaPosterWidget::class.java, R.layout.widget_cinema_poster),
            GLOW_TILE(GlowTileWidget::class.java, R.layout.widget_glow_tile),
        }

        @Volatile private var built: Built? = null
        /** The progress (per mille), chapter, and remaining minute last sent, so no-op ticks send nothing. */
        @Volatile private var sentProgress = -1
        private var sentChapter = -1
        private var sentRemainingMinute = -1

        /** The book the widget stands for: the one the service has loaded, else the active one if it has audio; null when there is nothing to play. */
        fun bookId(context: Context): String? {
            val state = ReadingState(context)
            if (state.serverToken.isBlank() && !state.standalone) return null
            return PlaybackService.playingBook() ?: state.active.takeIf { it.isNotBlank() }
        }

        /** Rebuilds the widget. `progressOnly`: the periodic call while playing, which loads no book and sends nothing unless the display changed. Returns at once. */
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
                val speed = state.speed(known.id)
                val remMin = (((known.duration - at).coerceAtLeast(0L) / speed.coerceIn(0.5f, 3f)) / 60_000L).toInt()
                if (permille(at, known.duration) != sentProgress ||
                    known.chapters.indexOfLast { it.start <= at } != sentChapter ||
                    remMin != sentRemainingMinute
                ) {
                    draw(context, manager, ids, at, speed, known)
                }
                return
            }
            val book = id?.let { b -> val db = Library(context); try { db.load(b) } finally { db.close() } }?.takeIf { it.tracks.isNotEmpty() }
            val cover = book?.let { coverOf(it) }
            val palette = if (book != null) coverPalette else WidgetArt.defaultPalette
            val record = book?.let { Built(it.id, it.title, it.author, it.duration, cover, palette, it.chapters) }
            built = record
            val at = record?.let { state.audio(it.id) } ?: 0L
            val speed = record?.let { state.speed(it.id) } ?: 1f
            draw(context, manager, ids, at, speed, record)
        }

        private fun permille(at: Long, duration: Long) = if (duration > 0) (at.coerceIn(0, duration) * 1000 / duration).toInt() else 0

        /** Sends the widget's views, one set per widget id (each can have its own size), drawn from the record; null is the tile with nothing to play. */
        private fun draw(context: Context, manager: AppWidgetManager, ids: Map<Style, IntArray>, at: Long, speed: Float, book: Built?) {
            val progress = book?.let { permille(at, it.duration) } ?: 0
            val chapter = book?.chapters?.indexOfLast { it.start <= at } ?: -1
            val remaining = book?.let { (it.duration - at).coerceAtLeast(0L) } ?: 0L
            val playing = book != null && ((PlaybackService.playingBook() == book.id && PlaybackService.playing()) || PlaybackService.starting(book.id))

            val glowBar = if (book != null && (Style.GLASS_BAR in ids || Style.CINEMA in ids || Style.GLOW_TILE in ids)) {
                WidgetArt.renderGlowBar(progress, book.palette)
            } else null

            for ((style, widgetIds) in ids) {
                fun fill(views: RemoteViews) {
                    if (book != null) {
                        fillPlayer(context, style, views, book, progress, chapter, remaining, speed, playing, glowBar)
                        return
                    }
                    views.setViewVisibility(R.id.widget_content, View.GONE)
                    views.setViewVisibility(R.id.widget_empty, View.VISIBLE)
                    if (style == Style.AMBIENT || style == Style.AURA || style == Style.GLASS_BAR) {
                        views.setImageViewBitmap(R.id.widget_backdrop, null)
                    }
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
            sentRemainingMinute = ((remaining / speed.coerceIn(0.5f, 3f)) / 60_000L).toInt()
        }

        private fun fillPlayer(
            context: Context,
            style: Style,
            views: RemoteViews,
            book: Built,
            progress: Int,
            chapter: Int,
            remaining: Long,
            speed: Float,
            playing: Boolean,
            glowBar: Bitmap?,
        ) {
            views.setViewVisibility(R.id.widget_content, View.VISIBLE)
            views.setViewVisibility(R.id.widget_empty, View.GONE)
            val openIntent = open(context, book.id)
            val percent = "${progress / 10}%"
            val chapterTitle = if (chapter >= 0) book.chapters[chapter].title.ifBlank { "Chapter ${chapter + 1}" } else "$percent complete"
            val authorLine = book.author.trim().ifBlank { "UNISON AUDIOBOOK" }.uppercase(Locale.getDefault())
            val timeLeft = WidgetArt.formatTimeLeft(remaining, speed)
            val compactLeft = WidgetArt.formatCompactLeft(remaining, speed)

            when (style) {
                Style.ORIGINAL, Style.PIXEL, Style.COVER, Style.STRIP -> {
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
                    views.setOnClickPendingIntent(openTarget, openIntent)
                    if (style == Style.COVER) views.setTextViewText(R.id.widget_percent, percent)
                    if (style == Style.PIXEL || style == Style.STRIP) {
                        views.setTextViewText(R.id.widget_title, book.title)
                        val meta = when {
                            style == Style.STRIP && chapter >= 0 -> "Ch. ${chapter + 1} · $percent complete"
                            style == Style.PIXEL && chapter >= 0 -> chapterTitle
                            else -> "$percent complete"
                        }
                        views.setTextViewText(R.id.widget_chapter, meta)
                    }
                    views.setImageViewResource(R.id.widget_play_icon, if (playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
                    bindPlay(context, views, playing)
                    if (style != Style.STRIP) {
                        views.setProgressBar(R.id.widget_progress, 1000, progress, false)
                        bindSkips(context, views)
                    }
                }

                Style.AMBIENT -> {
                    val backdrop = book.ambientBackdrop ?: WidgetArt.renderAmbientBackdrop(book.cover, book.palette).also { book.ambientBackdrop = it }
                    views.setImageViewBitmap(R.id.widget_backdrop, backdrop)
                    setCoverOrFallback(views, book.cover)
                    views.setContentDescription(R.id.widget_open, "Open ${book.title}")
                    views.setOnClickPendingIntent(R.id.widget_open, openIntent)
                    views.setTextViewText(R.id.widget_author, authorLine)
                    views.setTextViewText(R.id.widget_time_left, timeLeft)
                    views.setTextViewText(R.id.widget_title, book.title)
                    views.setTextViewText(R.id.widget_chapter, chapterTitle)
                    views.setTextViewText(R.id.widget_percent, percent)
                    views.setProgressBar(R.id.widget_progress, 1000, progress, false)
                    views.setImageViewResource(R.id.widget_play_icon, if (playing) R.drawable.ic_widget_pause_mono else R.drawable.ic_widget_play_mono)
                    if (android.os.Build.VERSION.SDK_INT >= 31) views.setColorStateList(R.id.widget_play_icon, "setImageTintList", ColorStateList.valueOf(book.palette.deep))
                    bindPlay(context, views, playing)
                    bindSkips(context, views)
                }

                Style.AURA -> {
                    val backdrop = book.auraBackdrop ?: WidgetArt.renderAuraBackdrop(book.palette).also { book.auraBackdrop = it }
                    views.setImageViewBitmap(R.id.widget_backdrop, backdrop)
                    views.setImageViewBitmap(R.id.widget_cover, WidgetArt.renderAuraDial(book.cover, progress, playing, book.palette))
                    views.setContentDescription(R.id.widget_open, "Open ${book.title}")
                    views.setOnClickPendingIntent(R.id.widget_open, openIntent)
                    views.setTextViewText(R.id.widget_percent, percent)
                    views.setTextViewText(R.id.widget_time_left, compactLeft)
                    views.setTextViewText(R.id.widget_title, book.title)
                    bindAccentPlay(context, views, playing, book.palette)
                }

                Style.GLASS_BAR -> {
                    val backdrop = book.barBackdrop ?: WidgetArt.renderAmbientBackdrop(book.cover, book.palette, 320, 84).also { book.barBackdrop = it }
                    views.setImageViewBitmap(R.id.widget_backdrop, backdrop)
                    setCoverOrFallback(views, book.cover)
                    if (glowBar != null) views.setImageViewBitmap(R.id.widget_glow_bar, glowBar)
                    views.setContentDescription(R.id.widget_open, "Open ${book.title}")
                    views.setOnClickPendingIntent(R.id.widget_open, openIntent)
                    views.setTextViewText(R.id.widget_title, book.title)
                    val meta = if (chapter >= 0) "Ch. ${chapter + 1} · $percent · $timeLeft" else "$percent · $timeLeft"
                    views.setTextViewText(R.id.widget_chapter, meta)
                    views.setContentDescription(R.id.widget_back, "Back 15 seconds")
                    views.setOnClickPendingIntent(R.id.widget_back, press(context, ACTION_BACK))
                    bindAccentPlay(context, views, playing, book.palette)
                }

                Style.CINEMA -> {
                    setCoverOrFallback(views, book.cover)
                    if (glowBar != null) views.setImageViewBitmap(R.id.widget_glow_bar, glowBar)
                    views.setContentDescription(R.id.widget_open, "Open ${book.title}")
                    views.setOnClickPendingIntent(R.id.widget_open, openIntent)
                    views.setTextViewText(R.id.widget_percent, percent)
                    views.setTextViewText(R.id.widget_time_left, compactLeft)
                    views.setTextViewText(R.id.widget_title, book.title)
                    views.setTextViewText(R.id.widget_chapter, chapterTitle)
                    bindAccentPlay(context, views, playing, book.palette)
                    bindSkips(context, views)
                }

                Style.GLOW_TILE -> {
                    setCoverOrFallback(views, book.cover)
                    if (glowBar != null) views.setImageViewBitmap(R.id.widget_glow_bar, glowBar)
                    views.setContentDescription(R.id.widget_open, "Open ${book.title}")
                    views.setOnClickPendingIntent(R.id.widget_open, openIntent)
                    views.setTextViewText(R.id.widget_percent, percent)
                    views.setTextViewText(R.id.widget_title, book.title)
                    views.setTextViewText(R.id.widget_time_left, timeLeft)
                    bindAccentPlay(context, views, playing, book.palette)
                }
            }
        }

        private fun setCoverOrFallback(views: RemoteViews, cover: Bitmap?) {
            if (cover != null) views.setImageViewBitmap(R.id.widget_cover, cover)
            else views.setImageViewResource(R.id.widget_cover, R.drawable.widget_missing_art)
        }

        private fun bindAccentPlay(context: Context, views: RemoteViews, playing: Boolean, palette: WidgetArt.CoverPalette) {
            views.setImageViewResource(R.id.widget_play_icon, if (playing) R.drawable.ic_widget_pause_mono else R.drawable.ic_widget_play_mono)
            if (android.os.Build.VERSION.SDK_INT >= 31) views.setColorStateList(R.id.widget_play_icon, "setBackgroundTintList", ColorStateList.valueOf(palette.accent))
            if (android.os.Build.VERSION.SDK_INT >= 31) views.setColorStateList(R.id.widget_play_icon, "setImageTintList", ColorStateList.valueOf(palette.onAccent))
            bindPlay(context, views, playing)
        }

        private fun bindPlay(context: Context, views: RemoteViews, playing: Boolean) {
            views.setContentDescription(R.id.widget_play, if (playing) "Pause audiobook" else "Play audiobook")
            views.setOnClickPendingIntent(R.id.widget_play, press(context, ACTION_TOGGLE))
        }

        private fun bindSkips(context: Context, views: RemoteViews) {
            views.setContentDescription(R.id.widget_back, "Back 15 seconds")
            views.setContentDescription(R.id.widget_forward, "Forward 30 seconds")
            views.setOnClickPendingIntent(R.id.widget_back, press(context, ACTION_BACK))
            views.setOnClickPendingIntent(R.id.widget_forward, press(context, ACTION_FORWARD))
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
                if (android.os.Build.VERSION.SDK_INT >= 31) views.setViewLayoutHeight(R.id.widget_cover_box, minOf(whole, room).coerceAtLeast(0f), android.util.TypedValue.COMPLEX_UNIT_DIP)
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
            coverKey = key
            coverBitmap = bitmap
            coverPalette = WidgetArt.extractPalette(bitmap)
            return bitmap
        }
    }
}

class PixelPlayerWidget : UnisonWidget()
class CoverTileWidget : UnisonWidget()
class ListeningStripWidget : UnisonWidget()
class AmbientPosterWidget : UnisonWidget()
class AuraDialWidget : UnisonWidget()
class LiquidGlassBarWidget : UnisonWidget()
class CinemaPosterWidget : UnisonWidget()
class GlowTileWidget : UnisonWidget()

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
