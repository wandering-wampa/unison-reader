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
 * Watch mode screens on Android phone and tablet: Watch Home (two matched Continue cards + Recently Added
 * + Watch stats + Collections doorway fitted cleanly on the first screen), Movies, TV Shows, Collections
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
    private var generation = 0
    private var movieFilter = "all" // "all" | "unwatched" | "recent"
    private var showFilter = "all" // "all" | "unwatched" | "recent"
    private var movieQuery = ""
    private var showQuery = ""
    private var kineticTab = "recent" // "recent" | "pinned"
    private val handler = Handler(Looper.getMainLooper())
    private val revealedEpisodes = HashSet<String>()

    private companion object {
        val pool = Executors.newFixedThreadPool(3) { r -> Thread(r, "video-art").apply { isDaemon = true } }
    }

    fun isWatchRoute(route: String): Boolean {
        val head = route.substringBefore(':')
        return head in setOf("watchHome", "watchMovies", "watchTv", "watchCollections", "watchCollection", "watchDetail", "watchStats")
    }

    /** Compact Library | Theater mode switcher styled for the active theme. */
    fun modeSwitch(inWatch: Boolean): View {
        if (ui.style == "index") {
            val box = LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            fun tab(label: String, active: Boolean, onTap: () -> Unit): LinearLayout {
                val col = ui.column().apply {
                    isClickable = true
                    minimumHeight = dp(48)
                    minimumWidth = dp(48)
                    gravity = Gravity.CENTER
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                    contentDescription = "Switch to $label mode"
                    setOnClickListener { if (!active) onTap() }
                }
                col.addView(ui.monoText(label.uppercase(), 11f, if (active) ui.heading else ui.muted).apply {
                    if (active) typeface = Typeface.create(ui.mono, Typeface.BOLD)
                })
                col.addView(View(a).apply { setBackgroundColor(if (active) ui.accent else 0x00000000) }, LinearLayout.LayoutParams(-1, dp(2)).apply { topMargin = dp(3) })
                return col
            }
            box.addView(tab("Library", !inWatch) { a.goHome() })
            box.addView(tab("Theater", inWatch) { watchHomeScreen() }, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) })
            return box
        }
        val radius = when (ui.style) {
            "kinetic" -> 5
            "deck" -> 12
            else -> 26
        }
        val innerRadius = when (ui.style) {
            "kinetic" -> 3
            "deck" -> 9
            else -> 24
        }
        val box = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(if (ui.style == "deck") ui.surfaceHigh else ui.surface)
                cornerRadius = dp(radius).toFloat()
                if (ui.style != "deck") setStroke(dp(if (ui.style == "kinetic") 2 else 1), ui.line)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun pill(label: String, active: Boolean, onTap: () -> Unit): TextView =
            ui.text(if (ui.style == "kinetic") label.uppercase() else label, if (ui.style == "kinetic") 11f else 12f).apply {
                gravity = Gravity.CENTER
                maxLines = 1
                minHeight = dp(48)
                minWidth = dp(48)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                typeface = when {
                    ui.style == "kinetic" -> Typeface.create(ui.mono, if (active) Typeface.BOLD else Typeface.NORMAL)
                    active -> Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    else -> Typeface.create("sans-serif", Typeface.NORMAL)
                }
                setTextColor(if (active) (if (ui.style == "deck") ui.heading else ui.onSelected) else ui.muted)
                if (active) background = ui.shape(if (ui.style == "deck") ui.surface else ui.selected, innerRadius)
                isClickable = true
                contentDescription = "Switch to $label mode"
                setOnClickListener { if (!active) onTap() }
            }
        box.addView(pill(if (ui.style == "kinetic") "Lib" else "Library", !inWatch) { a.goHome() })
        box.addView(pill(if (ui.style == "kinetic") "Tht" else "Theater", inWatch) { watchHomeScreen() })
        return box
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
            pool.execute {
                val bmp: Bitmap = store.loadArtBitmap(a.state, artPath, px) ?: return@execute
                a.runOnUiThread {
                    if (g != generation || a.gone()) return@runOnUiThread
                    img.setImageBitmap(bmp)
                    box.removeAllViews()
                    box.addView(img, FrameLayout.LayoutParams(-1, -1))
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

    // ---- Watch Home (two matched Continue cards + Recently Added + Watch stats + Collections doorway)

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

    private fun renderWatchHome(parent: LinearLayout, home: VideoClient.Home) {
        when (ui.style) {
            "stage" -> { renderStageHome(parent, home); return }
            "index" -> { renderIndexHome(parent, home); return }
            "deck" -> { renderDeckHome(parent, home); return }
            "kinetic" -> { renderKineticHome(parent, home); return }
            "atmos" -> { renderAtmosHome(parent, home); return }
            "lounge" -> { renderLoungeHome(parent, home); return }
        }
        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        if (cards.isNotEmpty()) {
            cards.forEachIndexed { idx, card ->
                if (idx > 0) ui.space(parent, 10)
                parent.addView(continueCardView(card))
            }
            ui.space(parent, 14)
        } else {
            val empty = ui.column().apply {
                background = cardShape()
                setPadding(dp(16), dp(14), dp(16), dp(14))
            }
            empty.addView(ui.caption("THEATER"))
            ui.space(empty, 4)
            empty.addView(ui.text("Nothing in progress yet.", 16f, literary = true))
            ui.space(empty, 10)
            val actions = ui.row()
            actions.addView(ui.button("Browse Movies", primary = true) { moviesScreen() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            actions.addView(ui.button("TV Shows", primary = false) { tvScreen() }, LinearLayout.LayoutParams(0, -2, 1f))
            empty.addView(actions)
            parent.addView(empty)
            ui.space(parent, 14)
        }

        if (home.recentlyAdded.isNotEmpty()) {
            val hdr = ui.topRow()
            hdr.addView(ui.caption("RECENTLY ADDED"), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("All movies ›", 12f).apply {
                setTextColor(ui.liveText)
                minHeight = dp(36)
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setOnClickListener { moviesScreen() }
            })
            parent.addView(hdr)
            ui.space(parent, 6)

            val rail = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            home.recentlyAdded.take(10).forEachIndexed { i, item ->
                val cell = ui.column().apply {
                    isClickable = true
                    setOnClickListener { detailScreen(item.id) }
                }
                val poster = artView(item.poster ?: item.backdrop, 92, 134, 12, item.title)
                if (item.badge.isNotBlank()) {
                    poster.addView(badgePill(item.badge), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
                }
                cell.addView(poster, LinearLayout.LayoutParams(dp(92), dp(134)))
                ui.space(cell, 5)
                cell.addView(ui.text(item.title, 12f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(dp(92), -2))
                rail.addView(cell, LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = dp(10) })
            }
            parent.addView(HorizontalScrollView(a).apply {
                isHorizontalScrollBarEnabled = false
                addView(rail)
            })
            ui.space(parent, 14)
        }

        // Watch-only weekly stats line (tapping opens Theater Stats)
        val w = home.weekly
        val statsSummary = buildString {
            append("This week · ")
            append(Figures.duration(w.watchMs / 60_000.0))
            append(" watching")
            if (w.episodesFinished > 0) append(" · ${w.episodesFinished} ${if (w.episodesFinished == 1) "episode" else "episodes"}")
            if (w.moviesFinished > 0) append(" · ${w.moviesFinished} ${if (w.moviesFinished == 1) "movie" else "movies"}")
        }
        val statsRow = ui.row().apply {
            minimumHeight = dp(44)
            isClickable = true
            setOnClickListener { statsScreen() }
        }
        statsRow.addView(ui.text(statsSummary, 13f).apply { setTextColor(ui.liveText) }, LinearLayout.LayoutParams(0, -2, 1f))
        statsRow.addView(ui.text("›", 18f).apply { setTextColor(ui.liveText) })
        parent.addView(statsRow)
        ui.space(parent, 10)

        // Collections & library counts doorway (mirrors ON MY SHELF row)
        val door = ui.row().apply {
            minimumHeight = dp(48)
            isClickable = true
            setOnClickListener { collectionsScreen() }
        }
        val doorLeft = ui.column()
        doorLeft.addView(ui.caption("COLLECTIONS"))
        doorLeft.addView(ui.text("${home.collectionCount} collections · ${home.movieCount} movies · ${home.showCount} shows", 14f))
        door.addView(doorLeft, LinearLayout.LayoutParams(0, -2, 1f))
        door.addView(ui.text("›", 20f).apply { setTextColor(ui.muted) })
        parent.addView(door)

        // Pinned collection rails (rendered cleanly below the first-screen core)
        home.rails.forEach { rail ->
            if (rail.items.isEmpty()) return@forEach
            ui.space(parent, 16)
            val rHdr = ui.topRow()
            rHdr.addView(ui.caption(rail.title.uppercase()), LinearLayout.LayoutParams(0, -2, 1f))
            rHdr.addView(ui.text("Open ›", 12f).apply {
                setTextColor(ui.liveText)
                minHeight = dp(36)
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                setOnClickListener { collectionDetailScreen(rail.id) }
            })
            parent.addView(rHdr)
            ui.space(parent, 6)
            val rStrip = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            rail.items.take(12).forEachIndexed { idx, item ->
                val cell = ui.column().apply { isClickable = true; setOnClickListener { detailScreen(item.id) } }
                val poster = artView(item.poster ?: item.backdrop, 92, 134, 12, item.title)
                if (item.badge.isNotBlank()) poster.addView(badgePill(item.badge), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
                cell.addView(poster, LinearLayout.LayoutParams(dp(92), dp(134)))
                ui.space(cell, 5)
                cell.addView(ui.text(item.title, 12f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(dp(92), -2))
                rStrip.addView(cell, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(10) })
            }
            parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(rStrip) })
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

    // ---- Styled Theater Home Layouts (Stage, Index, Deck, Kinetic, Atmos, Lounge)

    private fun weeklySummaryText(home: VideoClient.Home): String {
        val w = home.weekly
        return buildString {
            append(Figures.duration(w.watchMs / 60_000.0))
            if (w.episodesFinished > 0) append(" · ${w.episodesFinished} ep")
            if (w.moviesFinished > 0) append(" · ${w.moviesFinished} mov")
        }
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

    private fun renderPosterStrip(parent: LinearLayout, items: List<VideoClient.Summary>, wDp: Int = 104, hDp: Int = 152, hideTitles: Boolean = false) {
        val rail = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
        items.take(12).forEachIndexed { i, item ->
            val cell = ui.column().apply { isClickable = true; setOnClickListener { detailScreen(item.id) } }
            val poster = artView(item.poster ?: item.backdrop, wDp, hDp, ui.posterRadiusDp, item.title)
            if (item.badge.isNotBlank()) poster.addView(badgePill(item.badge), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
            cell.addView(poster, LinearLayout.LayoutParams(dp(wDp), dp(hDp)))
            if (!hideTitles) {
                ui.space(cell, 5)
                cell.addView(ui.text(item.title, 12f, literary = ui.style in setOf("index", "lounge")).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(dp(wDp), -2))
            }
            rail.addView(cell, LinearLayout.LayoutParams(-2, -2).apply { if (i > 0) marginStart = dp(10) })
        }
        parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(rail) })
    }

    /** 1. STAGE: Full-bleed Spotlight Hero + landscape 16:9 Up-Next rail + borderless art-first posters. */
    private fun renderStageHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        val heroCard = cards.firstOrNull()
        if (heroCard != null) {
            val box = FrameLayout(a).apply {
                background = ui.shape(ui.surface, 18)
                clipToOutline = true
                isClickable = true
                setOnClickListener { launchPlayer(heroCard.id, heroCard.title, heroCard.subtitle, heroCard.positionMs, null) }
            }
            box.addView(artView(heroCard.artwork, 360, 232, 0, heroCard.title, borderless = true), FrameLayout.LayoutParams(-1, dp(232)))
            box.addView(View(a).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x24000000, 0xB8000000.toInt(), 0xEE070709.toInt()))
            }, FrameLayout.LayoutParams(-1, dp(170), Gravity.BOTTOM))
            val ov = ui.column().apply { setPadding(dp(16), dp(12), dp(16), dp(14)) }
            ov.addView(ui.monoText(if (heroCard.kind == "tv") "CONTINUE · TV" else "CONTINUE · MOVIE", 10f, ui.accent))
            ui.space(ov, 3)
            ov.addView(ui.text(heroCard.title, 22f, literary = true).apply { setTextColor(0xFFFFFFFF.toInt()); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            if (heroCard.subtitle.isNotBlank()) ov.addView(ui.text("${heroCard.subtitle} · ${Figures.duration(heroCard.remainingMs / 60_000.0)} left", 12f).apply { setTextColor(0xCCFFFFFF.toInt()); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            ui.space(ov, 8)
            ov.addView(progressStrip(heroCard.percent), LinearLayout.LayoutParams(-1, dp(3)))
            ui.space(ov, 10)
            val ctaRow = ui.row()
            ctaRow.addView(ui.button("Resume", primary = true) { launchPlayer(heroCard.id, heroCard.title, heroCard.subtitle, heroCard.positionMs, null) }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            val secTarget = if (heroCard.kind == "tv" && !heroCard.showId.isNullOrBlank()) heroCard.showId else heroCard.id
            ctaRow.addView(ui.button(if (heroCard.kind == "tv") "Episodes" else "Details", primary = false) { detailScreen(secTarget) })
            ov.addView(ctaRow)
            box.addView(ov, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            parent.addView(box, LinearLayout.LayoutParams(-1, dp(232)))
            ui.space(parent, 16)
        } else {
            emptyTheaterCard(parent)
            ui.space(parent, 16)
        }

        // Up Next landscape rail (secondary continue card + stats link)
        val upHdr = ui.topRow()
        upHdr.addView(ui.text("Up Next", 16f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
        upHdr.addView(ui.text("${weeklySummaryText(home)} ›", 12f).apply {
            setTextColor(ui.liveText); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { statsScreen() }
        })
        parent.addView(upHdr)
        if (cards.size > 1) {
            val second = cards[1]
            val land = FrameLayout(a).apply {
                background = ui.shape(ui.surface, 14); clipToOutline = true; isClickable = true
                setOnClickListener { launchPlayer(second.id, second.title, second.subtitle, second.positionMs, null) }
            }
            land.addView(artView(second.artwork, 240, 128, 0, second.title, borderless = true), FrameLayout.LayoutParams(-1, dp(128)))
            land.addView(View(a).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xD9000000.toInt())) }, FrameLayout.LayoutParams(-1, dp(76), Gravity.BOTTOM))
            val info = ui.column().apply { setPadding(dp(12), dp(8), dp(12), dp(10)) }
            info.addView(ui.text(second.title, 15f, literary = true).apply { setTextColor(0xFFFFFFFF.toInt()); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            info.addView(ui.text("${Figures.duration(second.remainingMs / 60_000.0)} left · ${second.percent}%", 11f).apply { setTextColor(0xCCFFFFFF.toInt()) })
            land.addView(info, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            land.addView(progressStrip(second.percent), FrameLayout.LayoutParams(-1, dp(3), Gravity.BOTTOM))
            parent.addView(land, LinearLayout.LayoutParams(-1, dp(128)))
            ui.space(parent, 16)
        }

        if (home.recentlyAdded.isNotEmpty()) {
            val hdr = ui.topRow()
            hdr.addView(ui.text("Recently Added", 16f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("All ${home.movieCount} ›", 12f).apply { setTextColor(ui.liveText); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { moviesScreen() } })
            parent.addView(hdr)
            renderPosterStrip(parent, home.recentlyAdded, wDp = 110, hDp = 164, hideTitles = true)
            ui.space(parent, 16)
        }
        home.rails.forEach { rail ->
            if (rail.items.isEmpty()) return@forEach
            val hdr = ui.topRow()
            hdr.addView(ui.text(rail.title, 16f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("Open ›", 12f).apply { setTextColor(ui.liveText); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { collectionDetailScreen(rail.id) } })
            parent.addView(hdr)
            renderPosterStrip(parent, rail.items, wDp = 110, hDp = 164, hideTitles = true)
            ui.space(parent, 14)
        }
    }

    /** 2. INDEX: Zero-card Editorial Broadsheet with hairlines, 3-col contact sheet & numbered collections directory. */
    private fun renderIndexHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        if (cards.isNotEmpty()) {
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
        } else {
            emptyTheaterCard(parent)
            ui.space(parent, 12); ui.rule(parent)
        }

        // Ruled 3-column Watch Stats ticker
        val ticker = ui.row().apply { isClickable = true; minimumHeight = dp(56); setOnClickListener { statsScreen() } }
        fun cell(v: String, l: String) = ui.column().apply {
            gravity = Gravity.CENTER; setPadding(dp(4), dp(10), dp(4), dp(10))
            addView(ui.text(v, 16f, literary = true))
            addView(ui.monoText(l, 9.5f, ui.muted))
        }
        ticker.addView(cell(Figures.duration(home.weekly.watchMs / 60_000.0), "THIS WEEK"), LinearLayout.LayoutParams(0, -2, 1f))
        ticker.addView(View(a).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(dp(1), dp(34)))
        ticker.addView(cell(home.weekly.episodesFinished.toString().padStart(2, '0'), "EPISODES"), LinearLayout.LayoutParams(0, -2, 1f))
        ticker.addView(View(a).apply { setBackgroundColor(ui.line) }, LinearLayout.LayoutParams(dp(1), dp(34)))
        ticker.addView(cell(home.weekly.moviesFinished.toString().padStart(2, '0'), "MOVIES"), LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(ticker); ui.rule(parent); ui.space(parent, 12)

        // 3-column Contact Sheet grid for Recently Added
        if (home.recentlyAdded.isNotEmpty()) {
            val hdr = ui.topRow()
            hdr.addView(ui.caption("RECENTLY ADDED · CONTACT SHEET"), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.monoText("ALL ${home.movieCount} ›", 11f, ui.accent).apply { minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { moviesScreen() } })
            parent.addView(hdr)
            val sheet = ui.column()
            renderPosterGrid(sheet, home.recentlyAdded.take(6))
            parent.addView(sheet)
            ui.rule(parent); ui.space(parent, 10)
        }

        // Numbered Collections Directory
        parent.addView(ui.caption("COLLECTIONS DIRECTORY"))
        ui.space(parent, 6)
        val dirRows = home.rails.mapIndexed { idx, r -> Triple(String.format("%02d", idx + 1), r.title, "${r.items.size} titles") to { collectionDetailScreen(r.id) } } +
            listOf(Triple(String.format("%02d", home.rails.size + 1), "All Collections", "${home.collectionCount} lists") to { collectionsScreen() })
        dirRows.forEach { (meta, tap) ->
            val r = ui.row().apply { setPadding(0, dp(10), 0, dp(10)); minimumHeight = dp(48); isClickable = true; setOnClickListener { tap() } }
            r.addView(ui.monoText(meta.first, 11f, ui.muted), LinearLayout.LayoutParams(dp(28), -2))
            r.addView(ui.text(meta.second, 15f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
            r.addView(ui.monoText("${meta.third} ›", 10.5f, ui.muted))
            parent.addView(r); ui.rule(parent)
        }
    }

    /** 3. DECK: Scandinavian Modular Bento Grid (borderless tonal squircles + stats tile). */
    private fun renderDeckHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        val first = cards.firstOrNull()
        if (first != null) {
            val tile = ui.column().apply {
                background = ui.shape(ui.surface, 20); elevation = dp(3).toFloat(); clipToOutline = true
                isClickable = true; setOnClickListener { launchPlayer(first.id, first.title, first.subtitle, first.positionMs, null) }
            }
            tile.addView(artView(first.artwork, 340, 152, 0, first.title, borderless = true), LinearLayout.LayoutParams(-1, dp(152)))
            val body = ui.row().apply { setPadding(dp(14), dp(12), dp(14), dp(14)) }
            val info = ui.column()
            info.addView(ui.monoText(if (first.kind == "tv") "CONTINUE · TV" else "CONTINUE · MOVIE", 9.5f, ui.accent))
            info.addView(ui.text(first.title, 17f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            info.addView(ui.text("${first.subtitle.ifBlank { "${first.percent}%" }} · ${Figures.duration(first.remainingMs / 60_000.0)} left", 12f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            ui.space(info, 6)
            info.addView(progressStrip(first.percent), LinearLayout.LayoutParams(-1, dp(4)))
            body.addView(info, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
            body.addView(ui.button("Resume", primary = true) { launchPlayer(first.id, first.title, first.subtitle, first.positionMs, null) })
            tile.addView(body)
            parent.addView(tile)
            ui.space(parent, 12)
        } else {
            emptyTheaterCard(parent)
            ui.space(parent, 12)
        }

        // 2-column Bento row: Secondary Continue + Weekly Watch Stats Tile
        val split = ui.row().apply { gravity = Gravity.TOP }
        val second = cards.getOrNull(1)
        if (second != null) {
            val leftTile = ui.column().apply {
                background = ui.shape(ui.surface, 20); elevation = dp(2).toFloat(); clipToOutline = true
                isClickable = true; setOnClickListener { launchPlayer(second.id, second.title, second.subtitle, second.positionMs, null) }
            }
            leftTile.addView(artView(second.artwork, 160, 84, 0, second.title, borderless = true), LinearLayout.LayoutParams(-1, dp(84)))
            val pad = ui.column().apply { setPadding(dp(12), dp(10), dp(12), dp(12)) }
            pad.addView(ui.monoText("MOVIE · ${second.percent}%", 9.5f, ui.accent))
            pad.addView(ui.text(second.title, 14f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            pad.addView(ui.text("${Figures.duration(second.remainingMs / 60_000.0)} left", 11f).apply { setTextColor(ui.muted) })
            leftTile.addView(pad)
            split.addView(leftTile, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(10) })
        }
        val statsTile = ui.column().apply {
            background = ui.shape(ui.surface, 20); elevation = dp(2).toFloat(); setPadding(dp(14), dp(12), dp(14), dp(14))
            isClickable = true; setOnClickListener { statsScreen() }
        }
        statsTile.addView(ui.monoText("THIS WEEK", 9.5f, ui.accent))
        ui.space(statsTile, 2)
        statsTile.addView(ui.text(Figures.duration(home.weekly.watchMs / 60_000.0), 20f, literary = true))
        statsTile.addView(ui.text("${home.weekly.episodesFinished} ep · ${home.weekly.moviesFinished} movies", 11f).apply { setTextColor(ui.muted) })
        ui.space(statsTile, 10)
        // Mini 7-bar activity graphic
        val bars = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.BOTTOM }
        val heights = listOf(16, 30, 12, 38, 24, 42, 18)
        heights.forEachIndexed { idx, h ->
            bars.addView(View(a).apply { background = ui.shape(if (idx % 2 == 1) ui.accent else ui.surfaceHigh, 4) }, LinearLayout.LayoutParams(0, dp(h), 1f).apply { if (idx > 0) marginStart = dp(4) })
        }
        statsTile.addView(bars, LinearLayout.LayoutParams(-1, dp(44)))
        split.addView(statsTile, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(split)
        ui.space(parent, 12)

        // Collections Bento tile
        val colTile = ui.row().apply {
            background = ui.shape(ui.surface, 20); elevation = dp(2).toFloat(); setPadding(dp(14), dp(14), dp(14), dp(14))
            minimumHeight = dp(56); isClickable = true; setOnClickListener { collectionsScreen() }
        }
        val colTxt = ui.column()
        colTxt.addView(ui.monoText("COLLECTIONS", 9.5f, ui.accent))
        colTxt.addView(ui.text("${home.collectionCount} collections · ${home.movieCount} movies · ${home.showCount} shows", 13.5f))
        colTile.addView(colTxt, LinearLayout.LayoutParams(0, -2, 1f))
        colTile.addView(ui.text("›", 20f).apply { setTextColor(ui.muted) })
        parent.addView(colTile)
        ui.space(parent, 12)

        if (home.recentlyAdded.isNotEmpty()) {
            val box = ui.column().apply { background = ui.shape(ui.surface, 20); elevation = dp(2).toFloat(); setPadding(dp(14), dp(12), dp(14), dp(14)) }
            val hdr = ui.topRow()
            hdr.addView(ui.text("Recently Added", 15f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("All ›", 12f).apply { setTextColor(ui.accent); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { moviesScreen() } })
            box.addView(hdr)
            renderPosterStrip(box, home.recentlyAdded, wDp = 96, hDp = 142)
            parent.addView(box)
            ui.space(parent, 12)
        }
        home.rails.forEach { rail ->
            if (rail.items.isEmpty()) return@forEach
            val box = ui.column().apply { background = ui.shape(ui.surface, 20); elevation = dp(2).toFloat(); setPadding(dp(14), dp(12), dp(14), dp(14)) }
            val hdr = ui.topRow()
            hdr.addView(ui.text(rail.title, 15f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("Open ›", 12f).apply { setTextColor(ui.accent); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { collectionDetailScreen(rail.id) } })
            box.addView(hdr)
            renderPosterStrip(box, rail.items, wDp = 96, hDp = 142)
            parent.addView(box)
            ui.space(parent, 12)
        }
    }

    /** 4. KINETIC: Broadcast hardware tape-deck Continue strips + segmented block meters + filterable 2-col 16:9 still grid. */
    private fun renderKineticHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        if (cards.isNotEmpty()) {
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
        } else {
            emptyTheaterCard(parent)
            ui.space(parent, 10)
        }

        // Filter bar: RECENT | PINNED | WK STATS
        val tabRow = ui.row()
        val hasPinned = home.rails.isNotEmpty()
        fun tabBtn(key: String, label: String, onTap: () -> Unit) = ui.button(label, primary = false) { onTap() }.apply {
            textSize = 11f; typeface = ui.mono
            if (kineticTab == key) { backgroundTintList = ColorStateList.valueOf(ui.selected); setTextColor(ui.onSelected) }
        }
        tabRow.addView(tabBtn("recent", "RECENT") { kineticTab = "recent"; parent.removeAllViews(); renderKineticHome(parent, home) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        if (hasPinned) tabRow.addView(tabBtn("pinned", "PINNED") { kineticTab = "pinned"; parent.removeAllViews(); renderKineticHome(parent, home) }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
        tabRow.addView(ui.button("WK: ${Figures.duration(home.weekly.watchMs / 60_000.0)}", primary = false) { statsScreen() }.apply { textSize = 11f; typeface = ui.mono; setTextColor(ui.accent) })
        parent.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(tabRow) })
        ui.space(parent, 10)

        val feedItems = if (kineticTab == "pinned" && hasPinned) home.rails.first().items else home.recentlyAdded
        // 2-column landscape 16:9 still cards
        var i = 0
        while (i < minOf(feedItems.size, 8)) {
            val row = ui.row().apply { gravity = Gravity.TOP }
            for (col in 0..1) {
                val item = feedItems.getOrNull(i + col)
                if (item == null) { row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f).apply { if (col > 0) marginStart = dp(8) }); continue }
                val tile = ui.column().apply {
                    background = cardShape(4); clipToOutline = true; isClickable = true; setOnClickListener { detailScreen(item.id) }
                }
                tile.addView(artView(item.backdrop ?: item.poster, 168, 98, 0, item.title, borderless = true), LinearLayout.LayoutParams(-1, dp(98)))
                val pad = ui.column().apply { setPadding(dp(8), dp(6), dp(8), dp(8)) }
                val meta = listOfNotNull(item.year.takeIf { it > 0 }?.toString(), item.badge.takeIf { it.isNotBlank() }).joinToString(" · ")
                if (meta.isNotBlank()) pad.addView(ui.monoText(meta, 9.5f, ui.accent))
                pad.addView(ui.text(item.title, 12.5f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                tile.addView(pad)
                row.addView(tile, LinearLayout.LayoutParams(0, -2, 1f).apply { if (col > 0) marginStart = dp(8) })
            }
            parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            i += 2
        }
    }

    /** 5. ATMOS: Horizontal peek-carousel of tall 4:5 Continue cards w/ frosted bottom HUD + glass collection banner. */
    private fun renderAtmosHome(parent: LinearLayout, home: VideoClient.Home) {
        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        if (cards.isNotEmpty()) {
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
        } else {
            emptyTheaterCard(parent)
            ui.space(parent, 14)
        }

        val glassBanner = ui.row().apply {
            background = cardShape(20); setPadding(dp(16), dp(14), dp(16), dp(14))
            minimumHeight = dp(56); isClickable = true; setOnClickListener { statsScreen() }
        }
        val gLeft = ui.column()
        gLeft.addView(ui.monoText("THIS WEEK IN THEATER", 9.5f, ui.live))
        gLeft.addView(ui.text("${weeklySummaryText(home)} · ${home.collectionCount} collections", 13.5f))
        glassBanner.addView(gLeft, LinearLayout.LayoutParams(0, -2, 1f))
        glassBanner.addView(ui.text("›", 20f).apply { setTextColor(ui.accent) })
        parent.addView(glassBanner)
        ui.space(parent, 14)

        if (home.recentlyAdded.isNotEmpty()) {
            val hdr = ui.topRow()
            hdr.addView(ui.text("Recently Added", 16f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("All ›", 12f).apply { setTextColor(ui.accent); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { moviesScreen() } })
            parent.addView(hdr)
            renderPosterStrip(parent, home.recentlyAdded, wDp = 104, hDp = 154)
            ui.space(parent, 14)
        }
        home.rails.forEach { rail ->
            if (rail.items.isEmpty()) return@forEach
            val hdr = ui.topRow()
            hdr.addView(ui.text(rail.title, 16f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            hdr.addView(ui.text("Open ›", 12f).apply { setTextColor(ui.accent); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { collectionDetailScreen(rail.id) } })
            parent.addView(hdr)
            renderPosterStrip(parent, rail.items, wDp = 104, hDp = 154)
            ui.space(parent, 14)
        }
    }

    /** 6. LOUNGE: Immediate 2-column side-by-side Continue pair + curated Pinned Collection banner + 2-col rich cards. */
    private fun renderLoungeHome(parent: LinearLayout, home: VideoClient.Home) {
        val hdr = ui.topRow()
        hdr.addView(ui.text("Now Screening", 18f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
        hdr.addView(ui.text("${weeklySummaryText(home)} ›", 12f).apply { setTextColor(ui.gold); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { statsScreen() } })
        parent.addView(hdr)

        val cards = listOfNotNull(home.continueTv, home.continueMovie)
        if (cards.isNotEmpty()) {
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
        } else {
            emptyTheaterCard(parent)
            ui.space(parent, 14)
        }

        // Curated Collections banner
        val firstRail = home.rails.firstOrNull()
        val banner = ui.row().apply {
            background = cardShape(16); setPadding(dp(14), dp(14), dp(14), dp(14)); minimumHeight = dp(60)
            isClickable = true; setOnClickListener { if (firstRail != null) collectionDetailScreen(firstRail.id) else collectionsScreen() }
        }
        val bLeft = ui.column()
        bLeft.addView(ui.monoText(if (firstRail != null) "PINNED COLLECTION" else "COLLECTIONS", 9.5f, ui.gold))
        bLeft.addView(ui.text(firstRail?.title ?: "${home.collectionCount} Collections", 17f, literary = true))
        bLeft.addView(ui.text(if (firstRail != null) "${firstRail.items.size} curated titles ›" else "${home.movieCount} movies · ${home.showCount} shows ›", 12f).apply { setTextColor(ui.muted) })
        banner.addView(bLeft, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(banner)
        ui.space(parent, 14)

        if (home.recentlyAdded.isNotEmpty()) {
            val rHdr = ui.topRow()
            rHdr.addView(ui.text("Recently Added", 18f, literary = true), LinearLayout.LayoutParams(0, -2, 1f))
            rHdr.addView(ui.text("All ${home.movieCount} ›", 12f).apply { setTextColor(ui.accent); minHeight = dp(48); gravity = Gravity.CENTER_VERTICAL; isClickable = true; setOnClickListener { moviesScreen() } })
            parent.addView(rHdr)
            // Rich 2-column Lounge poster grid
            val items = home.recentlyAdded.take(6)
            var idx = 0
            while (idx < items.size) {
                val row = ui.row().apply { gravity = Gravity.TOP }
                for (c in 0..1) {
                    val item = items.getOrNull(idx + c)
                    if (item == null) { row.addView(View(a), LinearLayout.LayoutParams(0, 1, 1f).apply { if (c > 0) marginStart = dp(12) }); continue }
                    val cell = ui.column().apply { isClickable = true; setOnClickListener { detailScreen(item.id) } }
                    val p = artView(item.poster ?: item.backdrop, 160, 224, 10, item.title, borderless = true)
                    if (item.badge.isNotBlank()) p.addView(badgePill(item.badge), FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(6); marginEnd = dp(6) })
                    cell.addView(p, LinearLayout.LayoutParams(-1, dp(224)))
                    ui.space(cell, 5)
                    cell.addView(ui.text(item.title, 15f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                    if (item.year > 0) cell.addView(ui.monoText(item.year.toString(), 10f, ui.gold))
                    row.addView(cell, LinearLayout.LayoutParams(0, -2, 1f).apply { if (c > 0) marginStart = dp(12) })
                }
                parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
                idx += 2
            }
        }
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
        body.addView(ui.text(heading, 28f, literary = true))
        val countLine = ui.text("Loading…", 13f).apply { setTextColor(ui.muted) }
        body.addView(countLine)
        ui.space(body, 10)

        val currentFilter = if (kind == "movie") movieFilter else showFilter
        val currentQuery = if (kind == "movie") movieQuery else showQuery
        val gridHost = ui.column()
        val client = store.client(a.state)

        var pendingSearch: Runnable? = null
        fun fetchList(q: String) {
            val c = client ?: return
            val myGen = generation
            pool.execute {
                val sort = if (currentFilter == "recent") "added" else "title"
                val unwatched = currentFilter == "unwatched"
                val page = runCatching {
                    if (kind == "movie") c.movies(query = q, sort = sort, unwatched = unwatched, limit = 120)
                    else c.shows(query = q, sort = sort, unwatched = unwatched, limit = 120)
                }.getOrNull()
                a.runOnUiThread {
                    if (myGen != generation || a.gone()) return@runOnUiThread
                    if (page == null) { countLine.text = "Could not load $heading."; return@runOnUiThread }
                    countLine.text = "${page.total} ${if (kind == "movie") "movies" else "shows"}"
                    renderPosterGrid(gridHost, page.items)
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
                    pendingSearch?.let { handler.removeCallbacks(it) }
                    val task = Runnable { fetchList(q) }
                    pendingSearch = task
                    handler.postDelayed(task, if (q.isEmpty()) 0L else 250L)
                }
            })
        }
        body.addView(searchBox, LinearLayout.LayoutParams(-1, -2))
        ui.space(body, 10)

        val chips = ui.row()
        listOf("all" to "All", "unwatched" to "Unwatched", "recent" to "Recent").forEachIndexed { idx, (key, label) ->
            val on = currentFilter == key
            val b = ui.button(label, primary = false) {
                if (kind == "movie") movieFilter = key else showFilter = key
                catalogScreen(kind, route, heading)
            }.apply {
                if (on) {
                    backgroundTintList = ColorStateList.valueOf(ui.selected)
                    setTextColor(ui.onSelected)
                    strokeWidth = 0
                }
            }
            chips.addView(b, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(8) })
        }
        body.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        ui.space(body, 12)
        body.addView(gridHost)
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
                ui.space(cell, 5)
                cell.addView(ui.text(item.title, 13f, literary = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                val sub = if (item.year > 0) item.year.toString() else item.subtitle
                if (sub.isNotBlank()) cell.addView(ui.text(sub, 11f).apply { setTextColor(ui.muted); maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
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
            d.versions.firstOrNull()?.label?.takeIf { it.isNotBlank() },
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
                d.versions.firstOrNull()?.label?.takeIf { it.isNotBlank() }?.let { lbl ->
                    hero.addView(ui.monoText(lbl.uppercase(), 10f, ui.onAccent).apply {
                        setBackgroundColor(ui.accent); setPadding(dp(8), dp(4), dp(8), dp(4))
                    }, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { setMargins(0, 0, dp(8), dp(8)) })
                }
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
                    val pills = ui.row().apply { if (ui.style == "stage" || ui.style == "lounge") gravity = Gravity.CENTER }
                    metaParts.take(4).forEachIndexed { idx, part ->
                        pills.addView(ui.monoText(part, 10.5f, if (idx >= 2) ui.liveText else ui.ink).apply {
                            background = ui.shape(ui.surfaceHigh, 10)
                            setPadding(dp(8), dp(4), dp(8), dp(4))
                        }, LinearLayout.LayoutParams(-2, -2).apply { if (idx > 0) marginStart = dp(6) })
                    }
                    headerBlock.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(pills) })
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

        var chosenVersionId = d.versions.firstOrNull()?.id

        if (d.kind == "movie" || d.kind == "episode") {
            val isStarted = !d.place.watched && d.place.positionMs > 10_000L
            val playLabel = if (isStarted) "Resume · ${Figures.duration((d.durationMs - d.place.positionMs).coerceAtLeast(0L) / 60_000.0)} left" else "Play"
            val row = ui.row()
            row.addView(
                ui.button(playLabel, primary = true) {
                    launchPlayer(d.id, d.title, d.showTitle ?: metaParts.firstOrNull().orEmpty(), if (isStarted) d.place.positionMs else 0L, chosenVersionId)
                },
                LinearLayout.LayoutParams(0, -2, 1f),
            )
            if (d.versions.size > 1) {
                row.addView(
                    ui.button(d.versions.first().resolution.ifBlank { "Version" } + " ▾", primary = false) {
                        val labels = d.versions.map { "${it.label} (${it.container.uppercase()})" }.toTypedArray()
                        UnisonDialogBuilder(a).setTitle("Choose version").setItems(labels) { _, which ->
                            chosenVersionId = d.versions[which].id
                        }.show()
                    },
                    LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(8) },
                )
            }
            parent.addView(row)
            ui.space(parent, 8)
            val secRow = ui.row()
            if (isStarted) {
                secRow.addView(
                    ui.button("Start over", primary = false) { launchPlayer(d.id, d.title, d.showTitle.orEmpty(), 0L, chosenVersionId) },
                    LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) },
                )
            }
            val watchToggleLabel = if (d.place.watched) "Mark unwatched" else "Mark watched"
            secRow.addView(ui.button(watchToggleLabel, primary = false) {
                pool.execute {
                    runCatching { client.setWatched(d.id, !d.place.watched) }
                    a.runOnUiThread { if (!a.gone()) detailScreen(d.id) }
                }
            })
            parent.addView(secRow)
        }

        if (d.summary.isNotBlank()) {
            ui.space(parent, 12)
            parent.addView(ui.text(d.summary, 14f).apply { setTextColor(ui.ink) })
        }

        if (d.genres.isNotEmpty()) {
            ui.space(parent, 8)
            parent.addView(ui.text(d.genres.joinToString(" · "), 12f).apply { setTextColor(ui.muted) })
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
