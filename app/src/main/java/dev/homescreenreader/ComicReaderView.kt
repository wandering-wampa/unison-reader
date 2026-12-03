package dev.homescreenreader

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The native comic page reader: one page or a two-page spread on a near-black stage, turned only by the reader's own
 * action (tap, swipe, key, [next], [previous], [goTo]). It knows nothing of the server or of saved places: it is given a
 * [ComicPageSource] and tells the host what is on screen. Pages are decoded off the main thread at the size they occupy
 * and sharpened when the reader has zoomed in; only the pages on screen, the next two and the one before are kept.
 * Everything here runs on the main thread except the loader's workers, whose results are checked before they are used.
 */
class ComicReaderView(context: Context) : View(context) {
    /** "ltr" or "rtl". */
    var direction: String = "ltr"
        set(value) {
            val v = if (value == "rtl") "rtl" else "ltr"
            if (v == field) return
            field = v; rtl = v == "rtl"; clampPan(); reorderStops(); invalidate()
        }
    /** Two pages side by side when asked for and the view is wider than tall. */
    var twoPages: Boolean = false
        set(value) { if (value == field) return; field = value; rebuildScene(); reconcile(); plan(); invalidate() }
    /** False: the whole page or spread fits the screen. True: it fills the width and pans vertically. */
    var fitWidth: Boolean = false
        set(value) { if (value == field) return; field = value; rebuildScene(); plan(); invalidate() }

    /** (anchor page, last page on screen, whether the reader's own action brought it). Opening and re-layout report false. */
    var onShown: (anchor: Int, last: Int, byReader: Boolean) -> Unit = { _, _, _ -> }
    var onMiddleTap: () -> Unit = {}
    /** The reader asked for the page after the last; the view stays where it is. */
    var onPastEnd: () -> Unit = {}
    /** The reader asked for the page before the first. */
    var onBeforeStart: () -> Unit = {}
    /** While this says true, a touch on the page does nothing but a tap, which goes to [onBlockedTap] (the screen's panel is open over the page). */
    var tapBlocker: () -> Boolean = { false }
    var onBlockedTap: () -> Unit = {}
    private var blocked = false
    private var blockX = 0f
    private var blockY = 0f

    /** The preference "Panel by panel", kept by the host: a scene the reader arrives on that has stops opens in panel view. */
    var panelsOn: Boolean = false
    /** The server's panels for this issue as the host knows them now. Storing newer data never moves or re-zooms what is on screen. */
    var panelData: ((Int) -> ComicPanelRules.PageData?)? = null
    /** The reader's own gesture changed the mode: a double tap entered panel view (true), a pinch to the whole page or a double tap in the middle left it (false). */
    var onPanelMode: (Boolean) -> Unit = {}
    /** The reader is looking at stop `(page, index)` by their own action; `inScene` is true for a step inside the scene (a page turn has reported the page already). */
    var onStop: (page: Int, index: Int, inScene: Boolean) -> Unit = { _, _, _ -> }

    /** The anchor page (the first page of the spread on screen). */
    val current: Int get() = anchor

    /** The stop on screen as `(page, index)` (index -1 is the whole page inside a spread), or null when the scene is shown whole. */
    val stopId: Pair<Int, Int>? get() = sceneStops.getOrNull(stopAt)?.let { it.page to it.index }
    /** Position of the stop on screen in the scene's list, -1 when whole (for the instrumented checks). */
    internal val stopIndex: Int get() = stopAt
    /** How many stops the scene has (0 until its pictures were first drawn, and for a scene with none). */
    internal val stopCount: Int get() = sceneStops.size
    internal val inPanelView: Boolean get() = stopAt >= 0
    /** True once the scene's stops are decided (its pictures were drawn). */
    internal val stopsDecided: Boolean get() = stopsFixed

    /** How many page bitmaps this view holds (on screen, ahead and behind), for the instrumented checks. */
    internal val liveBitmaps: Int get() = slots.values.count { it.bitmap != null }

    private class Slot(val page: Int) {
        var bitmap: Bitmap? = null
        var srcW = 0; var srcH = 0; var sample = 1
        var hi = false
        var failed = false
        var job: ComicPageLoader.Ticket? = null
        var jobUrgent = false; var jobHi = false
    }

    private class OutPage(val bitmap: Bitmap, val dst: RectF)

    private var rtl = false
    private var source: ComicPageSource? = null
    private var count = 0
    private var anchor = 0
    private var span = 1
    private var shapeW = IntArray(0)
    private var shapeH = IntArray(0)
    private val slots = HashMap<Int, Slot>()
    private var loader: ComicPageLoader? = null
    private var attached = false
    private var needInitial = false
    private var snapPending = false
    private var reportedAnchor = -1
    private var reportedLast = -1
    private var backToken = 0
    private val backTickets = ArrayList<ComicPageLoader.Ticket>()

    private var zoom = 1f
    private var tx = 0f
    private var ty = 0f
    private var zoomAnim: ValueAnimator? = null

