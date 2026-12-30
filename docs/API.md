# HTTP API

The routes the app and the web client use. Bodies and answers are JSON unless a row says otherwise. [SERVER.md](SERVER.md) covers running the server.

Every route needs a device token in an `Authorization: Bearer <token>` header, except `GET /api/health`, `POST /api/login` and the two `/api/setup` routes. A missing or expired token answers 401. A route marked admin answers 403 to a member. A body that isn't the JSON the route reads, such as a missing field, answers 400, and so does an id that names nothing, for works, users and requests. The exceptions are comics, where an unknown series, issue or page is 404. Tokens are never read from the query string.

The web client's cookie stands in for the header only where a browser can't send one. That's `GET` of a work's cover, ebook and audio, and of a comic issue's cover and pages. It's also `POST` of a work's position and of `/api/me/sessions`, which a page-hide beacon sends.

An unknown path under `/api` answers 404 with a JSON message, for every method.

Many rows say "with `?format=`". `format=ebook` or `format=audio` keeps the works that have that format, and any other value is 400.

## Web client and health

| Route | What it does |
|---|---|
| `GET /` | The web client, a static single-page app packaged in the server jar, with foliate-js at `/foliate/`. A path that isn't one of its files answers 404. |
| `GET /api/health` | No token needed. The version, how many works are ready, preparing and missing, and with a token also what is syncing and which libraries could not be read or are empty. |

## Signing in

| Route | What it does |
|---|---|
| `POST /api/login` | Body: `name`, `password`, `device`, and `web: true` for the browser cookie. Answers `token` and `user`. 401 for a wrong name or password, 429 with `Retry-After` after five misses from one address or for one name. |
| `GET /api/setup` | No token needed. `needed` is true while no account has a password. While it is: `key` is true when this caller must send the setup key, `reset` after the admin password was reset, `minPassword`, and `library`, what the scan has found (`ebooks`, `audiobooks`, `paired`, `scanned`, `calibre`, `ebookFolderEmpty`, `audiobookFolderEmpty`). Once any account has a password it answers only `needed: false`. |
| `POST /api/setup` | No token needed. Body: `password`, `key`, `device`, `web`. Gives the built-in admin its password and answers like a sign-in. 400 for a password under eight characters, 403 without the right key from an address that isn't private, 409 once any account has a password, 429 after five wrong keys from one address. |
| `GET /api/me` | Who I am, my devices, and my synced `appearance` (`uiTheme`, `colorMode`). |
| `GET /api/me/appearance`, `PUT` | My synced appearance preferences across devices: `uiTheme` (`default`, `stage`, `index`, `deck`, `kinetic`, `atmos`, `lounge`) and `colorMode` (`system`, `light`, `dark`). 400 for an unknown theme or color mode. |
| `DELETE /api/me/tokens/{prefix}` | Signs one of my devices out, by the start of its token as listed in `GET /api/me`. |
| `POST /api/me/password` | Body: `current`, `password`. Signs out my other devices. 400 for a missing `current` or a short password, 403 for a wrong `current`, 429 after repeated wrong tries. |
| `POST /api/me/cookie` | Sets the browser cookie for the token the browser already holds. |

## Library

| Route | What it does |
|---|---|
| `GET /api/works?q=&shelf=` | The library with pairing and sync state, with `?format=`. `q` searches title, subtitle, authors, narrators and series. `shelf` is `ready`, `preparing` or `missing`. |
| `GET /api/series`, `GET /api/series/{name}` | Every series with its size, synced count, total audio, authors and a cover; and one series' works in sequence order. With `?format=`. |
| `GET /api/authors`, `GET /api/authors/{name}` | Authors with counts; and an author's works, by series and then standalone. With `?format=`. |
| `GET /api/narrators`, `GET /api/narrators/{name}` | The same for narrators. With `?format=`. |
| `GET /api/genres`, `GET /api/genres/{name}` | Genres with their number of works, where spellings differing only in case or punctuation are one genre; and a genre's works. With `?format=`. |
| `GET /api/works/{id}` | One work: metadata, tracks, chapters, units, sync summary, my position and my speed. |
| `GET /api/works/{id}/ebook` | The EPUB, as `application/epub+zip`. 404 when there is none. |
| `GET /api/works/{id}/cover` | The work's cover. With `?kind=audio`, the audiobook's own picture, usually square. 404 when there is none. |
| `GET /api/works/{id}/audio/{n}` | Track `n` from 0, with HTTP range requests for streaming and seeking. 404 for a missing track. |
| `GET /api/works/{id}/passages` | The parsed sentences, the list the alignment indexes. 404 when the ebook hasn't been parsed. |
| `GET /api/works/{id}/alignment` | The anchors: for each aligned sentence its start and end in milliseconds, and a confidence. |

