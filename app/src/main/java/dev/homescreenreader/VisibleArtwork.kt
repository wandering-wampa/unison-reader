package dev.homescreenreader

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewTreeObserver
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

/** Start after attachment. Invalidate queued work when a fast scroll passes the card,
 * and retry one missed download while the card is still on screen. */
internal fun View.visibleArtwork(pool: ExecutorService, load: () -> Bitmap?, show: (Bitmap) -> Unit) {
    val main = Handler(Looper.getMainLooper())
    val listener = object : View.OnAttachStateChangeListener, ViewTreeObserver.OnPreDrawListener {
        private val rect = Rect()
        @Volatile private var ticket = 0
        private var pending = false
        private var attempts = 0

        override fun onViewAttachedToWindow(v: View) {
            v.viewTreeObserver.addOnPreDrawListener(this)
        }

        private fun cancel() {
            ticket++
            pending = false
            attempts = 0
        }

        override fun onViewDetachedFromWindow(v: View) {
            v.viewTreeObserver.removeOnPreDrawListener(this)
            cancel()
        }

        override fun onPreDraw(): Boolean {
            val target = (this@visibleArtwork as? CoverSlot)?.visibilityTarget ?: this@visibleArtwork
            if (!target.getGlobalVisibleRect(rect)) {
                if (pending || attempts > 0) cancel()
                return true
            }
            if (pending || attempts >= 2 || pool.isShutdown) return true
            pending = true
            attempts++
            val id = ++ticket
            try {
                pool.execute {
                    if (id != ticket) return@execute
                    val bitmap = runCatching(load).getOrNull()
                    main.post {
                        if (id != ticket || !isAttachedToWindow) return@post
                        if (bitmap != null) {
                            viewTreeObserver.removeOnPreDrawListener(this)
                            removeOnAttachStateChangeListener(this)
                            show(bitmap)
                        } else if (attempts < 2) {
                            main.postDelayed({ if (ticket == id) { pending = false; target.invalidate() } }, 900)
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                cancel()
            }
            return true
        }
    }
    addOnAttachStateChangeListener(listener)
    if (isAttachedToWindow) listener.onViewAttachedToWindow(this)
}
