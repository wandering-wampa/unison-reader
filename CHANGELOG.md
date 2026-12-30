# Changelog

Versions before 0.11.0 were not published: the first release in this repository is 0.11.0. They are listed for the record.

## 0.19.0 (2026-12-29)

- Read and Listen are now the primary buttons on any book or audiobook page on both Android and the web, even before a work is on My shelf; tapping either opens the reader or player directly without forcing the book onto the shelf. Companion requests refresh live on Android without restarting the app, library and detail screens support pull-to-refresh (with throttled admin rescan when requests are pending), and the redundant Synced chip is removed from eBooks and Audiobooks.
- Added an optional read-only Podcasts library (`UNISON_PODCASTS`) under an `Audiobooks | Podcasts` switch on the server, web client, and Android app, with canonical Show, Season, and Episode ordering, cached local or fetched artwork, per-episode progress and cross-season auto-advance, listening statistics, and a shared Home Listening continue card.
- Unified margins, headers, gutters, and spacing across Android and the web, and added live Settings search on both clients.
- Large Library and Theater catalogs now browse as full sorted grids with A–Z letter jumping (`BrowseGrid` on Android with hold-Up/Down TV jumping; letter picker and `content-visibility: auto` on the web), alongside multi-source cover and artwork fallback.
- Improved keyboard, remote, and playback navigation across Library, Theater, and readers: in-memory return-point restoration on the web (`library-navigation.js`), unified Keep Watching queues, expanding Fire TV rails, tabbed title detail pages with season/episode return focus, Cinema Player icon controls with a unified More options panel, and consistent credits countdown and end-of-playback choices (Play next, Watch credits, Replay, and return).
- Server, web, and Android sync and storage hardening: atomic and monotonic position writes with `409` conflict handling across books, comics, podcasts, and video; verified SQLite backups; cross-tab web session isolation; and stricter APK build verification.

## 0.18.0 (2026-12-19)

- Book pages on the web and Android now offer one-click companion requests directly on single-format books (`Request audiobook` on an ebook-only page, `Request ebook` on an unpaired audiobook page), flipping to `✓ Audiobook requested` / `✓ Ebook requested` when an open wanted request matches (`GET /api/works/{id}` returns `pendingRequest`, skipping works marked audio-only).
- Book page actions are condensed on both web and Android: unshelved books show `Add to my shelf` as the primary button (switching to `Read` / `Listen` once shelved), while secondary actions (`Want to read`, `Collections`, `Download for offline`, `Remove from my shelf`, `Read/Listen now`, `Edit details`) sit in a `⋯` options menu.
- Android Home continue cards now show books started on another device from `GET /api/me/continue` even before they are downloaded locally.
- Android adds five more audiobook home-screen widget styles: Ambient Poster, Aura Dial, Liquid Glass Bar, Cinema Poster and Glow Tile.

## 0.17.0 (2026-12-07)

- Theater Home, the movie grid, and title pages have updated layouts across all seven themes on Android and the web. You can browse recently added titles from Home. On Android, the Library/Theater switch now animates between modes.
- Android adds three audiobook home screen widgets. Choose Pixel Player for playback controls, Cover Tile for the cover art, or Listening Strip for a compact horizontal layout.
- Comics open in panel mode by default on Android and the web. Covers and pages without a usable split still open as whole pages. Servers with the optional Inkwell model installed automatically take a second look at difficult pages. See the [server guide](docs/SERVER.md).

## 0.16.0 (2026-12-04)

- **Theater mode (Stage 1)**: added a strictly separated `Library | Theater` mode switcher on Android and Web for browsing and watching movies, TV shows, and collections without mixing video into Library mode or books into Theater mode. Backed by Plex (`UNISON_VIDEO_BACKEND=plex`, `UNISON_PLEX_URL`, `UNISON_PLEX_TOKEN`) or a local video folder, with per-user watch history, pinned collection rails, Theater stats, search, spoiler blur for unwatched episodes, a Media3 cinema player on Android, and an HLS cinema player on Web with audio and subtitle track selection.
- **Cross-device 7-theme UI & Theater layout selector**: added a per-user **App style** picker on Android (**Settings → App style**) and Web (**Account → Appearance**) synced across devices via `GET/PUT /api/me/appearance` and `GET /api/me`. Preserves the original look as **`Default`** and adds six distinct visual and layout themes — **`Stage`**, **`Index`**, **`Deck`**, **`Kinetic`**, **`Atmos`**, and **`Lounge`** — each with Light, Dark, and System color modes, bespoke Theater Home and Title Detail layouts, and per-theme navigation styling while keeping active video playback `#000` and eBook reader papers untouched.
- Phone, comics: the reader's bottom bar is the page slider and the page count. Fit, panel by panel, pages shown and reading direction are in a Page view panel that the sliders icon in the top bar opens; a choice applies at once, and the panel closes on the icon, the back key or a tap on the page. This replaces the row of chips.