Files are served with ETags, so a client that keeps a downloaded copy can tell when it's stale.

## Places, speed and syncing

| Route | What it does |
|---|---|
| `GET /api/works/{id}/position` | My newest place from any device: `passage`, `audio`, `updated` and `by`, the device's name. |
| `PUT /api/works/{id}/position`, `POST` | Saves my place on this device. `POST` exists because a page-hide beacon can only POST. With `?base=` set to the `updated` of the place the client last had, it answers 409 with the newer place when another device has moved since. 400 for a negative value. |
| `GET /api/works/{id}/speed`, `PUT` | My listening speed for the book, 0.5 to 3, in the body as `speed`. `GET` answers 1 with `updated` 0 when never set. |
| `POST /api/works/{id}/sync` | Starts or resumes syncing, open to every member. With `?restart=true` it wipes the alignment and starts over, which needs an admin. 409 when the work lacks an ebook or an audiobook. |
| `DELETE /api/works/{id}/sync` | Admin. Pauses a sync. |

## Pairing and scanning (admin)

| Route | What it does |
|---|---|
| `GET /api/pairing` | Audiobooks waiting for an ebook, with same-author ebook suggestions; ebooks without audio; and audio-only marks. |
| `PUT /api/works/{id}/pair`, `DELETE` | Pairs an audiobook with an ebook, given as `ebookWork` in the body, by title and author keys that are kept across rescans; or removes the pairing. Both rescan. 400 for an unknown work or an ebook work with no ebook. |
| `PUT /api/works/{id}/audio-only`, `DELETE` | Marks an audiobook as having no ebook to wait for, or clears the mark. |
| `POST /api/scan` | Reads the libraries again. |
| `POST /api/scan/accept-empty?library=` | Accepts a library that has become empty (`ebook`, `audiobook`, `comics`) or a held-back scan (`partial` for books, `comics-partial` for comics), then rescans. 400 when nothing is waiting to be accepted. |
| `GET /api/users/backups`, `POST /api/users/backup` | The database backups in `data/backups`, or write one now. |

## Metadata and lookup

| Route | What it does |
|---|---|
| `GET /api/works/{id}/meta`, `PUT` | Admin. The work as shown (`current`, with `edited` naming the corrected fields) and as the libraries describe it (`source`). `PUT` takes any of `title`, `subtitle`, `authors`, `narrators`, `series`, `description`, `publishedYear`, `publisher`, `language`, `genres`, `cover` (an address from a lookup) and `reset` (fields to put back). A value equal to the source removes the correction. 400 for a value too long or a bad year. |
| `GET /api/works/{id}/meta/lookup?title=&author=` | Admin. What Audible's catalogue and Open Library say about the book, as candidates to take into the correction. |
| `GET /api/works/{id}/meta/image?url=` | Admin. A candidate's cover, fetched through the server. |
| `GET /api/lookup?q=` | Any signed-in person. What Audible and Open Library say about the words typed, and for each answer the library's own work (`work`, `hasEbook`, `hasAudio`) and whether it is already wanted. `errors` names a catalogue that didn't answer. 400 for under two or over 200 characters. |
| `GET /api/lookup/image?url=` | A cover the lookup offered, fetched by the server from the two catalogues' image hosts only. |

## The wanted list

| Route | What it does |
|---|---|
| `GET /api/requests` | Every request with its status (`wanted`, `arrived`, `declined`), who asked, where, and the work once it arrived. |
| `POST /api/requests` | Body: `title`, `author`, `note`, `kind` (`ebook`, `audiobook` or `both`). Asking for a book that is already wanted answers with that request, widens its kind and adds the note. Asking for one the library has answers `arrived`. |
| `PUT /api/requests/{id}` | Admin. Body: `status`, and `work` when settling by hand. |
| `DELETE /api/requests/{id}` | The person who asked, or an admin, removes a request. 400 for anyone else. |

## My shelf, lists and marks

