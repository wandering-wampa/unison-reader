package dev.homescreenreader

import android.content.Context
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * The one place dialogs and bottom sheets get their width: a dialog's panel is at most 560 dp wide and a bottom sheet at most
 * 640 dp, in the middle of the screen. Every dialog of the app is built with [UnisonDialogBuilder] and every sheet goes
 * through [capWidth], so no dialog sets a size of its own.
 */
object DialogWidth {
    const val DIALOG_DP = 560
    const val SHEET_DP = 640

    /**
     * Keeps `dialog`'s panel to [DIALOG_DP] once it shows, and again after a rotation in place (the window goes back to its natural
     * width first and is cut again if that is still wider). Done before the first frame is drawn that is too wide.
     */
    fun cap(dialog: AlertDialog) {
        val decor = dialog.window?.decorView ?: return
        val density = decor.resources.displayMetrics.density
        var lastScreen = -1
        decor.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val window = dialog.window ?: return true
                if (!decor.isAttachedToWindow) return true
                val screen = decor.resources.displayMetrics.widthPixels
                val attrs = window.attributes
                // Full-height side drawers (e.g., Fire TV preferences) manage their own bounded width.
                if (attrs.height == WindowManager.LayoutParams.MATCH_PARENT && attrs.width > 0) return true
                if (screen != lastScreen) {
                    lastScreen = screen
                    if (attrs.width != WindowManager.LayoutParams.WRAP_CONTENT) { window.setLayout(WindowManager.LayoutParams.WRAP_CONTENT, attrs.height); return false }
                }
                val panel = dialog.findViewById<View>(androidx.appcompat.R.id.parentPanel) ?: return true
                val cap = (DIALOG_DP * density).toInt()
                if (panel.width > cap && attrs.width == WindowManager.LayoutParams.WRAP_CONTENT) {
                    // The window is wider than its panel by the insets of its background.
                    window.setLayout(cap + (decor.width - panel.width), attrs.height)
                    return false
                }
                return true
            }
        })
    }
}

/** A Material alert dialog whose panel never grows past [DialogWidth.DIALOG_DP]. */
class UnisonDialogBuilder(context: Context) : MaterialAlertDialogBuilder(context) {
    override fun create(): AlertDialog = super.create().also { d -> d.setOnShowListener { DialogWidth.cap(d) } }
}

/** A bottom sheet at most [DialogWidth.SHEET_DP] wide, centred. */
fun BottomSheetDialog.capWidth() = apply { behavior.maxWidth = (DialogWidth.SHEET_DP * context.resources.displayMetrics.density).toInt() }
