package dev.homescreenreader

import android.app.Instrumentation
import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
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
        val coverFile = File.createTempFile("widget-cover", ".png", context.cacheDir)
        val id = UUID.randomUUID().toString()
        val activity = runner.startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            state.standalone = true
            state.serverToken = ""
            state.active = ""
            val providers = listOf(
                PixelPlayerWidget::class.java,
                CoverTileWidget::class.java,
                ListeningStripWidget::class.java,
                AmbientPosterWidget::class.java,
                AuraDialWidget::class.java,
                LiquidGlassBarWidget::class.java,
                CinemaPosterWidget::class.java,
                GlowTileWidget::class.java,
            )
            val views = mutableListOf<AppWidgetHostView>()
            runner.runOnMainSync {
                host.startListening()
                for (provider in providers) {
                    val widgetId = host.allocateAppWidgetId()
                    val name = ComponentName(context, provider)
                    check(manager.bindAppWidgetIdIfAllowed(widgetId, name)) { "Widget host needs emulator grantbind" }
                    val info = manager.getAppWidgetInfo(widgetId)
                    val preview = android.widget.RemoteViews(context.packageName, info.previewLayout)
                        .apply(context, android.widget.FrameLayout(context))
                    check(preview.findViewById<View>(R.id.widget_play_icon) != null) { "Missing play icon in ${provider.simpleName} preview" }
                    check(preview.findViewById<View>(R.id.widget_cover) != null) { "Missing cover in ${provider.simpleName} preview" }
                    views += host.createView(context, widgetId, info)
                }
            }
            UnisonWidget.refresh(context)
            waitFor("empty widgets") { views.all { it.findViewById<View>(R.id.widget_empty)?.visibility == View.VISIBLE } }

            writeSilence(audio)
            writeFixtureCover(coverFile)
            val book = Book(
                id = id,
                title = "The Tidal Atlas",
                author = "M. Harbour",
                tracks = listOf(Track(Uri.fromFile(audio).toString(), "Audio", 100000)),
                chapters = listOf(Chapter("First chapter", 0), Chapter("Second chapter", 50000)),
                cover = coverFile.absolutePath,
            )
            Library(context).use { it.save(book) }
            state.active = id
            state.audio(id, 40000, null)
            UnisonWidget.refresh(context)

            val pixel = views[0]
            val tile = views[1]
            val strip = views[2]
            val ambient = views[3]
            val aura = views[4]
            val glassBar = views[5]
            val cinema = views[6]
            val glowTile = views[7]

            fun label(view: AppWidgetHostView, resource: Int) = view.findViewById<TextView>(resource)?.text?.toString()
            waitFor("populated widgets") {
                label(pixel, R.id.widget_title) == book.title &&
                    label(pixel, R.id.widget_chapter) == "First chapter" &&
                    label(tile, R.id.widget_percent) == "40%" &&
                    label(strip, R.id.widget_chapter) == "Ch. 1 · 40% complete" &&
                    label(ambient, R.id.widget_title) == book.title &&
                    label(ambient, R.id.widget_percent) == "40%" &&
                    label(aura, R.id.widget_title) == book.title &&
                    label(aura, R.id.widget_percent) == "40%" &&
                    label(glassBar, R.id.widget_title) == book.title &&
                    label(glassBar, R.id.widget_chapter)?.startsWith("Ch. 1 · 40%") == true &&
                    label(cinema, R.id.widget_title) == book.title &&
                    label(cinema, R.id.widget_percent) == "40%" &&
                    label(glowTile, R.id.widget_title) == book.title &&
                    label(glowTile, R.id.widget_percent) == "40%"
            }

            // Capture a real Android RemoteViews gallery PNG of all five new stylish widgets for visual QA.
            runner.runOnMainSync {
                renderGallery(ambient, glassBar, cinema, aura, glowTile)
            }

            runner.runOnMainSync {
                check(views.all { it.findViewById<View>(R.id.widget_open).hasOnClickListeners() })
                check(strip.findViewById<View>(R.id.widget_back) == null)
                check(aura.findViewById<View>(R.id.widget_back) == null)
                check(glowTile.findViewById<View>(R.id.widget_back) == null)
                check(glassBar.findViewById<View>(R.id.widget_forward) == null)
                check(cinema.findViewById<View>(R.id.widget_forward).performClick())
            }
            waitFor("forward and chapter change") {
                label(pixel, R.id.widget_chapter) == "Second chapter" &&
                    label(strip, R.id.widget_chapter) == "Ch. 2 · 70% complete" &&
                    label(glassBar, R.id.widget_chapter)?.startsWith("Ch. 2 · 70%") == true &&
                    label(cinema, R.id.widget_percent) == "70%" &&
                    label(aura, R.id.widget_percent) == "70%" &&
                    label(glowTile, R.id.widget_percent) == "70%"
            }
            runner.runOnMainSync { check(glassBar.findViewById<View>(R.id.widget_back).performClick()) }
            waitFor("back and progress") {
                label(tile, R.id.widget_percent) == "55%" &&
                    label(ambient, R.id.widget_percent) == "55%" &&
                    label(cinema, R.id.widget_percent) == "55%" &&
                    label(glowTile, R.id.widget_percent) == "55%" &&
                    pixel.findViewById<ProgressBar>(R.id.widget_progress).progress == 550 &&
                    ambient.findViewById<ProgressBar>(R.id.widget_progress).progress == 550
            }
            runner.runOnMainSync { check(glowTile.findViewById<View>(R.id.widget_play).performClick()) }
            waitFor("playing on all widgets") {
                PlaybackService.playing() && views.all { it.findViewById<View>(R.id.widget_play).contentDescription == "Pause audiobook" }
            }
            runner.runOnMainSync { check(aura.findViewById<View>(R.id.widget_play).performClick()) }
            waitFor("paused on all widgets") {
                !PlaybackService.playing() && views.all { it.findViewById<View>(R.id.widget_play).contentDescription == "Play audiobook" }
            }
        } finally {
            context.stopService(Intent(context, PlaybackService::class.java))
            runner.runOnMainSync { host.stopListening(); host.deleteHost(); activity.finish() }
            Library(context).use { it.remove(id) }
            audio.delete()
            coverFile.delete()
        }
    }

    private fun renderGallery(
        ambient: AppWidgetHostView,
        glassBar: AppWidgetHostView,
        cinema: AppWidgetHostView,
        aura: AppWidgetHostView,
        glowTile: AppWidgetHostView,
    ) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val pad = dp(18)
        val gap = dp(16)
        val wideW = dp(356)
        val barH = dp(74)
        val poster4x2H = dp(152)
        val sqSize = dp(170)
        val tallW = dp(170)
        val tallH = dp(252)

        val totalW = wideW + pad * 2
        val totalH = pad * 2 + barH + gap + poster4x2H + gap + sqSize + gap + tallH

        val bmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint()
        bg.shader = LinearGradient(
            0f, 0f, totalW.toFloat(), totalH.toFloat(),
            if (ReadingColors.dark(context)) Color.rgb(16, 22, 32) else Color.rgb(218, 226, 236),
            if (ReadingColors.dark(context)) Color.rgb(8, 10, 16) else Color.rgb(196, 208, 222),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, totalW.toFloat(), totalH.toFloat(), bg)

        fun drawAt(v: AppWidgetHostView, x: Int, y: Int, w: Int, h: Int) {
            v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, w, h)
            canvas.save()
            canvas.translate(x.toFloat(), y.toFloat())
            val clip = android.graphics.Path().apply {
                addRoundRect(android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat()), dp(28).toFloat(), dp(28).toFloat(), android.graphics.Path.Direction.CW)
            }
            canvas.clipPath(clip)
            v.draw(canvas)
            canvas.restore()
        }

        var y = pad
        drawAt(glassBar, pad, y, wideW, barH)
        y += barH + gap
        drawAt(ambient, pad, y, wideW, poster4x2H)
        y += poster4x2H + gap
        drawAt(aura, pad, y, sqSize, sqSize)
        drawAt(glowTile, pad + wideW - sqSize, y, sqSize, sqSize)
        y += sqSize + gap
        drawAt(cinema, (totalW - tallW) / 2, y, tallW, tallH)

        val mode = if (ReadingColors.dark(context)) "dark" else "light"
        val scale = (context.resources.configuration.fontScale * 10).toInt()
        val outFile = File(context.getExternalFilesDir(null) ?: context.filesDir, "widgets-gallery-$mode-fs$scale.png")
        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
        bmp.recycle()
    }

    private fun writeFixtureCover(file: File) {
        val bmp = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, 320f, 320f, Color.rgb(22, 68, 86), Color.rgb(12, 28, 46), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, 320f, 320f, p)
        p.shader = null
        p.color = Color.rgb(255, 168, 102)
        c.drawCircle(228f, 84f, 44f, p)
        p.color = Color.rgb(112, 214, 200)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 5f
        for (y in 150..290 step 18) c.drawLine(0f, y.toFloat(), 320f, (y - 12).toFloat(), p)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
        bmp.recycle()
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
