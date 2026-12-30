package dev.homescreenreader

import android.content.Intent
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/** This person's reading and listening: totals, streaks, the last two weeks, top books, hours of the day. */
internal fun MainActivity.hoursText(ms: Long): String {
    val h = ms / 3600000.0
    return if (h >= 10) "${Math.round(h)} h" else if (h >= 1) "%.1f h".format(h) else "${ms / 60000} min"
}

/** The year as one picture (1080 x 1350), the same one the web draws: the numbers, the three books with most time, a square per day. */
internal fun MainActivity.yearPoster(r: org.json.JSONObject, covers: List<android.graphics.Bitmap?>): android.graphics.Bitmap {
    val w = 1080; val h = 1350
    val bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888); val c = android.graphics.Canvas(bitmap)
    val serif = ui.text("", 1f, true).typeface; val sans = Typeface.create("sans-serif", Typeface.NORMAL)
    val ink = 0xFF06293D.toInt(); val blue = 0xFF064D73.toInt(); val teal = 0xFF00B7BC.toInt(); val muted = 0xFF5E6B70.toInt()
    val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    fun text(s: String, x: Float, y: Float, size: Float, color: Int, face: Typeface?, spacing: Float = 0f, maxWidth: Float = 0f) {
        p.typeface = face; p.textSize = size; p.color = color; p.letterSpacing = spacing
        var t = s; if (maxWidth > 0) while (t.length > 3 && p.measureText(t) > maxWidth) t = t.dropLast(2).trimEnd() + "…"
        c.drawText(t, x, y, p)
    }
    c.drawColor(0xFFF8F5ED.toInt())
    p.color = blue; c.drawRect(0f, 0f, w.toFloat(), 14f, p)
    text("UNISON  ·  YEAR IN REVIEW", 80f, 110f, 26f, muted, Typeface.create(sans, Typeface.BOLD), .2f)
    val year = r.getInt("year")
    text(year.toString(), 72f, 300f, 190f, ink, serif)
    text("${state.serverUser.ifBlank { "A" }}’s year with books", 80f, 356f, 34f, muted, serif)
    val listen = r.getLong("listenMs"); val read = r.getLong("readMs"); val finished = r.getJSONArray("finished").length(); val active = r.getInt("daysActive"); val streak = r.getInt("longestStreak")
    fun stat(x: Float, value: String, label: String) { text(value, x, 500f, 84f, blue, serif); text(label, x, 544f, 28f, muted, sans) }
    stat(80f, hoursText(listen + read), "with books"); stat(420f, finished.toString(), if (finished == 1) "book finished" else "books finished"); stat(760f, active.toString(), if (active == 1) "day with a book" else "days with books")
    text(listOfNotNull("${hoursText(listen)} listening", "${hoursText(read)} reading", if (streak > 0) "longest streak $streak ${if (streak == 1) "day" else "days"}" else null).joinToString("   ·   "), 80f, 620f, 30f, ink, sans, maxWidth = w - 160f)
    text("MOST TIME WITH", 80f, 706f, 24f, muted, Typeface.create(sans, Typeface.BOLD), .2f)
    val books = r.getJSONArray("books"); val cw = 190f; val ch = 285f; val gap = (w - 160 - 3 * cw) / 2
    for (i in 0 until minOf(3, books.length())) {
        val b = books.getJSONObject(i); val x = 80 + i * (cw + gap); val y = 736f
        p.color = 0xFFE4DFD2.toInt(); c.drawRect(x, y, x + cw, y + ch, p)
        covers.getOrNull(i)?.let { img ->
            val s = maxOf(cw / img.width, ch / img.height); val sw = cw / s; val sh = ch / s
            c.drawBitmap(img, android.graphics.Rect(((img.width - sw) / 2).toInt(), ((img.height - sh) / 2).toInt(), ((img.width + sw) / 2).toInt(), ((img.height + sh) / 2).toInt()), android.graphics.RectF(x, y, x + cw, y + ch), p.apply { color = 0xFF000000.toInt() })
        }
        text(b.getString("title"), x, y + ch + 42, 28f, ink, serif, maxWidth = minOf(cw + gap - 30, w - 60 - x))
        text(hoursText(b.getLong("listenMs") + b.getLong("readMs")), x, y + ch + 76, 24f, muted, sans)
    }
    if (books.length() == 0) text("Nothing listened to or read yet this year.", 80f, 800f, 30f, muted, serif)
    // A square per day, in weeks that start on Monday.
    val days = r.getJSONArray("days"); val first = java.time.LocalDate.of(year, 1, 1); val offset = first.dayOfWeek.value - 1
    for (i in 0 until days.length()) {
        val d = days.getJSONObject(i); val ms = d.getLong("listenMs") + d.getLong("readMs")
        p.color = when { ms <= 0L -> 0x297F7F7F; ms < 15 * 60000L -> 0x4D00B7BC; ms < 45 * 60000L -> 0x8500B7BC.toInt(); ms < 90 * 60000L -> 0xC200B7BC.toInt(); else -> teal }
        val col = (i + offset) / 7; val row = (i + offset) % 7; val x = 80 + col * 17.3f; val y = 1165 + row * 17.3f
        c.drawRoundRect(x, y, x + 15, y + 15, 3f, 3f, p)
    }
    val hour = r.optInt("topHour", -1); val author = r.optString("topAuthor")
    text(listOfNotNull(author.takeIf { it.isNotBlank() }?.let { "Most read author: $it" }, hour.takeIf { it >= 0 }?.let { "Favourite hour: ${(it + 11) % 12 + 1} ${if (it < 12) "am" else "pm"}" }).joinToString("   ·   "), 80f, 1318f, 24f, muted, sans, maxWidth = w - 160f)
    p.color = teal; c.drawRect(0f, h - 8f, w.toFloat(), h.toFloat(), p)
    return bitmap
}

