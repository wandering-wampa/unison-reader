package dev.homescreenreader

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.Executors

/**
 * Theater screens on Android phone and tablet: Continue Watching, recent and pinned titles, movies, TV shows, collections
 * and Title Detail (with full-bleed backdrop dissolve, version picker and spoiler-safe episode blur).
 *
 * Strictly separated from Library mode: nothing Watch-related renders on Library Home and nothing
 * Library-related renders on Watch screens.
 */
class VideoScreens(private val a: MainActivity) {
    val store: VideoStore = VideoStore.of(a)
    val enabled: Boolean get() = store.enabled

    private val ui get() = a.ui
    private fun dp(n: Int) = a.dp(n)
    @Volatile private var generation = 0
    private var movieFilter = "all" // "all" | "unwatched" | "recent"
    private var showFilter = "all" // "all" | "unwatched" | "recent"
    private var movieQuery = ""
    private var showQuery = ""
    private val handler = Handler(Looper.getMainLooper())
    private val revealedEpisodes = HashSet<String>()

    private companion object {
        val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "video-catalog").apply { isDaemon = true } }
        val artPool = Executors.newFixedThreadPool(3) { r -> Thread(r, "video-art").apply { isDaemon = true } }
    }

    fun isWatchRoute(route: String): Boolean {
        val head = route.substringBefore(':')
        return head in setOf("watchHome", "watchRecent", "watchMovies", "watchTv", "watchCollections", "watchCollection", "watchDetail", "watchStats")
    }

    // Navigation rebuilds the masthead synchronously. Carry the visible thumb position
    // into that one replacement, including when a second tap reverses an unfinished slide.
    private var switchFrom: Float? = null

    fun modeSwitch(inWatch: Boolean): View = LibraryModeSwitch(ui, inWatch, switchFrom) { position ->
        switchFrom = position
        try {
            if (inWatch) a.goHome() else watchHomeScreen()
        } finally {
            switchFrom = null
        }
    }

    private fun contentDp(): Float {
        val m = a.resources.displayMetrics
        val side = ViewCompat.getRootWindowInsets(a.window.decorView)
            ?.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            ?.let { it.left + it.right } ?: 0
        return (m.widthPixels - side) / m.density - 48
    }

    private fun columns(): Int = maxOf(3, ((contentDp() + 12) / (125 + 12)).toInt())

    private fun cardShape(radiusDp: Int = ui.cardRadiusDp): GradientDrawable {
        val r = if (ui.style == "default") radiusDp else ui.cardRadiusDp
        return ui.cardBg(ui.surface, r, if (ui.style == "default") 1 else ui.cardStrokeDp)
    }

    private fun artView(artPath: String?, wDp: Int, hDp: Int, radiusDp: Int, placeholderTitle: String, blur: Boolean = false, borderless: Boolean = false): FrameLayout {
        val g = generation
        val effRadius = if (ui.style == "default") radiusDp else if (radiusDp == 0) 0 else minOf(radiusDp, ui.posterRadiusDp)
        val drawBorder = !borderless && ui.style !in setOf("stage", "deck", "lounge")
        val box = FrameLayout(a).apply {
            background = GradientDrawable().apply {
                setColor(ui.surfaceHigh)
                cornerRadius = dp(effRadius).toFloat()
                if (drawBorder) setStroke(dp(if (ui.style == "kinetic") 2 else 1), ui.line)
            }
            clipToOutline = true
        }
        val ph = ui.coverTitle(placeholderTitle, if (wDp >= 90) 13f else 11f, 8, 8, 3)
        box.addView(ph, FrameLayout.LayoutParams(-1, -1))
        if (!artPath.isNullOrBlank()) {
            val img = ImageView(a).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                if (blur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setRenderEffect(RenderEffect.createBlurEffect(18f, 18f, Shader.TileMode.CLAMP))
                }
            }
            val px = dp(wDp).coerceAtLeast(160)
            artPool.execute {
                if (g != generation) return@execute
                val bmp: Bitmap = store.loadArtBitmap(a.state, artPath, px) ?: return@execute
                a.runOnUiThread {
                    if (g != generation || a.gone()) return@runOnUiThread
                    img.setImageBitmap(bmp)
                    box.removeView(ph)
                    box.addView(img, 0, FrameLayout.LayoutParams(-1, -1))
                }
            }
        }
        return box
    }

    private fun progressStrip(percent: Int): ProgressBar =
        ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = percent.coerceIn(0, 100)
            progressTintList = ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = ColorStateList.valueOf(ui.line)
        }

    // ---- Theater Home

    fun watchHomeScreen() {
        val g = ++generation
        a.arrive("watchHome")
        val body = a.screen("", scroll = true, bars = true)
        body.addView(a.masthead())
        ui.space(body, 6)
        val slot = ui.column()
        slot.addView(ui.text("Loading your library…", 13f).apply { setTextColor(ui.muted) })
        body.addView(slot)

        val client = store.client(a.state) ?: run {
            slot.removeAllViews()
            slot.addView(ui.text("Sign in to UnisonServer to watch your library.", 14f).apply { setTextColor(ui.muted) })
            return
        }
        pool.execute {
            val home = runCatching { client.home() }.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                slot.removeAllViews()
                if (home == null) {
                    slot.addView(ui.text("Could not reach your server.", 14f).apply { setTextColor(ui.muted) })
                    return@runOnUiThread
                }
                renderWatchHome(slot, home)
            }
        }
    }

    private val VideoClient.Summary.displayTitle: String
        get() = if (kind == "episode") showTitle ?: title else title

    private val VideoClient.Summary.caption: String
        get() = when {
            kind == "episode" -> subtitle.ifBlank { title }
            year > 0 -> year.toString()
            else -> subtitle
        }

    private fun homeHeading(parent: LinearLayout, title: String, link: String? = null, open: () -> Unit = {}) {
        val row = ui.row()
        row.addView(ui.text(title, 21f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
        if (link != null) row.addView(ui.button(link, false, open))
        parent.addView(row)
        ui.space(parent, 6)
    }

    private fun renderWatchHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie).sortedByDescending { it.updated }
        if (cards.isNotEmpty()) {
            homeHeading(parent, "Continue watching")
            when (ui.style) {
                "index" -> indexContinue(parent, cards)
                "kinetic" -> kineticContinue(parent, cards)
                "atmos" -> atmosContinue(parent, cards)
                "lounge" -> loungeContinue(parent, cards)
                "stage", "deck" -> {
                    val c = cards.first()
                    feature(parent, c.artwork, c.title, if (c.kind == "tv") "TV series" else "Movie",
                        listOf(c.subtitle, "${Figures.duration(c.remainingMs / 60_000.0)} left").filter { it.isNotBlank() }.joinToString(" · "),
                        "Resume", c.percent, { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) },
                        if (c.kind == "tv") "Episodes" else "Details", { detailScreen(c.showId ?: c.id) })
                    cards.drop(1).forEach { parent.addView(continueCardView(it)) }
                }
                else -> cards.forEach { parent.addView(continueCardView(it)); ui.space(parent, 8) }
            }
            ui.space(parent, 8)
        }
        val recent = home.recentlyAdded
        if (recent.isNotEmpty()) {
            homeHeading(parent, "Recently added", "See all") { recentScreen() }
            val items = if (cards.isEmpty()) {
                val item = recent.first()
                val kind = when (item.kind) { "episode", "show" -> "TV series"; else -> "Movie" }
                feature(parent, item.still ?: item.backdrop ?: item.poster, item.displayTitle, kind,
                    item.caption, "Details", onPrimary = { detailScreen(item.id) })
                recent.drop(1)
            } else recent
            renderHomeShelf(parent, items)
        } else if (cards.isEmpty()) {
            emptyTheaterCard(parent)
        }
        home.rails.filter { it.items.isNotEmpty() }.forEach { rail ->
            ui.space(parent, 14)
            homeHeading(parent, rail.title, "Open") { collectionDetailScreen(rail.id) }
            renderHomeShelf(parent, rail.items)
        }
        ui.space(parent, 14)
        ui.rule(parent)
        fun footer(label: String, value: String, open: () -> Unit) {
            val row = ui.row().apply { minimumHeight = dp(48); setOnClickListener { open() } }
            row.addView(ui.text(label, 14f), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.text("$value  ›", 13f).apply { setTextColor(ui.liveText) })
            parent.addView(row)
        }
        footer("Collections", "${home.collectionCount} collections") { collectionsScreen() }
        footer("This week", "${Figures.duration(home.weekly.watchMs / 60_000.0)} watched") { statsScreen() }
    }

    private fun feature(parent: LinearLayout, art: String?, title: String, kind: String, subtitle: String,
                        action: String, percent: Int? = null, onPrimary: () -> Unit,
                        secondary: String? = null, onSecondary: () -> Unit = {}) {
        val height = if (ui.style == "stage") 216 else 178
        val frame = FrameLayout(a).apply {
            background = cardShape()
            clipToOutline = true
            minimumHeight = dp(height)
        }
        val split = ui.style in setOf("default", "index", "kinetic", "lounge")
        val artWidth = if (split) (contentDp() * .37f).toInt() else contentDp().toInt()
        val imageParams = FrameLayout.LayoutParams(if (split) dp(artWidth) else -1, -1, Gravity.START)
        frame.addView(artView(art, artWidth, height, 0, "", borderless = true), imageParams)
        if (!split) frame.addView(View(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xEC0A1014.toInt(), 0xC60A1014.toInt(), 0x780A1014))
        }, FrameLayout.LayoutParams(-1, -1))
        val info = ui.column().apply { setPadding(dp(16), dp(16), dp(16), dp(12)) }
        val foreground = if (split) ui.heading else android.graphics.Color.WHITE
        if (ui.style == "atmos") info.background = ui.shape(0xCF101927.toInt(), ui.cardRadiusDp)
        info.addView(ui.caption(kind.uppercase()).apply { setTextColor(foreground) })
        ui.space(info, 3)
        info.addView(ui.text(title, 24f, literary = true).apply { setTextColor(foreground) })
        if (subtitle.isNotBlank()) info.addView(ui.text(subtitle, 13f).apply { setTextColor(foreground) })
        if (percent != null) {
            ui.space(info, 6)
            info.addView(progressStrip(percent), LinearLayout.LayoutParams(dp(110), dp(4)))
        }
        ui.space(info, 6)
        val buttons = ui.buttonRow(equal = false)
        buttons.addView(ui.button(action, true, onPrimary))
        if (secondary != null) buttons.addView(ui.button(secondary, false, onSecondary))
        info.addView(buttons)
        frame.addView(info, FrameLayout.LayoutParams(-1, -2, if (split) Gravity.CENTER_VERTICAL else Gravity.BOTTOM).apply {
            if (split) marginStart = dp(artWidth)
            if (ui.style == "atmos") setMargins(dp(8), dp(8), dp(8), dp(8))
        })
        parent.addView(frame)
        ui.space(parent, 10)
    }

    private fun renderHomeShelf(parent: LinearLayout, items: List<VideoClient.Summary>) {
        if (items.isEmpty()) return
        if (ui.style == "index") {
            val grid = ui.column()
            parent.addView(grid)
            renderPosterGrid(grid, items)
            return
        }
        val wide = ui.style == "kinetic"
        val width = when (ui.style) {
            "kinetic" -> 164
            "lounge" -> 138
            "stage", "atmos" -> 112
            else -> 100
        }
        val height = if (wide) width * 9 / 16 else width * 3 / 2
        val rail = ui.row().apply { gravity = Gravity.TOP }
        items.forEachIndexed { i, item ->
            val cell = ui.column().apply { setOnClickListener { detailScreen(item.id) } }
            val path = if (wide) item.still ?: item.backdrop ?: item.poster else item.poster ?: item.still ?: item.backdrop
            cell.addView(artView(path, width, height, ui.posterRadiusDp, item.displayTitle), LinearLayout.LayoutParams(-1, dp(height)))
            posterCaption(cell, item)
            rail.addView(cell, LinearLayout.LayoutParams(dp(width), -2).apply { if (i > 0) marginStart = dp(8) })
        }
        parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(rail) })
    }

    private fun posterCaption(cell: LinearLayout, item: VideoClient.Summary) {
        ui.space(cell, 5)
        cell.addView(ui.text(item.displayTitle, 13f, literary = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        if (item.caption.isNotBlank()) cell.addView(ui.text(item.caption, 12f).apply {
            setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        })
    }

    fun recentScreen() {
        val g = ++generation
        a.arrive("watchRecent")
        val body = a.screen("", scroll = true, bars = true)
        val header = ui.row()
        header.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        header.addView(ui.text("Recently added", 24f, literary = true))
        body.addView(header)
        val grid = ui.column()
        body.addView(grid)
        grid.addView(ui.text("Loading…", 13f))
        pool.execute {
            val items = runCatching { store.client(a.state)?.home()?.recentlyAdded }.getOrNull()
            a.runOnUiThread {
                if (g != generation || !grid.isAttachedToWindow) return@runOnUiThread
                if (items != null) renderPosterGrid(grid, items) else {
                    grid.removeAllViews()
                    grid.addView(ui.text("Could not load recently added titles.", 14f))
                }
            }
        }
    }

    /** Matched Continue card used for both TV and Movie on Watch Home. */
    private fun continueCardView(c: VideoClient.ContinueCard): LinearLayout {
        val card = ui.column().apply {
            background = cardShape(16)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        val top = ui.row()
        val thumb = artView(c.artwork, 108, 64, 10, c.title)
        top.addView(thumb, LinearLayout.LayoutParams(dp(108), dp(64)).apply { marginEnd = dp(12) })

        val info = ui.column()
        info.addView(ui.caption(if (c.kind == "tv") "CONTINUE · TV" else "CONTINUE · MOVIE"))
        info.addView(ui.text(c.title, 16f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (c.subtitle.isNotBlank()) {
            info.addView(ui.text(c.subtitle, 12f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        }
        ui.space(info, 5)
        info.addView(progressStrip(c.percent), LinearLayout.LayoutParams(-1, dp(4)))
        val meta = ui.row().apply { setPadding(0, dp(3), 0, 0) }
        meta.addView(ui.text("${Figures.duration(c.remainingMs / 60_000.0)} left", 11f).apply { setTextColor(ui.muted) }, LinearLayout.LayoutParams(0, -2, 1f))
        meta.addView(ui.text("${c.percent}%", 11f).apply { setTextColor(ui.muted) })
        info.addView(meta)
        top.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(top)

        ui.space(card, 10)
        val btns = ui.row()
        btns.addView(
            ui.button("Resume", primary = true) { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) },
        )
        val secondaryLabel = if (c.kind == "tv") "Episodes" else "Details"
        val secondaryTarget = if (c.kind == "tv" && !c.showId.isNullOrBlank()) c.showId else c.id
        btns.addView(
            ui.button(secondaryLabel, primary = false) { detailScreen(secondaryTarget) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        card.addView(btns)
        return card
    }

    private fun emptyTheaterCard(parent: LinearLayout) {
        val empty = ui.column().apply { background = cardShape(); setPadding(dp(16), dp(14), dp(16), dp(14)) }
        empty.addView(ui.caption("THEATER"))
        ui.space(empty, 4)
        empty.addView(ui.text("Nothing in progress yet.", 16f, literary = true))
        ui.space(empty, 10)
        val actions = ui.row()
        actions.addView(ui.button("Browse Movies", primary = true) { moviesScreen() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        actions.addView(ui.button("TV Shows", primary = false) { tvScreen() }, LinearLayout.LayoutParams(0, -2, 1f))
        empty.addView(actions)
        parent.addView(empty)
    }

    private fun indexContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        val first = cards[0]
        val hdr = ui.row()
        hdr.addView(ui.monoText("01 / CONTINUE ${if (first.kind == "tv") "TV" else "MOVIE"}", 10f, ui.accent), LinearLayout.LayoutParams(0, -2, 1f))
        hdr.addView(ui.monoText("${first.percent}% · ${Figures.duration(first.remainingMs / 60_000.0)} LEFT", 10f, ui.muted))
        parent.addView(hdr)
        ui.space(parent, 6)
        val still = artView(first.artwork, 340, 176, 2, first.title).apply {
            isClickable = true; setOnClickListener { launchPlayer(first.id, first.title, first.subtitle, first.positionMs, null) }
        }
        parent.addView(still, LinearLayout.LayoutParams(-1, dp(176)))
        ui.space(parent, 8)
        parent.addView(ui.text(if (first.subtitle.isNotBlank()) "${first.title} — ${first.subtitle}" else first.title, 21f, literary = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        ui.space(parent, 8)
        parent.addView(progressStrip(first.percent), LinearLayout.LayoutParams(-1, dp(2)))
        ui.space(parent, 8)
        val ledger = ui.row()
        val secTarget = if (first.kind == "tv" && !first.showId.isNullOrBlank()) first.showId else first.id
        ledger.addView(ui.button("Resume", primary = true) { launchPlayer(first.id, first.title, first.subtitle, first.positionMs, null) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        ledger.addView(ui.button(if (first.kind == "tv") "Episodes" else "Details", primary = false) { detailScreen(secTarget) }, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(ledger)
        ui.space(parent, 12); ui.rule(parent)

        if (cards.size > 1) {
            val second = cards[1]
            val row = ui.row().apply {
                setPadding(0, dp(10), 0, dp(10)); minimumHeight = dp(56); isClickable = true
                setOnClickListener { launchPlayer(second.id, second.title, second.subtitle, second.positionMs, null) }
            }
            row.addView(ui.monoText("02", 11f, ui.muted), LinearLayout.LayoutParams(dp(26), -2))
            row.addView(artView(second.artwork, 68, 42, 2, second.title), LinearLayout.LayoutParams(dp(68), dp(42)).apply { marginEnd = dp(10) })
            val mid = ui.column()
            mid.addView(ui.text(second.title, 15f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            mid.addView(ui.monoText("${second.percent}% · ${Figures.duration(second.remainingMs / 60_000.0)} left", 10f, ui.muted))
            row.addView(mid, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(ui.monoText("PLAY ›", 11f, ui.accent))
            parent.addView(row); ui.rule(parent)
        }
    }

    private fun kineticContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        cards.forEachIndexed { idx, c ->
            val deck = ui.row().apply {
                background = cardShape(5); clipToOutline = true; gravity = Gravity.CENTER_VERTICAL
                isClickable = true; setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            deck.addView(View(a).apply { setBackgroundColor(if (idx == 0) ui.accent else ui.muted) }, LinearLayout.LayoutParams(dp(5), dp(82)))
            deck.addView(artView(c.artwork, 96, 82, 0, c.title, borderless = true), LinearLayout.LayoutParams(dp(96), dp(82)))
            val mid = ui.column().apply { setPadding(dp(10), dp(8), dp(8), dp(8)) }
            mid.addView(ui.monoText("CH.0${idx + 1} · ${if (c.kind == "tv") "TV" else "MOVIE"} · ${c.percent}%", 9.5f, if (idx == 0) ui.accent else ui.muted))
            mid.addView(ui.text(c.title.uppercase(), 14f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            mid.addView(ui.monoText("${Figures.duration(c.remainingMs / 60_000.0)} LEFT", 9.5f, ui.muted))
            ui.space(mid, 5)
            val blocks = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            val filled = (c.percent + 5) / 10
            for (b in 0 until 10) {
                blocks.addView(View(a).apply { setBackgroundColor(if (b < filled) ui.accent else ui.surfaceHigh) }, LinearLayout.LayoutParams(0, dp(5), 1f).apply { if (b > 0) marginStart = dp(2) })
            }
            mid.addView(blocks)
            deck.addView(mid, LinearLayout.LayoutParams(0, -2, 1f))
            val playBox = FrameLayout(a).apply {
                setBackgroundColor(if (idx == 0) ui.accent else ui.surfaceHigh)
                isClickable = true; contentDescription = "Resume ${c.title}"
                setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            playBox.addView(ImageView(a).apply { setImageDrawable(BookishIcon("play", if (idx == 0) ui.onAccent else ui.heading)) }, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
            deck.addView(playBox, LinearLayout.LayoutParams(dp(48), dp(82)))
            parent.addView(deck, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun atmosContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        val carousel = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        cards.forEachIndexed { idx, c ->
            val cardW = if (cards.size == 1) contentDp().toInt().coerceAtLeast(260) else 256
            val tile = FrameLayout(a).apply {
                background = cardShape(24); clipToOutline = true; isClickable = true
                setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            tile.addView(artView(c.artwork, cardW, 268, 0, c.title, borderless = true), FrameLayout.LayoutParams(-1, dp(268)))
            val hud = ui.column().apply {
                background = GradientDrawable().apply { setColor(0xC20C1428.toInt()); cornerRadius = dp(18).toFloat(); setStroke(dp(1), 0x33FFFFFF) }
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            hud.addView(ui.monoText(if (c.kind == "tv") "TV · ${c.percent}%" else "MOVIE · ${c.percent}%", 9.5f, ui.live))
            hud.addView(ui.text(c.title, 16f, literary = true).apply { setTextColor(0xFFFFFFFF.toInt()); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            hud.addView(ui.text("${Figures.duration(c.remainingMs / 60_000.0)} left", 11f).apply { setTextColor(0xCCFFFFFF.toInt()) })
            ui.space(hud, 6)
            hud.addView(progressStrip(c.percent), LinearLayout.LayoutParams(-1, dp(3)))
            tile.addView(hud, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(10), 0, dp(10), dp(10)) })
            carousel.addView(tile, LinearLayout.LayoutParams(dp(cardW), dp(268)).apply { if (idx > 0) marginStart = dp(12) })
        }
        parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(carousel) })
        ui.space(parent, 14)
    }

    private fun loungeContinue(parent: LinearLayout, cards: List<VideoClient.ContinueCard>) {
        val pair = ui.row().apply { gravity = Gravity.TOP }
        cards.forEachIndexed { idx, c ->
            val tile = ui.column().apply {
                background = cardShape(14); clipToOutline = true; isClickable = true
                setOnClickListener { launchPlayer(c.id, c.title, c.subtitle, c.positionMs, null) }
            }
            val artBox = FrameLayout(a)
            artBox.addView(artView(c.artwork, 168, 102, 0, c.title, borderless = true), FrameLayout.LayoutParams(-1, dp(102)))
            val orb = FrameLayout(a).apply { background = ui.shape(if (idx == 0) ui.accent else ui.surfaceHigh, 16) }
            orb.addView(ImageView(a).apply { setImageDrawable(BookishIcon("play", if (idx == 0) ui.onAccent else ui.heading)) }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
            artBox.addView(orb, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
            tile.addView(artBox, LinearLayout.LayoutParams(-1, dp(102)))
            tile.addView(progressStrip(c.percent), LinearLayout.LayoutParams(-1, dp(3)))
            val bd = ui.column().apply { setPadding(dp(10), dp(8), dp(10), dp(10)) }
            bd.addView(ui.monoText("${Figures.duration(c.remainingMs / 60_000.0)} left", 9.5f, ui.gold))
            bd.addView(ui.text(c.title, 15f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            tile.addView(bd)
            pair.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply { if (idx > 0) marginStart = dp(10) })
        }
        parent.addView(pair)
        ui.space(parent, 14)
    }

    // ---- Movies & TV Shows grids

    fun moviesScreen() = catalogScreen(kind = "movie", route = "watchMovies", heading = "Movies")
    fun tvScreen() = catalogScreen(kind = "show", route = "watchTv", heading = "TV Shows")

    private fun catalogScreen(kind: String, route: String, heading: String) {
        val g = ++generation
        a.arrive(route)
        val body = a.screen("", scroll = true, bars = true)
        body.addView(a.masthead())
        ui.space(body, 6)
        val headingRow = ui.row()
        headingRow.addView(ui.text(heading, 28f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
        val countLine = ui.text("Loading…", 13f).apply { setTextColor(ui.muted) }
        headingRow.addView(countLine)
        body.addView(headingRow)
        ui.space(body, 8)

        val currentFilter = if (kind == "movie") movieFilter else showFilter
        val currentQuery = if (kind == "movie") movieQuery else showQuery
        val gridHost = ui.column()
        val client = store.client(a.state)

        var pendingSearch: Runnable? = null
        val more = ui.column()
        var request = 0
        fun fetchList(q: String, offset: Int = 0) {
            if (g != generation) return
            val c = client ?: return
            val ticket = ++request
            more.removeAllViews()
            pool.execute {
                val sort = if (currentFilter == "recent") "added" else "title"
                val unwatched = currentFilter == "unwatched"
                val page = runCatching {
                    if (kind == "movie") c.movies(query = q, sort = sort, unwatched = unwatched, offset = offset, limit = 120)
                    else c.shows(query = q, sort = sort, unwatched = unwatched, offset = offset, limit = 120)
                }.getOrNull()
                a.runOnUiThread {
                    if (g != generation || request != ticket || !gridHost.isAttachedToWindow) return@runOnUiThread
                    if (page == null) {
                        countLine.text = "Could not load $heading."
                        more.addView(ui.button("Retry", false) { fetchList(q, offset) })
                        return@runOnUiThread
                    }
                    countLine.text = "${page.total} ${if (kind == "movie") "movies" else "shows"}"
                    if (offset == 0) gridHost.removeAllViews()
                    val next = page.offset + page.limit
                    if (page.items.isNotEmpty() || (next >= page.total && gridHost.childCount == 0)) {
                        val batch = ui.column()
                        gridHost.addView(batch)
                        renderPosterGrid(batch, page.items)
                    }
                    if (next < page.total) more.addView(ui.button("Show more", false) { fetchList(q, next) })
                }
            }
        }

        // Clean search input (250 ms debounce, matching Library search)
        val searchBox = EditText(a).apply {
            hint = "Search ${heading.lowercase()}…"
            setText(currentQuery)
            setTextColor(ui.ink)
            setHintTextColor(ui.muted)
            textSize = 14f
            isSingleLine = true
            minHeight = dp(48)
            background = cardShape(24)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString().orEmpty().trim()
                    if (kind == "movie") movieQuery = q else showQuery = q
                    request++
                    more.removeAllViews()
                    pendingSearch?.let { handler.removeCallbacks(it) }
                    val task = Runnable { fetchList(q) }
                    pendingSearch = task
                    handler.postDelayed(task, if (q.isEmpty()) 0L else 250L)
                }
            })
        }
        val tools = ui.row()
        tools.addView(searchBox, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        val keys = listOf("all", "unwatched", "recent")
        val labels = arrayOf("All", "Unwatched", "Recent")
        val selected = keys.indexOf(currentFilter).coerceAtLeast(0)
        tools.addView(ui.button(if (selected == 0) "Filters" else labels[selected], false) {
            UnisonDialogBuilder(a).setTitle("Filters").setSingleChoiceItems(labels, selected) { dialog, index ->
                dialog.dismiss()
                if (kind == "movie") movieFilter = keys[index] else showFilter = keys[index]
                catalogScreen(kind, route, heading)
            }.show()
        })
        body.addView(tools)
        ui.space(body, 10)
        body.addView(gridHost)
        body.addView(more)
        fetchList(currentQuery)
    }

    private fun renderPosterGrid(parent: LinearLayout, items: List<VideoClient.Summary>) {
        parent.removeAllViews()
        if (items.isEmpty()) {
            parent.addView(ui.text("Nothing here yet.", 14f).apply { setTextColor(ui.muted) })
            return
        }
        val cols = columns()
        val cellW = ((contentDp() - 10 * (cols - 1)) / cols).toInt().coerceAtLeast(88)
        val cellH = (cellW * 3) / 2
        var i = 0
        while (i < items.size) {
            val row = ui.row().apply { gravity = Gravity.TOP }
            for (c in 0 until cols) {
                val item = items.getOrNull(i + c)
                if (item == null) {
                    row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f).apply { if (c > 0) marginStart = dp(10) })
                    continue
                }
                val cell = ui.column().apply {
                    isClickable = true
                    setOnClickListener { detailScreen(item.id) }
                }
                val poster = artView(item.poster ?: item.backdrop, cellW, cellH, 12, item.title)
                if (item.badge.isNotBlank()) {
                    poster.addView(badgePill(item.badge), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
                }
                if (item.watched) {
                    poster.addView(watchedMark(), FrameLayout.LayoutParams(dp(20), dp(20), Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(6); marginEnd = dp(6) })
                } else if (item.percent in 1..99) {
                    poster.addView(progressStrip(item.percent), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
                }
                cell.addView(poster, LinearLayout.LayoutParams(-1, dp(cellH)))
                posterCaption(cell, item)
                row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { if (c > 0) marginStart = dp(10) })
            }
            parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
            i += cols
        }
    }

    // ---- Collections

    fun collectionsScreen() {
        val g = ++generation
        a.arrive("watchCollections")
        val body = a.screen("", scroll = true, bars = true)
        body.addView(a.masthead())
        ui.space(body, 6)
        body.addView(ui.text("Collections", 28f, literary = true))
        val countLine = ui.text("Loading…", 13f).apply { setTextColor(ui.muted) }
        body.addView(countLine)
        ui.space(body, 12)
        val listHost = ui.column()
        body.addView(listHost)

        val client = store.client(a.state) ?: return
        pool.execute {
            val cols = runCatching { client.collections() }.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                if (cols == null) { countLine.text = "Could not load collections."; return@runOnUiThread }
                countLine.text = "${cols.size} collections"
                if (cols.isEmpty()) {
                    listHost.addView(ui.text("No collections yet.", 14f).apply { setTextColor(ui.muted) })
                    return@runOnUiThread
                }
                val colCount = maxOf(2, (contentDp() / 170).toInt())
                var i = 0
                while (i < cols.size) {
                    val row = ui.row().apply { gravity = Gravity.TOP }
                    for (c in 0 until colCount) {
                        val col = cols.getOrNull(i + c)
                        if (col == null) {
                            row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f).apply { if (c > 0) marginStart = dp(10) })
                            continue
                        }
                        val card = ui.column().apply {
                            background = cardShape(14)
                            clipToOutline = true
                            isClickable = true
                            setOnClickListener { collectionDetailScreen(col.id) }
                        }
                        card.addView(artView(col.backdrop ?: col.poster, 180, 96, 0, col.title), LinearLayout.LayoutParams(-1, dp(96)))
                        val pad = ui.column().apply { setPadding(dp(10), dp(8), dp(10), dp(10)) }
                        pad.addView(ui.text(col.title, 14f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                        pad.addView(ui.text("${col.count} titles", 11f).apply { setTextColor(ui.muted) })
                        card.addView(pad)
                        row.addView(card, LinearLayout.LayoutParams(0, -2, 1f).apply { if (c > 0) marginStart = dp(10) })
                    }
                    listHost.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
                    i += colCount
                }
            }
        }
    }

    fun collectionDetailScreen(collectionId: String) {
        val g = ++generation
        a.arrive("watchCollection:$collectionId")
        val body = a.screen("", scroll = true, bars = true)
        val top = ui.topRow()
        top.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        val heading = ui.text("Collection", 20f, literary = true)
        top.addView(heading, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        body.addView(top)
        ui.space(body, 8)

        val isPinned = collectionId in store.userPrefs.homeRows
        val client = store.client(a.state) ?: return
        val pinBtn = ui.button(if (isPinned) "Pinned to Theater" else "Pin to Theater", primary = false) {
            val cur = store.userPrefs
            val nextRows = if (collectionId in cur.homeRows) cur.homeRows - collectionId else (cur.homeRows + collectionId).take(6)
            val updated = cur.copy(homeRows = nextRows)
            store.updateUserPrefs(updated)
            pool.execute { runCatching { client.savePrefs(updated) } }
            collectionDetailScreen(collectionId)
        }.apply {
            if (isPinned) {
                backgroundTintList = ColorStateList.valueOf(ui.selected)
                setTextColor(ui.onSelected)
                strokeWidth = 0
            }
        }
        body.addView(pinBtn, LinearLayout.LayoutParams(-2, -2))
        ui.space(body, 10)
        val host = ui.column()
        body.addView(host)

        pool.execute {
            val detail = runCatching { client.collectionDetail(collectionId) }.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                if (detail == null) { host.addView(ui.text("Could not load collection.", 14f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
                heading.text = detail.collection.title
                renderPosterGrid(host, detail.items)
            }
        }
    }

    fun statsScreen() {
        val g = ++generation
        a.arrive("watchStats")
        val body = a.screen("", scroll = true, bars = true)
        val top = ui.topRow()
        top.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        top.addView(ui.text("Theater Stats", 22f, literary = true), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        body.addView(top)
        ui.space(body, 12)
        val slot = ui.column()
        slot.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
        body.addView(slot)

        val client = store.client(a.state) ?: return
        pool.execute {
            val report = runCatching { client.stats() }.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                slot.removeAllViews()
                if (report == null) { slot.addView(ui.text("Could not load watch stats.", 14f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
                val summary = ui.column().apply { background = cardShape(16); setPadding(dp(16), dp(14), dp(16), dp(14)) }
                summary.addView(ui.caption("ALL TIME"))
                summary.addView(ui.text(Figures.duration(report.totalWatchMs / 60_000.0), 26f, literary = true))
                ui.space(summary, 4)
                summary.addView(ui.text("${report.moviesFinished} movies · ${report.episodesFinished} episodes · ${report.activeDays} days · ${Figures.duration(report.weekWatchMs / 60_000.0)} this week", 13f).apply { setTextColor(ui.muted) })
                slot.addView(summary)

                if (report.topTitles.isNotEmpty()) {
                    ui.space(slot, 16)
                    slot.addView(ui.caption("MOST WATCHED"))
                    ui.space(slot, 8)
                    report.topTitles.forEach { t ->
                        val row = ui.row().apply {
                            background = cardShape(12)
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            minimumHeight = dp(48)
                            isClickable = true
                            setOnClickListener { detailScreen(t.id) }
                        }
                        val left = ui.column()
                        left.addView(ui.text(t.title, 15f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                        val sub = if (t.kind == "show" && t.episodes > 0) "${t.episodes} episodes" else "Movie"
                        left.addView(ui.text(sub, 12f).apply { setTextColor(ui.muted) })
                        row.addView(left, LinearLayout.LayoutParams(0, -2, 1f))
                        row.addView(ui.text(Figures.duration(t.watchMs / 60_000.0), 13f).apply { setTextColor(ui.liveText) })
                        slot.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
                    }
                }
            }
        }
    }

    // ---- Title Detail (Movie or TV Show, with full-bleed backdrop dissolve & Spoiler Blur)

    fun detailScreen(itemId: String) {
        val g = ++generation
        a.arrive("watchDetail:$itemId")
        val body = a.screen("", scroll = true, bars = true)
        val top = ui.topRow()
        top.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        top.addView(ui.caption("THEATER"), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(6) })
        body.addView(top)
        val slot = ui.column()
        slot.addView(ui.text("Loading…", 13f).apply { setTextColor(ui.muted) })
        body.addView(slot)

        val client = store.client(a.state) ?: return
        pool.execute {
            val detail = runCatching { client.detail(itemId) }.getOrNull()
            a.runOnUiThread {
                if (g != generation || a.gone()) return@runOnUiThread
                slot.removeAllViews()
                if (detail == null) {
                    slot.addView(ui.text("Could not load details.", 14f).apply { setTextColor(ui.muted) })
                    return@runOnUiThread
                }
                renderDetail(slot, detail, client, g)
            }
        }
    }

    private fun renderDetail(parent: LinearLayout, d: VideoClient.Detail, client: VideoClient, g: Int) {
        val metaParts = listOfNotNull(
            d.year.takeIf { it > 0 }?.toString(),
            d.contentRating.takeIf { it.isNotBlank() },
            d.durationMs.takeIf { it > 0 }?.let { Figures.duration(it / 60_000.0) },
            d.edition.takeIf { it.isNotBlank() },
        )

        // Theme-specific Hero Header Composition
        when (ui.style) {
            "index" -> {
                // Criterion Split Poster + Dossier Header
                val split = ui.row().apply { gravity = Gravity.TOP }
                split.addView(artView(d.poster ?: d.backdrop, 112, 166, 2, d.title), LinearLayout.LayoutParams(dp(112), dp(166)).apply { marginEnd = dp(14) })
                val dossier = ui.column()
                dossier.addView(ui.monoText(if (d.kind == "show") "TV SERIES" else "FEATURE FILM", 10f, ui.accent))
                ui.space(dossier, 4)
                dossier.addView(ui.text(d.title, 24f, literary = true))
                ui.space(dossier, 8)
                metaParts.forEach { part -> dossier.addView(ui.monoText(part.uppercase(), 10.5f, ui.muted).apply { setPadding(0, dp(2), 0, dp(2)) }) }
                split.addView(dossier, LinearLayout.LayoutParams(0, -2, 1f))
                parent.addView(split)
                ui.space(parent, 12); ui.rule(parent); ui.space(parent, 12)
            }
            "deck" -> {
                // Rounded banner + overlapping mini poster
                val hero = FrameLayout(a)
                hero.addView(artView(d.backdrop ?: d.still ?: d.poster, 360, 186, 20, d.title, borderless = true), FrameLayout.LayoutParams(-1, dp(186)))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(186)))
                val overlap = ui.row().apply { gravity = Gravity.BOTTOM; setPadding(dp(8), 0, 0, 0) }
                val miniP = FrameLayout(a).apply {
                    background = GradientDrawable().apply { setColor(ui.paper); cornerRadius = dp(12).toFloat(); setStroke(dp(3), ui.paper) }
                    setPadding(dp(3), dp(3), dp(3), dp(3)); clipToOutline = true; elevation = dp(4).toFloat()
                }
                miniP.addView(artView(d.poster ?: d.backdrop, 78, 116, 9, d.title, borderless = true), FrameLayout.LayoutParams(-1, -1))
                overlap.addView(miniP, LinearLayout.LayoutParams(dp(84), dp(122)).apply { marginEnd = dp(12) })
                val titleCol = ui.column().apply { setPadding(0, dp(42), 0, dp(4)) }
                titleCol.addView(ui.text(d.title, 22f, literary = true))
                if (metaParts.isNotEmpty()) titleCol.addView(ui.text(metaParts.joinToString(" · "), 12f).apply { setTextColor(ui.muted) })
                overlap.addView(titleCol, LinearLayout.LayoutParams(0, -2, 1f))
                parent.addView(overlap, LinearLayout.LayoutParams(-1, -2).apply { topMargin = -dp(42) })
                ui.space(parent, 14)
            }
            "kinetic" -> {
                // Corner-HUD sharp frame + 4-cell bordered spec matrix
                val hero = FrameLayout(a)
                hero.addView(artView(d.backdrop ?: d.still ?: d.poster, 360, 188, 4, d.title), FrameLayout.LayoutParams(-1, dp(188)))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(188)))
                ui.space(parent, 10)
                parent.addView(ui.text(d.title.uppercase(), 24f, literary = true))
                ui.space(parent, 8)
                val grid = ui.column().apply { background = cardShape(4) }
                val r1 = ui.row()
                fun specCell(k: String, v: String) = ui.column().apply {
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    addView(ui.monoText(k, 9f, ui.muted))
                    addView(ui.monoText(v, 11.5f, ui.heading).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                }
                r1.addView(specCell("YEAR / RATING", listOfNotNull(d.year.takeIf { it > 0 }?.toString(), d.contentRating.ifBlank { null }).joinToString(" · ").ifBlank { "—" }), LinearLayout.LayoutParams(0, -2, 1f))
                r1.addView(View(a).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(dp(1), -1))
                r1.addView(specCell("RUNTIME", if (d.durationMs > 0) Figures.duration(d.durationMs / 60_000.0) else "${d.seasons.size} SEASONS"), LinearLayout.LayoutParams(0, -2, 1f))
                grid.addView(r1)
                parent.addView(grid)
                ui.space(parent, 12)
            }
            "stage", "atmos", "lounge" -> {
                // Cinematic stage hero with scrim + scannable metadata pills
                val hero = FrameLayout(a).apply {
                    background = ui.shape(ui.surface, if (ui.style == "atmos") 22 else 18)
                    clipToOutline = true
                }
                hero.addView(artView(d.backdrop ?: d.still ?: d.poster, 360, 224, 0, d.title, borderless = true), FrameLayout.LayoutParams(-1, dp(224)))
                hero.addView(View(a).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0x20000000, (ui.paper and 0x00FFFFFF) or 0xAA000000.toInt(), ui.paper),
                    )
                }, FrameLayout.LayoutParams(-1, dp(148), Gravity.BOTTOM))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(224)))

                val headerBlock = ui.column().apply {
                    if (ui.style == "atmos") {
                        background = cardShape(22); setPadding(dp(16), dp(14), dp(16), dp(14))
                    } else if (ui.style == "lounge") {
                        gravity = Gravity.CENTER_HORIZONTAL
                    } else if (ui.style == "stage") {
                        gravity = Gravity.CENTER_HORIZONTAL
                    }
                }
                headerBlock.addView(ui.text(d.title, 26f, literary = true).apply {
                    if (ui.style == "stage" || ui.style == "lounge") gravity = Gravity.CENTER
                })
                if (metaParts.isNotEmpty()) {
                    ui.space(headerBlock, 6)
                    headerBlock.addView(ui.text(metaParts.joinToString(" · "), 13f).apply {
                        setTextColor(ui.muted)
                        if (ui.style != "atmos") gravity = Gravity.CENTER
                    })
                }
                parent.addView(headerBlock, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (ui.style == "atmos") -dp(36) else -dp(24) })
                ui.space(parent, 12)
            }
            else -> {
                // Default 16:9 hero backdrop dissolving cleanly into ui.paper
                val hero = FrameLayout(a)
                val art = artView(d.backdrop ?: d.still ?: d.poster, 360, 200, 16, d.title)
                hero.addView(art, FrameLayout.LayoutParams(-1, dp(200)))
                val fade = View(a).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(0x18000000, ui.paper and 0x00FFFFFF or 0xCC000000.toInt(), ui.paper),
                    )
                }
                hero.addView(fade, FrameLayout.LayoutParams(-1, dp(120), Gravity.BOTTOM))
                parent.addView(hero, LinearLayout.LayoutParams(-1, dp(200)))
                ui.space(parent, 8)
                parent.addView(ui.text(d.title, 26f, literary = true))
                if (metaParts.isNotEmpty()) {
                    parent.addView(ui.text(metaParts.joinToString(" · "), 13f).apply { setTextColor(ui.muted) })
                }
                ui.space(parent, 12)
            }
        }

        var version = d.versions.firstOrNull()
        val playable = d.kind == "movie" || d.kind == "episode"
        val started = !d.place.watched && d.place.positionMs > 10_000L
        if (playable) {
            val remaining = Figures.duration((d.durationMs - d.place.positionMs).coerceAtLeast(0L) / 60_000.0)
            parent.addView(ui.button(if (started) "Resume · $remaining left" else "Play", true) {
                launchPlayer(d.id, d.title, d.showTitle.orEmpty(), if (started) d.place.positionMs else 0L, version?.id)
            })
        }

        if (d.summary.isNotBlank()) {
            ui.space(parent, 12)
            parent.addView(ui.text(d.summary, 14f).apply { setTextColor(ui.ink) })
        }

        if (d.genres.isNotEmpty()) {
            ui.space(parent, 8)
            parent.addView(ui.text(d.genres.joinToString(" · "), 12f).apply { setTextColor(ui.muted) })
        }

        if (playable) {
            ui.space(parent, 14)
            ui.rule(parent)
            if (d.versions.isNotEmpty()) {
                fun playbackLabel() = listOfNotNull("Playback details", version?.label?.takeIf { it.isNotBlank() }).joinToString(" · ")
                val details = ui.text(playbackLabel() + "  ›", 13f).apply {
                    minimumHeight = dp(48)
                    gravity = Gravity.CENTER_VERTICAL
                    setTextColor(ui.liveText)
                    setOnClickListener {
                        val labels = d.versions.map { listOf(it.label, it.container.uppercase(), it.audioCodec.uppercase())
                            .filter(String::isNotBlank).joinToString(" · ") }.toTypedArray()
                        UnisonDialogBuilder(a).setTitle("Playback details")
                            .setSingleChoiceItems(labels, d.versions.indexOfFirst { it.id == version?.id }) { dialog, index ->
                                version = d.versions[index]
                                text = playbackLabel() + "  ›"
                                dialog.dismiss()
                            }.show()
                    }
                }
                parent.addView(details)
            }
            val options = ui.buttonRow(equal = false)
            if (started) options.addView(ui.button("Start over", false) {
                launchPlayer(d.id, d.title, d.showTitle.orEmpty(), 0L, version?.id)
            })
            options.addView(ui.button(if (d.place.watched) "Mark unwatched" else "Mark watched", false) {
                pool.execute {
                    val saved = runCatching { client.setWatched(d.id, !d.place.watched) }.isSuccess
                    a.runOnUiThread {
                        if (g == generation && parent.isAttachedToWindow) {
                            if (saved) detailScreen(d.id)
                            else android.widget.Toast.makeText(a, "Could not update watched status.", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            })
            parent.addView(options)
        }

        if (d.kind == "show" && d.seasons.isNotEmpty()) {
            ui.space(parent, 16)
            var activeSeason = d.seasons.firstOrNull { it.seasonNum > 0 }?.seasonNum ?: d.seasons.first().seasonNum
            val epHost = ui.column()
            val seasonBarHost = ui.row()

            // Spoiler blur toggle chip
            val blurBtn = ui.button("Spoiler blur: ${if (store.userPrefs.spoilerBlur) "On" else "Off"}", primary = false) {
                val updated = store.userPrefs.copy(spoilerBlur = !store.userPrefs.spoilerBlur)
                store.updateUserPrefs(updated)
                pool.execute { runCatching { client.savePrefs(updated) } }
                detailScreen(d.id)
            }
            parent.addView(blurBtn, LinearLayout.LayoutParams(-2, -2))
            ui.space(parent, 10)

            fun loadSeason(sNum: Int) {
                activeSeason = sNum
                seasonBarHost.removeAllViews()
                d.seasons.forEachIndexed { idx, s ->
                    val on = s.seasonNum == activeSeason
                    val chip = ui.button(s.title, primary = false) { loadSeason(s.seasonNum) }.apply {
                        if (on) {
                            backgroundTintList = ColorStateList.valueOf(ui.selected)
                            setTextColor(ui.onSelected)
                            strokeWidth = 0
                        }
                    }
                    seasonBarHost.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(8) })
                }
                epHost.removeAllViews()
                epHost.addView(ui.text("Loading episodes…", 13f).apply { setTextColor(ui.muted) })
                pool.execute {
                    val eps = runCatching { client.episodes(d.id, sNum) }.getOrNull()
                    a.runOnUiThread {
                        if (g != generation || a.gone()) return@runOnUiThread
                        epHost.removeAllViews()
                        if (eps == null) { epHost.addView(ui.text("Could not load episodes.", 13f).apply { setTextColor(ui.muted) }); return@runOnUiThread }
                        renderEpisodes(epHost, d, eps)
                    }
                }
            }

            parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(seasonBarHost) })
            ui.space(parent, 10)
            parent.addView(epHost)
            loadSeason(activeSeason)
        }
    }

    private fun renderEpisodes(parent: LinearLayout, show: VideoClient.Detail, eps: List<VideoClient.Episode>) {
        val blurEnabled = store.userPrefs.spoilerBlur
        if (ui.style == "stage") {
            // Stage: horizontal scrolling widescreen 16:9 episode cards
            val rail = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            eps.forEachIndexed { idx, ep ->
                val hide = blurEnabled && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
                val tile = ui.column().apply {
                    background = cardShape(14); clipToOutline = true; isClickable = true
                    setOnClickListener {
                        val startAt = if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L
                        launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title, startAt, null)
                    }
                }
                val thumb = artView(ep.still ?: show.backdrop, 210, 118, 0, "E${ep.episodeNum}", blur = hide, borderless = true)
                if (ep.watched) thumb.addView(watchedMark(), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
                else if (ep.percent in 1..99) thumb.addView(progressStrip(ep.percent), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
                tile.addView(thumb, LinearLayout.LayoutParams(dp(210), dp(118)))
                val pad = ui.column().apply { setPadding(dp(10), dp(8), dp(10), dp(10)) }
                pad.addView(ui.text("${ep.episodeNum}. ${ep.title}", 13.5f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (hide) {
                    pad.addView(ui.text("Synopsis hidden · Tap", 11.5f).apply {
                        setTextColor(ui.accent); minHeight = dp(32); gravity = Gravity.CENTER_VERTICAL; isClickable = true
                        setOnClickListener { revealedEpisodes.add(ep.id); parent.removeAllViews(); renderEpisodes(parent, show, eps) }
                    })
                } else if (ep.summary.isNotBlank()) {
                    pad.addView(ui.text(ep.summary, 11.5f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                }
                tile.addView(pad)
                rail.addView(tile, LinearLayout.LayoutParams(dp(210), -2).apply { if (idx > 0) marginStart = dp(10) })
            }
            parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(rail) })
            return
        }
        if (ui.style == "index") {
            // Index: clean numbered tabular episode index separated by hairlines
            eps.forEach { ep ->
                val hide = blurEnabled && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
                val row = ui.row().apply {
                    setPadding(0, dp(10), 0, dp(10)); gravity = Gravity.TOP; minimumHeight = dp(52); isClickable = true
                    setOnClickListener {
                        val startAt = if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L
                        launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title, startAt, null)
                    }
                }
                row.addView(ui.monoText(ep.episodeNum.toString().padStart(2, '0'), 11f, if (ep.percent in 1..99) ui.accent else ui.muted), LinearLayout.LayoutParams(dp(28), -2))
                val info = ui.column()
                info.addView(ui.text(ep.title, 15f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                if (hide) {
                    info.addView(ui.monoText("HIDDEN · TAP TO REVEAL", 10f, ui.accent).apply {
                        minHeight = dp(32); gravity = Gravity.CENTER_VERTICAL; isClickable = true
                        setOnClickListener { revealedEpisodes.add(ep.id); parent.removeAllViews(); renderEpisodes(parent, show, eps) }
                    })
                } else if (ep.summary.isNotBlank()) {
                    info.addView(ui.text(ep.summary, 12f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                }
                row.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
                row.addView(ui.monoText(if (ep.watched) "✓" else if (ep.durationMs > 0) Figures.duration(ep.durationMs / 60_000.0) else "", 10.5f, ui.muted))
                parent.addView(row); ui.rule(parent)
            }
            return
        }
        eps.forEach { ep ->
            val hideSpoilers = blurEnabled && !ep.watched && ep.positionMs <= 0L && ep.id !in revealedEpisodes
            val card = ui.row().apply {
                if (ui.style == "lounge") {
                    setPadding(0, dp(10), 0, dp(10))
                } else {
                    background = cardShape(14)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                }
                gravity = Gravity.TOP
                isClickable = true
                setOnClickListener {
                    val startAt = if (!ep.watched && ep.positionMs > 10_000L) ep.positionMs else 0L
                    launchPlayer(ep.id, "${show.title} · S${ep.seasonNum} E${ep.episodeNum}", ep.title, startAt, null)
                }
            }
            val thumb = artView(ep.still ?: show.backdrop, 108, 64, 10, "E${ep.episodeNum}", blur = hideSpoilers)
            if (ep.watched) {
                thumb.addView(watchedMark(), FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply { topMargin = dp(4); marginEnd = dp(4) })
            } else if (ep.percent in 1..99) {
                thumb.addView(progressStrip(ep.percent), FrameLayout.LayoutParams(-1, dp(4), Gravity.BOTTOM))
            }
            card.addView(thumb, LinearLayout.LayoutParams(dp(108), dp(64)).apply { marginEnd = dp(10) })

            val info = ui.column()
            val titleRow = ui.row()
            titleRow.addView(ui.text("${ep.episodeNum}. ${ep.title}", 14f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            if (ep.durationMs > 0) {
                titleRow.addView(ui.text(Figures.duration(ep.durationMs / 60_000.0), 11f).apply { setTextColor(ui.muted); setPadding(dp(6), 0, 0, 0) })
            }
            info.addView(titleRow)
            ui.space(info, 3)
            if (hideSpoilers) {
                val reveal = ui.text("Synopsis hidden · Tap to reveal", 12f).apply {
                    setTextColor(ui.muted)
                    minHeight = dp(32)
                    gravity = Gravity.CENTER_VERTICAL
                    isClickable = true
                    setOnClickListener {
                        revealedEpisodes.add(ep.id)
                        parent.removeAllViews()
                        renderEpisodes(parent, show, eps)
                    }
                }
                info.addView(reveal)
            } else if (ep.summary.isNotBlank()) {
                info.addView(ui.text(ep.summary, 12f).apply { setTextColor(ui.muted); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
            }
            card.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
            parent.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        }
    }

    private fun launchPlayer(itemId: String, title: String, subtitle: String, startMs: Long, versionId: String?) {
        // Pause any active audiobook before opening video playback.
        if (PlaybackService.playing()) PlaybackService.send(a, "pause", "")
        val intent = Intent(a, VideoPlayerActivity::class.java).apply {
            putExtra(VideoPlayerActivity.EXTRA_ITEM_ID, itemId)
            putExtra(VideoPlayerActivity.EXTRA_TITLE, title)
            putExtra(VideoPlayerActivity.EXTRA_SUBTITLE, subtitle)
            putExtra(VideoPlayerActivity.EXTRA_START_MS, startMs)
            if (versionId != null) putExtra(VideoPlayerActivity.EXTRA_VERSION_ID, versionId)
        }
        a.startActivity(intent)
    }

    private fun badgePill(label: String): TextView = TextView(a).apply {
        text = label
        textSize = 9.5f
        setTextColor(0xFFF3EEDF.toInt())
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = GradientDrawable().apply { setColor(0xA8000000.toInt()); cornerRadius = dp(5).toFloat() }
        setPadding(dp(5), dp(2), dp(5), dp(2))
    }

    private fun watchedMark(): TextView = TextView(a).apply {
        text = "✓"
        textSize = 10f
        gravity = Gravity.CENTER
        setTextColor(ui.onAccent)
        background = ui.shape(ui.accent, 10)
    }
}
