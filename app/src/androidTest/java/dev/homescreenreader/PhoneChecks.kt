package dev.homescreenreader

import android.app.Instrumentation
import android.content.ContextWrapper
import android.media.ImageReader
import android.os.Handler
import android.os.Looper
import androidx.media3.common.*
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Explicit, read-only checks on an idle, already paired phone. Never post progress or start a tracking service. */
@androidx.media3.common.util.UnstableApi
internal class PhoneChecks(private val runner: Instrumentation, private val report:(String)->Unit) {
    private var longRun=false
    private val ctx=runner.targetContext
    private val state=ReadingState(ctx)
    private val prefs=ctx.getSharedPreferences("reading-v2",0)
    fun run(syncOnly:Boolean=false, extended:Boolean=false) {
        longRun=extended
        check(state.serverUser.isNotBlank() && state.serverUser==BuildConfig.QA_USER && prefs.contains("deviceId"))
        val before=prefs.all.toMap()
        var failures=0
        fun test(label:String, f:()->Unit) {
            try { f(); report("PASS $label") } catch(e:Exception) {
                failures++
                report("FAIL $label "+e.javaClass.simpleName+" line "+e.stackTrace.firstOrNull { it.fileName=="PhoneChecks.kt" }?.lineNumber)
            }
        }
        val reader=checkNotNull(Server.client(state))
        fun totals()=reader.stats().getJSONObject("all").let { it.getLong("readMs") to it.getLong("listenMs") }
        fun unchanged():Boolean {
            val after=prefs.all
            val changed=(before.keys+after.keys).filter { before[it]!=after[it] }
            if(changed.isNotEmpty()) report("Reader changed cache timestamp only="+(changed==listOf("continueFetchedAt")))
            return changed.all { it=="continueFetchedAt" }
        }
        val start=totals()
        check(reader.me().name==state.serverUser)
        val ids=before.keys.filter { it.endsWith(".serverWork") }.map { it.removeSuffix(".serverWork") }
        check(ids.isNotEmpty())
        report("Reader works="+ids.size+" queued="+state.pendingSessions().length()+" read minutes="+start.first/60000+" listening minutes="+start.second/60000)
        var audio:String?=null
        fun snapshot()=ids.associateWith { id ->
            val work=state.serverWork(id)!!
            val detail=reader.detail(work)
            if(audio==null && detail.tracks.isNotEmpty()) audio=reader.audioUrl(work,detail.tracks.first().index)
            detail.position?.let { Triple(it.passage,it.audio,it.updated) }
        }
        val positions=snapshot()
        test("Reader pull into temporary state") {
            val key="qa-pull-"+java.util.UUID.randomUUID()
            val temp=ctx.getSharedPreferences(key,0)
            // Delegate connection reads in memory. All edits target a clean, disposable preference file.
            val overlay=object:android.content.SharedPreferences by temp {
                override fun getString(name:String?,def:String?):String? =
                    if(name in listOf("serverUrl","serverToken","deviceId")) prefs.getString(name,def) else temp.getString(name,def)
            }
            val scratch=object:ContextWrapper(ctx) {
                override fun getSharedPreferences(name:String,mode:Int)=overlay
            }
            try {
                val shadow=ReadingState(scratch)
                var checked=0
                var apart=0
                var same=0
                for((id,p) in positions) {
                    val work=state.serverWork(id)!!
                    val remote=reader.position(work)
                    if(remote==null) {
                        report("Remote absent localProgress="+(state.passage(id)>0 || state.audio(id)>0)+" priorSync="+(state.serverUpdated(id)>0))
                        check(p==null || p.third==0L)
                        continue
                    }
                    if(remote.passage!=state.passage(id) || remote.audio!=state.audio(id))
                        report("Remote minus phone passage="+(remote.passage-state.passage(id))+" audioMs="+(remote.audio-state.audio(id))+" newer="+(remote.updated>state.serverUpdated(id))+" localMatchesLastPush="+(state.pushed(id)=="${state.passage(id)}:${state.audio(id)}"))
                    // Fresh place with no unsent movement forces the GET-only path. Skip catalog repair.
                    shadow.setServerWork(id,work,false)
                    temp.edit().putBoolean(id,true).commit()
                    check(shadow.passage(id)==0 && shadow.audio(id)==0L && shadow.pushed(id).isEmpty())
                    val pulled=Server.sync(scratch,id) as Server.Pulled.Newer
                    check(pulled.remote.updated==remote.updated && pulled.remote.audio==remote.audio && pulled.remote.passage==remote.passage)
                    check(p==Triple(remote.passage,remote.audio,remote.updated))
                    if(remote.passage==state.passage(id) && remote.audio==state.audio(id)) same++
                    if(Server.apart(state.passage(id),state.audio(id),remote)) apart++
                    if(remote.passage>0 || remote.audio==0L) {
                        Server.keepRemote(scratch,id,remote)
                        check(shadow.audio(id)==remote.audio && shadow.passage(id)==remote.passage && shadow.serverUpdated(id)==remote.updated)
                    }
                    checked++
                }
                report("Remote positions=$checked exact=$same beyond conflict threshold=$apart")
                check(checked>0)
            } finally { temp.edit().clear().commit(); ctx.deleteSharedPreferences(key) }
        }
        if(syncOnly) {
            check(start==totals() && positions==snapshot() && unchanged() && failures==0)
            report("Server totals, positions and Reader progress unchanged")
            return
        }
        test("audiobook decoding") { decode(checkNotNull(audio), state.serverToken,state.deviceId,null) }
        test("Theater") {
            val v=checkNotNull(VideoStore.of(ctx).client(state))
            check(v.base==BuildConfig.PHONE_GATEWAY)
            val profile=v.profile()
            report("English sidecar preference="+(profile.subtitleMode=="sidecar" && profile.subtitleLanguage=="en"))
            val id="movie:tmdb:9739"
            val prior=v.detail(id).place
            val pb=v.openPlayback(id,quality=if (extended) "720p" else profile.quality)
            try {
                report("Playback mode="+pb.info.mode+" hls="+pb.streamUrl.contains(".m3u8"))
                test("English subtitles") {
                    val sub=pb.subtitleTracks.first { it.id==pb.selectedSubtitleId }
                    report("Subtitle language="+sub.language.take(3)+" sidecar="+sub.id.startsWith("sc"))
                    check(sub.id.startsWith("sc") && sub.language.lowercase() in listOf("en","eng","english"))
                    val path=checkNotNull(v.previewSubtitlePath(sub.externalUrl!!))
                    val text=if(path.endsWith("window.vtt")) v.subtitleWindow(path,0) {} else {
                        val conn=java.net.URL(v.absoluteUrl(path)).openConnection() as java.net.HttpURLConnection
                        try {
                            conn.instanceFollowRedirects=false
                            conn.connectTimeout=8000; conn.readTimeout=15000
                            conn.setRequestProperty("Authorization","Bearer "+v.token)
                            conn.setRequestProperty("X-Device",v.deviceId)
                            conn.inputStream.bufferedReader().use { it.readText() }
                        } finally { conn.disconnect() }
                    }
                    check(text.contains("WEBVTT") && text.contains("-->"))
                }
                val url=v.absoluteUrl(pb.streamUrl)
                check(url.startsWith(v.base+"/"))
                decode(url,v.token,v.deviceId,if(pb.mode=="transcode" || url.contains(".m3u8")) MimeTypes.APPLICATION_M3U8 else pb.mimeType)
            } finally {
                v.closeSession(pb.sessionId)
                check(prior==v.detail(id).place)
                report("Movie resume unchanged")
            }
        }
        check(start==totals() && positions==snapshot() && unchanged())
        report("Server totals, positions and Reader progress unchanged")
        check(failures==0)
    }
    /** Exercise shared Reader content without opening a reading or listening session. */
    fun readerMedia() {
        val r=checkNotNull(Server.client(state))
        check(r.me().name==BuildConfig.QA_USER && r.base.startsWith("https://"))
        fun totals()=r.stats().getJSONObject("all").let { it.getLong("readMs") to it.getLong("listenMs") }
        val before=totals()
        val works=r.works()
        val positions=r.shelf().filter { (it.position?.updated ?: 0)>0 }
        check(positions.isNotEmpty())
        fun matches()=positions.all { entry ->
            val p=entry.position!!
            val one=r.position(entry.work)
            one!=null && p.passage==one.passage && p.audio==one.audio && p.updated==one.updated
        }
        check(matches())
        report("Matched shelf and individual book positions="+positions.size+" requests="+r.requests().size)
        val work=works.first { it.hasEbook && it.ebookFormat=="epub" && it.passages>0 && it.hasAudio && it.duration>60000 }
        check(r.passages(work.id).first.isNotEmpty())
        val link=java.net.URL(r.base+"/api/works/"+work.id+"/ebook").openConnection() as java.net.HttpURLConnection
        try {
            link.instanceFollowRedirects=false
            link.connectTimeout=8000
            link.readTimeout=18000
            link.setRequestProperty("Authorization","Bearer "+state.serverToken)
            link.setRequestProperty("Range","bytes=0-63")
            check(link.responseCode in listOf(200,206))
            link.inputStream.use { check(it.read()==80 && it.read()==75) }
        } finally { link.disconnect() }
        report("PASS authenticated EPUB and passages")
        val track=r.detail(work.id).tracks.first { it.duration>30000 }
        decode(r.audioUrl(work.id,track.index),state.serverToken,state.deviceId,null)
        report("PASS audiobook")
        val series=ServerClient.comicLibrary(checkNotNull(r.comicsJson())).series.first { it.cover!=null }
        val issue=ServerClient.comicSeriesDetail(r.comicSeriesJson(series.id)).issues.first { it.status=="ready" }
        val prior=r.comicPosition(issue.id)
        val page=java.io.File.createTempFile("reader-qa-", ".img",ctx.cacheDir)
        try {
            r.downloadComicPage(issue.id,0,page)
            val opt=android.graphics.BitmapFactory.Options().apply { inSampleSize=4 }
            checkNotNull(android.graphics.BitmapFactory.decodeFile(page.path,opt)).recycle()
        } finally { page.delete() }
        check(r.comicPosition(issue.id).updated==prior.updated)
        report("PASS comic page and unchanged progress")
        val show=ServerClient.podcastLibrary(checkNotNull(r.podcastsJson())).shows.first { it.episodeCount>0 }
        val episodes=ServerClient.podcastShowDetail(r.podcastShowJson(show.id)).episodes
        val episode=episodes.first { it.duration>60000 }
        val place=r.podcastEpisode(episode.id).place
        decode(r.podcastAudioUrl(episode.id),state.serverToken,state.deviceId,null)
        check(r.podcastEpisode(episode.id).place==place)
        check(before==totals() && matches())
        report("PASS podcast playback, episodes="+episodes.size+", reading and listening totals unchanged")
    }
    /** Exercise a new phone login without changing the real pairing or signing anyone out. */
    fun phoneAccount() {
        check(BuildConfig.HOUSEHOLD_LINK && !BuildConfig.TV_BUILD)
        val key="qa-phone-login-"+java.util.UUID.randomUUID()
        val temp=ctx.getSharedPreferences(key,0)
        var signedIn=true
        val shadow=object:android.content.SharedPreferences by temp {
            override fun getString(name:String?,def:String?):String? =
                if(name=="serverToken" && signedIn) state.serverToken else temp.getString(name,def)
        }
        val scratch=object:ContextWrapper(ctx) {
            override fun getSharedPreferences(name:String,mode:Int)=shadow
        }
        try {
            val fresh=ReadingState(scratch)
            fresh.serverUrl=state.serverUrl
            fresh.serverUser=state.serverUser
            val store=VideoStore(scratch)
            check(store.available(fresh))
            val c=checkNotNull(store.client(fresh))
            check(c.base==ServerClient.normalize(state.serverUrl) && c.token==state.serverToken)
            val original=checkNotNull(VideoStore.of(ctx).client(state))
            check(c.household()?.activeId==original.household()?.activeId)
            check(c.home().movieCount==original.home().movieCount)
            check(c.myRequests()==original.myRequests())
            fresh.serverUrl="https://other.invalid"
            check(!store.available(fresh) && store.client(fresh)==null && !store.isCurrent(c))
            fresh.serverUrl=state.serverUrl
            signedIn=false
            check(!store.available(fresh) && store.client(fresh)==null)
            report("New login used its own unified session. Other origin and signed-out access blocked.")
        } finally {
            temp.edit().clear().commit()
            ctx.deleteSharedPreferences(key)
        }
    }

