package dev.homescreenreader

import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import java.io.File
import java.util.concurrent.Executors

/**
 * The phone's podcasts UI: the Podcasts sub-view inside Audiobooks (`renderShows`),
 * a show's seasons & episodes screen (`podcastShow:<id>`), the podcast player (`podcastPlayer:<id>`),
 * and Home's shared Listening continue card (`continueCard`).
 */
class PodcastScreens(private val a: MainActivity) {
    val store = PodcastStore.of(a)
    val enabled: Boolean get() = store.enabled

    private val ui get() = a.ui
    private fun dp(n: Int) = a.dp(n)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var generation = 0

    private companion object {
        val pool = Executors.newFixedThreadPool(3) { r -> Thread(r, "podcast-covers").apply { isDaemon = true } }
        val SPEEDS = listOf(0.75f, 0.8f, 1.0f, 1.1f, 1.2f, 1.25f, 1.5f, 1.75f, 2.0f)
    }

    private fun muted(text: String, size: Float = 13f) = ui.text(text, size).apply { setTextColor(ui.muted) }
    private fun clockish(ms: Long) = Figures.duration(ms / 60000.0)
    private fun formatSpeed(v: Float) = if (v == v.toInt().toFloat()) "${v.toInt()}×" else "${"%.2f".format(v).trimEnd('0')}×"

    /** Square show cover slot with background download & local cache under `cacheDir/podcast-covers`. */
    fun coverSlot(showId: String, hasCover: Boolean, title: String, sizeDp: Int, fitHeight: Boolean = false): CoverSlot {
        val slot = CoverSlot(ui, sizeDp, sizeDp, Gravity.TOP, fitHeight).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        slot.showPlaceholder(ui.coverTitle(title, if (sizeDp > 80) 13f else 11f, 8, 10, 4))
        if (!hasCover) return slot
        val file = store.coverFile(showId)
        val px = ui.dp(sizeDp)
        if (file.isFile && file.length() > 0L) {
            pool.execute {
                val bmp = runCatching { coverBitmap(file.path, px) }.getOrNull() ?: return@execute
                a.runOnUiThread { if (!a.gone() && (slot.isAttachedToWindow || slot.parent != null)) slot.showBitmap(bmp) }
            }
            return slot
        }
        val client = Server.client(a.state) ?: return slot
        val gen = generation
        pool.execute {
            if (gen != generation) return@execute
            runCatching {
                file.parentFile?.mkdirs()
                client.download(client.podcastCoverPath(showId), file)
            }
            if (!file.isFile || file.length() == 0L) return@execute
            val bmp = runCatching { coverBitmap(file.path, px) }.getOrNull() ?: return@execute
            a.runOnUiThread { if (!a.gone() && (slot.isAttachedToWindow || slot.parent != null)) slot.showBitmap(bmp) }
        }
        return slot
    }

    // ---- Shows view (rendered inside the Audiobooks tab when audioMode == "podcasts")

    fun renderShows(content: LinearLayout, query: String) {
        generation++
        val all = store.shows()
        val q = query.trim().lowercase()
        val list = if (q.isEmpty()) all else all.filter {
            it.title.lowercase().contains(q) || it.author.lowercase().contains(q)
        }
        ui.space(content, 12)
        if (list.isEmpty()) {
            content.addView(muted(if (q.isEmpty()) "No podcasts found on your server." else "No podcasts matching \"$query\".", 14f))
            return
        }
        val grid = ColumnsLayout(a, dp(140), dp(14), dp(18))
        for (show in list) {
            val tile = ui.column().apply {
                isClickable = true
                isFocusable = true
                ui.remoteFocus(this)
                contentDescription = "Open podcast ${show.title}"
                setOnClickListener { showScreen(show.id) }
            }
            val art = coverSlot(show.id, show.hasCover, show.title, 140).apply {
                elevation = dp(2).toFloat()
            }
            tile.addView(art, LinearLayout.LayoutParams(-1, -2))
            ui.space(tile, 8)
            tile.addView(ui.coverCaption(show.title))
            val unplayed = show.episodeCount - show.playedCount
            val sub = listOfNotNull(
                "${show.episodeCount} ${if (show.episodeCount == 1) "episode" else "episodes"}",
                if ((show.playedCount > 0 || show.inProgressCount > 0) && unplayed > 0) "$unplayed left"
                else if (show.episodeCount > 0 && unplayed == 0) "All played"
                else null,
            ).joinToString("  ·  ")
            tile.addView(ui.dotted(sub, 12f).apply { setTextColor(ui.muted); maxLines = 2 })
            grid.addView(tile)
        }
        content.addView(grid, LinearLayout.LayoutParams(-1, -2))
        ui.space(content, 24)
    }

