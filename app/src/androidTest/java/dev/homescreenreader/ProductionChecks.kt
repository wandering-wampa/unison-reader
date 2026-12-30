package dev.homescreenreader

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.media3.exoplayer.ExoPlayer
import java.io.File
import kotlin.math.abs

/** Use existing sessions in process. The runner mutes the app and disables all progress writes before onCreate. */
@androidx.media3.common.util.UnstableApi
internal class ProductionChecks(private val runner:ReaderInstrumentation, private val report:(String)->Unit) {
    private val ctx=runner.targetContext
    private val state=ReadingState(ctx)
    private fun ui(body:()->Unit) {
        var failed:Throwable?=null
        runner.runOnMainSync { try { body() } catch(t:Throwable) { failed=t } }
        failed?.let { throw it }
    }
    private fun until(what:String, seconds:Int=25, condition:()->Boolean) {
        val end=SystemClock.elapsedRealtime()+seconds*1000L
        do {
            var ready=false
            SystemClock.sleep(150)
            ui { ready=condition() }
            if (ready) return
        } while (SystemClock.elapsedRealtime()<end)
        error("Timed out checking "+what)
    }
    fun artwork() {
        val reader=checkNotNull(Server.client(state))
        check(reader.base.startsWith("https://") && reader.me().name==BuildConfig.QA_USER)
        val web=VideoClient(reader.base,state.serverToken,state.deviceId)
        val paired=checkNotNull(VideoStore.of(ctx).client(state))
        val household=checkNotNull(web.household())
        check(household.activeId==8L && paired.household()?.activeId==household.activeId)
        val home=web.home()
        val other=paired.home()
        check(home.movieCount==other.movieCount && home.showCount==other.showCount)
        check(web.profile()==paired.profile())
        check(web.myRequests()==paired.myRequests())
        val browse=web.theaterBrowse()
        val rail=paired.theaterBrowse()
        check(rail.continueWatching.map { it.id to it.positionMs }==browse.continueWatching.map { it.id to it.positionMs })
        check(rail.myList.map { it.id }==browse.myList.map { it.id })
        report("Same viewer, counts, preferences, requests, lists, Continue positions="+rail.continueWatching.size)
        val works=reader.works()
        val comics=ServerClient.comicLibrary(checkNotNull(reader.comicsJson())).series
        val podcasts=ServerClient.podcastLibrary(checkNotNull(reader.podcastsJson())).shows
        val paths=linkedMapOf<String,MutableSet<String>>()
        fun add(group:String,url:String?) {
            if (url.isNullOrEmpty()) return
            check(url.startsWith("/api/"))
            paths.getOrPut(group) { linkedSetOf() }.add(url)
        }
        val items=browse.featured+browse.rails.flatMap { it.items }+browse.continueWatching+browse.myList+browse.nextUp
        items.forEach { add("Theater",it.poster); add("Theater",it.backdrop); add("Theater",it.still) }
        for (page in listOf(web.movies(),web.shows())) page.items.forEach { add("Catalog",it.poster) }
        web.browse("movie","popular","").forEach { add("Discover",it.poster) }
        web.myRequests().forEach { add("Requests",it.poster) }
        val shelf=reader.shelf().map { it.work }.toSet()
        works.filter { it.cover }.sortedByDescending { it.id in shelf }.take(80).forEach { add("Books","/api/works/"+it.id+"/cover") }
        works.filter { it.audioCover }.take(12).forEach { add("Audio","/api/works/"+it.id+"/cover?kind=audio") }
        comics.mapNotNull { it.cover }.take(15).forEach { add("Comics","/api/comics/issues/"+it+"/cover") }
        podcasts.filter { it.hasCover }.take(12).forEach { add("Podcasts",reader.podcastCoverPath(it.id)) }
        fun open(path:String)=(java.net.URL(reader.base+path).openConnection() as java.net.HttpURLConnection).apply {
            instanceFollowRedirects=false
            connectTimeout=10000
            readTimeout=18000
            useCaches=false
        }
        val auth=open("/api/me/cookie")
        val cookie=try {
            auth.requestMethod="POST"
            auth.setRequestProperty("Authorization","Bearer "+state.serverToken)
            auth.setRequestProperty("Origin",reader.base)
            auth.setRequestProperty("X-Device",state.deviceId)
            check(auth.responseCode==200) { "cookie status "+auth.responseCode }
            val header=checkNotNull(auth.getHeaderField("Set-Cookie"))
            check(header.contains("HttpOnly",true) && header.contains("SameSite=Strict",true))
            header.substringBefore(';')
        } finally { auth.disconnect() }
        for (key in listOf("Theater","Books","Comics")) {
            val c=open(paths.getValue(key).first())
            try { check(c.responseCode==401) } finally { c.disconnect() }
        }
        report("Anonymous 401 verified, cookie renewed")
        var failed=0
        fun image(path:String):Int {
            val c=open(path)
            return try {
                c.setRequestProperty("Cookie",cookie)
                val code=c.responseCode
                if (code!=200) code
                else if (c.contentType?.startsWith("image/")!=true) -2
                else {
                    val options=android.graphics.BitmapFactory.Options().apply { inSampleSize=8 }
                    val bmp=c.inputStream.use { android.graphics.BitmapFactory.decodeStream(it,null,options) }
                    if (bmp==null) -3 else { bmp.recycle(); 200 }
                }
            } catch (_:java.io.IOException) { -1 } finally { c.disconnect() }
        }
        val pool=java.util.concurrent.Executors.newFixedThreadPool(3)
        try {
            for ((key,urls) in paths) {
                val results=urls.map { path -> pool.submit<Int> { image(path) } }.map { it.get() }
                report(key+" images "+results.groupingBy { it }.eachCount())
                failed+=results.count { it!=200 }
            }
        } finally { pool.shutdownNow() }
        check(failed==0)
    }
    fun library() {
        check(BuildConfig.TV_BUILD && state.libraryTab=="shelf" && state.pendingSessions().length()==0)
        val c=checkNotNull(Server.client(state))
        val works=c.works()
        val shelf=c.shelf()
        val a=runner.startActivitySync(checkNotNull(ctx.packageManager.getLeanbackLaunchIntentForPackage(ctx.packageName))) as MainActivity
        try {
            until("Theater") { a.window.decorView.findViewWithTag<View>("feature-actions")?.width?.let { it>0 }==true }
            ui {
                // Preload read-only results so this capture does not reconcile the local shelf.
                fun field(key:String, value:Any) {
                    a.javaClass.getDeclaredField(key).apply { isAccessible=true }.set(a,value)
                }
                field("serverWorks",works)
                field("serverShelf",shelf)
                field("serverFetchedAt",SystemClock.elapsedRealtime())
                a.goHome()
            }
            SystemClock.sleep(4700)
            ui {
                val root=a.window.decorView
                val row=checkNotNull(root.findViewWithTag<ViewGroup>("library-actions"))
                check(row.getChildAt(0).isFocusable && row.getChildAt(0).requestFocus())
                check(row.getChildAt(0).focusSearch(View.FOCUS_RIGHT)==row.getChildAt(1))
                check(row.getGlobalVisibleRect(android.graphics.Rect()))
                val image=Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
                root.draw(Canvas(image))
                File(ctx.cacheDir,"qa-library-native.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
                image.recycle()
                report("Library hero actions="+row.childCount+" shelf="+shelf.size+" works="+works.size)
            }
        } finally { ui { a.finish() } }
    }

    // Exercise Android's own focus graph and app callbacks. Never dispatch input events.
    private fun checkPlayerFocus(a:VideoPlayerActivity, episode:Boolean) {
        fun get(name:String) = a.javaClass.getDeclaredField(name).apply { isAccessible=true }.get(a)
        fun view(name:String) = get(name) as View
        fun menu() = get("playbackMenu") as? android.app.Dialog
        fun show(visible:Boolean) {
            a.javaClass.getDeclaredMethod("setChromeVisible", Boolean::class.javaPrimitiveType)
                .apply { isAccessible=true }.invoke(a,visible)
        }
        lateinit var more:View
        lateinit var captions:View
        ui { show(true) }
        until("player controls") { view("playPauseBtn").hasFocus() && view("seekBar").isShown }
        ui {
            val play=view("playPauseBtn")
            val bar=view("seekBar")
            val back=checkNotNull(bar.focusSearch(View.FOCUS_UP))
            check(back.contentDescription=="Back" && back.focusSearch(View.FOCUS_DOWN)===bar)
            var last=play
            val actions=listOf("Rewind 10 seconds","Forward 10 seconds")+
                (if (episode) listOf("Next episode") else emptyList())+listOf("Audio & Subtitles","More options")
            for (label in actions) {
                val target=checkNotNull(last.focusSearch(View.FOCUS_RIGHT)) { "No right target for $label" }
                check(target.contentDescription==label) { "Expected $label, got ${target.contentDescription}" }
                check(target.focusSearch(View.FOCUS_LEFT)===last && target.requestFocus()) { "Reverse path from $label" }
                check(target.focusSearch(View.FOCUS_UP)===bar && bar.requestFocus()) { "Timeline from $label" }
                check(bar.focusSearch(View.FOCUS_DOWN)===target && target.requestFocus()) { "Return to $label" }
                if (label=="Audio & Subtitles") captions=target
                last=target
            }
            more=last
            report("PASS play, seek row, Back and round-trip focus for ${actions.size} actions")
            check(more.callOnClick())
        }
        until("options focus") { menu()?.currentFocus!=null }
        ui {
            val first=menu()!!.currentFocus!!
            val rows=first.parent as ViewGroup
            val index=(0 until rows.childCount).first { (rows.getChildAt(it) as android.widget.TextView).text.trim()=="Quality" }
            val option=rows.getChildAt(index)
            check(option.requestFocus() && option.callOnClick())
        }
        until("selected quality") { (menu()?.currentFocus as? android.widget.TextView)?.text?.startsWith("✓")==true }
        ui { menu()!!.cancel() }
        until("return to Quality") { (menu()?.currentFocus as? android.widget.TextView)?.text?.trim()=="Quality" }
        ui {
            val rows=menu()!!.currentFocus!!.parent as ViewGroup
            val infoIndex=(0 until rows.childCount).first { (rows.getChildAt(it) as android.widget.TextView).text.trim()=="Playback info" }
            val infoOption=rows.getChildAt(infoIndex)
            check(infoOption.requestFocus() && infoOption.callOnClick())
        }
        until("playback info open") { (get("infoDialog") as? android.app.Dialog)?.isShowing==true }
        ui {
            check(view("chromeLayer").alpha==0f)
            (get("infoDialog") as android.app.Dialog).dismiss()
        }
        until("playback info dismissed") { get("infoDialog")==null && view("chromeLayer").alpha==1f }
        ui { check(more.requestFocus() && more.callOnClick()) }
        until("options reopened") { menu()?.currentFocus!=null }
        ui { menu()!!.cancel() }
        until("return to More") { more.hasFocus() && a.hasWindowFocus() && view("chromeLayer").alpha==1f }
        ui { check(captions.requestFocus() && captions.callOnClick()) }
        until("tracks focus") { menu()?.currentFocus!=null }
        ui { menu()!!.cancel() }
        until("return to captions") { a.hasWindowFocus() && captions.hasFocus() }
        ui { show(false); show(true) }
        until("restore play") { view("playPauseBtn").hasFocus() }
        report("PASS Quality to More to opener, tracks to captions, reopen on Play")
    }

    private fun checkEnding(a:VideoPlayerActivity, episode:Boolean) {
        fun get(name:String) = a.javaClass.getDeclaredField(name).apply { isAccessible=true }.get(a)
        fun button(name:String) = get(name) as android.widget.TextView
        ui {
            val p=get("player") as ExoPlayer
            check(p.duration>20000 && p.volume==0f)
            a.javaClass.getDeclaredMethod("setChromeVisible", Boolean::class.javaPrimitiveType)
                .apply { isAccessible=true }.invoke(a,false)
            p.seekTo(p.duration-1600)
            p.play()
        }
        until("natural completion and focused end card",45) {
            get("endHandled")==true && button("endPrimary").hasFocus()
        }
        ui {
            val first=button("endPrimary")
            val second=button("endSecondary")
            report("Finish focus=${first.text} secondary=${second.text}")
            check(first.text==if(episode) "Play Next" else "Back")
            check(second.text==if(episode) "Episodes" else "Replay")
            check(first.focusSearch(View.FOCUS_RIGHT)===second && second.requestFocus())
            check(second.focusSearch(View.FOCUS_LEFT)===first)
            if (episode) {
                val replay=button("endReplay")
                check(replay.isShown && second.focusSearch(View.FOCUS_DOWN)===replay && replay.requestFocus())
            }
            report("PASS completion focus, secondary action and replay")
        }
    }

    fun movie(mode:String) {
        check(BuildConfig.TV_BUILD && BuildConfig.DEBUG && state.serverUser==BuildConfig.QA_USER)
        val c=checkNotNull(VideoStore.of(ctx).client(state))
        check(c.household()?.activeId==8L)
        val captions=mode=="captionProbe"
        val episode=mode=="episodeFocus"
        val focus=episode || mode=="movieFocus"
        val id=if(episode) {
            val show=c.shows("Initial D").items.first { it.title=="Initial D" }
            c.episodes(show.id,1).first().id
        } else if(captions) "movie:tmdb:9739" else "movie:tmdb:8413"
        val before=c.detail(id)
        val start=if(captions) 95000L else 0L
        val a=runner.startActivitySync(Intent(ctx,VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(VideoPlayerActivity.EXTRA_ITEM_ID,id)
            .putExtra(VideoPlayerActivity.EXTRA_TITLE,before.title)
            .apply { if(episode) putExtra(VideoPlayerActivity.EXTRA_SEASON,1) }
            .putExtra(VideoPlayerActivity.EXTRA_START_MS,start)) as VideoPlayerActivity
        fun field(name:String)=a.javaClass.getDeclaredField(name).apply { isAccessible=true }.get(a)
        fun call(name:String,vararg args:Any) {
            a.javaClass.declaredMethods.single { it.name==name && it.parameterCount==args.size }
                .apply { isAccessible=true }.invoke(a,*args)
        }
        fun player()=field("player") as? ExoPlayer
        fun session()=field("session") as VideoClient.Playback
        fun sample(p:ExoPlayer) = "state="+p.playbackState+" playing="+p.isPlaying+" ms="+p.currentPosition+
            " buffered="+p.bufferedPosition+" frames="+p.videoDecoderCounters?.renderedOutputBufferCount+
            " audio="+p.audioDecoderCounters?.renderedOutputBufferCount+" error="+(p.playerError?.errorCode ?: 0)
        try {
            until("activity startup") { player()!=null }
            var probe=0L
            var bypassed=false
            until("audio and video",45) {
                val p=player() ?: return@until false
                check(p.volume==0f && a.probeQuality!=null)
                if (SystemClock.elapsedRealtime()>probe) {
                    report(session().info.mode+" "+sample(p))
                    probe=SystemClock.elapsedRealtime()+3000
                }
                val dialog=field("outputDialog") as? android.app.Dialog
                if (dialog?.isShowing==true && !bypassed) {
                    check(field("rebuiltOutput")==true && p.totalBufferedDuration>2000 && !p.isPlaying)
                    check(dialog.findViewById<android.widget.Button>(android.R.id.button3)?.text=="Watch without sound")
                    report("OUTPUT BLOCKED after audio recovery. Testing video-only fallback separately.")
                    dialog.dismiss()
                    bypassed=true
                    call("playWithoutSound",session(),p.currentPosition)
                    return@until false
                }
                p.isPlaying && p.currentPosition>start+3500 && (bypassed || (p.audioDecoderCounters?.renderedOutputBufferCount ?: 0)>20) &&
                    (p.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>20
            }
            lateinit var p:ExoPlayer
            lateinit var pb:VideoClient.Playback
            ui {
                p=player()!!
                pb=session()
                report("Decode "+pb.info.mode+" "+sample(p))
                if(episode) check(pb.nextEpisode!=null) else check(pb.info.mode==when(mode) { "movie720"->"transcode"; "captionProbe"->"direct"; else->"audio" })
            }
            if (mode=="movieLong" && !bypassed) {
                var initial=0
                ui { initial=p.videoDecoderCounters!!.renderedOutputBufferCount }
                repeat(13) {
                    SystemClock.sleep(5000)
                    ui {
                        check(p===player() && p.playerError==null && p.isPlaying)
                        check(p.currentPosition>start+3500+4500*(it+1))
                    }
                }
                ui {
                    val video=p.videoDecoderCounters!!
                    val count=video.renderedOutputBufferCount-initial
                    report("65s sustained frames="+count+" drops="+video.droppedBufferCount+" "+sample(p))
                    check(count>1250)
                }
            }
            ui { call("togglePlayPause") }
            if (focus) checkPlayerFocus(a,episode)
            SystemClock.sleep(350)
            var paused=0L
            ui { paused=p.currentPosition }
            SystemClock.sleep(1250)
            ui {
                check(!p.isPlaying && abs(paused-p.currentPosition)<150)
                call("seekRelative",10000L)
                call("togglePlayPause")
            }
            until("forward") { p.isPlaying && p.currentPosition in paused+11200..paused+15000 }
            ui { call("seekRelative",-10000L) }
            until("rewind") { p.isPlaying && p.currentPosition in paused+2200..paused+6200 }
            report("PASS pause, resume and both seeks")
            if (captions) {
                val sub=pb.subtitleTracks.single { it.id==pb.selectedSubtitleId }
                check(sub.id.startsWith("sc") && sub.language in listOf("en","eng"))
                val path=checkNotNull(c.previewSubtitlePath(sub.externalUrl!!))
                val conn=java.net.URL(c.absoluteUrl(path)).openConnection() as java.net.HttpURLConnection
                val text=try {
                    conn.instanceFollowRedirects=false
                    conn.connectTimeout=8000
                    conn.readTimeout=15000
                    conn.setRequestProperty("Authorization","Bearer "+c.token)
                    conn.setRequestProperty("X-Device",c.deviceId)
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally { conn.disconnect() }
                val cue=Regex("""(\d+):(\d\d):(\d\d)\.(\d\d\d) -->""").findAll(text).map {
                    val (h,m,s,ms)=it.destructured
                    h.toLong()*3600000+m.toLong()*60000+s.toLong()*1000+ms.toLong()
                }.first { it>125000L }
                ui { call("seekTo",cue-650) }
                until("English sidecar") { p.currentPosition>=cue && p.currentCues.cues.any { !it.text.isNullOrBlank() } }
                report("PASS timed English sidecar")
            }
            ui { report("Final "+sample(p)) }
            if (focus) checkEnding(a,episode)
            check(!bypassed) { "Video-only fallback passed. Audio output unavailable." }
        } finally {
            ui { a.finish() }
            until("player teardown") { a.isDestroyed }
            check(c.detail(id).place==before.place)
            report("Progress unchanged")
        }
    }
}
