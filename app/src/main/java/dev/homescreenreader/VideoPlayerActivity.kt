package dev.homescreenreader

import android.app.PictureInPictureParams
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Full-screen Cinema Player backed by Media3 ExoPlayer (Direct Play HTTP Range + HLS).
 * Includes Skip Intro/Credits pills, Up Next countdown, Playback Info diagnostics,
 * audio/subtitle/quality/speed sheets, edge brightness/volume swipes, double-tap ±10 s,
 * press-and-hold 2x speed, lock screen, PiP, and Unison's `?base=` 409 conflict sync.
 */
@OptIn(UnstableApi::class)
class VideoPlayerActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_ITEM_ID = "video.itemId"
        const val EXTRA_TITLE = "video.title"
        const val EXTRA_SUBTITLE = "video.subtitle"
        const val EXTRA_START_MS = "video.startMs"
        const val EXTRA_VERSION_ID = "video.versionId"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "video-player-io").apply { isDaemon = true } }
    private lateinit var state: ReadingState
    private lateinit var store: VideoStore
    private lateinit var client: VideoClient

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var chromeLayer: FrameLayout
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var playPauseBtn: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var timeElapsed: TextView
    private lateinit var timeRemaining: TextView
    private lateinit var skipPill: TextView
    private lateinit var feedbackPill: TextView
    private lateinit var upNextBox: LinearLayout
    private lateinit var upNextTitle: TextView
    private lateinit var upNextCountdown: TextView
    private lateinit var lockBtn: TextView

    private var currentItemId = ""
    private var currentTitle = ""
    private var currentSubtitle = ""
    private var currentVersionId: String? = null
    private var currentQuality = "original"
    private var currentAudioId: String? = null
    private var currentSubId: String? = null
    private var currentSpeed = 1.0f
    private var session: VideoClient.Playback? = null
    private var lastServerUpdated: Long = 0L
    private var lastSavedPosMs: Long = 0L
    private var lastHeartbeatAt: Long = 0L
    private var controlsVisible = true
    private var locked = false
    private var scrubbing = false
    private var upNextDismissed = false
    private var upNextRemainingSec = 10
    private var holding2x = false
    private var conflictOpen = false

    private val hideChromeRunnable = Runnable { setChromeVisible(false) }
    private val tickRunnable = object : Runnable {
        override fun run() {
            updateHud()
            handler.postDelayed(this, 500L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        enterImmersive()

        state = ReadingState(this)
        store = VideoStore.of(this)
        val c = store.client(state)
        if (c == null) { finish(); return }
        client = c

        currentItemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        currentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        currentVersionId = intent.getStringExtra(EXTRA_VERSION_ID)
        val startMs = intent.getLongExtra(EXTRA_START_MS, 0L)
        if (currentItemId.isBlank()) { finish(); return }

        setContentView(buildUi())
        loadPlayback(currentItemId, currentTitle, currentSubtitle, startMs)
        handler.post(tickRunnable)
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    private fun enterImmersive() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }

        playerView = PlayerView(this).apply {
            useController = false
            setBackgroundColor(Color.BLACK)
        }
        root.addView(playerView, FrameLayout.LayoutParams(-1, -1))

        // Gesture capture layer sits behind interactive chrome
        val gestureLayer = buildGestureLayer()
        root.addView(gestureLayer, FrameLayout.LayoutParams(-1, -1))

        loadingSpinner = ProgressBar(this).apply { visibility = View.VISIBLE }
        root.addView(loadingSpinner, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))

        feedbackPill = TextView(this).apply {
            visibility = View.GONE
            setTextColor(0xFFF3EEDF.toInt())
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = pillBg(0xCC0B2231.toInt(), 0x44FFFFFF)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        root.addView(feedbackPill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(28) })

        // Interactive chrome overlay
        chromeLayer = FrameLayout(this)

        // Top bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC000000.toInt(), 0x00000000))
            setPadding(dp(16), dp(14), dp(16), dp(20))
        }
        topBar.addView(actionPill("‹ Back") { finish() })
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), 0) }
        titleView = TextView(this).apply { text = currentTitle; setTextColor(0xFFF3EEDF.toInt()); textSize = 16f; typeface = Typeface.SERIF; maxLines = 1 }
        subtitleView = TextView(this).apply { text = currentSubtitle; setTextColor(0xFFA6B4BE.toInt()); textSize = 12f; maxLines = 1 }
        titles.addView(titleView)
        titles.addView(subtitleView)
        topBar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))

        lockBtn = actionPill("Lock") { toggleLock() }
        topBar.addView(lockBtn, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        topBar.addView(actionPill("PiP") { enterPip() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        topBar.addView(actionPill("Info") { showPlaybackInfoDialog() })
        chromeLayer.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        // Center transport row
        val centerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        centerRow.addView(circleTransport("-10s", 52) { seekRelative(-10_000L) })
        playPauseBtn = circleTransport("❚❚", 64, primary = true) { togglePlayPause() }
        centerRow.addView(playPauseBtn, LinearLayout.LayoutParams(dp(64), dp(64)).apply { marginStart = dp(28); marginEnd = dp(28) })
        centerRow.addView(circleTransport("+10s", 52) { seekRelative(10_000L) })
        chromeLayer.addView(centerRow, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))

        // Bottom bar
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xDD000000.toInt(), 0x00000000))
            setPadding(dp(18), dp(22), dp(18), dp(14))
        }
        val scrubRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timeElapsed = TextView(this).apply { text = "00:00"; setTextColor(0xFFA6B4BE.toInt()); textSize = 12f }
        timeRemaining = TextView(this).apply { text = "-00:00"; setTextColor(0xFFA6B4BE.toInt()); textSize = 12f }
        seekBar = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = effectiveDurationMs()
                        val target = (dur * progress) / 1000L
                        timeElapsed.text = fmtClock(target)
                        timeRemaining.text = "-${fmtClock((dur - target).coerceAtLeast(0L))}"
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { scrubbing = true; handler.removeCallbacks(hideChromeRunnable) }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    scrubbing = false
                    val dur = effectiveDurationMs()
                    val target = (dur * (sb?.progress ?: 0)) / 1000L
                    player?.seekTo(target)
                    scheduleHideChrome()
                }
            })
        }
        scrubRow.addView(timeElapsed)
        scrubRow.addView(seekBar, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10); marginEnd = dp(10) })
        scrubRow.addView(timeRemaining)
        bottomBar.addView(scrubRow)

        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, 0) }
        actionRow.addView(actionPill("Audio & Subs") { showTracksDialog() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actionRow.addView(actionPill("Quality") { showQualityDialog() }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
        actionRow.addView(actionPill("Speed") { showSpeedDialog() })
        bottomBar.addView(actionRow)
        chromeLayer.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        root.addView(chromeLayer, FrameLayout.LayoutParams(-1, -1))

        // Floating Skip Intro / Skip Credits pill
        skipPill = TextView(this).apply {
            visibility = View.GONE
            text = "Skip Intro ›"
            setTextColor(0xFFF3EEDF.toInt())
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = pillBg(0xE60B2231.toInt(), 0x885FD3D6.toInt())
            setPadding(dp(18), dp(11), dp(18), dp(11))
            minHeight = dp(48)
            gravity = Gravity.CENTER
            isClickable = true
        }
        root.addView(skipPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(88); marginEnd = dp(20) })

        // Netflix-style Up Next overlay card
        upNextBox = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xF00F2D40.toInt(), 0xFF1E4056.toInt())
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        upNextCountdown = TextView(this).apply { setTextColor(0xFF5FD3D6.toInt()); textSize = 11f; text = "UP NEXT" }
        upNextTitle = TextView(this).apply { setTextColor(0xFFF3EEDF.toInt()); textSize = 16f; typeface = Typeface.SERIF }
        val upBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        upBtns.addView(
            TextView(this).apply {
                text = "Play Next"
                setTextColor(0xFF062F47.toInt())
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                background = pillBg(0xFF00B7BC.toInt(), 0xFF00B7BC.toInt())
                setPadding(dp(16), dp(10), dp(16), dp(10))
                minHeight = dp(44)
                gravity = Gravity.CENTER
                isClickable = true
                setOnClickListener { playNextEpisodeNow() }
            },
            LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) },
        )
        upBtns.addView(actionPill("Watch Credits") { upNextDismissed = true; upNextBox.visibility = View.GONE })
        upNextBox.addView(upNextCountdown)
        upNextBox.addView(upNextTitle)
        upNextBox.addView(upBtns)
        root.addView(upNextBox, FrameLayout.LayoutParams(dp(300), -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(24); marginEnd = dp(20) })

        return root
    }

    private fun buildGestureLayer(): View {
        var downX = 0f
        var downY = 0f
        var draggingEdge = 0 // -1 brightness, +1 volume
        var startBrightness = 0.5f
        var startVol = 0
        val audioMgr = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (locked) {
                    lockBtn.visibility = View.VISIBLE
                    chromeLayer.visibility = View.VISIBLE
                    scheduleHideChrome()
                } else {
                    setChromeVisible(!controlsVisible)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (locked) return true
                val w = playerView.width.coerceAtLeast(1)
                if (e.x < w * 0.35f) {
                    seekRelative(-10_000L); showFeedback("-10s")
                } else if (e.x > w * 0.65f) {
                    seekRelative(10_000L); showFeedback("+10s")
                } else {
                    togglePlayPause()
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                if (locked) return
                holding2x = true
                player?.playbackParameters = PlaybackParameters(2.0f)
                showFeedback("2× speed >>", persistent = true)
            }
        })

        return View(this).apply {
            setOnTouchListener { v, ev ->
                detector.onTouchEvent(ev)
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = ev.x; downY = ev.y; draggingEdge = 0
                        startBrightness = window.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
                        startVol = audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!locked && !holding2x) {
                            val dy = downY - ev.y
                            val dx = abs(ev.x - downX)
                            if (draggingEdge == 0 && abs(dy) > dp(24) && abs(dy) > dx * 1.5f) {
                                draggingEdge = if (downX < v.width * 0.35f) -1 else if (downX > v.width * 0.65f) 1 else 0
                            }
                            if (draggingEdge == -1) {
                                val next = (startBrightness + dy / (v.height * 0.7f)).coerceIn(0.05f, 1.0f)
                                window.attributes = window.attributes.apply { screenBrightness = next }
                                showFeedback("Brightness ${(next * 100).toInt()}%")
                            } else if (draggingEdge == 1) {
                                val next = (startVol + (dy / (v.height * 0.6f) * maxVol).toInt()).coerceIn(0, maxVol)
                                audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
                                showFeedback("Volume ${(next * 100) / maxVol}%")
                            }
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (holding2x) {
                            holding2x = false
                            player?.playbackParameters = PlaybackParameters(currentSpeed)
                            feedbackPill.visibility = View.GONE
                        }
                        draggingEdge = 0
                    }
                }
                true
            }
        }
    }

    private fun loadPlayback(itemId: String, title: String, subtitle: String, startMs: Long) {
        currentItemId = itemId
        currentTitle = title
        currentSubtitle = subtitle
        upNextDismissed = false
        upNextRemainingSec = 10
        upNextBox.visibility = View.GONE
        titleView.text = title
        subtitleView.text = subtitle
        loadingSpinner.visibility = View.VISIBLE

        val priorSid = session?.sessionId
        io.execute {
            if (priorSid != null) runCatching { client.closeSession(priorSid) }
            val pb = runCatching {
                client.openPlayback(itemId, currentVersionId, currentAudioId, currentSubId, currentQuality, startMs)
            }.getOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (pb == null) {
                    loadingSpinner.visibility = View.GONE
                    UnisonDialogBuilder(this).setTitle("Playback unavailable").setMessage("Could not start playback from your server.")
                        .setPositiveButton("Close") { _, _ -> finish() }.show()
                    return@runOnUiThread
                }
                session = pb
                subtitleView.text = listOfNotNull(subtitle.takeIf { it.isNotBlank() }, if (pb.mode == "direct") "Direct Play" else "Transcode").joinToString(" · ")
                startExoPlayer(pb, startMs)
            }
        }
    }

    private fun startExoPlayer(pb: VideoClient.Playback, startMs: Long) {
        player?.release()
        val httpFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${client.token}", "X-Device" to client.deviceId))
            .setAllowCrossProtocolRedirects(true)

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()

        val mediaBuilder = MediaItem.Builder()
            .setUri(Uri.parse(client.absoluteUrl(pb.streamUrl)))
            .setMimeType(if (pb.mode == "transcode") MimeTypes.APPLICATION_M3U8 else pb.mimeType)

        // Attach external raw subtitles (SRT -> WebVTT from Unison server)
        val subConfigs = pb.subtitleTracks.mapNotNull { t ->
            val ext = t.externalUrl ?: return@mapNotNull null
            val chosen = t.id == pb.selectedSubtitleId
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(client.absoluteUrl(ext)))
                .setMimeType(if (t.codec.equals("ass", true) || t.codec.equals("ssa", true)) MimeTypes.TEXT_SSA else MimeTypes.TEXT_VTT)
                .setLanguage(t.language.ifBlank { "und" })
                .setLabel(t.title.ifBlank { t.language.ifBlank { "Subtitles" } })
                .setSelectionFlags(if (chosen) C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED else 0)
                .build()
        }
        if (subConfigs.isNotEmpty()) mediaBuilder.setSubtitleConfigurations(subConfigs)

        // Honor Plex's selected/default subtitle immediately on startup (or disable when explicitly "off").
        val chosenSubTrack = pb.subtitleTracks.firstOrNull { it.id == pb.selectedSubtitleId }
        val trackParams = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, pb.selectedSubtitleId == null)
        if (chosenSubTrack != null && chosenSubTrack.language.isNotBlank()) {
            trackParams.setPreferredTextLanguage(chosenSubTrack.language)
        }
        exo.trackSelectionParameters = trackParams.build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                loadingSpinner.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_ENDED) {
                    saveProgressNow(force = true)
                    if (pb.nextEpisode != null && store.userPrefs.autoNextEpisode && !upNextDismissed) {
                        playNextEpisodeNow()
                    }
                }
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playPauseBtn.text = if (isPlaying) "❚❚" else "▶"
                if (!isPlaying) saveProgressNow(force = false)
            }
            override fun onPlayerError(error: PlaybackException) {
                // Automatic graceful fallback: if Direct Play fails on an exotic codec, retry via server transcode.
                if (pb.mode == "direct" && currentQuality == "original") {
                    currentQuality = "1080p"
                    showFeedback("Switching to transcoded stream…")
                    loadPlayback(currentItemId, currentTitle, currentSubtitle, exo.currentPosition.coerceAtLeast(startMs))
                } else {
                    showFeedback("Playback error: ${error.errorCodeName}")
                }
            }
        })

        player = exo
        playerView.player = exo
        exo.setMediaItem(mediaBuilder.build())
        exo.playbackParameters = PlaybackParameters(currentSpeed)
        exo.prepare()
        if (startMs > 0 && pb.mode == "direct") exo.seekTo(startMs)
        exo.playWhenReady = true
        scheduleHideChrome()
    }

    private fun updateHud() {
        val exo = player ?: return
        val pb = session ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = effectiveDurationMs()

        if (!scrubbing && dur > 0) {
            seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            timeElapsed.text = fmtClock(pos)
            timeRemaining.text = "-${fmtClock((dur - pos).coerceAtLeast(0L))}"
        }

        // Skip Intro / Skip Credits pill
        val activeMarker = pb.markers.firstOrNull { pos in it.startMs..it.endMs && (it.type == "intro" || it.type == "credits") }
        if (activeMarker != null && !locked) {
            if (activeMarker.type == "intro" && store.userPrefs.autoSkipIntro) {
                exo.seekTo(activeMarker.endMs)
                showFeedback("Skipped intro")
            } else if (activeMarker.type == "credits" && pb.nextEpisode != null && !upNextDismissed) {
                showUpNext(pb.nextEpisode)
            } else {
                skipPill.text = if (activeMarker.type == "intro") "Skip Intro ›" else "Skip Credits ›"
                skipPill.visibility = View.VISIBLE
                skipPill.setOnClickListener { exo.seekTo(activeMarker.endMs); skipPill.visibility = View.GONE }
            }
        } else {
            skipPill.visibility = View.GONE
            if (pb.nextEpisode != null && dur > 20_000L && dur - pos in 1..15_000L && !upNextDismissed) {
                showUpNext(pb.nextEpisode)
            }
        }

        // Periodic 20 s heartbeat & progress save
        val now = System.currentTimeMillis()
        if (exo.isPlaying && now - lastHeartbeatAt >= 20_000L) {
            lastHeartbeatAt = now
            val sid = pb.sessionId
            io.execute { runCatching { client.heartbeat(sid, pos, dur, "playing") } }
            saveProgressNow(force = false)
        }
    }

    private fun showUpNext(next: VideoClient.Episode) {
        if (upNextBox.visibility != View.VISIBLE) {
            upNextTitle.text = "${next.episodeNum}. ${next.title}"
            upNextBox.visibility = View.VISIBLE
        }
        upNextCountdown.text = "UP NEXT · S${next.seasonNum} E${next.episodeNum}"
    }

    private fun playNextEpisodeNow() {
        val next = session?.nextEpisode ?: return
        saveProgressNow(force = true)
        loadPlayback(next.id, "${next.showTitle} · S${next.seasonNum} E${next.episodeNum}", next.title, 0L)
    }

    private fun saveProgressNow(force: Boolean) {
        val exo = player ?: return
        val pos = exo.currentPosition.coerceAtLeast(0L)
        val dur = effectiveDurationMs()
        if (!force && abs(pos - lastSavedPosMs) < 3_000L) return
        lastSavedPosMs = pos
        val itemId = currentItemId
        val base = if (force) null else lastServerUpdated.takeIf { it > 0L }
        io.execute {
            when (val res = runCatching { client.savePosition(itemId, pos, dur, base) }.getOrNull()) {
                is VideoClient.SaveResult.Saved -> lastServerUpdated = res.place.updated
                is VideoClient.SaveResult.Conflict -> {
                    val diff = abs(res.remote.positionMs - pos)
                    if (diff > 120_000L && !conflictOpen) {
                        conflictOpen = true
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            player?.pause()
                            val where = if (res.remote.deviceName.isNotBlank()) " on ${res.remote.deviceName}" else ""
                            UnisonDialogBuilder(this)
                                .setTitle("Two places in $currentTitle")
                                .setMessage("Another device$where is at ${fmtClock(res.remote.positionMs)}. This device is at ${fmtClock(pos)}.")
                                .setPositiveButton("Go there") { _, _ ->
                                    conflictOpen = false
                                    lastServerUpdated = res.remote.updated
                                    player?.seekTo(res.remote.positionMs)
                                    player?.play()
                                }
                                .setNegativeButton("Stay here") { _, _ ->
                                    conflictOpen = false
                                    lastServerUpdated = res.remote.updated
                                    saveProgressNow(force = true)
                                    player?.play()
                                }
                                .setOnDismissListener { conflictOpen = false }
                                .show()
                        }
                    } else {
                        lastServerUpdated = res.remote.updated
                    }
                }
                null -> Unit
            }
        }
    }

    private fun showTracksDialog() {
        val pb = session ?: return
        val options = ArrayList<Pair<String, () -> Unit>>()
        pb.audioTracks.forEach { a ->
            val mark = if (a.id == (currentAudioId ?: pb.selectedAudioId)) "✓ " else ""
            options.add("${mark}Audio: ${a.title.ifBlank { a.language.ifBlank { a.codec } }}" to {
                currentAudioId = a.id
                loadPlayback(currentItemId, currentTitle, currentSubtitle, player?.currentPosition ?: 0L)
            })
        }
        options.add("${if (currentSubId == "off") "✓ " else ""}Subtitles: Off" to {
            currentSubId = "off"
            loadPlayback(currentItemId, currentTitle, currentSubtitle, player?.currentPosition ?: 0L)
        })
        pb.subtitleTracks.forEach { s ->
            val mark = if (s.id == (currentSubId ?: pb.selectedSubtitleId)) "✓ " else ""
            options.add("${mark}Subtitles: ${s.title.ifBlank { s.language.ifBlank { s.codec } }}" to {
                currentSubId = s.id
                loadPlayback(currentItemId, currentTitle, currentSubtitle, player?.currentPosition ?: 0L)
            })
        }
        UnisonDialogBuilder(this).setTitle("Audio & Subtitles")
            .setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }.show()
    }

    private fun showQualityDialog() {
        val choices = listOf("original" to "Original (Direct Play)", "1080p" to "1080p · 8 Mbps", "720p" to "720p · 4 Mbps", "480p" to "480p · 1.5 Mbps")
        val labels = choices.map { (k, v) -> (if (k == currentQuality) "✓ " else "") + v }.toTypedArray()
        UnisonDialogBuilder(this).setTitle("Stream Quality").setItems(labels) { _, which ->
            currentQuality = choices[which].first
            loadPlayback(currentItemId, currentTitle, currentSubtitle, player?.currentPosition ?: 0L)
        }.show()
    }

    private fun showSpeedDialog() {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { s -> (if (s == currentSpeed) "✓ " else "") + "${s}×" }.toTypedArray()
        UnisonDialogBuilder(this).setTitle("Playback Speed").setItems(labels) { _, which ->
            currentSpeed = speeds[which]
            player?.playbackParameters = PlaybackParameters(currentSpeed)
            showFeedback("${currentSpeed}×")
        }.show()
    }

    private fun showPlaybackInfoDialog() {
        val info = session?.info ?: return
        val lines = listOf(
            "Mode: ${if (info.mode == "direct") "Direct Play" else "Transcode (${info.backend})"}",
            "Reason: ${info.reason}",
            "Container: ${info.container.uppercase()}",
            "Video: ${info.videoCodec.uppercase()} · ${info.resolution}${if (info.hdr.isNotBlank()) " · ${info.hdr}" else ""}",
            "Audio: ${info.audioCodec.uppercase()} (${info.audioChannels} ch)",
            "Subtitles: ${info.subtitleMode}",
            if (info.bitrateKbps > 0) "Bitrate: ${"%.2f".format(info.bitrateKbps / 1000.0)} Mbps" else "Bitrate: —",
        ).joinToString("\n")
        UnisonDialogBuilder(this).setTitle("Playback Info").setMessage(lines).setPositiveButton("Close", null).show()
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (exo.isPlaying) exo.pause() else exo.play()
        scheduleHideChrome()
    }

    private fun seekRelative(deltaMs: Long) {
        val exo = player ?: return
        val dur = effectiveDurationMs()
        val next = (exo.currentPosition + deltaMs).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
        exo.seekTo(next)
        scheduleHideChrome()
    }

    private fun toggleLock() {
        locked = !locked
        lockBtn.text = if (locked) "Unlock" else "Lock"
        showFeedback(if (locked) "Screen locked" else "Unlocked")
        if (locked) setChromeVisible(false)
    }

    private fun enterPip() {
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
        enterPictureInPictureMode(params)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        chromeLayer.visibility = if (isInPictureInPictureMode) View.GONE else if (controlsVisible) View.VISIBLE else View.GONE
        skipPill.visibility = View.GONE
        upNextBox.visibility = View.GONE
    }

    private fun setChromeVisible(show: Boolean) {
        controlsVisible = show
        chromeLayer.visibility = if (show) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideChromeRunnable)
        if (show) scheduleHideChrome()
    }

    private fun scheduleHideChrome() {
        handler.removeCallbacks(hideChromeRunnable)
        handler.postDelayed(hideChromeRunnable, 3_500L)
    }

    private fun showFeedback(msg: String, persistent: Boolean = false) {
        feedbackPill.text = msg
        feedbackPill.visibility = View.VISIBLE
        if (!persistent) {
            handler.removeCallbacksAndMessages("fb")
            handler.postDelayed({ if (!holding2x) feedbackPill.visibility = View.GONE }, 900L)
        }
    }

    private fun effectiveDurationMs(): Long {
        val pDur = player?.duration ?: C.TIME_UNSET
        return if (pDur != C.TIME_UNSET && pDur > 0) pDur else session?.durationMs ?: 0L
    }

    private fun fmtClock(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun pillBg(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun actionPill(label: String, onTap: () -> Unit) = TextView(this).apply {
        text = label
        setTextColor(0xFFF3EEDF.toInt())
        textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = pillBg(0x990B2231.toInt(), 0x44FFFFFF)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        minHeight = dp(44)
        gravity = Gravity.CENTER
        isClickable = true
        setOnClickListener { onTap() }
    }

    private fun circleTransport(label: String, sizeDp: Int, primary: Boolean = false, onTap: () -> Unit) = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = if (primary) 20f else 13f
        setTextColor(if (primary) 0xFF062F47.toInt() else 0xFFF3EEDF.toInt())
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (primary) 0xFF00B7BC.toInt() else 0x990B2231.toInt())
            if (!primary) setStroke(dp(1), 0x44FFFFFF)
        }
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
        isClickable = true
        setOnClickListener { onTap() }
    }

    override fun onPause() {
        super.onPause()
        if (!isInPictureInPictureMode) {
            player?.pause()
            saveProgressNow(force = false)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        val sid = session?.sessionId
        val pos = player?.currentPosition ?: 0L
        val dur = effectiveDurationMs()
        val itemId = currentItemId
        player?.release()
        player = null
        io.execute {
            if (pos > 0) runCatching { client.savePosition(itemId, pos, dur, null) }
            if (sid != null) runCatching { client.closeSession(sid) }
        }
        super.onDestroy()
    }
}