## 0.15.2 (2026-12-03)

- Phone: every screen is laid out for other screen sizes, from a 360 dp phone to a 10 inch tablet. Pages keep one width, text and forms stop at a readable width on wide screens, and the player fits tall and short screens.
- Server: the compose file and `.env.example` pass `UNISON_COMIC_PANELS` (`all`, `open` or `off`; `all` by default) and `UNISON_COMIC_CACHE_MB` (2048 by default) to the container. Set `UNISON_COMIC_PANELS=open` to find panels only for issues that are opened, or `off` for none. Download the new `compose.yaml` to use them.
- Server: a member who calls an admin route gets 403 (it was 400), and a JSON body with a missing field gets 400 (it was 500). A rescan no longer removes a comic's cached pages while they are being read, and the comics lists no longer load every issue's page names.
- Documents: the server guide is now three: [SERVER.md](docs/SERVER.md) for running it, [API.md](docs/API.md) for the routes and [SERVER_DESIGN.md](docs/SERVER_DESIGN.md) for why it behaves as it does.
- Phone, web and server: percents and times follow one rule everywhere. A percent rounds down and reads 100 only when the book or issue is finished (page 5 of 36 is 13% on the phone and on the web; the phone used to cut and the web to round), and a time is rounded to whole minutes, written "N min" or "H h MM min". The `percent` in `GET /api/me/continue` rounds down too.
- Phone: buttons other than the main one, the tab rows and the filter chips have a thin edge in the line colour, so they stand apart from a card in the dark theme.
- Server, comics: an issue's unpacked pages are never removed from the cache while someone is reading them, however full the cache is. A `ComicInfo.xml` is read from archives whose path contains `[`, `]`, `*` or `?`. Panels are saved in one transaction, and the comics shelf and Home's continue answer make fewer database queries.
- Phone, large text sizes: lines of counts under a heading break only between their parts, never inside a figure and its unit; the statistics page's counters go two to a row when a caption would not fit; captions under covers never break inside a word (the size steps down, then the word is cut with an ellipsis); the reading sheet's tabs share its width and read Text, Turns and Controls when the full names do not fit, and the sheet is the same height on all three tabs; Settings, genre and name rows keep a gap between a name and what follows; the book page's secondary buttons share one height and its note keeps its gap above the Want to read row; dialogs that offer a choice are as tall as their rows; a comic series' row on the statistics page is at least 48 dp high; the comic reader's title row in landscape keeps inside the status bar and the screen's edges, and its chips have a backing.
- Phone, tablets and wide screens: the comic series page's details and buttons share the issue grid's left and right edges at every width, with the buttons beside the details when there is room for their labels on one line and under them when there is not; the player's text scroller ends in a gap, not through a line.
- Phone, light theme: secondary buttons, tab rows and chips have an edge you can see, and a cover with no picture has a thin outline.
- Web: on My Shelf the week's figures stay on one line at every width; the top bar stays in place when a long page is scrolled (it used to scroll away after one screen); the year page's biggest day shows its date and hours without a dot left at the end of a line; a comic series' row on the statistics and year pages no longer starts with a dot.

## 0.15.1 (2026-12-02)

- Phone: the wordmark at the top of the app and on the sign-in screen reads "Unison".
- Phone: with three continue cards, Home opens with all three whole above the bottom bar. The spacing around and inside the cards gives way, never the text or the buttons; on a screen too short for that the cards keep their size and the page scrolls.
- Phone: on a wide screen (a tablet, a phone in landscape) Home is a centred column instead of stretching across, and on a narrow card the continue buttons read "Read", "Listen" and "Continue".

## 0.15.0 (2026-12-02)

