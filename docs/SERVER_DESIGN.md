# Why the server behaves as it does

Notes for someone reading the server's code or wondering what a scan will do. [SERVER.md](SERVER.md) is the guide to running it and [API.md](API.md) lists the routes.

## The libraries are never written to

Both library folders are mounted read-only. Calibre's `metadata.db` is copied into the data folder before SQLite opens it, so no journal or lock file ever appears inside the Calibre library. Calibre, Audiobookshelf and anything else using the same folders are unaffected. Source files are never renamed or edited. Everything the server produces, including covers it extracts, goes in the data folder.

## What the scanner reads

The scanner walks the audiobook folder (`Author/Title/`), orders each book's tracks numerically, and takes durations and chapters from ffprobe. For ebooks it uses a Calibre library through `metadata.db` or, when the folder has none, every EPUB under it through its own metadata and cover. The two are never mixed. An EPUB is opened again only when its size or modification time changes.

Each work carries a subtitle, description, published year, publisher, language, rating, genres, any number of series with a sequence, authors and narrators. Sources are ranked: Calibre's `metadata.db` or the EPUB's own metadata, then Audiobookshelf's `metadata.json`, then the audio files' tags, then the folder name. A field set by a stronger source is never overwritten by a weaker one, and a weaker one only fills blanks.

## Covers

An audiobook's own picture comes from the first of three places. The first is a `cover` or `folder` image in its folder, in any letter case. The second is any other jpg, jpeg, png or webp there, preferring a name containing `cover`, `folder` or `front`, otherwise the largest. The third is the picture embedded in the first audio file, which ffmpeg extracts into `audio-covers` in the data folder.

An ebook's cover, or one an admin chose, comes first as the book's cover. The audiobook's picture is kept separately and served at `GET /api/works/{id}/cover?kind=audio`, so apps can show it where the audiobook plays. It is looked for in the same three places for every audiobook, including those that have an ebook.

## Pairing

Each title becomes a work with zero or one ebook and zero or one audiobook. The shelves (Ready, Getting ready, Missing a piece) fall out of that.

The scanner plans all pairs before it updates any work. Existing pairs and an admin's overrides stay authoritative, and audio-only choices are respected. New matches use the folder and `metadata.json` titles and authors, and must be unique in both directions, so a title that fits two candidates is left for an admin to pair.

Comparison is conservative. Titles are treated as the same across ampersands, publisher descriptors, anniversary labels, collection counts and exact known series or volume wrappers. Different authors, contradictory collection counts or volumes, and different performances or editions stay separate. A second untracked copy of an audiobook can't take an existing narration or create a false missing-ebook entry, and copies already in the catalogue keep their ids.

Looking a book up and settling the wanted list use the same comparison rules.

## Holding back a scan that would hide books

A scan never removes books because a folder couldn't be read. If the ebook or audiobook folder can't be listed, or comes back empty although the server already knows books from it, the pass changes nothing and the Admin page names the folder. That is what a share that is down, or a mount point that isn't mounted, looks like. A Calibre `metadata.db` that can't be copied counts as an unreadable ebook folder.

If you emptied a folder on purpose, "It is empty on purpose" lets the next scan go ahead. The protection returns the next time that folder lists a book. An unreadable folder can't be accepted this way, because the right fix is the mount.

A scan that would hide at least five books and more than a quarter of the books the server shows is held back too. A library read only in part looks like this. Nothing is hidden or deleted, new and changed books are still saved, and the Admin page says how many of the books it knows were not found. If you removed that many on purpose, "They were removed on purpose" followed by "Yes, hide the books that were not found" lets the next scan hide them, and the protection applies again after that scan.

A book whose files vanish from a readable folder is hidden from everyone but not deleted. Its sync, places and corrections are kept for 30 days. If the files return within that time the book comes back as it was, without being read or synced again. After 30 days it is removed. Comics follow the same rules with the same thresholds.

## Syncing

A worker pool aligns units in parallel. A unit is one audiobook chapter or track, and the work's sync state is kept per unit. Each worker has one ONNX session and `cores / workers` threads, and decodes the unit's audio span with ffmpeg to 16 kHz mono floats. [ALIGNMENT.md](ALIGNMENT.md) explains the method.

A paired work syncs when first seen and again whenever either file changes. The alignment version is shared with the app through `core`. When every unit is done but fewer than a fifth of the book's sentences were found in the audio, the status is `Failed: only N% of the text was found in the audio` and the work stays on Getting ready. Starting or resuming a sync is open to every member. Pausing, and Sync again, which waits for the workers to stop, wipes the alignment and starts over, need an admin. A restart is written to the audit log.

Parsed ebook passages are cached as JSON per work, so the app and the aligner see the same sentence ids.

## Accounts and sign-in

Accounts live beside the catalogue: users with a PBKDF2-SHA256 hash and a per-user salt, one token per signed-in device, and each person's shelf. Positions recorded before accounts existed belong to the admin. The install's original token belongs to the built-in `admin` until the setup ends it.

The server is meant to survive being reachable from the internet, so:

