package dev.homescreenreader

/**
 * Where a comic on My shelf sits and what its line says, shared by the server (which answers `GET /api/me/comics/shelf`) and the
 * phone (which draws it again from the places it holds, so the shelf is right with no connection). A series is shelved as a whole;
 * a single issue is shelved for a one-shot or the one issue someone wants. Only issues that can be read count.
 */
object ComicShelfRules {
    const val QUEUED = "queued"
    const val READING = "reading"
    const val FINISHED = "finished"

    /** A series: finished when every readable issue is read, in progress once one is read or begun, else added and not begun. */
    fun seriesState(total: Int, read: Int, begun: Int): String = when {
        total > 0 && read >= total -> FINISHED
        read > 0 || begun > 0 -> READING
        else -> QUEUED
    }

    /** One issue: read, begun (past the first page) or not begun. */
    fun issueState(done: Boolean, page: Int): String = when {
        done -> FINISHED
        page > 0 -> READING
        else -> QUEUED
    }

    /** The place, counted from 1, of the first issue not yet read in a series' readable issues in reading order; 0 when all are read. */
    fun nextIndex(done: List<Boolean>): Int = done.indexOfFirst { !it } + 1

    /** "#5" for a numbered issue, the label as it is for another, blank without one (the same as the phone's issue number). */
    fun issueLabel(numberLabel: String, numbered: Boolean): String = if (numberLabel.isBlank()) "" else (if (numbered) "#" else "") + numberLabel.removePrefix("#")

    /** The one line under a series' cover: "Not started", "Issue 5 of 24" or "Finished" and the date, which the caller formats. */
    fun seriesLine(state: String, nextIndex: Int, total: Int, finishedDate: String): String = when (state) {
        FINISHED -> "Finished $finishedDate".trim()
        READING -> if (nextIndex > 0) "Issue $nextIndex of $total" else "Finished"
        else -> "Not started"
    }

    /** Whether a series with this many readable issues is shelved as the series even when one issue was asked for (a one-shot is offered once). */
    fun shelvedAsSeries(issuesInSeries: Int): Boolean = issuesInSeries <= 1

    /** Two or more shelved issues of one series in the same place (not read, or read) are shown as one folder; one stays an issue. */
    fun foldered(shelvedIssues: Int): Boolean = shelvedIssues >= 2

    /** A folder's state from its members' states: finished when every one is read, in progress once any is read or begun, else added and not begun. */
    fun folderState(states: List<String>): String = when {
        states.isNotEmpty() && states.all { it == FINISHED } -> FINISHED
        states.any { it != QUEUED } -> READING
        else -> QUEUED
    }

    /**
     * The place, counted from 0, of the member a folder's cover and "next" come from: the first begun, else the first not read, else the first.
     * Read issues sit in a folder of their own (the Finished one), so a folder on the shelf has none read.
     */
    fun folderCoverIndex(states: List<String>): Int =
        states.indexOfFirst { it == READING }.takeIf { it >= 0 } ?: states.indexOfFirst { it != FINISHED }.takeIf { it >= 0 } ?: 0

    /** The one line under a folder: "3 issues", "#5 next · 3 issues" (once one is begun) or "2 issues · 12/1/26" (read; the caller formats the date). */
    fun folderLine(state: String, nextLabel: String, count: Int, finishedDate: String): String = when (state) {
        FINISHED -> "$count issues" + if (finishedDate.isBlank()) "" else " · $finishedDate"
        READING -> (if (nextLabel.isBlank()) "Next" else "$nextLabel next") + " · $count issues"
        else -> "$count issues"
    }
}