- Upgrading the server: comics stay off until `.env` names a folder in `UNISON_COMICS`, which the compose file mounts read-only at `/comics`. Download the new `compose.yaml` and `.env.example` from `server/deploy/` and copy any new lines into your `.env`.
- With comics on, the server finds panels for the whole library in the background, starting two minutes after it starts. On a large library the first pass takes hours, and an issue someone opens goes to the front. The comics shelf routes are `GET /api/me/comics/shelf` and `PUT` or `DELETE` on `/api/me/comics/shelf/series/{id}` and `/issues/{id}`.
- The comic reader, on the phone and on the web, can show one panel at a time. The server works out the panels of every comic page in the background; double tap (phone) or double click (web) a panel to zoom to it with the rest dimmed, step with taps on the edges, swipes or the arrow keys, and leave by pinching out, double tapping the middle, pressing Escape or turning off the "Panel by panel" switch. Pages with no clear panels stay whole. The choice is remembered per person, and issues kept on the phone carry their panels for reading offline.
- Phone: the app works in portrait and landscape, and a rotation keeps the page, typed text, open dialogs and playback. Wide screens show lists in columns and put a book's cover beside its details. Journal moved from the bottom bar to an icon in the top bar. Large system text no longer wraps tab labels or buttons or cuts the mini player, and a name in Settings is never cut beside its buttons.
- Home shows up to three continue cards, one per kind (reading, listening, comics; a paired book that is both is one card with Read and Listen), newest first, in place of the single "Continue your story" hero, on the web (My Shelf) and the phone. The server's new `GET /api/me/continue` answers the list; an issue never opened shows 0%, and a cover with no picture never breaks its title inside a word.
- Phone: a home-screen widget (2 cells wide, 3 high, resizable) shows the audiobook's whole cover and progress with back 15 seconds, play or pause and forward 30 seconds buttons; tapping the cover opens the player.
- The server keeps an audiobook's own picture (usually square) beside a work's cover, even when an ebook's cover is the one shown, and serves it at `/api/works/{id}/cover?kind=audio`; the phone shows it in the player, widget and media notification while an audiobook plays.
- Web: a Comics section when the server has a comics folder, with the series grid, a series page, a reader (one or two pages, right to left, zoom), a saved place per person that asks before it moves, and comic reading in the statistics.
- Phone and web: comics can be put on My shelf, as a whole series or as single issues, and sit among the books in On my shelf and in Finished. Two or more shelved issues of one series become one folder tile (one for the issues still to read, one for the read ones); a folder's page lists its issues, with All issues and Add whole series. The server keeps the shelf per person (`/api/me/comics/shelf`).
- My shelf: the Finished section folds. It is closed each time the page is opened. On the web, shelf cards have an options button to remove a book, a comic or a folder from the shelf, and a folder's page has Remove all.
- Fixes: a selection across sentences names each sentence even when the line was cut between two text nodes; a button whose label changes (Want to read) is no longer cut at large text sizes; buttons and text fields are at least 48 dp each way; the comic reader's page counters stay on one line.
- Phone: a Comics section when the server has a comics folder (an item in the bottom bar): the series grid with Series, Publishers and Unread views, a series page with mark read or unread, a reader with zoom, two pages side by side in landscape, right to left, a saved place per device that asks before it moves, Continue your story on Home and the reading in the statistics. An issue can be kept on the phone and read with no connection; Settings lists what is kept and removes it.
- Server: `GET /api/comics/issues/{id}/download` sends an issue as one zip of its pages whatever the archive's own container, and the issue rows carry `size`.

## 0.14.0 (2026-11-27)

- The web client and the phone app have four sections: My Shelf (Home on the phone), eBooks, Audiobooks and Journal. Genres can be browsed for the first time, in eBooks and in Audiobooks, and a genre page on the phone offers the same genre in the other section. A series page counts finished books within its own section. On the web the header stays on one row down to 780 px.
- The server answers `/api/genres` and accepts `?format=` on the book list routes. A path under `/api` that does not exist now answers 404 in JSON, and the web page no longer answers every other unknown path.
- Play no longer overwrites a newer place from another device: a start that has not played on this device in the last two minutes asks the server first.
- Sync again during a running sync waits for the workers, then starts over, and a later Pause wins. Pausing a sync, Sync again and a restart need an admin, and the web shows those buttons to admins only.
- Server: the health route and the list of marks use one query each instead of one per shelf or book. The phone decodes covers at the size shown.
- The Wear OS app was removed, and with it signing in by a code shown on another device: the server's routes for it, the phone's Settings row and the web client's Account panel.
- A scan that would hide at least five books and more than a quarter of the books at once is held back, so a library read only in part does not hide the rest. The admin page says so and lets an admin accept it. A Calibre database that cannot be copied counts as an unreadable ebook folder for that scan.
- Asking again for a book that is already wanted widens what was asked for (ebook and audiobook make both) and keeps the new note.
- Statistics ignore a listening session longer than 24 hours or one that ends after the server's clock.
- The web client tries a failed position save again, and "Go there" moves the listening place with the text. The password-changed message says the other devices were signed out, and so does the admin's Set password dialog in the app.
- In the app, adding a book from the server no longer reads the EPUB on the phone, so a large book can be added. Highlighting several sentences sends one upload, and the reader's top and bottom fades no longer show half a line under the bar or above the dock.
- A library that cannot be read, or that lists nothing while the server knows books from it, changes nothing in a scan. A book whose files vanish from a readable folder is hidden and kept for 30 days before it is deleted, and returns as it was if the files come back. An admin can accept an empty folder as meant.
- A password change signs the person out of their other devices, and the cover fetch checks every redirect it follows.
- Web: the Pause button is readable in the dark theme, the header's search box keeps its width, an ordinary position save asks before it overwrites a newer place, the admin's password dialog is fixed, and short chapter lists no longer show the word "null".
- Phone: Home and the Library's list rows show a short status line (a failed sync's message may take two lines), My shelf shows percentages for books shelved elsewhere, a series page is one list, search waits for a pause in typing, and the reader's lines fade at the bars and the listening dock instead of being cut.
- Phone: the mini player on Home stays hidden while it would repeat Continue your story, Now listening's seek bar spans the chapter being played, a long-press on a sentence offers Highlight, and a book with audio keeps room for the listening dock so starting or stopping narration moves nothing.
- Phone: a square audiobook cover shows as a square everywhere in the app, not inside a tall frame. A long-press on a sentence no longer shows a bar at the bottom; the selection menu's first row is Copy, Highlight, Note and Listen, with Share, Select all, Define and Translate behind the arrow, and Note adds a note to the selected sentences. The Settings icon is a gear.
- Server: an audiobook with no cover of its own now gets one at the next scan, from a cover or folder picture in any letter case, any other picture in its folder, or the art embedded in its first audio file (extracted with ffmpeg into the data folder). Before, only `cover.jpg`, `cover.png`, `folder.jpg` or `folder.png` were looked for, and only when the audio changed.

