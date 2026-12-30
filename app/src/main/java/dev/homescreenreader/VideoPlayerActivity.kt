package dev.homescreenreader

import android.app.PictureInPictureParams
import android.app.Dialog
import android.app.UiModeManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Bitmap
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
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ImageButton
import android.widget.ImageView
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
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.net.HttpURLConnection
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
        @Volatile internal var layoutTest = false
        @Volatile private var viewerSelectionRequired = false
        internal fun consumeViewerSelectionRequired(): Boolean {
            if (!viewerSelectionRequired) return false
            viewerSelectionRequired = false
            return true
        }
        const val RETURN_TO_EPISODES = 4127
        const val EXTRA_SEASON = "video.season"
        const val EXTRA_ITEM_ID = "video.itemId"
        const val EXTRA_TITLE = "video.title"
        const val EXTRA_SUBTITLE = "video.subtitle"
        const val EXTRA_START_MS = "video.startMs"
        const val EXTRA_VERSION_ID = "video.versionId"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "video-player-io").apply { isDaemon = true } }
    private val previewIo = Executors.newSingleThreadExecutor { r -> Thread(r, "video-preview-io").apply { isDaemon = true } }
    private val markerIo = Executors.newSingleThreadExecutor { r -> Thread(r, "video-markers-io").apply { isDaemon = true } }
    private lateinit var state: ReadingState
    private lateinit var store: VideoStore
    private lateinit var client: VideoClient

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var previewSubtitleView: SubtitleView
    private var previewSubtitles: PreviewSubtitleWindows? = null
    private lateinit var chromeLayer: FrameLayout
    private lateinit var loadingSpinner: ProgressBar
    private lateinit var titleView: TextView
    private lateinit var subtitleView: TextView
    private lateinit var playPauseBtn: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var timeElapsed: TextView
    private lateinit var timeRemaining: TextView
    private lateinit var skipPill: TextView
    private lateinit var feedbackPill: TextView
    private lateinit var upNextBox: LinearLayout
    private lateinit var upNextTitle: TextView
    private lateinit var upNextCountdown: TextView
    private lateinit var lockBtn: TextView
    private lateinit var thumbnailView: ImageView
    private var thumbnailBitmap: Bitmap? = null
    private var thumbnailFuture: Future<*>? = null
    @Volatile private var thumbnailConnection: HttpURLConnection? = null
    @Volatile private var thumbnailRequest = 0
    private var thumbnailTask: Runnable? = null
    private var trickplayManifest: VideoClient.TrickplayManifest? = null
    private var markers: List<VideoClient.Marker> = emptyList()
    private var markerPolls = 0
    private var advancing = false
    private var endHandled = false
    private val countdown = EpisodeCountdown()
    private lateinit var endPrimary: TextView
    private lateinit var endSecondary: TextView
    private lateinit var endReplay: TextView
    private lateinit var nextShortcut: ImageButton
    private var currentSeason = -1
    private var showingEnd = false
    private var consecutiveEpisodes = 0
    private var stillWatchingDialog: androidx.appcompat.app.AlertDialog? = null

    private var currentItemId = ""
    private var previewFinished: Boolean? = null
    private var currentTitle = ""
    private var currentSubtitle = ""
    private var currentVersionId: String? = null
    private var currentQuality = "original"
    private var currentAudioId: String? = null
    private var currentSubId: String? = null
    private var playbackPrefs = VideoClient.UserPrefs()
    private var originalFallbackUsed = false
    private var playbackRequest = 0
    private var currentSpeed = 1.0f
    private var session: VideoClient.Playback? = null
    private val conflictState = VideoConflictMachine()
    private var lastSavedPosMs: Long = 0L
    private var lastHeartbeatAt: Long = 0L
    private var clockPosition = -1L
    private var clockAdvancedAt = 0L
    private var rebuiltOutput = false
    private var videoOnly = false
    private var outputDialog: Dialog? = null
    private var controlsVisible = true
    private val isTvMode: Boolean
        get() = BuildConfig.TV_BUILD || (getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager)?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
    private var locked = false
    private var scrubbing = false
    private var upNextDismissed = false
    private var holding2x = false
    private var activityResumed = false
    private var wantPlay = true
    private var infoDialog: androidx.appcompat.app.AlertDialog? = null
    private var infoText: TextView? = null
    private var infoPollSession: String? = null
    private var infoPollRequest = 0
    private var infoPlaybackRequest = 0
    private var infoDiagnostics: VideoClient.Diagnostics? = null
    private val infoPollRunnable = object : Runnable {
        override fun run() {
            val sid = infoPollSession ?: return
            val request = infoPollRequest
            io.execute {
                val result = runCatching { client.diagnostics(sid) }.getOrNull()
                runOnUiThread {
                    if (request != infoPollRequest || infoPlaybackRequest != playbackRequest || infoPollSession != sid || infoDialog?.isShowing != true || session?.sessionId != sid) return@runOnUiThread
                    infoDiagnostics = result
                    renderPlaybackInfo(sid)
                    handler.postDelayed(this, 4_000L)
                }
            }
        }
    }

    private val hideChromeRunnable = Runnable { if (player?.isPlaying == true) setChromeVisible(false) }
    private val markerPollRunnable = object : Runnable {
        override fun run() {
            val pb = session ?: return
            val request = playbackRequest
            if (markerPolls++ >= 20) return
            markerIo.execute {
                val result = runCatching { client.sessionMarkers(pb.sessionId) }.getOrNull()
                runOnUiThread {
                    if (isDestroyed || request != playbackRequest || session !== pb) return@runOnUiThread
                    if (result != null) markers = (pb.markers + result.markers).distinctBy { Triple(it.type, it.startMs, it.endMs) }
                    if (markerPolls < 20 && result?.pending == true) handler.postDelayed(this, 7_000L)
                }
            }
        }
    }
    private val tickRunnable = object : Runnable {
        override fun run() {
            updateHud()
            handler.postDelayed(this, 500L)
        }
    }

    // Set only by in-process instrumentation before onCreate, never from intent extras.
    internal var testPlaybackClient: VideoClient? = null
    // Set by in-process instrumentation before onCreate. No intent can suppress real progress.
    internal var probeQuality: String? = null
    private val readOnlyProbe get() = BuildConfig.DEBUG && probeQuality != null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    endHandled -> finish()
                    ::upNextBox.isInitialized && upNextBox.visibility == View.VISIBLE -> dismissNext()
                    isTvMode && controlsVisible -> setChromeVisible(false)
                    else -> finish()
                }
            }
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        enterImmersive()

        state = ReadingState(this)
        store = VideoStore.of(this)
        val c = (if (BuildConfig.DEBUG) testPlaybackClient else null) ?: store.client(state)
        if (c == null) { finish(); return }
        client = c
        playbackPrefs = store.userPrefs
        currentQuality = playbackPrefs.quality

        currentSeason = intent.getIntExtra(EXTRA_SEASON, -1)
        currentItemId = intent.getStringExtra(EXTRA_ITEM_ID).orEmpty()
        currentTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        currentSubtitle = intent.getStringExtra(EXTRA_SUBTITLE).orEmpty()
        currentVersionId = intent.getStringExtra(EXTRA_VERSION_ID)
        val startMs = intent.getLongExtra(EXTRA_START_MS, 0L)
        if (currentItemId.isBlank()) { finish(); return }

        setContentView(buildUi())
        if (isTvMode) playPauseBtn.requestFocus()
        if (BuildConfig.DEBUG && layoutTest) return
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

        previewSubtitleView = SubtitleView(this)
        root.addView(previewSubtitleView, FrameLayout.LayoutParams(-1, -1))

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

        val side = dp(if (isTvMode) 36 else 20)
        val back = playerButton(R.drawable.player_back, "Back") { finish() }
        val topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xDB000000.toInt(), 0))
            setPadding(side, dp(if (isTvMode) 20 else 8), side, dp(36))
        }
        topBar.addView(back)
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun titleLine(size: Float, color: Int) = TextView(this).apply {
            setTextColor(color)
            textSize = size
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        titleView = titleLine(if (isTvMode) 21f else 17f, Color.WHITE).apply { typeface = Typeface.DEFAULT_BOLD }
        subtitleView = titleLine(if (isTvMode) 15f else 13f, 0xFFE2E4E8.toInt())
        updateTitles()
        titles.addView(titleView)
        titles.addView(subtitleView)
        topBar.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10) })
        chromeLayer.addView(topBar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))

        playPauseBtn = playerButton(R.drawable.player_pause, "Pause", if (isTvMode) 52 else 68) { togglePlayPause() }
        val rewind = playerButton(R.drawable.player_rewind, "Rewind 10 seconds") { seekRelative(-10_000L) }
        val forward = playerButton(R.drawable.player_forward, "Forward 10 seconds") { seekRelative(10_000L) }
        val captions = playerButton(R.drawable.player_captions, "Audio & Subtitles") { showTracksDialog() }
        val more = playerButton(R.drawable.player_more, "More options") { showOptions() }
        nextShortcut = playerButton(R.drawable.player_next, "Next episode") { playNextEpisodeNow() }.apply { visibility = View.GONE }
        if (!isTvMode) {
            val transport = LinearLayout(this).apply {
                gravity = Gravity.CENTER
                addView(rewind)
                addView(playPauseBtn, LinearLayout.LayoutParams(dp(68), dp(68)).apply { marginStart = dp(24); marginEnd = dp(24) })
                addView(forward)
            }
            chromeLayer.addView(transport, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
            topBar.addView(nextShortcut)
            topBar.addView(captions)
            topBar.addView(more)
        }

        // Bottom bar
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xDD000000.toInt(), 0x00000000))
            setPadding(side, dp(48), side, dp(if (isTvMode) 20 else 12))
        }
        val scrubRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        timeElapsed = TextView(this).apply { text = "00:00"; setTextColor(0xFFA6B4BE.toInt()); textSize = 12f }
        timeRemaining = TextView(this).apply { text = "-00:00"; setTextColor(0xFFA6B4BE.toInt()); textSize = 12f }
        for (clock in listOf(timeElapsed, timeRemaining)) {
            clock.textSize = if (isTvMode) 14f else 12f
            clock.setTextColor(Color.WHITE)
            clock.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        }
        seekBar = SeekBar(this).apply {
            contentDescription = "Playback position"
            minHeight = dp(44)
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val dur = effectiveDurationMs()
                        val target = (dur * progress) / 1000L
                        timeElapsed.text = fmtClock(target)
                        timeRemaining.text = "-${fmtClock((dur - target).coerceAtLeast(0L))}"
                        requestThumbnail(target)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) { scrubbing = true; handler.removeCallbacks(hideChromeRunnable) }
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    scrubbing = false
                    val dur = effectiveDurationMs()
                    val target = (dur * (sb?.progress ?: 0)) / 1000L
                    cancelThumbnail()
                    seekTo(target)
                    scheduleHideChrome()
                }
            })
        }
        scrubRow.addView(timeElapsed)
        scrubRow.addView(seekBar, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(10); marginEnd = dp(10) })
        scrubRow.addView(timeRemaining)
        bottomBar.addView(scrubRow)
        if (isTvMode) {
            val actions = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(playPauseBtn)
                addView(rewind)
                addView(forward)
                addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                addView(nextShortcut)
                addView(captions)
                addView(more)
            }
            bottomBar.addView(actions, LinearLayout.LayoutParams(-1, -2))
            seekBar.id = View.generateViewId()
            seekBar.isFocusable = true
            seekBar.nextFocusUpId = back.id
            back.nextFocusDownId = seekBar.id
            seekBar.nextFocusDownId = playPauseBtn.id
            val buttons = listOf(playPauseBtn, rewind, forward, nextShortcut, captions, more)
            for (button in buttons) {
                button.nextFocusUpId = seekBar.id
                button.nextFocusDownId = button.id
                button.setOnFocusChangeListener { _, focused ->
                    if (focused) seekBar.nextFocusDownId = button.id
                }
            }
            seekBar.setOnFocusChangeListener { _, focused ->
                seekBar.thumbTintList = android.content.res.ColorStateList.valueOf(if (focused) Color.WHITE else TvStyle.focus)
                seekBar.scaleY = if (focused) 1.35f else 1f
            }
        }
        chromeLayer.addView(bottomBar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        root.addView(chromeLayer, FrameLayout.LayoutParams(-1, -1))
        lockBtn = actionPill("Unlock") { toggleLock() }.apply { visibility = View.GONE }
        root.addView(lockBtn, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { topMargin = dp(16); marginEnd = side })
        thumbnailView = ImageView(this).apply { visibility = View.GONE; scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(0xDD000000.toInt()) }
        root.addView(thumbnailView, FrameLayout.LayoutParams(dp(192), dp(108), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(148) })

        // Floating Skip Intro / Skip Credits pill
        skipPill = TextView(this).apply {
            visibility = View.GONE
            isFocusable = isTvMode
            text = "Skip Intro ›"
            setTextColor(0xFFF3EEDF.toInt())
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = pillBg(0xE60B2231.toInt(), 0x885FD3D6.toInt())
            setPadding(dp(18), dp(11), dp(18), dp(11))
            minHeight = dp(48)
            gravity = Gravity.CENTER
            isClickable = true
            if (isTvMode) tvControl(false)
        }
        val endOverscan = dp(if (isTvMode) TvStyle.inset else 20)
        root.addView(skipPill, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(if (isTvMode) 132 else 88); marginEnd = endOverscan })

        // Netflix-style Up Next overlay card
        upNextBox = LinearLayout(this).apply {
            visibility = View.GONE
            orientation = LinearLayout.VERTICAL
            background = pillBg(0xF00F2D40.toInt(), 0xFF1E4056.toInt())
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        upNextCountdown = TextView(this).apply { setTextColor(0xFF5FD3D6.toInt()); textSize = 11f; text = "UP NEXT" }
        upNextTitle = TextView(this).apply { setTextColor(0xFFF3EEDF.toInt()); textSize = 16f; typeface = Typeface.DEFAULT_BOLD }
        val upBtns = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, 0) }
        endPrimary = actionPill("Play Next") {
            if (session?.nextEpisode != null) playNextEpisodeNow() else finish()
        }
        endSecondary = actionPill("Watch Credits") {
            when {
                !endHandled -> dismissNext()
                session?.nextEpisode == null -> replay()
                else -> finish()
            }
        }
        endReplay = actionPill("Replay episode") { replay() }.apply { visibility = View.GONE }
        endPrimary.id = View.generateViewId()
        endSecondary.id = View.generateViewId()
        endPrimary.nextFocusRightId = endSecondary.id
        endSecondary.nextFocusLeftId = endPrimary.id
        for (button in listOf(endPrimary, endSecondary, endReplay)) {
            button.minHeight = dp(48)
            button.setPadding(dp(6), 0, dp(6), 0)
            if (isTvMode) button.tvControl(false)
        }
        if (!isTvMode) {
            endPrimary.background = pillBg(0xFF5FD3D6.toInt(), 0xFF5FD3D6.toInt())
            endPrimary.setTextColor(0xFF062F47.toInt())
        }
        upBtns.addView(endPrimary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
        upBtns.addView(endSecondary, LinearLayout.LayoutParams(0, -2, 1f))
        upNextBox.addView(upNextCountdown)
        upNextBox.addView(upNextTitle)
        upNextBox.addView(upBtns)
        upNextBox.addView(endReplay, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        root.addView(upNextBox, FrameLayout.LayoutParams(minOf(dp(344), resources.displayMetrics.widthPixels - endOverscan * 2), -2, Gravity.BOTTOM or Gravity.END).apply { bottomMargin = dp(24); marginEnd = endOverscan })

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
                if (endHandled) return true
                if (locked) {
                    lockBtn.visibility = View.VISIBLE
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
            isFocusable = false
            isFocusableInTouchMode = false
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
        cancelThumbnail()
        trickplayManifest = null
        handler.removeCallbacks(markerPollRunnable)
        previewSubtitles?.stop()
        previewSubtitles = null
        countdown.reset()
        stillWatchingDialog?.dismiss()
        stillWatchingDialog = null
        val itemChanged = itemId != currentItemId
        if (itemChanged) previewFinished = null
        if (itemChanged) {
            currentVersionId = null
            currentAudioId = null
            currentSubId = null
            currentQuality = playbackPrefs.quality
            originalFallbackUsed = false
        }
        rebuiltOutput = false
        if (itemChanged) videoOnly = false
        val request = ++playbackRequest
        val versionId = currentVersionId
        val audioId = currentAudioId
        val subtitleId = currentSubId
        val quality = currentQuality
        player?.pause()
        currentItemId = itemId
        currentTitle = title
        currentSubtitle = subtitle
        if (itemChanged) {
            upNextDismissed = false
            setChromeVisible(false)
        }
        nextShortcut.visibility = View.GONE
        advancing = true
        endHandled = false
        lastSavedPosMs = startMs.coerceAtLeast(0L)
        if (itemChanged) {
            conflictState.resetForNewItem()
        }
        hideUpNext()
        updateTitles()
        loadingSpinner.visibility = View.VISIBLE

        val priorSid = session?.sessionId
        session = null
        player?.release()
        player = null
        playerView.player = null
        val needInitialPlace = !conflictState.baselineFetched || (itemChanged && previewFinished == null)
        io.execute {
            // Overlap read-only metadata with shutdown. Keep saves and stream opens ordered on io.
            val profileRequest = if (store.backend == "preview") java.util.concurrent.CompletableFuture.supplyAsync {
                runCatching { client.profile() }.getOrNull()
            } else null
            if (priorSid != null) runCatching { client.closeSession(priorSid) }
            // Resolve quality and conflict baseline before opening; null track IDs let the server choose profile languages.
            val detailRes = if (needInitialPlace) runCatching { client.detail(itemId) } else null
            val initialPlace = detailRes?.getOrNull()?.place
            val profile = profileRequest?.get()
            val selectedQuality = if (readOnlyProbe) probeQuality!! else if (profile != null && (itemChanged || request == 1)) profile.quality else quality
            val pbRes = runCatching {
                client.openPlayback(itemId, versionId, audioId, subtitleId, selectedQuality, startMs)
            }
            val pb = pbRes.getOrNull()
            val fatalErr = pbRes.exceptionOrNull() ?: detailRes?.exceptionOrNull()
            runOnUiThread {
                if (isFinishing || isDestroyed || request != playbackRequest) {
                    if (pb != null) io.execute { runCatching { client.closeSession(pb.sessionId) } }
                    return@runOnUiThread
                }
                if (pb == null) {
                    loadingSpinner.visibility = View.GONE
                    if (ClientErrors.isUnauthorized(fatalErr) && store.handleUnauthorized(state, client)) {
                        viewerSelectionRequired = true
                        finish()
                        return@runOnUiThread
                    }
                    if (ClientErrors.isChooseViewerRequired(fatalErr)) {
                        store.clearProfile(client)
                        viewerSelectionRequired = true
                        finish()
                        return@runOnUiThread
                    }
                    UnisonDialogBuilder(this).setTitle("Playback unavailable").setMessage("Could not start playback from your server.")
                        .setPositiveButton("Close") { _, _ -> finish() }.show()
                    return@runOnUiThread
                }
                if (initialPlace != null) {
                    conflictState.onBaselineFetched(initialPlace.updated)
                    if (pb.info.backend == "preview" && previewFinished == null) {
                        previewFinished = initialPlace.watched || initialPlace.finished
                    }
                } else if (pb.info.backend == "preview" && previewFinished == null) {
                    previewFinished = false
                }
                session = pb
                if (currentSeason >= 0) setResult(RESULT_OK, android.content.Intent().putExtra(EXTRA_ITEM_ID, pb.itemId)
                    .putExtra(EXTRA_SEASON, currentSeason))
                nextShortcut.visibility = if (pb.nextEpisode == null) View.GONE else View.VISIBLE
                if (profile != null) {
                    store.updateProfile(client, profile)
                    playbackPrefs = store.userPrefs
                    currentQuality = selectedQuality
                }
                advancing = false
                markers = pb.markers
                markerPolls = 0
                if (pb.info.backend == "preview" && pb.itemId.startsWith("ep:")) handler.postDelayed(markerPollRunnable, 5_000L)
                if (pb.info.backend == "preview") {
                    currentAudioId = pb.selectedAudioId
                }
                startExoPlayer(pb, startMs)
            }
        }
    }

    private fun startExoPlayer(pb: VideoClient.Playback, startMs: Long) {
        val request = playbackRequest
        previewSubtitles?.stop()
        previewSubtitles = null
        val previous = player
        player = null
        playerView.player = null
        previous?.release()
        val preview = pb.info.backend == "preview"
        val selectedSubId = if (currentSubId == "off") null else pb.selectedSubtitleId
        val selectedTrack = pb.subtitleTracks.firstOrNull { it.id == selectedSubId }
        val windowPath = if (preview) selectedTrack?.externalUrl?.let(client::previewSubtitlePath)
            ?.takeIf { it.endsWith("/window.vtt") } else null
        val httpFactory = DefaultHttpDataSource.Factory()
            .setDefaultRequestProperties(mapOf("Authorization" to "Bearer ${client.token}", "X-Device" to client.deviceId))
            .setAllowCrossProtocolRedirects(true)

        val exo = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .build()

        if (readOnlyProbe || (BuildConfig.DEBUG && testPlaybackClient != null)) exo.volume = 0f
        val mediaBuilder = MediaItem.Builder()
            .setUri(Uri.parse(client.absoluteUrl(pb.streamUrl)))
            .setMimeType(if (pb.mode == "transcode" || pb.streamUrl.substringBefore('?').endsWith("/master.m3u8")) MimeTypes.APPLICATION_M3U8 else pb.mimeType)

        // Attach external raw subtitles (SRT -> WebVTT from Unison server)
        val subConfigs = pb.subtitleTracks.mapNotNull { t ->
            val ext = t.externalUrl ?: return@mapNotNull null
            val chosen = t.id == selectedSubId
            val subtitleUrl = if (preview) {
                if (!chosen) return@mapNotNull null
                client.previewSubtitlePath(ext)?.takeUnless { it.endsWith("/window.vtt") }
                    ?: return@mapNotNull null
            } else ext
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(client.absoluteUrl(subtitleUrl)))
                .setMimeType(if (!preview && (t.codec.equals("ass", true) || t.codec.equals("ssa", true))) MimeTypes.TEXT_SSA else MimeTypes.TEXT_VTT)
                .setLanguage(t.language.ifBlank { "und" })
                .setLabel(t.title.ifBlank { t.language.ifBlank { "Subtitles" } })
                .setSelectionFlags(if (chosen) C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_FORCED else 0)
                .build()
        }
        if (subConfigs.isNotEmpty()) mediaBuilder.setSubtitleConfigurations(subConfigs)

        // Honor Plex's selected/default subtitle immediately on startup (or disable when explicitly "off").
        val chosenSubTrack = selectedTrack
        val trackParams = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, videoOnly)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, selectedSubId == null || windowPath != null)
            .setSelectUndeterminedTextLanguage(selectedSubId != null)
        if (chosenSubTrack != null && chosenSubTrack.language.isNotBlank()) {
            trackParams.setPreferredTextLanguage(chosenSubTrack.language)
        }
        exo.trackSelectionParameters = trackParams.build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (request != playbackRequest || player !== exo) return
                loadingSpinner.visibility = if (playbackState == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                if (playbackState == Player.STATE_ENDED && !endHandled && !advancing) {
                    val expected = if (preview) maxOf(pb.durationMs, effectiveDurationMs()) else effectiveDurationMs()
                    val pos = currentTimelinePosMs(exo, pb)
                    if (expected <= 0L || pos < (expected - 1_500L).coerceAtLeast(0L)) return
                    endHandled = true
                    if (preview) previewFinished = true
                    saveProgressNow(force = true)
                    if (locked) toggleLock()
                    setChromeVisible(false)
                    skipPill.visibility = View.GONE
                    updateEndCard(pb, finalCredits = false, offer = true)
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (!isTvMode || request != playbackRequest || player !== exo) return
                if (playWhenReady) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (request != playbackRequest || player !== exo) return
                playPauseBtn.setImageResource(if (isPlaying) R.drawable.player_pause else R.drawable.player_play)
                playPauseBtn.contentDescription = if (isPlaying) "Pause" else "Play"
                if (controlsVisible) scheduleHideChrome()
                if (!isPlaying) saveProgressNow(force = false)
            }
            override fun onPlayerError(error: PlaybackException) {
                if (request != playbackRequest || player !== exo || session !== pb) return
                val pos = currentTimelinePosMs(exo, pb)
                val originalMode = if (preview) pb.info.mode in setOf("direct", "remux", "audio") else pb.mode == "direct"
                // One attempt per original selection, including remux/audio HLS startup failures.
                if (originalMode && currentQuality == "original" && !originalFallbackUsed) {
                    originalFallbackUsed = true
                    currentQuality = if (preview) "adaptive" else "720p"
                    showFeedback("Switching to transcoded stream…")
                    loadPlayback(currentItemId, currentTitle, currentSubtitle, pos)
                } else {
                    loadingSpinner.visibility = View.GONE
                    setChromeVisible(true)
                    if (!isFinishing && !isDestroyed) {
                        UnisonDialogBuilder(this@VideoPlayerActivity)
                            .setTitle("Playback error")
                            .setMessage("Could not play this video (${error.errorCodeName}).")
                            .setPositiveButton("Retry") { _, _ ->
                                wantPlay = true
                                loadPlayback(currentItemId, currentTitle, currentSubtitle, pos)
                            }
                            .setNegativeButton("Close") { _, _ -> finish() }
                            .show()
                    }
                }
            }
        })

        clockPosition = -1L
        player = exo
        playerView.player = exo
        applyCaptionAppearance()
        // Preview HLS exposes the full VOD timeline, just like direct files; Plex transcode starts at pb.startMs.
        val resumeMs = VideoTimelineMath.exoSeekTargetMs(startMs, pb.mode, pb.info.backend, pb.startMs) ?: 0L
        exo.setMediaItem(mediaBuilder.build(), resumeMs)
        exo.playbackParameters = PlaybackParameters(currentSpeed)
        exo.prepare()
        if (windowPath != null) {
            previewSubtitles = PreviewSubtitleWindows(client, windowPath, previewSubtitleView, pb.durationMs) {
                exo.currentPosition
            }.also { it.start() }
        }
        exo.playWhenReady = wantPlay && (activityResumed || isInPictureInPictureMode)
        scheduleHideChrome()
    }

    private fun currentTimelinePosMs(exo: ExoPlayer? = player, pb: VideoClient.Playback? = session): Long {
        val raw = (exo?.currentPosition ?: 0L).coerceAtLeast(0L)
        if (pb == null) return raw
        return VideoTimelineMath.timelinePositionMs(raw, pb.mode, pb.info.backend, pb.startMs)
    }

    private fun updateHud() {
        val exo = player ?: return
        val pb = session ?: return
        val pos = currentTimelinePosMs(exo, pb)
        val dur = effectiveDurationMs()

        if (!scrubbing && dur > 0) {
            seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            timeElapsed.text = fmtClock(pos)
            timeRemaining.text = "-${fmtClock((dur - pos).coerceAtLeast(0L))}"
        }

        if (endHandled) {
            updateEndCard(pb, finalCredits = false, offer = true)
            return
        }

        if (playbackPrefs.autoSkipRecap && exo.isPlaying) {
            val recapEnd = markers.firstOrNull { it.type == "recap" && pos >= it.startMs && pos < it.endMs }?.endMs
            if (recapEnd != null) { seekTo(recapEnd); showFeedback("Skipped recap"); return }
            val recap = pb.chapters.firstOrNull {
                pos >= it.startMs && pos < it.endMs && it.endMs > it.startMs &&
                    Regex("(?i)\\b(recap|previously(?: on)?)\\b").containsMatchIn(it.title)
            }
            if (recap != null) { seekTo(recap.endMs); showFeedback("Skipped recap"); return }
        }
        val activeMarker = markers.firstOrNull { pos >= it.startMs && pos < it.endMs && (it.type == "intro" || it.type == "credits" || it.type == "recap") }
        val nextRegion = if (activeMarker?.type == "credits") activeMarker.final
            else dur > 20_000L && dur - pos in 1L..15_000L
        skipPill.visibility = View.GONE
        if (activeMarker != null && !locked && !scrubbing && !isInPictureInPictureMode) {
            val labeled = pb.info.backend != "preview" || pb.chapters.any {
                it.startMs == activeMarker.startMs && it.endMs == activeMarker.endMs
            }
            if (activeMarker.type == "intro" && labeled && playbackPrefs.autoSkipIntro) {
                seekTo(activeMarker.endMs)
                showFeedback("Skipped intro")
            } else if (activeMarker.type == "credits" && pb.nextEpisode != null && nextRegion) {
                // The Up Next card owns the actions in final credits.
            } else {
                skipPill.text = when (activeMarker.type) { "intro" -> "Skip Intro ›"; "recap" -> "Skip Recap ›"; else -> "Skip Credits ›" }
                skipPill.visibility = View.VISIBLE
                skipPill.setOnClickListener { seekTo(activeMarker.endMs); skipPill.visibility = View.GONE }
            }
        }
        updateEndCard(pb, activeMarker?.type == "credits" && activeMarker.final, nextRegion)

        // Fire OS can report READY while HDMI audio holds the playback clock still.
        // Don't keep sending "playing" forever or silently change the user's tracks.
        if (isTvMode) {
            val elapsed = android.os.SystemClock.elapsedRealtime()
            if (!exo.isPlaying || scrubbing || pos != clockPosition) {
                clockPosition = pos
                clockAdvancedAt = elapsed
            } else if (!rebuiltOutput && !videoOnly && elapsed - clockAdvancedAt >= 4500L &&
                exo.totalBufferedDuration >= 2000L && (exo.audioDecoderCounters?.renderedOutputBufferCount ?: 0)>0 &&
                !isFinishing && !isDestroyed) {
                // Recreate AudioTrack once on a frozen HDMI clock. Reuse the buffered session,
                // selected streams and VOD position. Do not submit a spurious pause or seek.
                rebuiltOutput = true
                showFeedback("Reconnecting audio…")
                startExoPlayer(pb,pos)
                return
            } else if (elapsed - clockAdvancedAt >= 8500L && !isFinishing && !isDestroyed) {
                clockPosition = -1L
                exo.pause()
                setChromeVisible(true)
                val stalled = UnisonDialogBuilder(this).setTitle("Playback stalled")
                    .setMessage(if (rebuiltOutput && !videoOnly)
                        "The audio clock is stuck. Turn on the TV and check the HDMI input, then retry. You can also watch without sound until you select an audio track."
                        else "Check the TV and connection, then retry from this position.")
                    .setPositiveButton("Retry") { _, _ ->
                        if (session === pb) { wantPlay = true; videoOnly = false; loadPlayback(currentItemId, currentTitle, currentSubtitle, pos) }
                    }.setNegativeButton("Stay paused", null)
                if (rebuiltOutput && !videoOnly) stalled.setNeutralButton("Watch without sound") { _, _ ->
                    if (session === pb) playWithoutSound(pb,pos)
                }
                outputDialog = stalled.show().also { dialog ->
                    dialog.setOnDismissListener { if (outputDialog === dialog) outputDialog = null }
                }
                return
            }
        }
        // Periodic 20 s heartbeat & progress save
        val now = System.currentTimeMillis()
        if (!readOnlyProbe && exo.isPlaying && now - lastHeartbeatAt >= 20_000L) {
            lastHeartbeatAt = now
            val sid = pb.sessionId
            io.execute { runCatching { client.heartbeat(sid, pos, dur, "playing") } }
            saveProgressNow(force = false)
        }
    }

    private fun playWithoutSound(pb: VideoClient.Playback, pos: Long) {
        wantPlay = true
        videoOnly = true
        startExoPlayer(pb,pos)
        showFeedback("Sound off · Choose an audio track to restore")
    }

    private fun applyCaptionAppearance() {
        val foreground = when (playbackPrefs.subtitleColor) { "yellow" -> Color.YELLOW; "cyan" -> Color.CYAN; else -> Color.WHITE }
        val panel = playbackPrefs.subtitleBackground == "black"
        val shadow = playbackPrefs.subtitleBackground == "shadow"
        val font = Typeface.create(when (playbackPrefs.subtitleFont) { "serif" -> "serif"; "mono" -> "monospace"; else -> "sans-serif" }, Typeface.NORMAL)
        val style = CaptionStyleCompat(foreground, if (panel) 0xCC000000.toInt() else Color.TRANSPARENT,
            Color.TRANSPARENT, if (shadow) CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW else CaptionStyleCompat.EDGE_TYPE_NONE,
            Color.BLACK, font)
        listOfNotNull(playerView.subtitleView, previewSubtitleView).forEach { view ->
            view.setApplyEmbeddedStyles(false)
            view.setApplyEmbeddedFontSizes(false)
            view.setStyle(style)
            view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * playbackPrefs.subtitleSize / 100f)
            view.setBottomPaddingFraction(when (playbackPrefs.subtitlePosition) { "top" -> 0.78f; "middle" -> 0.45f; else -> 0.08f })
        }
    }

    private fun updateEndCard(pb: VideoClient.Playback, finalCredits: Boolean, offer: Boolean) {
        val next = pb.nextEpisode
        val available = endHandled || (next != null && offer && !upNextDismissed)
        if (!available || advancing || scrubbing || locked || isInPictureInPictureMode) {
            countdown.reset()
            hideUpNext()
            return
        }
        val blocked = isFinishing || !activityResumed || playbackMenu != null || infoDialog != null ||
            stillWatchingDialog != null || outputDialog != null || !hasWindowFocus()
        if (blocked || (!endHandled && controlsVisible)) {
            countdown.tick(android.os.SystemClock.elapsedRealtime(), playbackPrefs.countdownSeconds, false)
            if (!endHandled && controlsVisible) hideUpNext()
            return
        }
        if (upNextBox.visibility != View.VISIBLE || showingEnd != endHandled) {
            showingEnd = endHandled
            upNextTitle.text = if (next == null) currentTitle else
                "S${next.seasonNum} E${next.episodeNum}  ·  ${next.title}"
            upNextTitle.maxLines = 2
            upNextTitle.ellipsize = android.text.TextUtils.TruncateAt.END
            val backLabel = if (intent.hasExtra(EXTRA_SEASON)) "Episodes" else "Back"
            endReplay.visibility = if (endHandled && next != null) View.VISIBLE else View.GONE
            endPrimary.text = if (next != null) "Play Next" else backLabel
            endSecondary.text = when {
                !endHandled -> "Watch Credits"
                next == null -> "Replay"
                else -> backLabel
            }
            upNextBox.visibility = View.VISIBLE
            if (isTvMode && !endSecondary.hasFocus()) endPrimary.requestFocus()
        }
        if (next == null || !playbackPrefs.autoNextEpisode || upNextDismissed || !(endHandled || finalCredits)) {
            countdown.reset()
            upNextCountdown.text = if (next == null) "FINISHED" else "UP NEXT"
            return
        }
        val running = (endHandled || player?.isPlaying == true) && !(isTvMode && (endSecondary.hasFocus() || endReplay.hasFocus()))
        val seconds = countdown.tick(android.os.SystemClock.elapsedRealtime(), playbackPrefs.countdownSeconds, running)
        upNextCountdown.text = if (running) "Next episode in ${seconds}s" else "UP NEXT  ·  Paused"
        if (seconds > 0 || !running) return
        val limit = playbackPrefs.stillWatchingAfter
        if (limit in 2..6 && consecutiveEpisodes + 1 >= limit) {
            player?.pause()
            stillWatchingDialog = UnisonDialogBuilder(this).setTitle("Are you still watching?")
                .setMessage("Continue with the next episode?")
                .setPositiveButton("Keep watching") { _, _ ->
                    consecutiveEpisodes = 0
                    stillWatchingDialog = null
                    playNextEpisodeNow()
                }.setNegativeButton("Stop") { _, _ -> stillWatchingDialog = null; finish() }
                .setOnCancelListener { stillWatchingDialog = null; dismissNext() }.show()
        } else {
            consecutiveEpisodes++
            playNextEpisodeNow(automatic = true)
        }
    }

    private fun dismissNext() {
        upNextDismissed = true
        countdown.reset()
        hideUpNext()
    }

    private fun hideUpNext() {
        upNextBox.visibility = View.GONE
    }

    private fun replay() {
        if (advancing) return
        consecutiveEpisodes = 0
        upNextDismissed = false
        wantPlay = true
        seekTo(0L)
        player?.play()
        setChromeVisible(false)
    }

    private fun playNextEpisodeNow(automatic: Boolean = false) {
        if (advancing) return
        val next = session?.nextEpisode ?: return
        val pos = currentTimelinePosMs()
        val finalCredits = markers.any { it.type == "credits" && it.final && pos >= it.startMs && pos < it.endMs }
        if (finalCredits && session?.info?.backend == "preview") previewFinished = true
        if (!endHandled) saveProgressNow(force = true)
        if (!automatic) consecutiveEpisodes = 0
        currentSeason = next.seasonNum
        wantPlay = true
        loadPlayback(next.id, "${next.showTitle} · S${next.seasonNum} E${next.episodeNum}", next.title, 0L)
    }

    private fun seekTo(positionMs: Long) {
        countdown.reset()
        if (positionMs < effectiveDurationMs() - 15_000L) upNextDismissed = false
        hideUpNext()
        skipPill.visibility = View.GONE
        endHandled = false
        val target = positionMs.coerceAtLeast(0L)
        val pb = session
        val exo = player
        if (pb != null && exo != null) {
            val exoDur = exo.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: -1L
            val rel = VideoTimelineMath.exoSeekTargetMs(target, pb.mode, pb.info.backend, pb.startMs, exoDur)
            if (rel == null) {
                loadPlayback(currentItemId, currentTitle, currentSubtitle, target)
            } else {
                exo.seekTo(rel)
            }
        } else {
            exo?.seekTo(target)
        }
    }

    private fun showChaptersDialog() {
        val pb = session ?: return
        if (pb.chapters.isEmpty()) return
        val pos = currentTimelinePosMs(player, pb)
        val current = pb.chapters.indexOfLast { it.startMs <= pos }
        val labels = pb.chapters.mapIndexed { index, chapter ->
            "${if (index == current) "✓ " else ""}${fmtClock(chapter.startMs)} · ${chapter.title.ifBlank { "Chapter ${index + 1}" }}"
        }.toTypedArray()
        showPlaybackMenu("Chapters", pb.chapters.mapIndexed { index, chapter ->
            PlaybackMenuItem(labels[index], index == current) {
                if (session === pb) { seekTo(chapter.startMs); scheduleHideChrome() }
            }
        })
    }

    private fun cancelThumbnail() {
        thumbnailRequest++
        thumbnailTask?.let(handler::removeCallbacks)
        thumbnailTask = null
        thumbnailConnection?.disconnect()
        thumbnailConnection = null
        thumbnailFuture?.cancel(true)
        thumbnailFuture = null
        if (::thumbnailView.isInitialized) {
            thumbnailView.visibility = View.GONE
            thumbnailView.setImageDrawable(null)
        }
        thumbnailBitmap?.recycle()
        thumbnailBitmap = null
    }

    private fun requestThumbnail(positionMs: Long) {
        val pb = session?.takeIf { it.info.backend == "preview" } ?: return
        val path = pb.trickplayUrl?.let { client.previewTrickplayPath(it, pb.sessionId) } ?: return
        cancelThumbnail()
        val request = thumbnailRequest
        val playback = playbackRequest
        val cachedManifest = trickplayManifest
        val task = Runnable {
            thumbnailFuture = previewIo.submit {
                val connection: (HttpURLConnection?) -> Unit = { c ->
                    if (request == thumbnailRequest) thumbnailConnection = c
                    else if (c != null) { c.disconnect(); throw InterruptedException() }
                }
                val result = runCatching {
                    val manifest = cachedManifest ?: client.trickplayManifest(path, pb.sessionId, connection)
                    val cue = manifest.cues.lastOrNull { positionMs >= it.startMs && positionMs < it.endMs }
                    val bitmap = cue?.let { client.trickplayBitmap(path, pb.sessionId, it.index, connection) }
                    manifest to bitmap
                }.getOrNull()
                runOnUiThread {
                    val bitmap = result?.second
                    if (isDestroyed || request != thumbnailRequest || playback != playbackRequest || session !== pb || !scrubbing) {
                        bitmap?.recycle()
                        return@runOnUiThread
                    }
                    trickplayManifest = result?.first
                    thumbnailBitmap = bitmap
                    thumbnailView.setImageBitmap(bitmap)
                    thumbnailView.visibility = if (bitmap != null) View.VISIBLE else View.GONE
                }
            }
        }
        thumbnailTask = task
        handler.postDelayed(task, 180L)
    }

    private fun saveProgressNow(force: Boolean) {
        if (readOnlyProbe || (endHandled && !force) || conflictState.shouldSkipSave(force)) return
        val exo = player ?: return
        val pb = session ?: return
        val request = playbackRequest
        val pos = currentTimelinePosMs(exo, pb)
        val dur = effectiveDurationMs()
        if (!force && abs(pos - lastSavedPosMs) < 3_000L) return
        lastSavedPosMs = pos
        val itemId = pb.itemId
        val base = conflictState.baseForSave(force)
        val finished = previewFinished.takeIf { pb.info.backend == "preview" }
        io.execute {
            val saveRes = runCatching { client.savePosition(itemId, pos, dur, base, finished) }
            val err = saveRes.exceptionOrNull()
            if (err != null) {
                if (ClientErrors.isUnauthorized(err) || ClientErrors.isChooseViewerRequired(err)) {
                    runOnUiThread {
                        if (isFinishing || isDestroyed || request != playbackRequest || session !== pb) return@runOnUiThread
                        if (ClientErrors.isUnauthorized(err) && store.handleUnauthorized(state, client)) {
                            viewerSelectionRequired = true
                            finish()
                        } else if (ClientErrors.isChooseViewerRequired(err)) {
                            store.clearProfile(client)
                            viewerSelectionRequired = true
                            finish()
                        }
                    }
                }
                return@execute
            }
            when (val res = saveRes.getOrNull()) {
                is VideoClient.SaveResult.Saved -> runOnUiThread {
                    if (request == playbackRequest && session === pb) {
                        conflictState.onSaved(res.place.updated)
                    }
                }
                is VideoClient.SaveResult.Conflict -> runOnUiThread {
                    if (isFinishing || isDestroyed || request != playbackRequest || session !== pb) return@runOnUiThread
                    when (conflictState.onConflict(pos, res.remote.positionMs, res.remote.updated)) {
                        VideoConflictMachine.ConflictAction.OPEN_DIALOG -> {
                            player?.pause()
                            val where = if (res.remote.deviceName.isNotBlank()) " on ${res.remote.deviceName}" else ""
                            UnisonDialogBuilder(this)
                                .setTitle("Two places in $currentTitle")
                                .setMessage("Another device$where is at ${fmtClock(res.remote.positionMs)}. This device is at ${fmtClock(pos)}.")
                                .setPositiveButton("Go there") { _, _ ->
                                    if (request != playbackRequest || session !== pb) return@setPositiveButton
                                    conflictState.onResolved(res.remote.updated)
                                    seekTo(res.remote.positionMs)
                                    wantPlay = true
                                    player?.play()
                                }
                                .setNegativeButton("Stay here") { _, _ ->
                                    if (request != playbackRequest || session !== pb) return@setNegativeButton
                                    conflictState.onResolved(res.remote.updated)
                                    saveProgressNow(force = true)
                                    wantPlay = true
                                    player?.play()
                                }
                                .setOnDismissListener {
                                    if (request == playbackRequest && session === pb) conflictState.onDialogDismissed()
                                }
                                .show()
                        }
                        VideoConflictMachine.ConflictAction.KEEP_HELD,
                        VideoConflictMachine.ConflictAction.ACCEPT_CLOSE -> Unit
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
            val mark = if (!videoOnly && a.id == (currentAudioId ?: pb.selectedAudioId)) "✓ " else ""
            options.add("${mark}Audio: ${a.title.ifBlank { a.language.ifBlank { a.codec } }}" to {
                currentAudioId = a.id
                videoOnly = false
                loadPlayback(currentItemId, currentTitle, currentSubtitle, currentTimelinePosMs(player, pb))
            })
        }
        options.add("${if (currentSubId == "off" || (currentSubId == null && pb.selectedSubtitleId == null)) "✓ " else ""}Subtitles: Off" to {
            currentSubId = "off"
            loadPlayback(currentItemId, currentTitle, currentSubtitle, currentTimelinePosMs(player, pb))
        })
        pb.subtitleTracks.forEach { s ->
            val mark = if (s.id == (currentSubId ?: pb.selectedSubtitleId)) "✓ " else ""
            options.add("${mark}Subtitles: ${s.title.ifBlank { s.language.ifBlank { s.codec } }}" to {
                currentSubId = s.id
                loadPlayback(currentItemId, currentTitle, currentSubtitle, currentTimelinePosMs(player, pb))
            })
        }
        showPlaybackMenu("Audio & Subtitles", options.mapIndexed { index, option ->
            PlaybackMenuItem(option.first, option.first.startsWith("✓ ")) { options[index].second() }
        })
    }

    private fun showQualityDialog() {
        val originalLabel = if (session?.info?.backend == "preview") "Auto (prefer original)" else "Original (Direct Play)"
        val choices = buildList {
            add("original" to originalLabel)
            if (session?.info?.backend == "preview") add("adaptive" to "Adaptive")
            val preview = session?.info?.backend == "preview"
            add("1080p" to if (preview) "1080p" else "1080p · 8 Mbps")
            add("720p" to if (preview) "720p" else "720p · 4 Mbps")
            add("480p" to if (preview) "480p" else "480p · 1.5 Mbps")
        }
        val labels = choices.map { (k, v) -> (if (k == currentQuality) "✓ " else "") + v }.toTypedArray()
        showPlaybackMenu("Stream Quality", choices.mapIndexed { index, choice ->
            PlaybackMenuItem(labels[index], choice.first == currentQuality) {
                currentQuality = choice.first
                if (currentQuality == "original") originalFallbackUsed = false
                loadPlayback(currentItemId, currentTitle, currentSubtitle, currentTimelinePosMs())
            }
        })
    }

    private fun showSpeedDialog() {
        val speeds = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val labels = speeds.map { s -> (if (s == currentSpeed) "✓ " else "") + "${s}×" }.toTypedArray()
        showPlaybackMenu("Playback Speed", speeds.mapIndexed { index, speed ->
            PlaybackMenuItem(labels[index], speed == currentSpeed) {
                currentSpeed = speed
                player?.playbackParameters = PlaybackParameters(currentSpeed)
                showFeedback("${currentSpeed}×")
            }
        })
    }

    private data class PlaybackMenuItem(val label: String, val selected: Boolean, val onClick: () -> Unit)

    private var playbackMenu: Dialog? = null
    private var returnOption: String? = null

    private fun showOptions(focus: String? = null) {
        val options = buildList<PlaybackMenuItem> {
            fun option(label: String, action: () -> Unit) {
                add(PlaybackMenuItem(label, false) {
                    returnOption = label
                    action()
                    returnOption = null
                })
            }
            if (session?.chapters?.isNotEmpty() == true) option("Chapters") { showChaptersDialog() }
            option("Quality") { showQualityDialog() }
            option("Playback speed") { showSpeedDialog() }
            option("Restart") { replay() }
            if (!isTvMode) {
                option("Lock screen") { toggleLock() }
                if (packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                    option("Picture in picture") { enterPip() }
                }
            }
            option("Playback info") { showPlaybackInfoDialog() }
        }
        showPlaybackMenu("More options", options, focus)
    }

    private fun showPlaybackMenu(title: String, items: List<PlaybackMenuItem>, focus: String? = null) {
        val parent = returnOption
        returnOption = null
        val dialog = Dialog(this)
        playbackMenu = dialog
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xFC090F18.toInt())
                cornerRadius = 0f
            }
            setPadding(dp(24), dp(22), dp(24), dp(20))
        }
        val heading = TextView(this).apply {
            text = title
            setTextColor(0xFFF7F9FF.toInt()); textSize = 25f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), dp(2), dp(8), dp(14))
        }
        panel.addView(heading)
        val scroll = android.widget.ScrollView(this).apply { isFillViewport = false; isVerticalScrollBarEnabled = false }
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        items.forEach { item ->
            val row = TextView(this).apply {
                text = item.label.removePrefix("✓ ").let { if (item.selected) "✓   $it" else "     $it" }
                setTextColor(if (item.selected) 0xFF72E0DF.toInt() else 0xFFF7F9FF.toInt())
                textSize = 16f
                typeface = if (item.selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER_VERTICAL
                minHeight = dp(58)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                background = android.graphics.drawable.StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), GradientDrawable().apply {
                        setColor(0xFF283849.toInt()); cornerRadius = dp(8).toFloat(); setStroke(dp(2), 0xFF72E0DF.toInt())
                    })
                    addState(intArrayOf(), GradientDrawable().apply {
                        setColor(if (item.selected) 0xFF182533.toInt() else 0x00000000); cornerRadius = dp(8).toFloat()
                    })
                }
                isFocusable = true; isClickable = true
                setOnClickListener { dialog.dismiss(); item.onClick() }
            }
            rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        }
        scroll.addView(rows)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        dialog.setContentView(panel)
        handler.removeCallbacks(hideChromeRunnable)
        val opener = currentFocus
        chromeLayer.alpha = 0f
        dialog.setOnDismissListener {
            if (playbackMenu === dialog) playbackMenu = null
            if (!isFinishing && !isDestroyed && playbackMenu == null && infoDialog == null) {
                chromeLayer.alpha = 1f
                if (controlsVisible && opener?.isShown == true) opener.requestFocus()
                scheduleHideChrome()
            }
        }
        if (parent != null) dialog.setOnCancelListener {
            if (!isFinishing && !isDestroyed && !endHandled) showOptions(parent)
        }
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.let { window ->
            window.setBackgroundDrawableResource(android.R.color.transparent)
            window.setDimAmount(0.58f)
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.setLayout(minOf(dp(380), resources.displayMetrics.widthPixels), -1)
            window.setGravity(Gravity.END)
            window.decorView.setPadding(0, 0, 0, 0)
        }
        dialog.show()
        dialog.window?.setLayout(minOf(dp(380), resources.displayMetrics.widthPixels), -1)
        dialog.window?.setGravity(Gravity.END)
        rows.getChildAt(items.indexOfFirst { it.selected || it.label == focus }.coerceAtLeast(0))?.requestFocus()
    }

    private fun playbackModeLabel(pb: VideoClient.Playback): String = if (pb.info.backend == "preview") {
        when (pb.info.mode) {
            "direct" -> "Direct Play"
            "remux" -> "Remux (original video and audio)"
            "audio" -> "Audio Transcode (original video)"
            "transcode" -> "Video Transcode"
            else -> "Playback"
        }
    } else if (pb.mode == "direct") "Direct Play" else "Transcode (${pb.info.backend})"

    private fun showPlaybackInfoDialog() {
        val pb = session ?: return
        infoDiagnostics = null
        val text = TextView(this).apply { setTextColor(0xFFF3EEDF.toInt()); textSize = 14f; setPadding(dp(24), dp(8), dp(24), dp(8)) }
        val scroll = android.widget.ScrollView(this).apply { addView(text) }
        val dialog = UnisonDialogBuilder(this).setTitle("Playback Info").setView(scroll).setPositiveButton("Close", null).create()
        val parent = returnOption
        returnOption = null
        handler.removeCallbacks(hideChromeRunnable)
        if (parent != null) dialog.setOnCancelListener {
            if (!isFinishing && !isDestroyed && !endHandled) showOptions(parent)
        }
        infoDialog = dialog
        infoText = text
        infoPollSession = pb.sessionId
        infoPollRequest++
        infoPlaybackRequest = playbackRequest
        dialog.setOnDismissListener {
            if (infoDialog === dialog) {
                infoDialog = null; infoText = null; infoPollSession = null; infoPollRequest++
                handler.removeCallbacks(infoPollRunnable)
                if (!isFinishing && !isDestroyed && playbackMenu == null) {
                    chromeLayer.alpha = 1f
                    scheduleHideChrome()
                }
            }
        }
        dialog.show()
        renderPlaybackInfo(pb.sessionId)
        if (pb.info.backend == "preview") handler.post(infoPollRunnable)
    }

    private fun renderPlaybackInfo(sid: String) {
        val pb = session?.takeIf { it.sessionId == sid } ?: return
        val info = pb.info
        val d = infoDiagnostics
        val lines = mutableListOf(
            "Mode: ${playbackModeLabel(pb)}",
            "Reason: ${info.reason}",
            "Container: ${info.container.uppercase()}",
            "Video: ${info.videoCodec.uppercase()} · ${info.resolution}${if (info.hdr.isNotBlank()) " · ${info.hdr}" else ""}",
            "Audio: ${info.audioCodec.uppercase()} (${info.audioChannels} ch)",
            "Subtitles: ${info.subtitleMode}",
            if (info.bitrateKbps > 0) "Bitrate: ${"%.2f".format(info.bitrateKbps / 1000.0)} Mbps" else "Bitrate: —",
        )
        if (pb.info.backend == "preview") {
            lines += "Engine: ${d?.engine?.takeIf { it.isNotBlank() } ?: "Loading…"}"
            if (d != null) {
                lines += "Rendition: ${d.rendition.ifBlank { "—" }}${if (d.adaptive) " · Adaptive" else ""}"
                if (d.segmentMs > 0) lines += "Last segment · ${d.bitrateKbps} kbps · ${d.segmentMs} ms"
                if (d.speedX > 0) lines += "Encoder speed · ${"%.2f×".format(d.speedX)}"
                if (d.adaptive || d.fallbacks > 0) lines += "Switches · ${d.switches}   Fallbacks · ${d.fallbacks}"
                val gpu = listOf("Encode" to d.gpuEncodePct, "Decode" to d.gpuDecodePct).filter { it.second >= 0 }.joinToString(" · ") { "${it.first} ${it.second}%" }
                if (gpu.isNotBlank() || d.gpuMemoryMiB >= 0 || d.gpuTempC >= 0) lines += "GPU: ${listOfNotNull(gpu.takeIf { it.isNotBlank() }, if (d.gpuMemoryMiB >= 0) "${d.gpuMemoryMiB}/${d.gpuTotalMiB} MiB" else null, if (d.gpuTempC >= 0) "${d.gpuTempC}°C" else null).joinToString(" · ")}"
            }
            val exo = player
            if (exo != null) {
                val bufferSec = ((exo.bufferedPosition - exo.currentPosition).coerceAtLeast(0L) / 1000.0)
                val size = exo.videoSize
                lines += "Buffer: ${"%.1f".format(bufferSec)} s · Video size: ${if (size.width > 0 && size.height > 0) "${size.width}×${size.height}" else "—"}"
            }
        }
        infoText?.text = lines.joinToString("\n")
    }

    private fun togglePlayPause() {
        val exo = player ?: return
        if (endHandled) { replay(); return }
        if (exo.isPlaying) {
            wantPlay = false
            exo.pause()
        } else {
            wantPlay = true
            exo.play()
        }
        scheduleHideChrome()
    }

    private fun seekRelative(deltaMs: Long) {
        if (player == null) return
        val dur = effectiveDurationMs()
        val next = (currentTimelinePosMs() + deltaMs).coerceIn(0L, if (dur > 0) dur else Long.MAX_VALUE)
        seekTo(next)
        scheduleHideChrome()
    }

    private fun toggleLock() {
        locked = !locked
        lockBtn.visibility = View.GONE
        showFeedback(if (locked) "Screen locked" else "Unlocked")
        setChromeVisible(!locked)
    }

    private fun enterPip() {
        val params = PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()
        enterPictureInPictureMode(params)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            scrubbing = false
            cancelThumbnail()
        } else if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
            handler.removeCallbacks(tickRunnable)
            wantPlay = false
            if (upNextBox.visibility == View.VISIBLE) upNextDismissed = true
            countdown.reset()
            player?.pause()
            saveProgressNow(force = false)
        }
        chromeLayer.visibility = if (isInPictureInPictureMode) View.GONE else if (controlsVisible) View.VISIBLE else View.GONE
        skipPill.visibility = View.GONE
        upNextBox.visibility = View.GONE
    }

    private fun setChromeVisible(show: Boolean) {
        lockBtn.visibility = View.GONE
        controlsVisible = show
        chromeLayer.visibility = if (show) View.VISIBLE else View.GONE
        handler.removeCallbacks(hideChromeRunnable)
        if (show) {
            if (!endHandled) hideUpNext()
            if (isTvMode) playPauseBtn.requestFocus()
            scheduleHideChrome()
        }
    }

    private fun scheduleHideChrome() {
        handler.removeCallbacks(hideChromeRunnable)
        if (playbackMenu != null || infoDialog != null || scrubbing) return
        if (!isTvMode || player?.isPlaying == true) handler.postDelayed(hideChromeRunnable, if (isTvMode) 4_500L else 3_500L)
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
        val pDur = (player?.duration ?: C.TIME_UNSET).takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        val pb = session ?: return pDur
        return VideoTimelineMath.effectiveDurationMs(pDur, pb.durationMs, pb.mode, pb.info.backend, pb.startMs)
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

    private fun TextView.tvControl(round: Boolean) {
        setDefaultFocusHighlightEnabled(false)
        if (!round) {
            textSize = 15f
            minWidth = dp(82)
            setPadding(dp(16), 0, dp(16), 0)
        }
        fun fill(tint: Int) = GradientDrawable().apply {
            if (round) shape = GradientDrawable.OVAL else cornerRadius = dp(TvStyle.radius).toFloat()
            setColor(tint)
        }
        val focus = intArrayOf(android.R.attr.state_focused)
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(focus, fill(TvStyle.focus))
            addState(intArrayOf(), fill(TvStyle.secondary))
        }
        setTextColor(android.content.res.ColorStateList(arrayOf(focus, intArrayOf()), intArrayOf(0xFF07121A.toInt(), Color.WHITE)))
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
        isFocusable = isTvMode
        if (isTvMode) tvControl(false)
        isFocusableInTouchMode = false
        setOnClickListener { onTap() }
    }

    private fun updateTitles() {
        titleView.text = currentTitle
        val line = currentSubtitle.trim().replace(Regex("""^(?:Play|Resume|Continue watching)\s*(?=S\d+\s*E\d+|$)""", RegexOption.IGNORE_CASE), "")
        subtitleView.text = line
        subtitleView.visibility = if (line.isBlank() || line == currentTitle) View.GONE else View.VISIBLE
    }

    private fun playerButton(icon: Int, label: String, size: Int = 50, action: () -> Unit) = ImageButton(this).apply {
        id = View.generateViewId()
        contentDescription = label
        setImageResource(icon)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        val pad = dp(if (size > 60) 12 else 11)
        setPadding(pad, pad, pad, pad)
        scaleType = ImageView.ScaleType.FIT_CENTER
        val focus = intArrayOf(android.R.attr.state_focused)
        val press = intArrayOf(android.R.attr.state_pressed)
        fun disc(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        background = android.graphics.drawable.StateListDrawable().apply {
            addState(press, disc(TvStyle.focus))
            addState(focus, disc(Color.WHITE))
            addState(intArrayOf(), disc(if (isTvMode) Color.TRANSPARENT else 0x42000000))
        }
        imageTintList = android.content.res.ColorStateList(arrayOf(focus, press, intArrayOf()), intArrayOf(Color.BLACK, Color.BLACK, Color.WHITE))
        isFocusable = isTvMode
        isFocusableInTouchMode = false
        if (isTvMode) setDefaultFocusHighlightEnabled(false)
        setOnClickListener { action() }
    }

    // D-pad adjustment does not trigger SeekBar.onStopTrackingTouch.
    private fun seekWithRemote(key: Int): Boolean {
        val delta = when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -10_000L
            KeyEvent.KEYCODE_DPAD_RIGHT -> 10_000L
            else -> return false
        }
        seekRelative(delta)
        showFeedback(if (delta < 0) "-10s" else "+10s")
        scheduleHideChrome()
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isTvMode && event.action == KeyEvent.ACTION_DOWN) {
            if (upNextBox.visibility == View.VISIBLE && !controlsVisible) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { endPrimary.requestFocus(); return true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { endSecondary.requestFocus(); return true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                        when {
                            !endHandled -> { setChromeVisible(true); scheduleHideChrome() }
                            event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN && endReplay.visibility == View.VISIBLE -> endReplay.requestFocus()
                            event.keyCode == KeyEvent.KEYCODE_DPAD_UP && endReplay.hasFocus() -> endPrimary.requestFocus()
                        }
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                        return super.dispatchKeyEvent(event)
                }
            }
            if (controlsVisible && currentFocus === seekBar && seekWithRemote(event.keyCode)) return true
            if (event.repeatCount > 0) return super.dispatchKeyEvent(event)
            if (controlsVisible) scheduleHideChrome()
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlayPause(); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY -> { if (endHandled) replay() else { wantPlay = true; player?.play() }; return true }
                KeyEvent.KEYCODE_MEDIA_PAUSE -> { wantPlay = false; player?.pause(); return true }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seekRelative(-10_000L); showFeedback("-10s"); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekRelative(10_000L); showFeedback("+10s"); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (!controlsVisible) {
                        if (skipPill.visibility == View.VISIBLE) { skipPill.performClick(); return true }
                        setChromeVisible(true)
                        scheduleHideChrome()
                        return true
                    }
                    if (currentFocus == null || currentFocus === playerView) {
                        playPauseBtn.requestFocus()
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (!controlsVisible) {
                        setChromeVisible(true)
                        when (event.keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                seekBar.requestFocus()
                                seekWithRemote(event.keyCode)
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> seekBar.requestFocus()
                            else -> Unit
                        }
                        scheduleHideChrome()
                        return true
                    }
                    // Let Android move focus between controls and operate the seek bar.
                    if (currentFocus == null || currentFocus === playerView) {
                        playPauseBtn.requestFocus()
                        return true
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        if (!(BuildConfig.DEBUG && layoutTest)) {
            handler.removeCallbacks(tickRunnable)
            handler.post(tickRunnable)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
    }

    override fun onPause() {
        activityResumed = false
        super.onPause()
        if (!isInPictureInPictureMode) {
            wantPlay = false
            if (upNextBox.visibility == View.VISIBLE) upNextDismissed = true
            countdown.reset()
            player?.pause()
            saveProgressNow(force = false)
        }
    }

    override fun onStop() {
        handler.removeCallbacks(tickRunnable)
        wantPlay = false
        countdown.reset()
        player?.pause()
        saveProgressNow(force = false)
        super.onStop()
    }

    override fun onDestroy() {
        outputDialog?.dismiss()
        stillWatchingDialog?.dismiss()
        playbackMenu?.dismiss()
        playbackMenu = null
        cancelThumbnail()
        previewIo.shutdownNow()
        markerIo.shutdownNow()
        infoPollRequest++
        infoPollSession = null
        handler.removeCallbacks(infoPollRunnable)
        infoDialog?.dismiss()
        previewSubtitles?.stop()
        previewSubtitles = null
        handler.removeCallbacksAndMessages(null)
        val sid = session?.sessionId
        val pos = currentTimelinePosMs(player, session)
        val dur = effectiveDurationMs()
        val itemId = currentItemId
        val finished = previewFinished.takeIf { session?.info?.backend == "preview" }
        val base = conflictState.baseForSave(force = false)
        val skipSave = conflictState.shouldSkipDestroySave()
        player?.release()
        player = null
        io.execute {
            if (!readOnlyProbe && !skipSave && pos > 0 && !endHandled) runCatching { client.savePosition(itemId, pos, dur, base, finished) }
            if (sid != null) runCatching { client.closeSession(sid) }
        }
        super.onDestroy()
    }
}
