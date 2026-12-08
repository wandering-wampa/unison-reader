package dev.homescreenreader

import android.app.Instrumentation
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Exercises the RemoteViews delivered by Android to a real host on the test emulator. */
class WidgetStyleChecks(private val runner: Instrumentation) {
    private val context = runner.targetContext
    private val state = ReadingState(context)

    fun run() {
        val manager = AppWidgetManager.getInstance(context)
        val host = AppWidgetHost(context, 92743)
        val audio = File.createTempFile("widget-test", ".wav", context.cacheDir)
        val id = UUID.randomUUID().toString()
        val activity = runner.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            state.standalone = true
            state.serverToken = ""
            state.active = ""
            val views = mutableListOf<AppWidgetHostView>()
            runner.runOnMainSync {
                host.startListening()
                for (provider in listOf(PixelPlayerWidget::class.java, CoverTileWidget::class.java, ListeningStripWidget::class.java)) {
                    val widgetId = host.allocateAppWidgetId()
                    val name = ComponentName(context, provider)
                    check(manager.bindAppWidgetIdIfAllowed(widgetId, name)) { "Widget host needs emulator grantbind" }
                    val info = manager.getAppWidgetInfo(widgetId)
                    val preview = android.widget.RemoteViews(context.packageName, info.previewLayout)
                        .apply(context, android.widget.FrameLayout(context))
                    check(preview.findViewById<View>(R.id.widget_play_icon) != null)
                    check(preview.findViewById<View>(R.id.widget_cover) != null)
                    views += host.createView(context, widgetId, info)
                }
            }
            UnisonWidget.refresh(context)
            waitFor("empty widgets") { views.all { it.findViewById<View>(R.id.widget_empty)?.visibility == View.VISIBLE } }
            writeSilence(audio)
            val book = Book(id, "Fixture audiobook", "Author", tracks = listOf(Track(Uri.fromFile(audio).toString(), "Audio", 100000)),
                chapters = listOf(Chapter("First chapter", 0), Chapter("Second chapter", 50000)))
            Library(context).use { it.save(book) }
            state.active = id
            state.audio(id, 40000, null)
            UnisonWidget.refresh(context)
            val (pixel, tile, strip) = views
            fun label(view: AppWidgetHostView, resource: Int) = view.findViewById<TextView>(resource)?.text?.toString()
            waitFor("populated widgets") {
                label(pixel, R.id.widget_title) == book.title && label(pixel, R.id.widget_chapter) == "First chapter" &&
                    label(tile, R.id.widget_percent) == "40%" && label(strip, R.id.widget_chapter) == "Ch. 1 · 40% complete"
            }
            runner.runOnMainSync {
                check(views.all { it.findViewById<View>(R.id.widget_open).hasOnClickListeners() })
                check(strip.findViewById<View>(R.id.widget_back) == null)
                check(pixel.findViewById<View>(R.id.widget_forward).performClick())
            }
            waitFor("forward and chapter change") {
                label(pixel, R.id.widget_chapter) == "Second chapter" && label(strip, R.id.widget_chapter) == "Ch. 2 · 70% complete"
            }
            runner.runOnMainSync { check(tile.findViewById<View>(R.id.widget_back).performClick()) }
            waitFor("back and progress") { label(tile, R.id.widget_percent) == "55%" && pixel.findViewById<ProgressBar>(R.id.widget_progress).progress == 550 }
            runner.runOnMainSync { check(strip.findViewById<View>(R.id.widget_play).performClick()) }
            waitFor("playing on all three widgets") { PlaybackService.playing() && views.all { it.findViewById<View>(R.id.widget_play).contentDescription == "Pause audiobook" } }
            runner.runOnMainSync { check(pixel.findViewById<View>(R.id.widget_play).performClick()) }
            waitFor("paused on all three widgets") { !PlaybackService.playing() && views.all { it.findViewById<View>(R.id.widget_play).contentDescription == "Play audiobook" } }
        } finally {
            context.stopService(Intent(context, PlaybackService::class.java))
            runner.runOnMainSync { host.stopListening(); host.deleteHost(); activity.finish() }
            Library(context).use { it.remove(id) }
            audio.delete()
        }
    }

    private fun waitFor(description: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 12000
        while (SystemClock.elapsedRealtime() < end) {
            var ready = false
            runner.runOnMainSync { ready = condition() }
            if (ready) return
            SystemClock.sleep(75)
        }
        error("Timed out waiting for $description")
    }

    private fun writeSilence(file: File) {
        val bytes = 100 * 16000 // 100 seconds of 8 kHz, mono, signed 16-bit PCM
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + bytes); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(bytes)
        }
        RandomAccessFile(file, "rw").use { it.write(header.array()); it.setLength(44L + bytes) }
    }
}
