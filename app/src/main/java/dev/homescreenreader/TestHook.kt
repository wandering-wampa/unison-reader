package dev.homescreenreader

/**
 * The one seam the instrumentation harness (`app/src/androidTest`, the layout audit) uses to show the app states a phone
 * without a server cannot reach. The harness installs an implementation in [TestHooks.current]; the app asks it in a few
 * places and does nothing different when none is installed, which is always the case outside the harness.
 */
interface TestHook {
    /** Replaces Home's continue cards. `books` are the books on this phone. */
    fun homeCards(books: List<Book>): List<TestCard>? = null
    /** Replaces the comics on My shelf and Home. */
    fun comicShelf(): List<ServerClient.ComicShelfEntry>? = null
    /** A book's page draws "Want to read" as set whatever the server's list says. */
    fun wanted(): Boolean = false
    /** Receives the function that draws a book page's Want to read label again. */
    fun wantRefresh(refresh: () -> Unit) {}
    /** Receives the fit of Home's three cards (null with fewer cards). */
    fun homeFit(fit: ContinueFit?) {}
}

/** One continue card given by a [TestHook]: a book with its kind, or a comic. */
class TestCard(val kind: String, val updated: Long, val book: Book? = null, val comic: ServerClient.ComicContinueItem? = null)

object TestHooks {
    @Volatile var current: TestHook? = null
}