    fun unified() {
        val v=checkNotNull(VideoStore.of(ctx).client(state))
        val owner=ServerClient(state.serverUrl,state.serverToken,state.deviceId).me()
        check(owner.name==state.serverUser)
        val current=checkNotNull(v.household())
        check(current.activeId==8L)
        val home=v.home()
        check(home.movieCount>=309 && home.showCount>=25)
        report("Unified account, movies="+home.movieCount+" shows="+home.showCount)
        val id="movie:tmdb:8413"
        val prior=v.detail(id)
        check(prior.title=="Event Horizon" && prior.year==1997)
        check(v.myRequests().any { it.tmdb=="8413" && it.status=="available" })
        if(BuildConfig.TV_BUILD) report("Digital movies="+v.recentDigital { true }.size)
        val pb=v.openPlayback(id)
        try {
            check(pb.streamUrl.startsWith("/api/video/"))
            report("Stream mode="+pb.info.mode)
            decode(v.absoluteUrl(pb.streamUrl),v.token,v.deviceId,if(pb.streamUrl.contains(".m3u8")) MimeTypes.APPLICATION_M3U8 else pb.mimeType)
        } finally {
            v.closeSession(pb.sessionId)
            check(prior.place==v.detail(id).place)
            report("Event Horizon resume unchanged")
        }
    }
    private fun decode(url:String,token:String,device:String,mime:String?) {
        val done=CountDownLatch(1)
        val frames=AtomicInteger()
        var error=0
        lateinit var exo:ExoPlayer
        var sink:ImageReader?=null
        val handler=Handler(Looper.getMainLooper())
        val http=DefaultHttpDataSource.Factory().setDefaultRequestProperties(mapOf("Authorization" to "Bearer $token","X-Device" to device))
        var phase=0
        var pauseAt=0L
        var stoppedAt=0L
        var lastPosition=-1L
        var advanced=0L
        var blocked=false
        val poll=object:Runnable {
            override fun run() {
                val now=android.os.SystemClock.elapsedRealtime()
                val pos=exo.currentPosition
                if(exo.playerError!=null) { done.countDown(); return }
                if(!exo.isPlaying || pos!=lastPosition) {
                    lastPosition=pos
                    advanced=now
                } else if(now-advanced>=8000L && exo.totalBufferedDuration>2000L) {
                    blocked=true
                    done.countDown()
                    return
                }
                when(phase) {
                    0 -> if(pos>=(if(longRun) 61000L else 8500L) && exo.isPlaying) {
                        exo.pause(); pauseAt=now; stoppedAt=exo.currentPosition; phase=1
                    }
                    1 -> if(now-pauseAt>=1100) {
                        if(kotlin.math.abs(pos-stoppedAt)>150) { error=-1;done.countDown();return }
                        exo.seekTo(if(longRun) 76500 else 14500); exo.setPlaybackSpeed(1.5f); exo.play();phase=2
                    }
                    2 -> if(pos>=(if(longRun) 79600L else 17600L) && exo.isPlaying) {
                        exo.seekTo(3000); exo.setPlaybackSpeed(1f); phase=3
                    }
                    3 -> if(pos in 5800..13000 && exo.isPlaying) { phase=4;done.countDown();return }
                }
                handler.postDelayed(this,150)
            }
        }
        runner.runOnMainSync {
            exo=ExoPlayer.Builder(ctx).setMediaSourceFactory(DefaultMediaSourceFactory(http)).build()
            exo.volume=0f
            if(mime!=null) {
                sink=ImageReader.newInstance(1920,1080,android.graphics.ImageFormat.PRIVATE,4,android.hardware.HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
                sink!!.setOnImageAvailableListener({ r -> r.acquireLatestImage()?.use { frames.incrementAndGet() } },handler)
                exo.setVideoSurface(sink!!.surface)
            }
            exo.addListener(object:Player.Listener {
                override fun onPlayerError(e:PlaybackException) { error=e.errorCode; done.countDown() }
            })
            exo.setMediaItem(MediaItem.Builder().setUri(url).setMimeType(mime).build())
            exo.prepare(); exo.play(); handler.post(poll)
        }
        var time=0L
        var buffers=0
        try { done.await(if(longRun) 125 else 65,TimeUnit.SECONDS) } finally {
            runner.runOnMainSync {
                handler.removeCallbacks(poll)
                time=exo.currentPosition
                buffers=exo.audioDecoderCounters?.renderedOutputBufferCount ?: 0
                exo.release()
                sink?.close()
            }
        }
        report("Decoded seekPhase=$phase endMs=$time audio buffers=$buffers frames="+frames.get()+" error=$error")
        check(!blocked) { "Buffered playback clock stalled. Check audio output and run the activity probe." }
        check(phase==4 && error==0 && time>=4500 && buffers>0 && (mime==null || frames.get()>0))
    }
}