## 0.13.0 (2026-11-25)

- A sync that finds under a fifth of the book's sentences in the audio (another book or edition, or a book that is not in English) now ends as `Failed: only N% of the text was found in the audio` instead of Synced, and the book page explains it and offers Sync again. The app says so too, for a book in the catalogue and for one already added. Works already stored as Synced are corrected when the server starts.
- A forgotten admin password can be reset: put an empty file named `reset-admin` in the data folder. The server reads it once at start, and the setup page then asks for a new password and the setup key.
- The apps can be built on Linux with `bootstrap.sh`, and the workflow builds both on every push.
- The README and the server guide have clearer install steps.
- A workflow runs the server's tests on every pull request. This changelog and the security and contributing notes are new.
- The documents now say that narration follow is for English books.

## 0.12.0 (2026-11-25)

- The server comes as a published Docker image, `ghcr.io/wandering-wampa/unison-reader`, for x86-64 and ARM64. The compose file in `server/deploy/` pulls it, and `.env.example` lists every setting. Building the image from a clone still works with one `docker build`.
- A new server starts with a setup page. It shows what it found in the two library folders and asks for the admin password. From outside the local network it also asks for the key in `data/token`; the key stops working once setup is done.
- Ebooks no longer need Calibre. With no `metadata.db` in the ebook folder, the server reads every EPUB under it and takes the title, authors, series and cover from the file. A Calibre library is read as before.
- In an app built without a default server, the sign-in screen opens with the address field ready and says when the address is empty or malformed. The watch app offers typing the address on its first screen.

## 0.11.0 (2026-11-25)

- A Wear OS app plays the audiobooks on your shelf from the watch alone, streamed or downloaded. It keeps the same place as the phone and the browser.
- The watch signs in with a six-digit code that you approve in the phone app or on the web client's Account page. No password is typed on the watch. This needs a server of this version or later.
- Play buttons change to pause at once, and Listen here, Continue and the headphones on Home say that they are opening.
- The server pairs an audiobook with its ebook by title, full author and series volume together, so different editions, different narrations and a second copy of the same audiobook are no longer mixed up.
- A demo library of public-domain books, for trying narration follow without a library of your own.

## 0.10.0 (2026-11-19)

- A bar along the bottom of the app: Home, Library (Books, Series, Authors and Narrators) and Lists. A mini player sits above it while a book is loaded.
- Now listening is a screen of its own, with the chapter, time left at your speed, chapter buttons, speed, sleep timer and Read from here.
- A book with only one half can be added, and a book the server is still syncing can be read and listened to.
- Asking for a book starts with a lookup that shows what the server already has. The app tells you when a requested book arrives.
- An admin can set someone's password. Passwords need eight characters or more.
- Fixes: Back returns to the previous screen with its scroll and search, changes made offline are sent later, and a failed stream says so.

## 0.9.0 (2026-11-10)

- Lists: Want to read and your own collections.
- The wanted list: ask for a book the library does not have.
- Android Auto shows My shelf, Recent and Series, and answers "play ... on Unison".
- A year in review that can be shared as a picture.
- Search inside a book, define and translate on a long press, time left in the chapter and the book, and highlights exported as Markdown.
- The app is much smaller, about 25 MB instead of 121 MB, because it reads and listens from the server. Importing files and syncing on the phone are gone; books already on the phone stay readable.
- Fixes: a page turn landing in the next chapter, and statistics counted in your own time zone.