- Only the SHA-256 of a device token is stored, so the database alone signs nobody in.
- A token idle for 30 days (browser) or a year (app) expires.
- Tokens are never read from the query string. The web client gets an `HttpOnly`, `SameSite=Strict` cookie at sign-in, and the server accepts it only for covers, audio, the ebook and the two page-hide beacons, the places a browser can't send a header.
- Sign-in is throttled per address and per name. Five misses bring a lockout that doubles from 30 seconds to 15 minutes, answered with 429 and `Retry-After`. An unknown name costs the same time as a wrong password.
- The proxy's `X-Forwarded-For` is trusted only when the request comes from a private address.
- Every response carries a content security policy: scripts from the server only, styles and fonts from the server and Google Fonts, frames and media from the server and blob URLs. It also sends headers against framing, sniffing and referrers.
- The public health answer doesn't list what is syncing.
- Sign-ins, the setup, failures, lockouts, expiries, device sign-outs and account changes go to an `audit` table that admins see on the Account page.

There is no second factor yet. TOTP or passkeys would be the next step.

## Who may do the first setup

The setup page takes a password alone from the machine itself or a private address, and wants the setup key from anywhere else. Both simpler rules were worse. Asking everyone for the key would send every new owner to a terminal, when the usual first run is a browser on the same network. Allowing private addresses only would leave a server on a rented machine, or behind a VPN that hands out other addresses, with no way to be set up.

The key is generated once, kept in `data/token`, and ends with the setup. Setup works only while no account has a password. After a forgotten-password reset the key is needed from every address, since other people may already have accounts and behind Docker every caller looks private.

## How places are kept

The place is kept on the server, one per person and device, and any device resumes at the sentence. A save carries the server time of the place the client last had. If another device has moved the book since, the server refuses with 409 and returns the newer place, so the client asks the person and doesn't overwrite it.

The app pulls the place when a book's details open and before Continue opens a book, waiting up to 1.5 seconds. It takes a newer place from another device when nothing moved here since the last exchange. When both moved, it keeps this device's place if the two are close. If they're far apart, two minutes of audio or thirty sentences, it asks: Go there or Stay here. It pushes every twenty seconds while a book is open and when it goes to the background.

A place with audio but no sentence takes the sentence narrated there from the alignment. The web client saves only places it moved to, so an idle tab never re-sends. A player tab that already had the book loaded checks before resuming, and a reader tab checks when it comes back into view. A reader tab asks and never moves the text by itself.

## The wanted list

`requests` holds what the household asked for: title, author, note, kind, who, where from, status, and the work once it arrived. After every scan a wanted request is marked arrived when a work with the same persisted title key has the form asked for, the ebook, the audiobook or both. If the request names an author, the author's key or last name has to match too, and a surname alone isn't enough.

Settlement uses the title key stored in the catalogue, so a display title like `Book 1 - Leviathan Wakes`, or an admin's title correction, can't hide an available book. It requires the requested medium and an unambiguous work. The scan at start and every two minutes does the settling, and there's no separate repair timer.

With `UNISON_WANTED_WEBHOOK` set, each new request is posted to the channel about two seconds after it is made, as plain text from the webhook under the name `Unison`:

```
Request · type: <ebook|audiobook> · title: <title>[ by <author>][ · from: <who asked>]
```

The separator is a space, a middle dot (U+00B7) and a space. A request for both forms is two messages, `type: ebook` and then `type: audiobook`. Runs of white space in a title, author or name become one space and a middle dot becomes a hyphen, so a message is always one line with the fields in this order. The title part is cut at 300 characters. `allowed_mentions` is empty, so nothing in a title pings anyone.

A request for a book the library already has, one taken back within those two seconds, and anything on the list before the webhook was first set are never posted. If the webhook refuses a post, the pass stops and tries again, in order, after the next change to the list and with every scan. A 429 waits as long as Discord says, once.

Whatever is still wanted is also written whole to `data/wanted.json`, moved into place, at start and after every change:

```json
{"version": 1, "written": 1700000000000, "requests": [{"id": 1, "title": "", "author": "", "kind": "both", "note": "", "requester": "", "created": 1700000000000}]}
```

Requests are oldest first. A request leaves the file when it arrives, is declined or is removed. The server reads nothing back from the file.

## The metadata overlay

An admin's corrections are kept one row per field, laid over what Calibre and the audiobook folders say whenever works are read. The library, series, authors, narrators and search all show the corrected book. The work's id and the scanner's pairing keys don't change.

A chosen cover is fetched into `data/works/<id>/cover-override.*` from Audible's or Open Library's image hosts only, and the work's `coverVersion` lets the app fetch it again. Lookups send only the title and author the admin typed. A value equal to what the source says removes the correction.

## Collections

Each person's Want to read and hand-made lists are their own. Want to read is for a book not picked up yet, so putting a work on the shelf removes it there. Resetting a person's progress and removing a person clear their lists.

## Comics in the catalogue

Comic series and issues are stored apart from the books, with their own scan, protections and 30-day grace. An issue keeps its id, and so each person's place, when its file is renamed or its bracketed tags change. Moving it to another series folder starts a new issue. Panels are found with image analysis, once per page, and cached in the database. A page that is a cover or has no clear panels is left whole, because a wrong split is worse than none.

A series' reading direction is one value for the household, so it can't differ between people. The files' `Manga` flag sets it, and a hand-set value wins and survives scans.