/** The year in review: the picture, a way to share it, the other years, and what was finished. */
internal fun MainActivity.yearScreen(year: Int?) {
    arrive("year:${year ?: ""}")
    current = null
    val body = screen("")
    pageHeader(body, "READING & LISTENING") { statsScreen() }
    val title = ui.text(year?.let { "Your $it" } ?: "Your year in review", 28f, true); body.addView(title)
    val box = ui.column(); body.addView(box)
    ui.space(box, 16); box.addView(ui.text("Adding it up…", 13f).apply { setTextColor(ui.muted) })
    kotlin.concurrent.thread {
        Server.flushSessions(this)
        val result = runCatching {
            val client = Server.client(state)!!; val r = client.year(year); val books = r.getJSONArray("books")
            // Covers of the three books with most time: the copy on this device, else the server's.
            val covers = (0 until minOf(3, books.length())).map { i ->
                val work = books.getJSONObject(i).getString("work")
                // A comic series is not a work: it has no cover to ask the server for here.
                if (work.startsWith("comic:")) return@map null
                runCatching {
                    val local = db.load(Server.bookId(work))?.cover?.takeIf { it.isNotBlank() && java.io.File(it).exists() }
                    val file = local?.let { java.io.File(it) } ?: java.io.File(cacheDir, "year-cover-$work").also { if (!it.exists() || it.length() == 0L) client.download("/api/works/$work/cover", it) }
                    android.graphics.BitmapFactory.decodeFile(file.path)
                }.getOrNull()
            }
            r to covers
        }
        runOnUiThread {
            try {
            if (box.parent == null || !box.isAttachedToWindow) return@runOnUiThread
            box.removeAllViews()
            val (r, covers) = result.getOrElse { box.addView(ui.text("Could not load: ${it.message}", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
            val y = r.getInt("year"); title.text = "Your $y"
            val years = r.getJSONArray("years")
            if (years.length() > 1) {
                ui.space(box, 10); val chips = ui.row()
                for (i in 0 until years.length()) { val other = years.getInt(i); chips.addView(ui.button(other.toString(), other == y) { if (other != y) yearScreen(other) }.apply { textSize = 13f; minHeight = dp(38) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) }) }
                box.addView(chips)
            }
            ui.space(box, 16)
            val poster = yearPoster(r, covers)
            // The width of the column (the page keeps it to 560 dp), at the start edge like the heading and the button.
            box.addView(android.widget.ImageView(this).apply { setImageBitmap(poster); adjustViewBounds = true; contentDescription = "Your $y in review, as a picture"; elevation = dp(2).toFloat() }, LinearLayout.LayoutParams(-1, -2))
            ui.space(box, 14)
            box.addView(ui.button("Share picture", true) {
                runCatching {
                    val values = android.content.ContentValues().apply { put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, "Unison $y.png"); put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png"); put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Unison") }
                    // One picture per year: the copy from an earlier share is replaced, not multiplied.
                    runCatching { contentResolver.delete(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "${android.provider.MediaStore.Images.Media.DISPLAY_NAME} = ? AND ${android.provider.MediaStore.Images.Media.RELATIVE_PATH} LIKE ?", arrayOf("Unison $y.png", "Pictures/Unison%")) }
                    val uri = contentResolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                    contentResolver.openOutputStream(uri)!!.use { poster.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share your $y"))
                }.onFailure { note("Could not save the picture: ${it.message}") }
            }.apply { contentDescription = "Share picture" }, LinearLayout.LayoutParams(-2, -2))
            ui.space(box, 4)
            box.addView(ui.text("Sharing keeps a copy in Pictures/Unison.", 12f).apply { setTextColor(ui.muted) })
            val finished = r.getJSONArray("finished")
            if (finished.length() > 0) {
                sectionHead(box, "FINISHED IN $y", finished.length())
                for (i in 0 until finished.length()) {
                    val f = finished.getJSONObject(i); val row = ui.row().apply { setPadding(0, dp(6), 0, dp(6)) }
                    val info = ui.column()
                    info.addView(ui.text(f.getString("title"), 15f, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    info.addView(ui.text(f.getString("author"), 12f).apply { setTextColor(ui.muted) })
                    row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(ui.text(java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(f.getLong("finishedAt"))), 12f).apply { setTextColor(ui.muted) })
                    box.addView(row)
                }
            }
            } catch (e: Exception) {
                // An older server, or an answer cut short: say so rather than close the app.
                box.removeAllViews(); box.addView(ui.text("Could not show this: the server's answer was not what this version of the app expects.", 13f).apply { setTextColor(ui.muted) })
            }
        }
    }
}

internal fun MainActivity.statsScreen() {
    arrive("stats")
    current = null
    val body = screen("")
    pageHeader(body, "READING & LISTENING") { journalScreen() }
    body.addView(ui.text("Your year in books", 28f, true))
    ui.space(body, 6)
    body.addView(ui.text(if (state.serverUser.isNotBlank()) "For ${state.serverUser}, from every device you sign in on." else "From every device connected with this server.", 13f).apply { setTextColor(ui.muted) })
    ui.space(body, 12)
    body.addView(ui.button("Your ${java.time.LocalDate.now().year} in review", false) { yearScreen(null) }.apply { contentDescription = "Year in review" }, LinearLayout.LayoutParams(-2, -2))
    val box = ui.column(); body.addView(box)
    ui.space(box, 16); box.addView(ui.text("Adding it up…", 13f).apply { setTextColor(ui.muted) })
    kotlin.concurrent.thread {
        Server.flushSessions(this)
        val result = runCatching { Server.client(state)!!.stats() }
        runOnUiThread {
            try {
            if (box.parent == null) return@runOnUiThread
            box.removeAllViews()
            val r = result.getOrElse { box.addView(ui.text("Could not load: ${it.message}", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
            val periods = FigureGroup()   // the rows decide together where their figures go
            fun period(label: String, key: String) {
                val t = r.getJSONObject(key)
                val row = ui.labelFigures(group = periods).apply { setPadding(0, dp(8), 0, dp(8)) }
                row.addView(ui.text(label, 15f).apply { maxLines = 1 })
                row.addView(ui.dotted("${clockish(t.getLong("listenMs"))} listening   ·   ${clockish(t.getLong("readMs"))} reading", 13f).apply { setTextColor(ui.muted) })
                box.addView(row)
            }
            sectionHead(box, "TIME WITH BOOKS")
            period("Today", "today"); period("This week", "week"); period("This month", "month"); period("This year", "year"); period("All time", "all")
            sectionHead(box, "HABIT")
            val facts = CounterGrid(this, dp(8))   // the figures on one line, the captions under them; two to a row when a caption would wrap
            for ((n, label) in listOf(r.getInt("streak") to "day streak", r.getInt("longestStreak") to "longest streak", r.getInt("daysActive") to "days with books", r.getInt("finished") to "finished")) {
                val cell = ui.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
                cell.addView(ui.text(n.toString(), 26f, true).apply { gravity = Gravity.CENTER })
                cell.addView(ui.text(label, 11f).apply { gravity = Gravity.CENTER; setTextColor(ui.muted) })
                facts.addView(cell)
            }
            box.addView(facts, LinearLayout.LayoutParams(-1, -2))
            sectionHead(box, "LAST TWO WEEKS", note = "Each bar is a day: reading on top in grey, listening beneath it in teal.")
            val days = r.getJSONArray("days")
            val recent = (maxOf(0, days.length() - 14) until days.length()).map { days.getJSONObject(it) }
            val peak = recent.maxOfOrNull { it.getLong("listenMs") + it.getLong("readMs") }?.coerceAtLeast(1) ?: 1
            val bars = ui.row().apply { gravity = Gravity.BOTTOM }
            for (d in recent) {
                val col = ui.column().apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL }
                val listen = (d.getLong("listenMs") * 110 / peak).toInt(); val read = (d.getLong("readMs") * 110 / peak).toInt()
                col.contentDescription = "${d.getString("date")}: ${clockish(d.getLong("listenMs"))} listening, ${clockish(d.getLong("readMs"))} reading"; col.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                col.addView(View(this).apply { setBackgroundColor(ui.muted) }, LinearLayout.LayoutParams(dp(12), dp(read.coerceAtLeast(if (d.getLong("readMs") > 0) 2 else 0))))
                col.addView(View(this).apply { setBackgroundColor(ui.live) }, LinearLayout.LayoutParams(dp(12), dp(listen.coerceAtLeast(if (d.getLong("listenMs") > 0) 2 else 0))))
                ui.space(col, 4)
                col.addView(ui.text(d.getString("date").takeLast(2), 10f).apply { setTextColor(ui.muted) })
                bars.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            }
            box.addView(bars, LinearLayout.LayoutParams(-1, dp(140)))
            val books = r.getJSONArray("books")
            if (books.length() > 0) {
                sectionHead(box, "MOST TIME WITH")
                for (i in 0 until minOf(8, books.length())) {
                    val b = books.getJSONObject(i)
                    val row = ui.row().apply { setPadding(0, dp(6), 0, dp(6)) }
                    val info = ui.column()
                    info.addView(ui.text(b.getString("title"), 15f, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    if (b.optString("author").isNotBlank()) info.addView(ui.text(b.getString("author"), 12f).apply { setTextColor(ui.muted) })
                    row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(ui.text(clockish(b.getLong("listenMs") + b.getLong("readMs")), 13f).apply { setTextColor(ui.muted) })
                    // Comic and podcast rows open their series/show directly.
                    b.optString("work").takeIf { it.startsWith("comic:") }?.let { key ->
                        // A comic series has no author line, so its row alone would be under the 48 dp a row that can be tapped needs.
                        row.minimumHeight = dp(48)
                        row.isClickable = true; row.contentDescription = "Open ${b.getString("title")}, a comic series"; row.foreground = selectable()
                        row.setOnClickListener { open("comicSeries:" + key.removePrefix("comic:")) }
                    }
                    b.optString("work").takeIf { it.startsWith("podcast:") }?.let { key ->
                        row.minimumHeight = dp(48)
                        row.isClickable = true; row.contentDescription = "Open ${b.getString("title")}, a podcast"; row.foreground = selectable()
                        row.setOnClickListener { open("podcastShow:" + key.removePrefix("podcast:")) }
                    }
                    box.addView(row)
                }
            }
            sectionHead(box, "TIME OF DAY", note = "When you read and listen, midnight to midnight.")
            val hours = r.getJSONArray("hours")
            val hpeak = (0 until 24).maxOf { hours.getLong(it) }.coerceAtLeast(1)
            val hbars = ui.row().apply { gravity = Gravity.BOTTOM }
            for (h in 0 until 24) hbars.addView(View(this).apply { setBackgroundColor(if (hours.getLong(h) > 0) ui.live else ui.line) }, LinearLayout.LayoutParams(0, dp((hours.getLong(h) * 60 / hpeak).toInt().coerceAtLeast(2)), 1f).apply { marginEnd = dp(2) })
            box.addView(hbars, LinearLayout.LayoutParams(-1, dp(64)))
            val labels = ui.row()
            for (t in listOf("12am", "6am", "noon", "6pm", "")) labels.addView(ui.text(t, 10f).apply { setTextColor(ui.muted) }, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(labels)
            ui.space(box, 30)
            } catch (e: Exception) {
                // An older server, or an answer cut short: say so rather than close the app.
                box.removeAllViews(); box.addView(ui.text("Could not show this: the server's answer was not what this version of the app expects.", 13f).apply { setTextColor(ui.muted) })
            }
        }
    }
}
