package dev.homescreenreader

import android.app.Instrumentation
import android.content.ContextWrapper
import java.io.File

/** Disposable HTTPS fixture only. Never derive a write endpoint from the phone's own configuration. */
internal class SyncRoundTrip(private val runner: Instrumentation, private val report:(String)->Unit) {
    fun run() {
        val ctx=runner.targetContext
        val real=ctx.getSharedPreferences("reading-v2",0)
        val before=real.all.toMap()
        val url=BuildConfig.FIXTURE_GATEWAY
        val pass=File(ctx.cacheDir,"qa-fixture-password").readText().trim()
        check(pass.matches(Regex("[0-9a-f]{40}")))
        val key="qa-two-"+java.util.UUID.randomUUID()
        val temp=ctx.getSharedPreferences(key,0)
        val scratch=object:ContextWrapper(ctx) {
            override fun getSharedPreferences(name:String,mode:Int)=temp
        }
        val s=ReadingState(scratch)
        try {
            check(temp.all.isEmpty())
            val token=ServerClient(url,"","TestPixel").login("admin",pass,"Pixel fixture").first
            val other=ServerClient(url,ServerClient(url,"","Other").login("admin",pass,"Second fixture").first,"Other")
            val work=other.works().single()
            check(work.title=="Clock")
            val w=work.id
            val id=Server.bookId(w)
            s.serverUrl=url; s.serverToken=token; s.setServerWork(id,w,false)
            temp.edit().putBoolean(id,true).putString("deviceId","TestPixel").commit()
            check(s.serverUrl==url && s.serverToken==token)
            other.putPosition(w,2,5000)
            fun pull() {
                val p=(Server.sync(scratch,id) as Server.Pulled.Newer).remote
                Server.keepRemote(scratch,id,p)
                check(s.audio(id)==p.audio && s.passage(id)==p.passage)
            }
            pull()
            check(s.audio(id)==5000L && s.passage(id)==2)
            s.position(id,12,35000)
            Server.push(scratch,id)
            val first=other.position(w)!!
            check(first.audio==35000L && first.passage==12 && first.updated==s.serverUpdated(id))
            other.putPosition(w,55,180000,first.updated).also { check(it.saved) }
            pull()
            check(s.passage(id)==55 && s.audio(id)==180000L)
            report("PASS phone push, second client read/write, phone pull")
            s.position(id,63,215000)
            other.putPosition(w,190,600000)
            Server.push(scratch,id)
            check(Server.sync(scratch,id) is Server.Pulled.Apart)
            check(s.audio(id)==215000L && other.position(w)!!.audio==600000L)
            report("PASS stale write refused, divergent positions preserved")
            fun totals()=other.stats().getJSONObject("all").let { it.getLong("readMs") to it.getLong("listenMs") }
            val initial=totals()
            val end=System.currentTimeMillis()-60000
            s.queueSession(w,"read",end-100000,end-70000,15)
            s.queueSession(w,"listen",end-60000,end)
            val pending=s.pendingSessions()
            s.serverToken=""
            Server.flushSessions(scratch)
            check(s.pendingSessions().length()==2)
            s.serverToken=token
            Server.flushSessions(scratch)
            check(s.pendingSessions().length()==0)
            val received=totals()
            report("Reader delta readMs="+(received.first-initial.first)+" listenMs="+(received.second-initial.second))
            check(received==Pair(initial.first+30000,initial.second+60000))
            Server.client(s)!!.postSessions(pending)
            check(totals()==received)
            report("PASS offline queue, reconnect, replay deduplication")
        } finally {
            temp.edit().clear().commit()
            ctx.deleteSharedPreferences(key)
            check(real.all==before)
        }
    }
}