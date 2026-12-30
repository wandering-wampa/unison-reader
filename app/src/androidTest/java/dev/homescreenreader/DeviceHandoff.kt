package dev.homescreenreader

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.C
import androidx.media3.ui.PlayerView
import kotlin.math.abs

/** Only the disposable Linux server. Never open playback in the signed-in account. */
@androidx.media3.common.util.UnstableApi
internal class DeviceHandoff(val r:Instrumentation,val report:(String)->Unit) {
    val ctx=r.targetContext
    val movie="movie:tmdb:9739"
    fun run(mode:String) {
        val tv=mode.startsWith("stick")
        check(tv==(android.os.Build.MODEL=="AFTMA08C15"))
        val input=File(ctx.cacheDir,"qa-handoff").readLines()
        val expected=input[1].toLong()
        val c=VideoClient(BuildConfig.FIXTURE_GATEWAY,input[0],if(tv)"StickQA" else "PixelQA")
        check(c.base==BuildConfig.FIXTURE_GATEWAY)
        check(c.profile().profileName=="TV QA")
        val before=c.detail(movie).place
        val shown=c.theaterBrowse().continueWatching.firstOrNull { it.id==movie }
        report("Before resumeMs="+before.positionMs+" railMs="+shown?.positionMs)
        if(expected>0) check(before.positionMs==expected && shown?.positionMs==expected)
        val start=if(expected>0) expected else 95000L
        val pb=c.openPlayback(movie,quality=if(mode=="stickHls")"720p" else "original",startMs=start)
        val track=pb.subtitleTracks.first { it.id==pb.selectedSubtitleId }
        report("Mode="+pb.info.mode+" English sidecar="+track.id.startsWith("sc")+" language="+track.language)
        check(track.id.startsWith("sc") && track.language in listOf("en","eng"))
        val url=c.previewSubtitlePath(track.externalUrl!!)!!
        val conn=java.net.URL(c.absoluteUrl(url)).openConnection() as java.net.HttpURLConnection
        val text=try {
            conn.instanceFollowRedirects=false;conn.connectTimeout=10000;conn.readTimeout=12000
            conn.setRequestProperty("Authorization","Bearer "+c.token)
            conn.setRequestProperty("X-Device",c.deviceId)
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally { conn.disconnect() }
        val cue=Regex("""(\d+):(\d\d):(\d\d)\.(\d\d\d) -->""").findAll(text).map {
            val (h,m,s,ms)=it.destructured
            h.toLong()*3600000+m.toLong()*60000+s.toLong()*1000+ms.toLong()
        }.first { it>125000L }
        if (tv) {
            c.closeSession(pb.sessionId)
            val quality = if (mode=="stickHls") "720p" else "original"
            check(c.saveProfile(org.json.JSONObject().put("quality",quality)).quality == quality)
            (r as ReaderInstrumentation).isolatedPlayer=c
        }
        val startedAt=SystemClock.elapsedRealtime()
        VideoPlayerActivity.layoutTest=!tv
        val a=try {
            r.startActivitySync(Intent(ctx,VideoPlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(VideoPlayerActivity.EXTRA_ITEM_ID,movie)
                .putExtra(VideoPlayerActivity.EXTRA_START_MS,start)
                .putExtra(VideoPlayerActivity.EXTRA_TITLE,"Demolition Man")) as VideoPlayerActivity
        } finally {
            VideoPlayerActivity.layoutTest=false
            if(tv) (r as ReaderInstrumentation).isolatedPlayer=null
        }
        fun field(name:String)=a.javaClass.getDeclaredField(name).apply { isAccessible=true }
        fun call(name:String,vararg args:Any){
            val fn=a.javaClass.declaredMethods.single { it.name==name && it.parameterCount==args.size }
            fn.isAccessible=true;fn.invoke(a,*args)
        }
        lateinit var exo:ExoPlayer
        fun ui(f:()->Unit) {
            var e:Throwable?=null
            r.runOnMainSync { try { f() } catch(t:Throwable) { e=t } }
            e?.let { throw it }
        }
        fun waitUntil(what:String,ms:Long=20000,f:()->Boolean) {
            val end=SystemClock.elapsedRealtime()+ms
            while(true) {
                SystemClock.sleep(120)
                var ok=false
                ui { check(exo.playerError==null) { "player error "+exo.playerError?.errorCode };ok=f() }
                if(ok)return
                if(SystemClock.elapsedRealtime()>=end) { ui { report("Timeout "+what+" state="+exo.playbackState+" position="+exo.currentPosition+" play="+exo.playWhenReady+" frames="+exo.videoDecoderCounters?.renderedOutputBufferCount) }; error(what) }
            }
        }
        var sink:android.media.ImageReader?=null
        var finalMs=0L
        try {
            if(tv) {
                var loaded=false
                while(!loaded) {
                    SystemClock.sleep(100)
                    ui {
                        check(field("client").get(a)===c)
                        (field("player").get(a) as? ExoPlayer)?.let {
                            exo=it
                            if (input.getOrNull(2)=="silent") {
                                exo.trackSelectionParameters=exo.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).build()
                                report("Mode=video-only diagnostic, HDMI audio bypassed")
                            }
                            val actual=field("session").get(a) as VideoClient.Playback
                            check(it.volume==0f && actual.info.mode==pb.info.mode)
                            check(actual.selectedSubtitleId==track.id)
                            loaded=true
                        }
                    }
                    check(SystemClock.elapsedRealtime()-startedAt<30000) { "normal player startup" }
                }
            } else ui {
                check(field("player").get(a)==null && field("session").get(a)==null)
                field("client").set(a,c)
                check(field("client").get(a)===c)
                field("session").set(a,pb)
                field("previewFinished").set(a,false)
                field("lastServerUpdated").set(a,before.updated)
                call("startExoPlayer",pb,start)
                exo=field("player").get(a) as ExoPlayer
                exo.volume=0f
                if(!tv) {
                    sink=android.media.ImageReader.newInstance(1920,1080,android.graphics.ImageFormat.PRIVATE,4,android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
                    sink!!.setOnImageAvailableListener({ reader->reader.acquireLatestImage()?.close() },android.os.Handler(android.os.Looper.getMainLooper()))
                    exo.setVideoSurface(sink!!.surface)
                    exo.play()
                }
                check(abs(exo.currentPosition-start)<500)
            }
            if(tv && input.getOrNull(2)=="clockCheck") {
                waitUntil("playback clock or stall warning",35000) {
                    exo.currentPosition>start+2000 || !exo.playWhenReady
                }
                var stalled=false
                ui { stalled=!exo.playWhenReady }
                if(stalled) {
                    SystemClock.sleep(900)
                    ui {
                        val dialog=android.view.inspector.WindowInspector.getGlobalWindowViews().last { it!==a.window.decorView && it.width>0 }
                        check(dialog.findViewById<android.widget.Button>(android.R.id.button1)?.text.toString()=="Retry")
                        captureTv(dialog,"stall")
                        check(dialog.findViewById<android.widget.Button>(android.R.id.button2).performClick())
                        check(!exo.playWhenReady)
                        report("PASS stall warning and stay paused at "+exo.currentPosition+" audio decoded="+exo.audioDecoderCounters?.renderedOutputBufferCount)
                    }
                    return
                }
            }
            waitUntil("initial decode",40000) { exo.isPlaying && exo.currentPosition>start+2000 && (exo.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>0 }
            var paused=0L
            ui {
                report("Launch to two seconds of video ms="+(SystemClock.elapsedRealtime()-startedAt))
                report("Resume target="+start+" decodedAt="+exo.currentPosition+" frames="+exo.videoDecoderCounters?.renderedOutputBufferCount+" audio="+exo.audioDecoderCounters?.renderedOutputBufferCount)
                check(exo.currentPosition<start+5000)
                call("togglePlayPause");paused=exo.currentPosition
            }
            SystemClock.sleep(1000)
            if(tv) {
                ui { call("setChromeVisible",true) }
                SystemClock.sleep(450)
                ui {
                    val play=field("playPauseBtn").get(a) as View
                    val bar=field("seekBar").get(a) as View
                    check(play.requestFocus() && play.focusSearch(View.FOCUS_UP) === bar)
                    check(bar.focusSearch(View.FOCUS_DOWN) === play)
                    val back = checkNotNull(bar.focusSearch(View.FOCUS_UP))
                    check(back.contentDescription == "Back" && back.focusSearch(View.FOCUS_DOWN) === bar)
                    val rewind = checkNotNull(play.focusSearch(View.FOCUS_RIGHT))
                    check(rewind.contentDescription == "Rewind 10 seconds")
                    check(rewind.requestFocus() && bar.focusSearch(View.FOCUS_DOWN) === rewind)
                    check(play.requestFocus())
                    check((bar as android.widget.SeekBar).progress>0)
                    check((field("timeRemaining").get(a) as android.widget.TextView).text.toString()!="-00:00")
                    check(a.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON == 0)
                    captureTv(field("chromeLayer").get(a) as View,"controls")
                }
                val panels=mutableListOf("Tracks","Quality","Speed")
                if(pb.chapters.isNotEmpty()) panels.add("Chapters")
                for(panel in panels){
                    ui { call("show"+panel+"Dialog") }
                    SystemClock.sleep(550)
                    ui {
                        val menu=field("playbackMenu").get(a) as android.app.Dialog
                        check(menu.isShowing && menu.currentFocus!=null)
                        captureTv(menu.window!!.decorView,panel)
                        menu.dismiss()
                    }
                    SystemClock.sleep(200)
                }
                report("PASS control focus and menus "+panels)
            }
            ui { check(abs(exo.currentPosition-paused)<180);if(tv) call("seekWithRemote",android.view.KeyEvent.KEYCODE_DPAD_RIGHT) else call("seekRelative",10000L);call("togglePlayPause") }
            waitUntil("forward") { exo.isPlaying && exo.currentPosition>=paused+11000 }
            ui { if(tv) call("seekWithRemote",android.view.KeyEvent.KEYCODE_DPAD_LEFT) else call("seekRelative",-10000L) }
            waitUntil("rewind") { exo.isPlaying && exo.currentPosition in paused..paused+6000 }
            report("PASS pause/resume, forward and rewind")
            ui { call("seekTo",cue-650L) }
            waitUntil("subtitle render",24000) { exo.currentCues.cues.any { !it.text.isNullOrBlank() } && exo.currentPosition>=cue-100 }
            ui {
                val pv=field("playerView").get(a) as PlayerView
                if(tv) check(pv.subtitleView?.isShown==true)
                report("PASS active subtitle cue at "+exo.currentPosition)
            }
            if (tv && pb.chapters.size>1) {
                val chapter=pb.chapters[1]
                ui { call("showChaptersDialog") }
                SystemClock.sleep(500)
                ui {
                    val menu=field("playbackMenu").get(a) as android.app.Dialog
                    val row=menu.currentFocus!!
                    val list=row.parent as android.view.ViewGroup
                    check(list.getChildAt(1).performClick())
                }
                waitUntil("chapter jump",30000) { exo.isPlaying && exo.currentPosition in chapter.startMs..chapter.startMs+5000 }
                report("PASS chapter jump to "+chapter.startMs)
            }
            if(tv && mode=="stickRelay") {
                var initial=0
                ui { initial=exo.videoDecoderCounters!!.renderedOutputBufferCount }
                repeat(12) {
                    SystemClock.sleep(5000)
                    ui { check(exo.isPlaying && exo.playerError==null) }
                }
                ui {
                    val frames=exo.videoDecoderCounters!!.renderedOutputBufferCount-initial
                    check(frames>1000)
                    report("PASS uninterrupted sample 60s frames="+frames+" droppedTotal="+exo.videoDecoderCounters!!.droppedBufferCount)
                }
            }
            if (tv && mode=="stickHls") {
                for (enabled in listOf(false,true)) {
                    ui { call("showTracksDialog") }
                    SystemClock.sleep(500)
                    ui {
                        val menu=field("playbackMenu").get(a) as android.app.Dialog
                        val list=menu.currentFocus!!.parent as android.view.ViewGroup
                        val index=pb.audioTracks.size + if(enabled) 1 + pb.subtitleTracks.indexOf(track) else 0
                        check(list.getChildAt(index).performClick())
                    }
                    val limit=SystemClock.elapsedRealtime()+25000
                    var ready=false
                    while(!ready) {
                        SystemClock.sleep(100)
                        ui {
                            val next=field("player").get(a) as? ExoPlayer
                            if (next!=null && next!==exo) {
                                val selection=field("session").get(a) as VideoClient.Playback
                                check(if(enabled) selection.selectedSubtitleId==track.id else selection.selectedSubtitleId==null)
                                exo=next
                                check(exo.volume==0f)
                                if(input.getOrNull(2)=="silent") exo.trackSelectionParameters=exo.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO,true).build()
                                ready=true
                            }
                        }
                        check(SystemClock.elapsedRealtime()<limit) { "track reload" }
                    }
                    waitUntil("track decode",25000) { exo.isPlaying && (exo.videoDecoderCounters?.renderedOutputBufferCount ?: 0)>4 }
                    report("PASS subtitles enabled="+enabled)
                }
            }
            val pos=when(mode) { "phoneSeed"->181000L;"stickRelay"->267000L;"phoneReturn"->329000L;else->390000L }
            ui { call("seekTo",pos) }
            waitUntil("last seek",30000) { exo.isPlaying && exo.currentPosition in pos..pos+5000 }
            SystemClock.sleep(1450)
            ui {
                call("togglePlayPause")
            }
            SystemClock.sleep(700)
            ui {
                check(!exo.isPlaying)
                finalMs=exo.currentPosition
                call("saveProgressNow",false)
            }
            SystemClock.sleep(900)
        } finally { ui { a.finish() }; SystemClock.sleep(1700);sink?.close() }
        var saved=c.detail(movie).place
        val deadline=SystemClock.elapsedRealtime()+12000
        while(saved.positionMs!=finalMs && SystemClock.elapsedRealtime()<deadline){ SystemClock.sleep(600); saved=c.detail(movie).place }
        report("SavedMs="+saved.positionMs+" expected="+finalMs)
        check(saved.positionMs==finalMs && !saved.finished)
    }
}
