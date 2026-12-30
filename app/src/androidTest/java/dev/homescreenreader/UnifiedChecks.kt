package dev.homescreenreader

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.*

/** Disposable emulator only. Exercises native view construction without sending input events. */
internal class UnifiedChecks(private val runner: Instrumentation, private val report:(String)->Unit) {
    fun run(preferencesOnly: Boolean = false) {
        check(android.os.Build.FINGERPRINT.contains("generic") || android.os.Build.MODEL.contains("sdk_gphone"))
        if (BuildConfig.TV_BUILD) runner.setInTouchMode(false)
        val ctx=runner.targetContext
        val state=ReadingState(ctx)
        check(state.serverToken=="local-fixture-only")
        state.audio("fixture-book",123450L,22)
        state.listened("fixture-book",246810L)
        if(state.pendingSessions().length()==0) state.queueSession("fixture-book","listen",1000L,61000L)
        val queued=state.pendingSessions().toString()
        val original=Triple(state.serverUrl,state.serverUser,state.serverToken)
        val store=VideoStore.of(ctx)
        check(store.available(state))
        check(store.refresh(state) || store.backend=="preview")
        val c=checkNotNull(store.client(state))
        check(c.token!=state.serverToken && c.base.endsWith(":8445"))
        val h=checkNotNull(store.household(c))
        check(h.activeId!=0L && h.profiles.size==1)
        val titles=c.theaterBrowse()
        check(titles.profile?.subtitleMode=="sidecar" && titles.profile?.subtitleLanguage=="en")
        val sample = Book("qa-local","The Observatory at the End of the Road","Casey Chen",
            passages=List(60) { Passage("The sun appeared over the hills.", "The sun appeared over the hills.",0,it*33,it) },
            toc=listOf("At dawn" to 0), tracks=listOf(Track("file:///qa-only","At dawn",600000L)))
        Library(ctx).use { it.save(sample) }
        state.addToShelf(sample.id)
        state.libraryTab="shelf"
        val activity=runner.startActivitySync(Intent(ctx,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        fun views(v:View):List<View> = if(v.visibility!=View.VISIBLE) emptyList() else listOf(v)+
            if(v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()
        val failures=linkedSetOf<String>()
        fun route(key:String, expect:String) {
            val screens=activity.videoScreens
            fun window(): View? = if(key=="preferences") android.view.inspector.WindowInspector.getGlobalWindowViews().firstOrNull { v -> views(v).filterIsInstance<TextView>().any { it.text.toString()=="Subtitle preference" } } else activity.window.decorView
            runner.runOnMainSync {
                when(key) {
                    "saved","following","fresh","notifications" -> screens.javaClass.getDeclaredMethod("discoveryActivityScreen", VideoClient::class.java, String::class.java).apply { isAccessible=true }.invoke(screens,c,key)
                    "preferences" -> screens.javaClass.getDeclaredMethod("profileSettings",VideoClient::class.java).apply { isAccessible=true }.invoke(screens,c)
                    "ebooks","audio" -> { state.libraryTab=key; activity.open("library") }
                    "search" -> {
                        screens.javaClass.getDeclaredField("discoveryQuery").apply { isAccessible=true }.set(screens,"Dune")
                        activity.open("watchDiscover")
                    }
                    else -> activity.open(key)
                }
            }
            val deadline=SystemClock.elapsedRealtime()+30000
            while(true) {
                SystemClock.sleep(200)
                var ready=false
                runner.runOnMainSync {
                    ready=if(key=="watchHome") activity.window.decorView.findViewWithTag<View>("feature-actions")?.width?.let { it>0 }==true else window()?.let { views(it) }.orEmpty().filterIsInstance<TextView>().any { it.text.toString().contains(expect,true) && it.width>0 }
                }
                if(ready) break
                check(SystemClock.elapsedRealtime()<deadline) { "Timeout: $key / $expect" }
            }
            SystemClock.sleep(if(key=="watchHome") 1750 else 800)
            runner.runOnMainSync {
                val root=checkNotNull(window())
                if(key=="notifications") {
                    val tab=views(root).filterIsInstance<TextView>().first { it.text.toString()=="Notifications" }
                    check(tab.getGlobalVisibleRect(android.graphics.Rect()))
                }
                val visible=views(root)
                fun capture(v: View, name: String) {
                    val w=if(BuildConfig.TV_BUILD) 960 else 420
                    val scale=w.toFloat()/v.width
                    val bitmap=android.graphics.Bitmap.createBitmap(w,(v.height*scale).toInt().coerceIn(1,940),android.graphics.Bitmap.Config.ARGB_8888)
                    val canvas=android.graphics.Canvas(bitmap)
                    canvas.drawColor(activity.ui.paper)
                    canvas.scale(scale,scale)
                    v.draw(canvas)
                    java.io.File(ctx.cacheDir,"qa-$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                    bitmap.recycle()
                }
                capture(root,key.substringBefore(':'))
                if(key=="watchHome") {
                    val actionRow=visible.single { it.tag=="feature-actions" } as LinearLayout
                    if (BuildConfig.TV_BUILD) {
                        check(root.width>root.height && actionRow.getChildAt(0).isFocusable)
                        check(actionRow.getGlobalVisibleRect(android.graphics.Rect()))
                        check(actionRow.getChildAt(0).focusSearch(View.FOCUS_RIGHT)!=null)
                    }
                    check(actionRow.childCount==3 && actionRow.height<=activity.dp(85))
                    val rail=visible.filterIsInstance<LinearLayout>().firstOrNull { it.childCount>=2 && it.getChildAt(0).findViewWithTag<View>("poster-meta")!=null && it.parent is HorizontalScrollView }
                    if(rail!=null) {
                        val entries=(0 until rail.childCount).map { rail.getChildAt(it) }
                        check(entries.map { it.findViewWithTag<View>("poster-meta").top }.distinct().size==1)
                        capture(rail.parent as View,"rail")
                    }
                }
                var actions=0
                for(v in visible) {
                    val p=v.parent as? ViewGroup ?:continue
                    if (v.width<1 || v.height<1 || p is HorizontalScrollView || p is ScrollView) continue
                    if(p is LinearLayout && (v.right>p.width+3 || v.left< -3 || v.bottom>p.height+3)) {
                        failures.add("$key outside parent: "+(v as? TextView)?.text?.take(24)+" "+v.javaClass.simpleName+" "+v.right+"/"+p.width+" "+v.bottom+"/"+p.height)
                    }
                    if(v is TextView && (v.isClickable || v.parent is LibraryModeSwitch) && v.text.isNotBlank()) {
                        actions++
                        val l=v.layout?:continue
                        val expandable = v.tag=="expandable-overview"
                        if((!expandable && (0 until l.lineCount).any { l.getEllipsisCount(it)>0 }) || l.height>v.height-v.compoundPaddingTop-v.compoundPaddingBottom+4)
                            failures.add("$key truncated control: "+v.text.take(25))
                    }
                }
                report("$key / width="+root.width+" / scale="+activity.resources.configuration.fontScale+" / controls="+actions)
                if(visible.none { it.isClickable }) failures.add("$key has no actions")
            }
        }
        try {
            route("watchHome","Discover")
            if (!preferencesOnly) {
                route("watchMovies","308 movies")
                route("watchTv","25 shows")
                route("watchDetail:movie:tmdb:9739","Mark watched")
                route("watchHome","Discover")
                route("watchDiscover","Available to request")
                route("search","Dune")
                for(section in listOf("saved","fresh","following","notifications")) route(section,"Your activity")
                route("watchRequests","My requests")
                route("watchCollections","collections")
                route("watchRecent","Recently added")
                route("watchStats","stats")
                route("library","")
                route("ebooks","")
                route("audio","")
                state.libraryTab="shelf"
                route("book:qa-local","Observatory")
                route("marks:qa-local","")
                route("stats","")
                route("journal","")
                route("settings","")
                route("watchHome","Discover")
            }
            route("preferences","Subtitle preference")
            check(Triple(state.serverUrl,state.serverUser,state.serverToken)==original)
            check(state.audio("fixture-book")==123450L && state.listened("fixture-book")==246810L && state.passage("fixture-book")==22)
            check(state.pendingSessions().toString()==queued)
            check(state.marks("fixture-book").length()==1)
            check(failures.isEmpty()) { failures.take(14).joinToString("\n") }
        } finally { runner.runOnMainSync { activity.finish() } }
        if(preferencesOnly) return
        playerLayout()
    }

    fun playerLayout() {
        val ctx = runner.targetContext
        if (BuildConfig.TV_BUILD) runner.setInTouchMode(false)
        VideoPlayerActivity.layoutTest = true
        try {
            val player=runner.startActivitySync(Intent(ctx,VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(VideoPlayerActivity.EXTRA_ITEM_ID,"layout-only")
                .putExtra(VideoPlayerActivity.EXTRA_TITLE,"Initial D")
                .putExtra(VideoPlayerActivity.EXTRA_SUBTITLE,"Play S1 E1")) as VideoPlayerActivity
            SystemClock.sleep(950)
            var focusOk = true
            runner.runOnMainSync {
                val root = player.window.decorView
                fun field(name: String) = player.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(player)
                check((field("subtitleView") as TextView).text.toString() == "S1 E1")
                (field("loadingSpinner") as View).visibility = View.GONE
                (field("nextShortcut") as View).visibility = View.VISIBLE
                (field("seekBar") as SeekBar).progress = 115
                (field("timeElapsed") as TextView).text = "02:51"
                (field("timeRemaining") as TextView).text = "-22:05"
                root.measure(View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(root.height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, root.width, root.height)
                if (BuildConfig.TV_BUILD) {
                    val play = field("playPauseBtn") as View
                    val seek = field("seekBar") as View
                    val up = play.focusSearch(View.FOCUS_UP)
                    val down = seek.focusSearch(View.FOCUS_DOWN)
                    report("TV focus up="+up?.contentDescription+" down="+down?.contentDescription+" initial="+player.currentFocus?.contentDescription)
                    focusOk = up === seek && down === play && player.currentFocus === play
                }
                val b = android.graphics.Bitmap.createBitmap(1080,1080*root.height/root.width,android.graphics.Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(b)
                canvas.scale(1080f/root.width,1080f/root.width)
                root.draw(canvas)
                java.io.File(ctx.cacheDir,"qa-player.png").outputStream().use { b.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                b.recycle()
                player.finish()
            }
            check(focusOk) { "Unexpected TV focus path" }
            report("Player controls rendered without media")
        } finally { VideoPlayerActivity.layoutTest = false }
    }
}