| Route | What it does |
|---|---|
| `GET /api/me/shelf` | My shelf: each work with its state (`reading`, `queued` or `finished`), dates and place. |
| `PUT /api/me/shelf/{work}`, `DELETE` | Puts a work on the shelf with `state` and `finishedAt`, or takes it off. Shelving a work takes it off Want to read. |
| `GET /api/me/continue` | What Home offers, as `items` (up to three, newest first) and `times`. Each item has `kind` (`reading`, `listening`, `both` or `comic`), `updated`, `cover`, and `book` or, for a comic, `comic`. `times` lists every begun, unfinished book with its read and listen times, whether or not it won a card. |
| `GET /api/me/series` | Each series I've started or finished a book in: total, finished, the book to go on with (`current` if started, otherwise `next`), and when I last finished one. |
| `GET /api/me/collections`, `POST` | My lists: Want to read first (`kind` `want`, always there, can't be renamed or removed), then the ones I made (`kind` `list`), each with its works' ids. `POST` takes `name`, one to sixty characters, unique per person whatever the case. |
| `PUT /api/me/collections/{id}`, `DELETE` | Renames or removes a list. `{id}` is the collection's number. |
| `PUT /api/me/collections/{id}/works/{work}`, `DELETE` | Puts a work in a list or takes it out. `{id}` may be `want`. |
| `GET /api/me/marks` | Everything I marked, by work, the most recently marked book first. |
| `GET /api/me/marks/{work}`, `PUT` | My bookmarks and highlights on a work, one per sentence and kind. `PUT` takes `passage`, `kind` (`bookmark` or `highlight`), `note`, `text` and `created`. |
| `DELETE /api/me/marks/{work}/{kind}/{passage}` | Removes one mark. |

## Statistics

Days and hours are counted in the zone named by an `X-Timezone: <IANA zone>` header, or the server's own when it's absent or unknown.

| Route | What it does |
|---|---|
| `POST /api/me/sessions` | Listening and reading sessions as a batch: `work`, `kind`, `started`, `ended`, `sentences`, `pages`. A comic session has `work: "comic:<issue>"`. Sessions under three seconds, over 24 hours, or ending more than ten minutes after the server's clock are dropped, and a resend is stored once. |
| `GET /api/me/stats` | Totals for today, the week, month, year and all time, the streak and longest streak, days with books, the finished count, 365 days, hours of the day and top books. |
| `GET /api/me/year`, `GET /api/me/year/{yyyy}` | The year in review for this year or the one named: totals, days active, longest streak, biggest day, favourite hour, most-read author, months, every day, top books, books finished that year, the years with anything, and the active days of every year. 400 for a year outside 2000 to 2200. |

## Accounts (admin)

| Route | What it does |
|---|---|
| `GET /api/users`, `POST /api/users` | The household's accounts; add one with `name`, `password` and `role`. |
| `DELETE /api/users/{id}` | Removes an account. |
| `POST /api/users/{id}/password` | Sets a password and signs that person out everywhere. |
| `PUT /api/users/{id}/role` | Body: `role`, `admin` or `member`. Never your own, the built-in admin's or the last admin's. |
| `DELETE /api/users/{id}/tokens` | Signs a person out of every device. |
| `DELETE /api/users/{id}/data` | Starts a person over: shelf, lists, marks, places, comic places and shelf, and sessions are removed. The account and its devices stay. |
| `GET /api/users/overview` | Everyone with their devices, last activity, shelf counts and time with books. |
| `GET /api/users/audit` | Recent sign-ins, failures, lockouts and account changes. |

## Comics

With no comics folder, `GET /api/comics` answers `{"enabled":false,"series":[]}` and the other comics routes answer 404. The panel routes are disabled the same way. Issue and series ids are opaque strings from the list routes.

| Route | What it does |
|---|---|
| `GET /api/comics` | `{enabled, series}`: each series with its year, publisher, direction, issue count, my read and in-progress counts, and the issue to draw as its cover. |
| `GET /api/comics/series/{id}` | A series with its issues in reading order: group, number, title, pages, status, my page, whether I finished it, and `size`, the archive's size in bytes. |
| `PUT /api/comics/series/{id}/direction` | Body `{"direction":"ltr"}`, `"rtl"` or `""` to follow the files. Any signed-in person. Answers the series row with the direction now in effect. 400 for another value. |
| `GET /api/comics/issues/{id}` | An issue with its series' direction, the previous and next issue, and my place. |
| `GET /api/comics/issues/{id}/pages/{n}` | Page `n` from 0 as the archive stores it, with a strong ETag and `private, max-age=86400`. 404 past the last page. |
| `GET /api/comics/issues/{id}/cover` | A JPEG cover at most 480 pixels wide, made from the first page, or the page itself when it can't be decoded, as with AVIF. |
| `GET /api/comics/issues/{id}/download` | The whole issue as one stored zip for keeping offline: one entry per page in reading order, named by page number with the extension of its image type, so entry N is page N. It's streamed a page at a time, with an ETag built from the file's size and time. With `?panels=1` and panels enabled, a last entry `panels.json` holds the same JSON as the panels route. This route accepts the token only, not the cookie. |
| `GET /api/comics/issues/{id}/panels` | The panels of every page: `{issue, version, stamp, enabled, complete, pages}`. Each page has `state` (`ready`, `none` or `pending`), `width`, `height`, `confidence`, `panels`, `rtl` and `note`. A panel is `[x, y, w, h]` as fractions of the page, left to right, and `rtl` lists the indices in right-to-left order. While `complete` is false the answer isn't cached, and the request puts the issue first in the queue (`?from=<page>` starts at that page). When `complete`, it carries an ETag and answers 304 on a match. A client asks again after a few seconds while `complete` is false, and stops when `enabled` is false. |
| `GET /api/comics/panels` | The panel worker's status: `{enabled, mode, version, pages, done, running}`. |
| `GET /api/comics/issues/{id}/position`, `PUT` | My place in an issue: `{page, device, name}`. `PUT` takes `page` and optionally `device` and `name`, and answers 409 with the newer place when `?base=` shows another device has saved since. The last page marks the issue read. 400 for a negative page. |
| `PUT /api/comics/issues/{id}/read`, `DELETE` | Marks an issue read or unread for me. |
| `GET /api/comics/continue` | `{"item": null}` or `{"item": {issue, series, seriesName, numberLabel, title, writers, page, pages, updated}}`: the unfinished place past the first page, or the next issue of a series whose issue I just finished. |
| `GET /api/me/comics/shelf` | My comics shelf: `{enabled, entries}`, newest added first. An entry is a `series`, a single `issue`, or a folder (`kind` `issues`) of two or more shelved issues of one series that are all unread or all read. Each has its `state` (`queued`, `reading` or `finished`), a `cover` issue id, and where I am in it. |
| `PUT /api/me/comics/shelf/series/{id}`, `DELETE` | Puts a whole series on my shelf, or takes that entry off. Answers the whole shelf. `PUT` answers 404 for a series with no visible issue. |
| `PUT /api/me/comics/shelf/issues/{id}`, `DELETE` | Puts one issue on my shelf, or takes it off. Answers the whole shelf. `PUT` answers 404 for an unknown or hidden issue. A folder is removed by taking its issues off one at a time. |

## Podcasts

With no podcasts folder (`UNISON_PODCASTS` unset), `GET /api/podcasts` answers `{"enabled":false,"shows":[]}` and the other podcast routes answer 404.

| Route | What it does |
|---|---|
| `GET /api/podcasts` | `{enabled, shows}`: each show with its episode, played, in-progress and season counts, cover flag, sort order, total duration and `nextEpisode`. |
| `GET /api/podcasts/continue` | `{"item": null}` or the most recent unfinished episode or next unplayed episode for me. |
| `GET /api/podcasts/shows/{id}` | A show with its `seasons` and `episodes` in canonical listening order, including my progress on each episode. |
| `GET /api/podcasts/shows/{id}/cover` | The show's cached cover image (local, embedded or fetched). |
| `PUT /api/podcasts/shows/{id}/sort` | Admin. Body `{"sortOrder":"asc"}` or `"desc"`. |
| `GET /api/podcasts/episodes/{id}` | One episode with its show details, `previous`/`next` episode ids and my `place`. |
| `GET /api/podcasts/episodes/{id}/audio` | Streams the episode audio file with HTTP range support. |
| `GET /api/podcasts/episodes/{id}/position`, `PUT`, `POST` | My place in an episode (`position`, `finished`, `updated`, `device`, `name`). `PUT`/`POST` answers 409 with the newer place when `?base=` shows another device has saved since. |
| `PUT /api/podcasts/episodes/{id}/played`, `DELETE` | Marks an episode played or unplayed for me. |
