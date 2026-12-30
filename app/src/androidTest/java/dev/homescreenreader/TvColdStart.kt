package dev.homescreenreader

import android.app.Instrumentation
import android.view.View
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import java.io.File

/** Exercise only a launcher intent, with no test route, simulated input or playback. */
internal class TvColdStart(val runner: Instrumentation, val report:(String)->Unit) {
    fun run(wakeDisplay: Boolean = false) {
        val ctx=runner.targetContext
        check(BuildConfig.TV_BUILD)
        // Fire OS can leave an active screensaver above a turnScreenOn activity.
        if (wakeDisplay) {
            @Suppress("DEPRECATION")
            val wake = ctx.getSystemService(android.os.PowerManager::class.java).newWakeLock(
                android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Unison:ColdStartTest"
            )
            wake.acquire(3000L)
            try { SystemClock.sleep(600) } finally { if (wake.isHeld) wake.release() }
        }
        val intent=checkNotNull(ctx.packageManager.getLeanbackLaunchIntentForPackage(ctx.packageName))
        val icon=ctx.packageManager.getActivityIcon(intent.component!!)
        val banner=ctx.packageManager.getActivityBanner(intent.component!!)!!
        report("TV tile and banner "+icon.intrinsicWidth+"x"+icon.intrinsicHeight+" / "+banner.intrinsicWidth+"x"+banner.intrinsicHeight)
        // Fire OS uses the square icon independently of the wide Leanback banner.
        check(icon.intrinsicWidth > 0 && icon.intrinsicWidth == icon.intrinsicHeight)
        check(banner.intrinsicWidth > 0 && banner.intrinsicWidth * 9 == banner.intrinsicHeight * 16)
        val a=runner.startActivitySync(intent) as MainActivity
        var ready=false
        val end=SystemClock.elapsedRealtime()+30000
        while(!ready && SystemClock.elapsedRealtime()<end) {
            SystemClock.sleep(400)
            runner.runOnMainSync { ready=a.window.decorView.findViewWithTag<View>("feature-actions")?.width?.let { it>0 }==true }
        }
        SystemClock.sleep(4200)
        var visible=false
        runner.runOnMainSync {
            val root=a.window.decorView
            val actions=root.findViewWithTag<android.view.ViewGroup>("feature-actions")
            visible=actions!=null && actions.getGlobalVisibleRect(android.graphics.Rect()) &&
                actions.getChildAt(0).nextFocusRightId==actions.getChildAt(1).id &&
                root.findViewWithTag<View>("tv-navigation")!=null
            val rect=android.graphics.Rect()
            visible = visible && actions!!.getGlobalVisibleRect(rect) && rect.left >= root.width/32
            if (root.width == 0 || root.height == 0) {
                report("TV display asleep, no render")
                a.finish()
                return@runOnMainSync
            }
            val bm=Bitmap.createBitmap(960,960*root.height/root.width,Bitmap.Config.ARGB_8888)
            val canvas=Canvas(bm)
            canvas.scale(960f/root.width,960f/root.width)
            root.draw(canvas)
            File(ctx.cacheDir,"tv-cold.png").outputStream().use { bm.compress(Bitmap.CompressFormat.PNG,100,it) }
            bm.recycle()
            report("TV launcher "+root.width+"x"+root.height+" hero="+ready+" actions visible="+visible)
            a.finish()
        }
        check(ready && visible)
    }
}