    // Panel view. The scene's stops are fixed when its pictures are first drawn (see fixStops); stopAt is -1 for the whole scene.
    private var sceneStops: List<ComicPanelRules.Stop> = emptyList()
    private var stopAt = -1
    private var stopsFixed = false
    private var arriveDir = 1
    private var wantStop: Pair<Int, Int>? = null
    private var holdWhole = false
    private var sceneByReader = false
    private var pinchFromPanel = false
    private var panelAnim: ValueAnimator? = null
    private var dimAmount = 0f
    private val dimRect = RectF()
    private var edgeTapStepped = false
    private var lastEdgeStep = 0L
    private var held = false
    private var initialNow = false
    private var pairSecond = false
    private var tapCandidate = false
    private var downTime = 0L
    private val dimPaint = Paint().apply { color = STAGE; style = Paint.Style.FILL }
    private var outDim: RectF? = null
    private var scaling = false
    private var multi = false
    private var flingSeen = false
    private var downX = 0f
    private var downY = 0f
    private var restLeft = true
    private var restRight = true
    private var lastFx = 0f
    private var lastFy = 0f

    private var outScene: List<OutPage>? = null
    private var slideT = 1f
    private var slideFrom = 0
    private var slider: ValueAnimator? = null

    private var waitingSince = 0L
    private var hardware = true
    private var maxBitmap = 4096
    private val graveyard = ArrayList<Bitmap>()
    private val handler = Handler(Looper.getMainLooper())
    private val settle = Runnable { ensureSharpness() }
    private val sweep = Runnable { sweepGraveyard() }

    // The spread's geometry in content units (every page scaled to the tallest page's height, side by side, no gap).
    private val pw = FloatArray(2)
    private val ph = FloatArray(2)
    private val gRects = arrayOf(RectF(), RectF())
    private val gPages = IntArray(2)
    private val gPh = FloatArray(2)
    private var gN = 0
    private var gCW = 0f
    private var gCH = 0f
    private var gFit = 1f
    private val dst = RectF()