    // ---- Show detail screen (route: podcastShow:<id>)

    fun showScreen(showId: String) {
        a.arrive("podcastShow:$showId")
        a.leaveBook()
        generation++
        val gen = generation
        val body = a.screen("")
        val cached = store.showDetail(showId)
        a.pageHeader(body, "PODCASTS") { a.onBackPressedDispatcher.onBackPressed() }

        val container = ui.column()
        body.addView(container, LinearLayout.LayoutParams(-1, -2))

        var selectedSeason: String? = null
        var sortOrderOverride: String? = null
        var currentDetail: ServerClient.PodcastShowDetail? = cached

        fun draw(detail: ServerClient.PodcastShowDetail) {
            currentDetail = detail
            val s = detail.show
            container.removeAllViews()
            val seasons = detail.seasons
            if (selectedSeason == null && seasons.size > 1) {
                selectedSeason = s.nextEpisode?.season?.takeIf { it in seasons } ?: seasons.first()
            }
            val sortOrder = sortOrderOverride ?: s.sortOrder

            // Top card: square art beside title, author, counts
            ui.space(container, 10)
            val top = ui.sideBySide(300, gap = 16, stackGap = 12)
            val art = coverSlot(s.id, s.hasCover, s.title, 112).apply { elevation = dp(3).toFloat() }
            top.addView(art, ViewGroup.MarginLayoutParams(dp(112), dp(112)))

            val meta = ui.column()
            meta.addView(ui.text(s.title, 22f, true))
            if (s.author.isNotBlank()) {
                ui.space(meta, 4)
                meta.addView(muted(s.author, 15f))
            }
            ui.space(meta, 6)
            val statsLine = listOfNotNull(
                "${s.episodeCount} ${if (s.episodeCount == 1) "episode" else "episodes"}",
                if (s.playedCount > 0) "${s.playedCount} played" else null,
                if (s.totalDuration > 0) clockish(s.totalDuration) else null,
            ).joinToString("  ·  ")
            meta.addView(ui.dotted(statsLine, 13f).apply { setTextColor(ui.muted); maxLines = 2 })
            if (s.genres.isNotEmpty()) {
                ui.space(meta, 6)
                meta.addView(muted(s.genres.joinToString(" · "), 12f))
            }
            top.addView(meta, ViewGroup.MarginLayoutParams(-1, -2))
            container.addView(top)

            if (s.description.isNotBlank()) {
                ui.space(container, 12)
                var expanded = false
                val desc = ui.text(s.description, 14f).apply {
                    setTextColor(ui.muted)
                    maxLines = 4
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setLineSpacing(dp(3).toFloat(), 1f)
                    isClickable = true
                    isFocusable = true
                    ui.remoteFocus(this)
                    setOnClickListener {
                        expanded = !expanded
                        maxLines = if (expanded) Int.MAX_VALUE else 4
                    }
                }
                container.addView(desc)
            }

            // Primary actions: Play/Resume next episode + Sort order toggle
            ui.space(container, 14)
            val actions = ButtonRow(a, dp(10), equal = true)
            val next = s.nextEpisode
            if (next != null) {
                val playText = if (next.position > 0 && !next.finished) "Continue" else "Play"
                actions.addView(ui.button(playText, true) {
                    openAndPlay(next.id, autoPlay = true)
                }.apply { minHeight = dp(48); contentDescription = "$playText ${next.title}" })
            }
            val sortLabel = if (sortOrder == "asc") "Oldest first" else "Newest first"
            actions.addView(ui.button(sortLabel, false) {
                val nextOrder = if (sortOrder == "asc") "desc" else "asc"
                sortOrderOverride = nextOrder
                draw(detail)
                kotlin.concurrent.thread {
                    runCatching { Server.client(a.state)?.setPodcastSort(showId, nextOrder) }
                }
            }.apply { minHeight = dp(48); contentDescription = "Toggle episode sort order, currently $sortLabel" })
            container.addView(actions, LinearLayout.LayoutParams(-1, -2))

            // Season selector pills when > 1 season
            if (seasons.size > 1) {
                ui.space(container, 14)
                val scroll = HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; isFocusable = false }
                val row = ui.row()
                val opts = listOf("" to "All (${detail.episodes.size})") + seasons.map { it to it }
                val active = selectedSeason ?: ""
                for ((value, label) in opts) {
                    val on = active == value
                    val btn = ui.button(label, on) {
                        selectedSeason = value
                        draw(detail)
                    }.apply {
                        textSize = 12f
                        minimumWidth = dp(48)
                        minHeight = dp(48)
                        setPadding(dp(12), 0, dp(12), 0)
                        setSingleLine(true)
                        contentDescription = "Season filter $label"
                    }
                    row.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                }
                scroll.addView(row)
                container.addView(scroll, LinearLayout.LayoutParams(-1, -2))
            }

            // Episode list
            ui.space(container, 14)
            var eps = if (!selectedSeason.isNullOrEmpty()) detail.episodes.filter { it.season == selectedSeason } else detail.episodes
            if (sortOrder == "desc") eps = eps.reversed()
            for (ep in eps) {
                val row = ui.row().apply {
                    gravity = Gravity.CENTER_VERTICAL
                    background = ui.shape(ui.surface, 12)
                    setPadding(dp(14), dp(12), dp(8), dp(12))
                    minimumHeight = dp(56)
                }
                val info = ui.column().apply {
                    isClickable = true
                    isFocusable = true
                    ui.remoteFocus(this)
                    contentDescription = "Play episode ${ep.title}"
                    setOnClickListener { openAndPlay(ep.id, autoPlay = true) }
                }
                val titleView = ui.text(ep.title, 15f, true).apply {
                    setTextColor(if (ep.finished) ui.muted else ui.heading)
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                info.addView(titleView)
                ui.space(info, 4)
                val pct = if (ep.finished) 100 else if (ep.duration > 0 && ep.position > 0) Figures.percent(ep.position, ep.duration) else 0
                val epNo = ep.episodeNumber?.let { n -> if (n == n.toLong().toDouble()) "#${n.toLong()}" else "#$n" }
                val metaParts = listOfNotNull(
                    if (selectedSeason.isNullOrEmpty() && ep.season.isNotBlank()) ep.season else null,
                    epNo,
                    if (ep.duration > 0) clockish(ep.duration) else null,
                    when {
                        ep.finished -> "Played"
                        ep.position > 0 && ep.duration > 0 -> "$pct%  ·  ${clockish((ep.duration - ep.position).coerceAtLeast(0))} left"
                        else -> null
                    },
                ).joinToString("  ·  ")
                info.addView(ui.dotted(metaParts, 12f).apply { setTextColor(ui.muted); maxLines = 2 })
                if (!ep.finished && pct > 0) {
                    ui.space(info, 6)
                    info.addView(ui.progressBar(pct), LinearLayout.LayoutParams(-1, dp(4)))
                }
                row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))

                // Mark played / unplayed button (48 dp target)
                val markBtn = ui.button(if (ep.finished) "✓" else "○", ep.finished) {
                    val wantPlayed = !ep.finished
                    val reqEpoch = a.identityEpoch
                    val client = Server.client(a.state) ?: return@button
                    kotlin.concurrent.thread {
                        val res = runCatching { client.setPodcastPlayed(ep.id, wantPlayed) }
                        res.onSuccess { p ->
                            if (reqEpoch != a.identityEpoch) return@onSuccess
                            store.noteLocalProgress(
                                s.id, s.title, s.author, ep.id, ep.title, ep.season,
                                p.position, ep.duration, p.finished, s.hasCover, p.updated.takeIf { it > 0 } ?: System.currentTimeMillis(),
                            )
                            val fresh = runCatching { store.refreshShow(client, showId) }.getOrNull()
                            if (reqEpoch == a.identityEpoch) runCatching { store.refresh(client) }
                            a.runOnUiThread {
                                if (!a.gone() && reqEpoch == a.identityEpoch && gen == generation) {
                                    fresh?.let { draw(it) } ?: store.showDetail(showId)?.let { draw(it) }
                                }
                            }
                        }.onFailure {
                            a.runOnUiThread { if (!a.gone() && reqEpoch == a.identityEpoch) a.note("Could not update episode: ${it.message}") }
                        }
                    }
                }.apply {
                    textSize = 15f
                    minWidth = dp(48); minimumWidth = dp(48)
                    minHeight = dp(48); minimumHeight = dp(48)
                    insetTop = 0; insetBottom = 0
                    setPadding(0, 0, 0, 0)
                    cornerRadius = dp(24)
                    contentDescription = if (ep.finished) "Mark ${ep.title} unplayed" else "Mark ${ep.title} played"
                }
                row.addView(markBtn, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(8) })
                container.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            ui.space(container, 24)
        }

        if (cached != null) draw(cached) else {
            ui.space(container, 20)
            container.addView(muted("Loading episodes…", 14f))
        }

        fun fetch(done: () -> Unit = {}) {
            val client = Server.client(a.state) ?: run { done(); return }
            val reqEpoch = a.identityEpoch
            kotlin.concurrent.thread {
                val res = runCatching { store.refreshShow(client, showId) }
                a.runOnUiThread {
                    done()
                    if (a.gone() || reqEpoch != a.identityEpoch || gen != generation) return@runOnUiThread
                    res.onSuccess { draw(it) }.onFailure {
                        if (currentDetail == null) {
                            container.removeAllViews()
                            ui.space(container, 20)
                            container.addView(muted("Could not load podcast: ${it.message}", 14f))
                        }
                    }
                }
            }
        }
        fetch()
        a.onPullToRefresh { done -> fetch(done) }
    }

    private var loadingEpisodeId: String? = null

    /** Fetches fresh episode detail, downloads show cover if needed, starts playback and opens the podcast player. */
    fun openAndPlay(episodeId: String, autoPlay: Boolean = true) {
        val client = Server.client(a.state) ?: run { a.note("Connect to a server first"); return }
        // If already loaded in PlaybackService, open player immediately!
        val active = PlaybackService.playingPodcast()
        if (active?.episodeId == episodeId) {
            if (autoPlay && !PlaybackService.playing()) PlaybackService.sendPodcast(a, "podcast_toggle")
            playerScreen(episodeId)
            return
        }
        if (loadingEpisodeId == episodeId) return
        loadingEpisodeId = episodeId
        val reqEpoch = a.identityEpoch
        kotlin.concurrent.thread {
            val res = runCatching {
                val detail = client.podcastEpisode(episodeId)
                val cover = store.coverFile(detail.episode.showId)
                if (detail.hasCover && !cover.isFile) {
                    runCatching { client.download(client.podcastCoverPath(detail.episode.showId), cover) }
                }
                val startPos = if (detail.place.finished) 0L else detail.place.position
                detail to (if (cover.isFile) cover.path else "") to startPos
            }
            a.runOnUiThread {
                if (loadingEpisodeId == episodeId) loadingEpisodeId = null
                if (a.gone() || reqEpoch != a.identityEpoch || !a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@runOnUiThread
                res.onSuccess { (pair, startPos) ->
                    val (detail, coverPath) = pair
                    PlaybackService.sendPodcast(
                        a, "podcast_play", detail = detail,
                        audioUrl = client.podcastAudioUrl(detail.episode.id),
                        coverPath = coverPath, position = startPos, autoPlay = autoPlay,
                    )
                    playerScreen(detail.episode.id, detail)
                }.onFailure { a.note("Could not start episode: ${it.message}") }
            }
        }
    }

    // ---- Podcast Now Listening screen (route: podcastPlayer:<episodeId>)

    fun playerScreen(episodeId: String, initialDetail: ServerClient.PodcastEpisodeDetail? = null) {
        a.arrive("podcastPlayer:$episodeId")
        a.leaveBook()
        generation++
        val gen = generation
        val body = a.screen("", bars = false)
        val header = ui.topRow()
        header.addView(ui.icon("back", "Back") { a.onBackPressedDispatcher.onBackPressed() })
        val showBtn = ui.text("Podcast", 17f, true).apply {
            setTextColor(ui.accent)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            isClickable = true
            isFocusable = true
            ui.remoteFocus(this)
            background = ui.pressable(0, 8)
        }
        header.addView(showBtn, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(4) })
        body.addView(header)

        val stage = ui.column().apply { gravity = Gravity.CENTER_HORIZONTAL }
        body.addView(stage, LinearLayout.LayoutParams(-1, -2))

        val coverHolder = FrameLayout(a)
        stage.addView(coverHolder, LinearLayout.LayoutParams(dp(220), dp(220)).apply { topMargin = dp(12) })
        ui.space(stage, 18)
        val titleView = ui.text("", 22f, true).apply { gravity = Gravity.CENTER_HORIZONTAL; maxLines = 3 }
        stage.addView(titleView, LinearLayout.LayoutParams(-1, -2))
        ui.space(stage, 4)
        val subView = ui.dotted("", 14f).apply { setTextColor(ui.muted); gravity = Gravity.CENTER_HORIZONTAL; maxLines = 2 }
        stage.addView(subView, LinearLayout.LayoutParams(-1, -2))

        ui.space(stage, 20)
        var dragging = false
        val seekBar = SeekBar(a).apply {
            max = 1000; setPadding(dp(4), 0, dp(4), 0)
            progressTintList = android.content.res.ColorStateList.valueOf(ui.accent)
            thumbTintList = android.content.res.ColorStateList.valueOf(ui.accent)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(ui.line)
            contentDescription = "Episode playback position"
        }
        stage.addView(seekBar, LinearLayout.LayoutParams(-1, dp(48)))
        val timesRow = ui.row().apply { setPadding(seekBar.paddingLeft, 0, seekBar.paddingRight, 0) }
        val elapsedView = muted("0:00", 12f)
        val remainView = muted("−0:00", 12f).apply { gravity = Gravity.END }
        timesRow.addView(elapsedView, LinearLayout.LayoutParams(0, -2, 1f))
        timesRow.addView(remainView, LinearLayout.LayoutParams(0, -2, 1f))
        stage.addView(timesRow, LinearLayout.LayoutParams(-1, -2))

        ui.space(stage, 16)
        val transport = SqueezeRow(a)
        val prevBtn = ui.icon("previous", "Previous episode") {
            PlaybackService.playingPodcast()?.prevEpisodeId?.let { openAndPlay(it, autoPlay = true) }
        }
        val backBtn = ui.button("−15s", false) { PlaybackService.sendPodcast(a, "podcast_back") }.apply {
            minWidth = dp(52); minimumWidth = dp(52); minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0); contentDescription = "Back 15 seconds"
        }
        val playBtn = ImageButton(a).apply {
            background = ui.pressable(ui.accent, 36)
            setImageDrawable(BookishIcon("play", ui.onAccent))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(dp(20), dp(20), dp(20), dp(20))
            isFocusable = true
            ui.remoteFocus(this)
            contentDescription = "Play or pause"
            setOnClickListener { PlaybackService.sendPodcast(a, "podcast_toggle") }
        }
        val fwdBtn = ui.button("+30s", false) { PlaybackService.sendPodcast(a, "podcast_forward") }.apply {
            minWidth = dp(52); minimumWidth = dp(52); minHeight = dp(48); setPadding(dp(12), 0, dp(12), 0); contentDescription = "Forward 30 seconds"
        }
        val nextBtn = ui.icon("next", "Next episode") {
            PlaybackService.playingPodcast()?.nextEpisodeId?.let { openAndPlay(it, autoPlay = true) }
        }
        transport.addView(prevBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        transport.addView(backBtn, LinearLayout.LayoutParams(-2, dp(48)))
        transport.addView(playBtn, LinearLayout.LayoutParams(dp(72), dp(72)).apply { marginStart = dp(14); marginEnd = dp(14) })
        transport.addView(fwdBtn, LinearLayout.LayoutParams(-2, dp(48)))
        transport.addView(nextBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        stage.addView(transport, LinearLayout.LayoutParams(-1, -2))

        ui.space(stage, 18)
        val extras = ButtonRow(a, dp(10), equal = true)
        val speedBtn = ui.button(formatSpeed(a.state.podcastSpeed), false) {
            val cur = a.state.podcastSpeed
            val idx = SPEEDS.indexOfFirst { kotlin.math.abs(it - cur) < 0.02f }
            val nextSpeed = SPEEDS[(idx + 1) % SPEEDS.size]
            a.state.podcastSpeed = nextSpeed
            PlaybackService.sendPodcast(a, "podcast_speed")
        }.apply { minHeight = dp(48); contentDescription = "Change playback speed" }
        val sleepBtn = ui.button("Sleep", false) {
            val labels = arrayOf("Off", "15 minutes", "30 minutes", "45 minutes", "60 minutes", "End of episode")
            val mins = longArrayOf(0L, 15L, 30L, 45L, 60L, -1L)
            UnisonDialogBuilder(a).setTitle("Sleep timer").setItems(labels) { _, which ->
                PlaybackService.sendPodcast(a, "podcast_sleep", minutes = mins[which])
            }.show()
        }.apply { minHeight = dp(48); contentDescription = "Sleep timer" }
        extras.addView(speedBtn)
        extras.addView(sleepBtn)
        stage.addView(extras, LinearLayout.LayoutParams(-1, -2))
        ui.space(stage, 24)

        var shownCoverShowId: String? = null
        fun bindPodcast(pod: PlaybackService.PodcastPlayback) {
            titleView.text = pod.episodeTitle
            subView.text = listOf(pod.showTitle, pod.season, pod.showAuthor).filter { it.isNotBlank() }.joinToString("  ·  ")
            showBtn.text = pod.showTitle
            showBtn.setOnClickListener { showScreen(pod.showId) }
            prevBtn.isEnabled = pod.prevEpisodeId != null
            prevBtn.alpha = if (pod.prevEpisodeId != null) 1f else 0.35f
            nextBtn.isEnabled = pod.nextEpisodeId != null
            nextBtn.alpha = if (pod.nextEpisodeId != null) 1f else 0.35f
            if (shownCoverShowId != pod.showId) {
                shownCoverShowId = pod.showId
                coverHolder.removeAllViews()
                coverHolder.addView(coverSlot(pod.showId, pod.hasCover, pod.showTitle, 220, fitHeight = true), FrameLayout.LayoutParams(-1, -1))
            }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = PlaybackService.podcastDuration()
                    if (dur > 0) {
                        val pos = dur * progress / 1000L
                        elapsedView.text = Alignment.clock(pos)
                        remainView.text = "-" + Alignment.clock((dur - pos).coerceAtLeast(0L))
                    }
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { dragging = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                val dur = PlaybackService.podcastDuration()
                if (dur > 0 && sb != null) PlaybackService.sendPodcast(a, "podcast_seek", position = dur * sb.progress / 1000L)
            }
        })

        val ticker = object : Runnable {
            override fun run() {
                if (a.gone() || gen != generation) return
                PlaybackService.takeFailure()?.let { a.note(it) }
                PlaybackService.pendingPodcastConflict()?.let { a.askPodcastConflict(it) }
                val pod = PlaybackService.playingPodcast()
                if (pod != null) {
                    bindPodcast(pod)
                    val pos = PlaybackService.podcastPosition()
                    val dur = PlaybackService.podcastDuration()
                    if (!dragging) {
                        elapsedView.text = Alignment.clock(pos)
                        remainView.text = if (dur > 0) "-" + Alignment.clock((dur - pos).coerceAtLeast(0L)) else ""
                        seekBar.progress = if (dur > 0) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
                    }
                    val playing = PlaybackService.playing()
                    val starting = PlaybackService.podcastStarting(pod.episodeId)
                    val face = if (playing) "pause" else if (starting) "starting" else "play"
                    if (playBtn.tag != face) {
                        playBtn.tag = face
                        playBtn.setImageDrawable(BookishIcon(if (face == "play") "play" else "pause", ui.onAccent))
                        playBtn.foreground = if (face == "starting") BookishRing(ui.onAccent, dp(4), dp(2).toFloat()) else null
                        playBtn.contentDescription = if (face == "play") "Play episode" else "Pause episode"
                    }
                    speedBtn.text = formatSpeed(a.state.podcastSpeed)
                    val sl = PlaybackService.sleepLeft()
                    sleepBtn.text = if (sl > 0) "Sleep · ${Alignment.clock(sl)}" else "Sleep"
                }
                mainHandler.postDelayed(this, 500)
            }
        }
        stage.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { mainHandler.removeCallbacks(ticker); mainHandler.post(ticker) }
            override fun onViewDetachedFromWindow(v: View) { mainHandler.removeCallbacks(ticker) }
        })
        if (initialDetail != null) {
            val ep = initialDetail.episode
            bindPodcast(
                PlaybackService.PodcastPlayback(
                    episodeId = ep.id, showId = ep.showId, showTitle = initialDetail.showTitle, showAuthor = initialDetail.showAuthor,
                    episodeTitle = ep.title, season = ep.season, audioUrl = "", coverPath = "",
                    duration = ep.duration, hasCover = initialDetail.hasCover, nextEpisodeId = initialDetail.next, prevEpisodeId = initialDetail.previous,
                ),
            )
        }
        PlaybackService.playingPodcast()?.let { bindPodcast(it) }
        mainHandler.post(ticker)
        if (PlaybackService.playingPodcast() == null && initialDetail == null) {
            val reqEpoch = a.identityEpoch
            val client = Server.client(a.state)
            if (client != null) kotlin.concurrent.thread {
                // Opened directly from a saved route after process restart: load episode metadata without auto-playing.
                val res = runCatching {
                    val detail = client.podcastEpisode(episodeId)
                    val cover = store.coverFile(detail.episode.showId)
                    if (detail.hasCover && !cover.isFile) runCatching { client.download(client.podcastCoverPath(detail.episode.showId), cover) }
                    detail to (if (cover.isFile) cover.path else "")
                }
                a.runOnUiThread {
                    if (a.gone() || gen != generation || reqEpoch != a.identityEpoch || !a.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return@runOnUiThread
                    res.onSuccess { (detail, coverPath) ->
                        val startPos = if (detail.place.finished) 0L else detail.place.position
                        PlaybackService.sendPodcast(
                            a, "podcast_play", detail = detail,
                            audioUrl = client.podcastAudioUrl(detail.episode.id),
                            coverPath = coverPath, position = startPos, autoPlay = false,
                        )
                    }
                }
            }
        }
    }

    // ---- Home Continue card (shares Listening slot with audiobooks)

    fun continueOffer(): ServerClient.PodcastContinueItem? {
        if (!enabled) return null
        val fromContinue = a.state.continueAnswer?.let { runCatching { ServerClient.continuePodcast(it) }.getOrNull() }
        val fromStore = store.continueOffer()
        return when {
            fromContinue == null -> fromStore
            fromStore == null -> fromContinue
            fromStore.updated >= fromContinue.updated -> fromStore
            else -> fromContinue
        }
    }

    fun continueCard(content: LinearLayout, item: ServerClient.PodcastContinueItem) {
        val cover = coverSlot(item.showId, item.hasCover, item.showTitle, if (BuildConfig.TV_BUILD) 76 else 320, fitHeight = true).apply {
            elevation = dp(3).toFloat()
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = "Open ${item.showTitle}"
            setOnClickListener { showScreen(item.showId) }
        }
        val under = listOf(item.showTitle, item.season).filter { it.isNotBlank() }.joinToString("\n")
        val rem = if (item.duration > 0) clockish((item.duration - item.position).coerceAtLeast(0L)) else ""
        val figText = if (item.upNext) {
            listOfNotNull("Up next", rem.takeIf { it.isNotBlank() }).joinToString("  ·  ")
        } else {
            listOfNotNull("${item.percent}%", rem.takeIf { it.isNotBlank() }?.let { "$it left" }).joinToString("  ·  ")
        }
        val figures = ui.dotted(figText, 12f).apply { setTextColor(ui.muted); maxLines = 2 }
        val btnText = if (item.upNext) "Play next" else "Continue listening"
        val button = ui.cardButton(btnText, true, "$btnText: ${item.episodeTitle}") {
            openAndPlay(item.episodeId, autoPlay = true)
        }
        ui.addContinueCard(content, cover, "LISTENING", item.episodeTitle, under, item.percent, figures, button)
    }
}
