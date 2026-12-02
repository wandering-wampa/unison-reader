package dev.homescreenreader

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ComicShelfRulesTest {
    @Test fun aSeriesIsFinishedOnlyWhenEveryReadableIssueIsRead() {
        assertEquals("queued", ComicShelfRules.seriesState(24, 0, 0))
        assertEquals("reading", ComicShelfRules.seriesState(24, 4, 0))
        assertEquals("reading", ComicShelfRules.seriesState(24, 0, 1))
        assertEquals("reading", ComicShelfRules.seriesState(24, 23, 0))
        assertEquals("finished", ComicShelfRules.seriesState(24, 24, 0))
        assertEquals("queued", ComicShelfRules.seriesState(0, 0, 0))
    }

    @Test fun anIssueIsBegunPastItsFirstPage() {
        assertEquals("queued", ComicShelfRules.issueState(false, 0))
        assertEquals("reading", ComicShelfRules.issueState(false, 3))
        assertEquals("finished", ComicShelfRules.issueState(true, 3))
    }

    @Test fun theNextIssueIsTheFirstNotRead() {
        assertEquals(1, ComicShelfRules.nextIndex(listOf(false, false)))
        assertEquals(3, ComicShelfRules.nextIndex(listOf(true, true, false, true)))
        assertEquals(0, ComicShelfRules.nextIndex(listOf(true, true)))
        assertEquals(0, ComicShelfRules.nextIndex(emptyList()))
    }

    @Test fun aFolderHoldsTwoOrMoreIssuesAndTakesTheirState() {
        assertTrue(!ComicShelfRules.foldered(1)); assertTrue(ComicShelfRules.foldered(2))
        assertEquals("queued", ComicShelfRules.folderState(listOf("queued", "queued")))
        assertEquals("reading", ComicShelfRules.folderState(listOf("queued", "reading")))
        assertEquals("reading", ComicShelfRules.folderState(listOf("finished", "queued")))
        assertEquals("finished", ComicShelfRules.folderState(listOf("finished", "finished")))
        assertEquals(1, ComicShelfRules.folderCoverIndex(listOf("queued", "reading", "queued")))
        assertEquals(1, ComicShelfRules.folderCoverIndex(listOf("finished", "queued", "queued")))
        assertEquals(0, ComicShelfRules.folderCoverIndex(listOf("finished", "finished")))
        assertEquals("4 issues", ComicShelfRules.folderLine("queued", "#3", 4, ""))
        assertEquals("#5 next · 3 issues", ComicShelfRules.folderLine("reading", "#5", 3, ""))
        assertEquals("Next · 3 issues", ComicShelfRules.folderLine("reading", "", 3, ""))
        assertEquals("2 issues · 12/1/26", ComicShelfRules.folderLine("finished", "", 2, "12/1/26"))
    }

    @Test fun linesAndLabels() {
        assertEquals("Not started", ComicShelfRules.seriesLine("queued", 1, 24, ""))
        assertEquals("Issue 5 of 24", ComicShelfRules.seriesLine("reading", 5, 24, ""))
        assertEquals("Finished 12/1/26", ComicShelfRules.seriesLine("finished", 0, 24, "12/1/26"))
        assertEquals("#5", ComicShelfRules.issueLabel("5", true))
        assertEquals("Annual", ComicShelfRules.issueLabel("Annual", false))
        assertEquals("", ComicShelfRules.issueLabel("", true))
        assertTrue(ComicShelfRules.shelvedAsSeries(1)); assertTrue(!ComicShelfRules.shelvedAsSeries(2))
    }
}
