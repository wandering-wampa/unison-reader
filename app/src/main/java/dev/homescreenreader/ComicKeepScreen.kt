package dev.homescreenreader

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/**
 * Settings, "Comics on this phone" (route `comicKept`): the issues kept here, by series, each with its size and a Remove button,
 * and "Remove all" under a confirmation. Removing never touches a place. Lists come from [ComicKeep]'s metas in memory.
 */
class ComicKeepScreen(private val a: MainActivity) {
    private val ui get() = a.ui
    private fun dp(n: Int) = a.dp(n)
    /** Held here (the store holds it weakly) for as long as this screen is the one on show. */
    private var listener: ComicKeep.Listener? = null

    fun show() {
        a.arrive("comicKept"); a.leaveBook()
        val body = a.screen("")
        val deviceWord = if (BuildConfig.TV_BUILD) "this TV" else "this phone"
        a.pageHeader(body, "COMICS ON ${deviceWord.uppercase()}") { a.goBack { a.open(if (a.openedFromComicsTab()) "comics" else "settings") } }
        val content = ui.column(); body.addView(content)
        fun render() {
            content.removeAllViews()
            val list = ComicKeep.kept()
            content.addView(ui.text("Comics on $deviceWord", if (BuildConfig.TV_BUILD) 26f else 30f, true)); ui.space(content, 8)
            content.addView(ui.text(if (list.isEmpty()) "Nothing is kept on $deviceWord." else "${list.size} ${if (list.size == 1) "issue" else "issues"} · ${ComicKeep.mb(list.sumOf { it.bytes })}", 15f).apply { setTextColor(ui.muted) })
            if (list.isEmpty()) return
            ui.space(content, 6)
            content.addView(ui.text("Kept issues read without a connection. Removing one leaves it on your server and keeps your place in it.", 13f).apply { setTextColor(ui.muted); setLineSpacing(dp(3).toFloat(), 1f) })
            for ((series, issues) in list.groupBy { it.series }) {
                ui.space(content, 22)
                val name = issues.first().seriesName.ifBlank { "Comics" }
                val head = ui.row()
                head.addView(ui.text(name, 18f, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(0, -2, 1f))
                head.addView(ui.text(ComicKeep.mb(issues.sumOf { it.bytes }), 12f).apply { setTextColor(ui.muted) })
                content.addView(head)
                for (m in issues) {
                    ui.space(content, 8)
                    val row = ui.row().apply {
                        minimumHeight = dp(52)
                        isClickable = true
                        isFocusable = true
                        ui.remoteFocus(this)
                        contentDescription = "Open $name ${m.text}, on $deviceWord"
                        setOnClickListener { a.open("comic:${m.issue}") }
                    }
                    val words = ui.column()
                    words.addView(ui.text(m.text, 15f).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                    words.addView(ui.text("${m.pages} pages · ${ComicKeep.mb(m.bytes)}", 12f).apply { setTextColor(ui.muted) })
                    row.addView(words, LinearLayout.LayoutParams(0, -2, 1f))
                    row.addView(ui.button("Remove", false) {
                        ComicKeep.remove(m.issue)
                        a.note("${m.text} is off $deviceWord")
                    }.apply { textSize = 12f; minHeight = dp(40); contentDescription = "Remove ${name} ${m.text} from $deviceWord, ${ComicKeep.mb(m.bytes)}" })
                    content.addView(row)
                }
            }
            ui.space(content, 28)
            content.addView(ui.button("Remove all", false) {
                UnisonDialogBuilder(a)
                    .setTitle("Remove all comics from $deviceWord?")
                    .setMessage("${list.size} ${if (list.size == 1) "issue" else "issues"} (${ComicKeep.mb(list.sumOf { it.bytes })}) go. They stay on your server, and your places in them are kept.")
                    .setPositiveButton("Remove all") { _, _ -> ComicKeep.removeAll(); a.note("Comics are off $deviceWord") }
                    .setNegativeButton("Cancel", null).show()
            }.apply { contentDescription = "Remove all comics from $deviceWord" }, LinearLayout.LayoutParams(-1, -2))
            ui.space(content, 30)
        }
        render()
        val mine = ComicKeep.Listener { if (!a.gone() && body.isAttachedToWindow) render() }
        listener?.let { ComicKeep.unlisten(it) }
        listener = ComicKeep.listen(mine)
    }
}
