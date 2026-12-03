package dev.unison.server

/** Every issue row, hidden ones too, with its page names: what a test reads back after a scan. */
fun Comics.everyIssue(): List<ComicIssue> = knownIssues().map { issue(it.id)!! }