    private val density = resources.displayMetrics.density
    private val pagePaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { isFilterBitmap = true }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = MUTED; strokeWidth = 3f * density }
    private val failPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD5DCE1.toInt(); textAlign = Paint.Align.CENTER; textSize = sp(16f) }
    private val failSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MUTED; textAlign = Paint.Align.CENTER; textSize = sp(14f) }
    private val ringBox = RectF()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFling = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 4f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            zoomAnim?.cancel(); handler.removeCallbacks(settle)
            // A pinch in panel view takes the picture over from the panel's transform (see afterZoom for where it ends).
            if (stopAt >= 0 || panelAnim != null) { finishPanelAnim(); pinchFromPanel = true; stopAt = -1 }
            scaling = true; lastFx = detector.focusX; lastFy = detector.focusY
            return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            tx += detector.focusX - lastFx; ty += detector.focusY - lastFy
            lastFx = detector.focusX; lastFy = detector.focusY
            applyZoom(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            invalidate()
            return true
        }
        override fun onScaleEnd(detector: ScaleGestureDetector) { scaling = false; afterZoom() }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (edgeTapStepped) { edgeTapStepped = false; return true } // an edge tap in panel view stepped at once, on finger up
            tapAt(e.x); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { doubleTapAt(e.x, e.y); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (scaling || multi || e2.pointerCount > 1) return false
            if (stopAt >= 0 || panelAnim != null) return true // panel view has no panning
            panBy(-distanceX, -distanceY)
            return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (scaling || multi || !ComicRules.isHorizontal(velocityX, velocityY) || abs(velocityX) < minFling) return false // falls through to the distance rule
            val step = ComicRules.stepForSwipe(velocityX, rtl)
            if (step == 0) return false
            // Zoomed in, a fling only turns when the picture was already resting on the edge it is pushed against.
            if (stopAt < 0 && zoom > 1.01f && !(if (velocityX < 0f) restRight else restLeft)) { flingSeen = true; return false }
            flingSeen = true
            stepBy(step)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    init {
        setBackgroundColor(STAGE)
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        defaultFocusHighlightEnabled = false
    }

    // ---- Public

    /**
     * Shows [page] from [source]. Opening is not a turn. With [snapToPairs] the page is snapped as [goTo] does; a host
     * that reopens at [current] after a rotation passes false so the anchor it was given is kept.
     */
    fun open(source: ComicPageSource, page: Int, snapToPairs: Boolean = true, remembered: Pair<Int, Int>? = null, whole: Boolean = false) {
        closeWork()
        stopAt = -1; sceneStops = emptyList(); stopsFixed = false; dimAmount = 0f; pinchFromPanel = false
        wantStop = remembered; holdWhole = whole; arriveDir = 1; sceneByReader = false
        this.source = source
        count = source.count
        shapeW = IntArray(count); shapeH = IntArray(count)
        anchor = page.coerceIn(0, max(0, count - 1)); span = 1
        reportedAnchor = -1; reportedLast = -1
        needInitial = count > 0
        snapPending = snapToPairs
        resetZoom()
        if (attached && count > 0) loader = ComicPageLoader(source)
        if (needInitial && width > 0 && height > 0) initialShow()
        invalidate()
    }

    /** A jump (scrubber, "Go there"): lands on the default pairing, as `snap()` does on the web. */
    fun goTo(page: Int) {
        if (source == null || count == 0 || needInitial) return
        arriveDir = 1; wantStop = null; holdWhole = false
        show(ComicRules.snap(page, count, twoOn(), ::isWide), true, 0)
    }

    /** One step forward or back: the next stop in panel view, else the next page. */
    fun next() = stepBy(1)
    fun previous() = stepBy(-1)

    // ---- Turning

    /** A step of the reader's: inside the scene to the next stop, or, past its last (first) stop or with none, the page turns. */
    private fun stepBy(dir: Int) {
        if (source == null || needInitial || count == 0) return
        if (stopAt >= 0) {
            val n = ComicPanelRules.step(sceneStops.size, stopAt, dir)
            if (n >= 0) { goToStop(n, true); return }
        }
        turn(dir)
    }

    private fun turn(step: Int) {
        if (source == null || needInitial || count == 0) return
        arriveDir = step; wantStop = null; holdWhole = false
        if (step > 0) {
            val last = anchor + span - 1
            if (last >= count - 1) { onPastEnd(); return }
            show(last + 1, true, slideIn(1))
        } else {
            if (anchor <= 0) { onBeforeStart(); return }
            goBack()
        }
    }

    /** +1 when the new page comes in from the right: next when reading left to right, previous when right to left. */
    private fun slideIn(step: Int) = if ((step > 0) != rtl) 1 else -1

    private fun goBack() {
        val a = anchor
        val unknown = ArrayList<Int>(2)
        if (twoOn() && a >= 3 && !(known(a - 2) && isWide(a - 2))) {
            if (!known(a - 2)) unknown += a - 2
            if (!known(a - 1)) unknown += a - 1
        }
        val ld = loader
        if (unknown.isEmpty() || ld == null) { show(ComicRules.backAnchor(a, count, twoOn(), ::isWide), true, slideIn(-1)); return }
        // Going back across a pair needs the shapes of the two pages before: read their headers first.
        backTickets.forEach { it.cancel() }; backTickets.clear()
        val token = ++backToken
        var left = unknown.size
        for (p in unknown) backTickets.add(ld.shape(p, true) { w, h ->
            if (token != backToken) return@shape
            if (w > 0 && h > 0) { shapeW[p] = w; shapeH[p] = h }
            if (--left == 0) show(ComicRules.backAnchor(a, count, twoOn(), ::isWide), true, slideIn(-1))
        })
    }

    private fun show(a: Int, byReader: Boolean, from: Int) {
        if (source == null || count == 0) return
        endSlide(); finishPanelAnim()
        if (!initialNow) held = false
        val out = if (from != 0 && animationsOn() && ready()) captureScene() else null
        backToken++
        anchor = a.coerceIn(0, count - 1)
        span = spanAt(anchor)
        newScene(byReader)
        for (i in 0 until span) slots[anchor + i]?.failed = false // a page that failed is tried again when it is turned to
        waitingSince = 0L
        plan()
        publish(byReader)
        if (out != null && ready()) startSlide(out, from)
        invalidate()
    }

    private fun publish(byReader: Boolean) {
        val last = anchor + span - 1
        reportedAnchor = anchor; reportedLast = last
        describe()
        onShown(anchor, last, byReader)
    }

    private fun initialShow() {
        needInitial = false
        if (snapPending) anchor = ComicRules.snap(anchor, count, twoOn(), ::isWide)
        snapPending = false
        span = spanAt(anchor)
        initialNow = true
        show(anchor, false, 0)
        initialNow = false
    }

    /** The spread at the anchor may change when a page's header is read or the layout changes; the anchor never does. */
    private fun reconcile() {
        if (source == null || needInitial || count == 0) return
        val s = spanAt(anchor)
        if (s != span) { span = s; waitingSince = 0L }
        if (anchor + span - 1 != reportedLast) publish(false)
        clampPan()
    }

    private fun twoOn() = twoPages && width > height
    private fun spanAt(a: Int) = ComicRules.spanAt(a, count, twoOn(), ::isWide)
    private fun known(p: Int) = p in shapeW.indices && shapeW[p] > 0 && shapeH[p] > 0
    private fun isWide(p: Int) = known(p) && shapeW[p] > shapeH[p]

    /**
     * The first scene's first drawing waits (the waiting state shows, decoding goes on) until [releaseHold]: the host uses it so that
     * panel data that is about to arrive can decide the first scene's stop. Set before [open]; a page turn is never held.
     */
    var holdFirstScene: Boolean
        get() = held
        set(v) { held = v }

    fun releaseHold() {
        if (!held) return
        held = false
        settleScene(); invalidate()
    }

    private fun ready(): Boolean {
        if (held) return false
        for (i in 0 until span) {
            val s = slots[anchor + i] ?: return false
            if (s.bitmap == null && !s.failed) return false
        }
        return true
    }

    // ---- Loading

    private fun plan() {
        val src = source ?: return
        if (!attached || width <= 0 || height <= 0 || count == 0 || needInitial) return
        if (loader == null) loader = ComicPageLoader(src)
        val keep = ComicRules.keepAround(anchor, span, count)
        val it = slots.entries.iterator()
        while (it.hasNext()) {
            val s = it.next().value
            val shown = s.page >= anchor && s.page < anchor + span
            // Pages that are not wanted are let go, and a sharpened page that is left drops back to the small bitmap.
            if ((!shown && s.page !in keep) || (!shown && s.hi)) { drop(s); it.remove() }
        }
        for (i in 0 until span) want(anchor + i, true)
        for (p in keep) want(p, false)
        ensureSharpness()
        settleScene()
    }

    private fun want(page: Int, urgent: Boolean) {
        val s = slots.getOrPut(page) { Slot(page) }
        if (s.bitmap != null || s.failed) return
        val job = s.job
        if (job != null) {
            if (!urgent || s.jobUrgent) return
            job.cancel(); s.job = null // a preload that is now wanted goes to the front
        }
        request(s, urgent, false, baseScale())
    }

    private fun request(s: Slot, urgent: Boolean, hi: Boolean, scaleFor: (Int, Int) -> Float) {
        val ld = loader ?: return
        s.job?.cancel()
        s.jobUrgent = urgent; s.jobHi = hi
        lateinit var ticket: ComicPageLoader.Ticket
        ticket = ld.decode(s.page, urgent, maxBitmap, hardware, scaleFor) { d, err -> onDecoded(s, ticket, d, err) }
        s.job = ticket
    }

    /** Screen pixels per source pixel for a page of the given size shown alone at fit (half the width when it may be in a pair). */
    private fun baseScale(): (Int, Int) -> Float {
        val vw = width.toFloat(); val vh = height.toFloat(); val two = twoOn(); val fw = fitWidth
        return { w, h ->
            val bw = if (two && h > w) vw / 2f else vw
            if (fw) bw / w else min(bw / w, vh / h)
        }
    }

    private fun onDecoded(s: Slot, ticket: ComicPageLoader.Ticket, d: ComicPageLoader.Decoded?, err: Throwable?) {
        if (s.job !== ticket || slots[s.page] !== s || source == null) { d?.bitmap?.recycle(); return }
        s.job = null
        if (d != null) {
            val old = s.bitmap
            s.bitmap = d.bitmap; s.srcW = d.srcW; s.srcH = d.srcH; s.sample = d.sample
            s.hi = s.jobHi; s.failed = false
            old?.let(::release)
            if (d.srcW > 0 && d.srcH > 0) { shapeW[s.page] = d.srcW; shapeH[s.page] = d.srcH }
        } else if (s.bitmap == null) {
            s.failed = true // a sharper decode that fails keeps the picture it had
        }
        if (err != null) android.util.Log.w("ComicReader", "page ${s.page}: ${err.message}")
        reconcile()
        settleScene()
        ensureSharpness()
        invalidate()
    }

    /** Decodes a page again at the size it is now shown at when the bitmap in hand has fewer pixels than the page occupies. */
    private fun ensureSharpness() {
        if (!attached || !geometry()) return
        val s = gFit * zoom
        for (k in 0 until gN) {
            val slot = slots[gPages[k]] ?: continue
            val bmp = slot.bitmap ?: continue
            if (slot.job != null || slot.srcW <= 0) continue
            val need = s * gCH / gPh[k] // screen pixels per source pixel
            val have = bmp.width.toFloat() / slot.srcW
            if (need <= have * 1.05f) continue
            if (ComicRules.sampleSize(slot.srcW, slot.srcH, need, ComicRules.MAX_DECODE_PIXELS, maxBitmap) >= slot.sample) continue
            request(slot, true, zoom > 1.05f) { _, _ -> need }
        }
    }

    private fun scheduleSettle() { handler.removeCallbacks(settle); handler.postDelayed(settle, SETTLE_MS) }

    private fun drop(s: Slot) { s.job?.cancel(); s.job = null; s.bitmap?.let(::release); s.bitmap = null }

    /** A bitmap nothing in the slots refers to any more; it is recycled once a few frames have passed and nothing draws it. */
    private fun release(b: Bitmap) {
        graveyard.add(b)
        if (!handler.hasCallbacks(sweep)) handler.postDelayed(sweep, 100)
    }

    private fun sweepGraveyard() {
        val it = graveyard.iterator()
        while (it.hasNext()) {
            val b = it.next()
            if (slots.values.any { s -> s.bitmap === b } || outScene?.any { o -> o.bitmap === b } == true) continue
            it.remove()
            if (!b.isRecycled) b.recycle()
        }
        if (graveyard.isNotEmpty()) handler.postDelayed(sweep, 200)
    }

    private fun closeWork() {
        endSlide(); zoomAnim?.cancel(); handler.removeCallbacks(settle)
        backToken++; backTickets.forEach { it.cancel() }; backTickets.clear()
        loader?.close(); loader = null
        for (s in slots.values) drop(s)
        slots.clear()
    }

    // ---- Geometry, zoom and pan

    private fun geometry(): Boolean {
        if (source == null || width <= 0 || height <= 0 || count == 0 || needInitial) return false
        val n = min(span, 2)
        for (i in 0 until n) {
            val p = anchor + i
            if (known(p)) { pw[i] = shapeW[p].toFloat(); ph[i] = shapeH[p].toFloat() } else { pw[i] = 0f; ph[i] = 0f }
        }
        for (i in 0 until n) if (pw[i] <= 0f) {
            val o = if (n == 2) 1 - i else -1
            if (o >= 0 && pw[o] > 0f) { pw[i] = pw[o]; ph[i] = ph[o] } else { pw[i] = 1000f; ph[i] = 1500f }
        }
        var h = 0f
        for (i in 0 until n) h = max(h, ph[i])
        var x = 0f
        for (k in 0 until n) {
            val i = if (rtl && n == 2) 1 - k else k // right to left: the anchor is on the right
            val w = pw[i] * h / ph[i]
            gRects[k].set(x, 0f, x + w, h); gPages[k] = anchor + i; gPh[k] = ph[i]
            x += w
        }
        gN = n; gCW = x; gCH = h
        gFit = ComicRules.fitScale(gCW, gCH, width.toFloat(), height.toFloat(), fitWidth)
        return true
    }

    /** Panel view (and a pinch begun in it) is not held to the page's edges: the stop's rectangle is centred wherever it lies. */
    private fun panelFree() = stopAt >= 0 || pinchFromPanel || panelAnim != null

    private fun offX(s: Float) = if (panelFree()) tx else ComicRules.clampOffset(gCW * s, width.toFloat(), tx)
    private fun offY(s: Float) = if (panelFree()) ty else ComicRules.clampOffset(gCH * s, height.toFloat(), ty)

    private fun clampPan() {
        if (!geometry() || panelFree()) return
        val s = gFit * zoom
        tx = ComicRules.clampOffset(gCW * s, width.toFloat(), tx)
        ty = ComicRules.clampOffset(gCH * s, height.toFloat(), ty)
    }

    private fun resetZoom() { zoomAnim?.cancel(); zoom = 1f; tx = 0f; ty = 0f; clampPan() }

    private fun applyZoom(target: Float, fx: Float, fy: Float) {
        // Coming from a panel the picture may already be past the usual limit; it can be pinched back but not further out.
        val z = if (target > zoom) min(ComicRules.clampZoom(target), max(ComicRules.MAX_ZOOM, zoom)) else max(1f, target)
        if (geometry()) {
            val s0 = gFit * zoom; val s1 = gFit * z
            tx = fx - (fx - tx) / s0 * s1
            ty = fy - (fy - ty) / s0 * s1
            zoom = z
            clampPan()
        } else zoom = z
    }

    private fun afterZoom() {
        if (pinchFromPanel) { endPinchFromPanel(); return }
        if (zoom < 1.03f) { zoom = 1f; clampPan() }
        invalidate()
        scheduleSettle()
    }

    private fun animateZoom(target: Float, fx: Float, fy: Float) {
        zoomAnim?.cancel(); handler.removeCallbacks(settle)
        if (!animationsOn()) { applyZoom(target, fx, fy); afterZoom(); return }
        zoomAnim = ValueAnimator.ofFloat(zoom, target).apply {
            duration = 160
            addUpdateListener { applyZoom(it.animatedValue as Float, fx, fy); invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                var cancelled = false
                override fun onAnimationCancel(animation: Animator) { cancelled = true }
                override fun onAnimationEnd(animation: Animator) { if (!cancelled) afterZoom() }
            })
            start()
        }
    }

    private fun panBy(dx: Float, dy: Float) { tx += dx; ty += dy; clampPan(); invalidate() }

    // ---- Panel view

    private fun describe() {
        if (source == null || count == 0) return
        val base = if (span > 1) "Pages ${anchor + 1} and ${anchor + 2} of $count" else "Page ${anchor + 1} of $count"
        contentDescription = if (stopAt >= 0 && sceneStops.isNotEmpty()) "$base, panel ${stopAt + 1} of ${sceneStops.size}" else base
    }

    private fun computeStops(): List<ComicPanelRules.Stop> {
        val data = panelData ?: return emptyList()
        return ComicPanelRules.stops(List(min(span, 2)) { anchor + it }, rtl, data)
    }

    /** A new scene starts whole; its stops are decided when its pictures are first drawn ([settleScene]). */
    private fun newScene(byReader: Boolean) {
        finishPanelAnim()
        stopAt = -1; sceneStops = emptyList(); stopsFixed = false; dimAmount = 0f; pinchFromPanel = false; sceneByReader = byReader
        resetZoom()
    }

    /** The geometry changed under the same scene (rotation, spread or fit changed): the same stop, or whole, comes back. */
    private fun rebuildScene() {
        finishPanelAnim()
        if (stopsFixed) { val id = stopId; wantStop = id; holdWhole = id == null }
        arriveDir = 1; sceneByReader = false
        stopAt = -1; sceneStops = emptyList(); stopsFixed = false; dimAmount = 0f; pinchFromPanel = false
        resetZoom()
    }

    /** The direction changed: the same stops in the other reading order, the same picture. */
    private fun reorderStops() {
        if (!stopsFixed || stopAt < 0) return
        val id = stopId ?: return
        val fresh = computeStops()
        val k = ComicPanelRules.find(fresh, id.first, id.second)
        if (k >= 0) { sceneStops = fresh; stopAt = k; describe() }
    }

    private fun settleScene() { if (!stopsFixed && !needInitial && source != null && ready()) fixStops() }

    /** Decides the scene's stops, once, when its pictures are first drawn: late data never changes them. */
    private fun fixStops() {
        if (stopsFixed || !geometry()) return
        stopsFixed = true
        sceneStops = computeStops()
        val remembered = wantStop?.let { ComicPanelRules.find(sceneStops, it.first, it.second) } ?: -1
        val at = if (holdWhole) -1 else ComicPanelRules.arrive(sceneStops.size, panelsOn, arriveDir, remembered)
        wantStop = null; holdWhole = false; arriveDir = 1
        if (at >= 0) {
            stopAt = at
            val t = stopTarget(at)
            zoom = t.zoom; tx = t.tx; ty = t.ty
            dimRect.set(t.rect); dimAmount = 1f
            if (sceneByReader) sceneStops[at].let { onStop(it.page, it.index, false) }
            scheduleSettle()
        }
        describe()
        invalidate()
    }

    private class Target(val zoom: Float, val tx: Float, val ty: Float, val rect: RectF)

    /** Where the stop's rectangle is in content units. */
    private fun contentRect(s: ComicPanelRules.Stop, out: RectF): RectF {
        for (k in 0 until gN) if (gPages[k] == s.page) {
            val g = gRects[k]
            if (s.index < 0) return out.apply { set(g) }
            return out.apply { set(g.left + s.rect.x * g.width(), s.rect.y * gCH, g.left + (s.rect.x + s.rect.w) * g.width(), (s.rect.y + s.rect.h) * gCH) }
        }
        return out.apply { set(0f, 0f, gCW, gCH) }
    }

    private fun stopTarget(k: Int): Target {
        val r = contentRect(sceneStops[k], RectF())
        val f = ComicPanelRules.fit(r.left, r.top, r.width(), r.height(), width.toFloat(), height.toFloat(), gFit)
        return Target(f.scale / gFit, f.tx, f.ty, r)
    }

    private fun wholeTarget(): Target {
        val s = gFit
        return Target(1f, ComicRules.clampOffset(gCW * s, width.toFloat(), 0f), ComicRules.clampOffset(gCH * s, height.toFloat(), 0f), RectF(0f, 0f, gCW, gCH))
    }

    /** Moves to stop [k] (a step of the reader's): 220 ms, decelerating; a step made during the last one finishes it first. */
    private fun goToStop(k: Int, byReader: Boolean) {
        if (k !in sceneStops.indices || !geometry()) return
        finishPanelAnim()
        stopAt = k
        val t = stopTarget(k)
        animateTo(t.zoom, t.tx, t.ty, t.rect, 1f)
        describe()
        if (byReader) sceneStops[k].let { onStop(it.page, it.index, true) }
    }

    private fun leaveToWhole() {
        if (!geometry()) return
        finishPanelAnim()
        stopAt = -1
        val t = wholeTarget()
        animateTo(t.zoom, t.tx, t.ty, dimRect, 0f)
        describe()
    }

    private fun finishPanelAnim() { panelAnim?.end() }

    private fun animateTo(tz: Float, ttx: Float, tty: Float, rect: RectF, dim: Float) {
        val z0 = zoom; val x0 = tx; val y0 = ty; val d0 = dimAmount
        val r1 = RectF(rect)
        if (dim > 0f && d0 == 0f) dimRect.set(0f, 0f, gCW, gCH) // entering: the dim closes in from the whole scene
        val from = RectF(dimRect)
        fun apply(f: Float) {
            zoom = z0 + (tz - z0) * f; tx = x0 + (ttx - x0) * f; ty = y0 + (tty - y0) * f
            dimAmount = d0 + (dim - d0) * f
            dimRect.set(from.left + (r1.left - from.left) * f, from.top + (r1.top - from.top) * f, from.right + (r1.right - from.right) * f, from.bottom + (r1.bottom - from.bottom) * f)
        }
        zoomAnim?.cancel(); handler.removeCallbacks(settle)
        if (!animationsOn()) { apply(1f); invalidate(); scheduleSettle(); return }
        panelAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PANEL_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { apply(it.animatedValue as Float); invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (panelAnim === animation) panelAnim = null
                    apply(1f); invalidate(); scheduleSettle()
                }
            })
            start()
        }
    }

    /** The pinch begun in panel view is over: the whole page leaves panel view (the preference goes off); anything else stays free zoom. */
    private fun endPinchFromPanel() {
        pinchFromPanel = false
        if (!geometry()) { invalidate(); return }
        if (zoom < 1.1f) {
            val t = wholeTarget()
            animateTo(1f, t.tx, t.ty, dimRect, 0f)
            onPanelMode(false)
        } else {
            val s = gFit * zoom
            animateTo(zoom, ComicRules.clampOffset(gCW * s, width.toFloat(), tx), ComicRules.clampOffset(gCH * s, height.toFloat(), ty), dimRect, 0f)
        }
        describe()
    }

    /** The page and the place on it (fractions) under a screen point, for entering at the stop under a double tap. */
    private fun pageAt(x: Float, y: Float): Triple<Int, Float, Float> {
        val s = gFit * zoom
        val ex = offX(s); val ey = offY(s)
        var best = 0; var bestD = Float.MAX_VALUE
        for (k in 0 until gN) {
            val r = gRects[k]
            val l = ex + r.left * s; val rr = ex + r.right * s
            val d = if (x < l) l - x else if (x > rr) x - rr else 0f
            if (d < bestD) { best = k; bestD = d }
        }
        val r = gRects[best]
        val l = ex + r.left * s; val t = ey + r.top * s
        val fx = ((x - l) / max(1f, r.width() * s)).coerceIn(0f, 1f); val fy = ((y - t) / max(1f, r.height() * s)).coerceIn(0f, 1f)
        return Triple(gPages[best], fx, fy)
    }

    /** Enters panel view at stop [k] of [stops] (read now, from the newest data): the reader's own double tap or switch. */
    private fun enterPanelView(stops: List<ComicPanelRules.Stop>, k: Int) {
        finishPanelAnim(); zoomAnim?.cancel()
        sceneStops = stops; stopsFixed = true
        goToStop(k, true)
    }

    /** The "Panel by panel" switch turned on: the first stop of this scene, when it has any (read from the newest data). */
    fun enterPanelView() {
        if (source == null || needInitial || !ready() || !geometry() || stopAt >= 0) return
        val st = computeStops()
        if (st.isNotEmpty()) enterPanelView(st, 0)
    }

    /** The "Panel by panel" switch turned off: the whole page. */
    fun leavePanelView() { if (stopAt >= 0) leaveToWhole() }

    // ---- Input

    private fun tapAt(x: Float) {
        if (source == null || needInitial) return
        val zone = ComicRules.tapZone(x, width.toFloat())
        if (zone != 0 && zoom > 1.01f && stopAt < 0) { panBy(-zone * width * 0.8f, 0f); return } // zoomed in, the edges pan
        if (zone == 0) {
            var retry = false
            for (i in 0 until span) slots[anchor + i]?.let { if (it.failed) { it.failed = false; retry = true; want(it.page, true) } }
            if (retry) { waitingSince = 0L; invalidate() } else onMiddleTap()
            return
        }
        stepBy(ComicRules.stepForTap(zone, rtl))
    }

    private fun doubleTapAt(x: Float, y: Float) {
        if (source == null || needInitial || !ready()) return
        // The second tap of a pair whose first tap stepped as an edge tap is an edge tap too (it steps on finger up).
        if (pairSecond && ComicRules.tapZone(x, width.toFloat()) != 0) return
        if (stopAt >= 0) {
            // In panel view a double tap is only read in the middle third (the edges are two steps); there it leaves.
            if (ComicRules.tapZone(x, width.toFloat()) == 0) { tapCandidate = false; leaveToWhole(); onPanelMode(false) }
            return
        }
        tapCandidate = false // this double tap is one gesture: its second finger-up is not an edge tap
        if (zoom <= 1.05f && geometry()) {
            val st = computeStops() // the reader's own action reads the newest data
            if (st.isNotEmpty()) {
                val (page, fx, fy) = pageAt(x, y)
                onPanelMode(true)
                enterPanelView(st, ComicPanelRules.nearest(st, page, fx, fy).coerceAtLeast(0))
                return
            }
        }
        animateZoom(if (zoom > 1.05f) 1f else min(ComicRules.DOUBLE_TAP_ZOOM, ComicRules.MAX_ZOOM), x, y)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) { blocked = tapBlocker(); blockX = ev.x; blockY = ev.y }
        if (blocked) {
            if (ev.actionMasked == MotionEvent.ACTION_UP) { blocked = false; if (abs(ev.x - blockX) <= slop && abs(ev.y - blockY) <= slop) onBlockedTap() }
            else if (ev.actionMasked == MotionEvent.ACTION_CANCEL) blocked = false
            return true
        }
        if (source == null) return super.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = ev.x; downY = ev.y; multi = false; flingSeen = false
                tapCandidate = true; edgeTapStepped = false; downTime = ev.eventTime
                pairSecond = lastEdgeStep != 0L && ev.eventTime - lastEdgeStep < ViewConfiguration.getDoubleTapTimeout()
                if (geometry()) {
                    val w = gCW * gFit * zoom
                    restLeft = tx >= -1f; restRight = tx + w <= width + 1f
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> { multi = true; tapCandidate = false }
            MotionEvent.ACTION_MOVE -> if (tapCandidate && (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop)) tapCandidate = false
        }
        scaleDetector.onTouchEvent(ev)
        gestures.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP && tapCandidate && (stopAt >= 0 || pairSecond) && !multi && !scaling && ev.eventTime - downTime < TAP_MS) {
            // Panel view: an edge tap steps at once, on finger up (a double tap is only read in the middle third).
            val zone = ComicRules.tapZone(ev.x, width.toFloat())
            if (zone != 0 && source != null && !needInitial) { edgeTapStepped = true; lastEdgeStep = ev.eventTime; stepBy(ComicRules.stepForTap(zone, rtl)); return true }
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP) lastEdgeStep = 0L
        if (ev.actionMasked == MotionEvent.ACTION_UP && !flingSeen && !multi && !scaling && (zoom <= 1.01f || stopAt >= 0)) {
            // A slow swipe that is not a fling still turns when it went far enough and mostly sideways.
            val dx = ev.x - downX; val dy = ev.y - downY
            if (abs(dx) > max(width * 0.15f, slop * 4f) && abs(dx) > 1.5f * abs(dy)) stepBy(ComicRules.stepForSwipe(dx, rtl))
        }
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val step = when (keyCode) {
            KeyEvent.KEYCODE_PAGE_DOWN -> 1
            KeyEvent.KEYCODE_PAGE_UP -> -1
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (rtl) -1 else 1
            KeyEvent.KEYCODE_DPAD_LEFT -> if (rtl) 1 else -1
            KeyEvent.KEYCODE_SPACE -> if (event.isShiftPressed) -1 else 1
            else -> 0
        }
        if (step == 0) return super.onKeyDown(keyCode, event)
        stepBy(step)
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val what = if (stopAt >= 0) "panel" else "page"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, "Next $what"))
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, "Previous $what"))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { next(); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { previous(); true }
        else -> super.performAccessibilityAction(action, arguments)
    }

    // ---- Slide

    private fun animationsOn() = try { Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f } catch (_: Exception) { true }

    private fun captureScene(): List<OutPage>? {
        if (!geometry()) return null
        val s = gFit * zoom
        val ex = offX(s); val ey = offY(s)
        val out = ArrayList<OutPage>(2)
        for (k in 0 until gN) {
            val bmp = slots[gPages[k]]?.bitmap ?: continue
            val r = gRects[k]
            out += OutPage(bmp, RectF(ex + r.left * s, ey + r.top * s, ex + r.right * s, ey + r.bottom * s))
        }
        outDim = if (dimAmount > 0f) RectF(ex + dimRect.left * s, ey + dimRect.top * s, ex + dimRect.right * s, ey + dimRect.bottom * s) else null
        return if (out.isEmpty()) null else out
    }

    private fun startSlide(out: List<OutPage>, from: Int) {
        outScene = out; slideFrom = from; slideT = 0f
        slider = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = SLIDE_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { slideT = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) { if (slider === animation) endSlide() }
            })
            start()
        }
    }

    private fun endSlide() {
        slider?.let { it.removeAllUpdateListeners(); it.removeAllListeners(); it.cancel() }
        slider = null
        outDim = null
        if (outScene != null) { outScene = null; if (graveyard.isNotEmpty() && !handler.hasCallbacks(sweep)) handler.postDelayed(sweep, 100) }
        slideT = 1f
        invalidate()
    }

    // ---- Layout and drawing

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0 || source == null) return
        if (needInitial) { initialShow(); return }
        endSlide(); rebuildScene(); reconcile(); plan(); invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        if (source != null && !needInitial) { waitingSince = 0L; plan() }
    }

    override fun onDetachedFromWindow() {
        attached = false
        closeWork()
        super.onDetachedFromWindow()
    }

    override fun onDraw(c: Canvas) {
        maxBitmap = min(c.maximumBitmapWidth, c.maximumBitmapHeight)
        if (!c.isHardwareAccelerated && hardware) { hardware = false; post { for (s in slots.values) drop(s); plan() } }
        if (source == null || !geometry()) return
        val out = outScene
        if (out != null && slideT < 1f) {
            val w = width.toFloat()
            c.save(); c.translate(-slideFrom * w * slideT, 0f)
            for (o in out) if (!o.bitmap.isRecycled) c.drawBitmap(o.bitmap, null, o.dst, pagePaint)
            outDim?.let { drawDim(c, it.left, it.top, it.right, it.bottom, 1f) }
            c.restore()
            c.save(); c.translate(slideFrom * w * (1f - slideT), 0f); drawSpread(c); c.restore()
            return
        }
        if (ready()) { waitingSince = 0L; drawSpread(c) } else drawWaiting(c)
    }

    private fun drawSpread(c: Canvas) {
        val s = gFit * zoom
        val ex = offX(s); val ey = offY(s)
        for (k in 0 until gN) {
            val r = gRects[k]
            dst.set(ex + r.left * s, ey + r.top * s, ex + r.right * s, ey + r.bottom * s)
            val slot = slots[gPages[k]]
            val bmp = slot?.bitmap
            if (bmp != null && !bmp.isRecycled && (hardware || bmp.config != Bitmap.Config.HARDWARE)) c.drawBitmap(bmp, null, dst, pagePaint)
            else if (slot != null && slot.failed) drawFailure(c, dst)
        }
        if (dimAmount > 0f) drawDim(c, ex + dimRect.left * s, ey + dimRect.top * s, ex + dimRect.right * s, ey + dimRect.bottom * s, dimAmount)
    }

    /** Everything outside the rectangle is covered by the stage colour at 85 percent (times [amount]): dimmed, not masked. */
    private fun drawDim(c: Canvas, l: Float, t: Float, r: Float, b: Float, amount: Float) {
        dimPaint.alpha = (DIM_ALPHA * amount).toInt().coerceIn(0, 255)
        val w = width.toFloat(); val h = height.toFloat()
        val left = l.coerceIn(0f, w); val right = r.coerceIn(0f, w); val top = t.coerceIn(0f, h); val bottom = b.coerceIn(0f, h)
        c.drawRect(0f, 0f, w, top, dimPaint); c.drawRect(0f, bottom, w, h, dimPaint)
        c.drawRect(0f, top, left, bottom, dimPaint); c.drawRect(right, top, w, bottom, dimPaint)
    }

    private fun drawFailure(c: Canvas, cell: RectF) {
        val cx = (max(cell.left, 0f) + min(cell.right, width.toFloat())) / 2f
        val cy = height / 2f
        val room = (min(cell.right, width.toFloat()) - max(cell.left, 0f)) * 0.9f
        val a = "This page could not be loaded"; val b = "Tap to try again"
        val shrink = min(1f, room / max(1f, failPaint.measureText(a)))
        val size = failPaint.textSize; val subSize = failSubPaint.textSize
        failPaint.textSize = size * shrink; failSubPaint.textSize = subSize * shrink
        c.drawText(a, cx, cy - 4f * density, failPaint)
        c.drawText(b, cx, cy + failSubPaint.textSize + 4f * density, failSubPaint)
        failPaint.textSize = size; failSubPaint.textSize = subSize
    }

    private fun drawWaiting(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        if (waitingSince == 0L) waitingSince = now
        val waited = now - waitingSince
        if (waited < RING_DELAY_MS) { postInvalidateDelayed(RING_DELAY_MS - waited); return }
        val r = 14f * density
        ringBox.set(width / 2f - r, height / 2f - r, width / 2f + r, height / 2f + r)
        c.drawArc(ringBox, (now % 900L) / 900f * 360f, 100f, false, ringPaint)
        postInvalidateOnAnimation()
    }

    private fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

    private companion object {
        const val STAGE = 0xFF0C0F10.toInt()
        const val MUTED = 0xFFA6B4BE.toInt()
        const val SLIDE_MS = 180L
        const val RING_DELAY_MS = 300L
        const val SETTLE_MS = 250L
        const val PANEL_MS = 220L
        const val TAP_MS = 300L
        const val DIM_ALPHA = 217f // 85 percent
    }
}
