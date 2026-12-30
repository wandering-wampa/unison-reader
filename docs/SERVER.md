# Running the server

UnisonServer reads your ebooks and audiobooks where they already are, pairs each ebook with its audiobook, works out when every sentence is spoken, and serves books, audio, places, accounts and the web client to the Android app and to browsers. It runs in Docker on any machine that stays on.

This page is for the person running it. [API.md](API.md) lists the routes and [SERVER_DESIGN.md](SERVER_DESIGN.md) explains why the server behaves as it does.

## What it needs

Two folders of books, and somewhere to keep its own data.

| | What | Layout |
|---|---|---|
| Ebooks | A Calibre library, or any folder of EPUBs | A Calibre library is Calibre's own folder: `Author/Title (id)/Title - Author.epub`, with `metadata.db` at the top. Titles, authors, series and covers come from `metadata.db`. Without a `metadata.db` the server reads every `.epub` under the folder, however it's arranged, and takes the same details from the EPUB itself. Only EPUBs are read. |
| Audiobooks | A folder of audiobooks | `Author/Title/` with the audio inside, in M4B, M4A, MP3, FLAC, OGG, Opus, AAC or WAV. Several files are played in numeric order. This is Audiobookshelf's layout, and its `metadata.json` beside the audio is used when it's there. |
| Data | An empty folder to begin with | The catalogue database, alignments, covers and backups. The server writes nothing anywhere else. |

Neither Calibre nor Audiobookshelf has to be running. Both library folders are mounted read-only, and the server never changes them. A book with only one half still works: an ebook alone can be read, an audiobook alone can be played. Following the narration needs both, and the book has to be in English.

Any machine that runs Docker will do. The published image is built for x86-64 and ARM64, but only x86-64 has run on real hardware.

Aligning a book is the heavy part, and it happens once per book. One worker runs at about 100 times real time on a six-core laptop processor, so a thirty-hour audiobook takes about twenty minutes. The speech model is 21 MB. Each worker holds one chapter of audio in memory, under 200 MB for an hour-long chapter.

## Starting it

The server is one container from the image `ghcr.io/wandering-wampa/unison-reader`. Docker with the Compose plugin is all you install: no JDK or Android SDK, on Linux, macOS or Windows.

1. Make an empty folder for the stack and open a terminal in it. Download the two files from `server/deploy/` in the repository: `compose.yaml` as it is, and `.env.example` saved as `.env`. In Windows PowerShell, type `curl.exe` in place of `curl`.

   ```sh
   curl -fsSLO https://raw.githubusercontent.com/wandering-wampa/unison-reader/main/server/deploy/compose.yaml
   curl -fsSL https://raw.githubusercontent.com/wandering-wampa/unison-reader/main/server/deploy/.env.example -o .env
   ```

2. In `.env`, set `UNISON_AUDIOBOOKS` and `UNISON_EBOOKS` to your two folders. On Windows, write paths with forward slashes, such as `C:/Books/audiobooks`. To list comics too, also set `UNISON_COMICS` (see "Comics" below).

3. Run `docker compose up -d` in that folder. The first run pulls the image, about 340 MB for x86-64. The command is `docker compose` from the Compose plugin, not the older `docker-compose`. On Linux, `docker` may need `sudo` unless your user is in the `docker` group.

4. Open `http://<host>:8095` in a browser and do the first sign-in (below).

Those two lines are all that has to change. The server keeps its data in `data/` beside `compose.yaml`, made on the first start. If a library folder isn't set, Compose refuses to start and names the missing line. The `.env` can hold a secret (the wanted-list webhook), so make it readable by you alone.

If port 8095 is taken, set `UNISON_PORT`. Other machines reach the server only if the host's firewall lets that port through. The first scan runs for a while after the page opens, and the library fills in as it goes.

### Building the image from source

To run your own changes, or on a platform the published image doesn't cover, clone the repository and build from its top folder:

```sh
docker build -t unisonserver:local .
```

The build compiles the server, fetches the reader's pinned third-party source and the speech model, and installs ffmpeg. It stops if the model doesn't match its SHA-256. It takes a few minutes the first time and needs network access. The image is built for the platform you build on. Then remove the `#` from the `UNISON_IMAGE=unisonserver:local` line in `.env` and run `docker compose up -d`.

## Settings

Compose reads `.env` and passes most settings into the container. `server/deploy/.env.example` has every line with a note. The last rows are variables the compose file doesn't pass on from `.env`: to use one, add it to the `environment` list in `compose.yaml`.

| Setting | Set in | Default | What it does |
|---|---|---|---|
| `UNISON_IMAGE` | `.env` | the published `:latest` | The image to run. Use a version tag to stay on one release, or `unisonserver:local` for an image you built. |
| `UNISON_AUDIOBOOKS` | `.env` | none, required | The audiobook folder on the host, mounted read-only at `/audiobooks`. |
| `UNISON_EBOOKS` | `.env` | none, required | The ebook folder on the host, mounted read-only at `/ebooks`. |
| `UNISON_DATA` | `.env` | `./data` | Where the server keeps its files, mounted at `/data`. To move it, move its contents too: an empty data folder is a new server. |
| `UNISON_PORT` | `.env` | `8095` | The port on the host. |
| `TZ` | `.env` | UTC | An IANA zone such as `Europe/Berlin`. Only a fallback: the app and the web client send each person's own zone for their statistics. |
| `UNISON_COMICS` | `.env` | off | A folder of comics on the host, mounted read-only at `/comics`. Comics stay off while this is empty. |
| `UNISON_PODCASTS` | `.env` | off | A folder of podcasts (`Show/` or `Show/Season N/` with audio files inside) on the host, mounted read-only at `/podcasts`. Podcasts stay off while this is empty. |
| `UNISON_COMIC_PANELS` | `.env` | `all` | How panels are found: `all` on request and in the background, `open` only for issues someone opens, `off` never. |
| `UNISON_COMIC_CACHE_MB` | `.env` | `2048` | How much unpacked comic pages the server keeps in `data/comic-cache` before it removes the least recently used. |
| `UNISON_WANTED_WEBHOOK` | `.env` | off | A Discord channel webhook that new wanted-list requests are posted to. The address is a secret. |
| `UNISON_WORKERS` | `compose.yaml` | 4 (a third of the cores, from 1 to 4, outside Compose) | How many books are aligned at the same time. |
| `UNISON_MAX_EBOOK_MB` | the container's environment | `400` | The largest EPUB the server will parse. |
| `UNISON_TOKEN` | the container's environment | made at the first start, kept in `data/token` | The setup key (see "The first sign-in"). |

The image also sets `UNISON_MODEL` (`/app/model.onnx`, the speech model), and the server listens on `PORT`, `8080` inside the container. You shouldn't need to change either.

## The first sign-in

A new server has one account, `admin`, with no password, so nobody can sign in yet. Until some account has a password, the web client shows a setup page in place of the sign-in form.

The page says how many ebooks and audiobooks the first scan has found. It also warns when the ebook folder has no `metadata.db` (the EPUBs are then read directly) and when either folder is empty, which usually means a wrong path in `.env`. You don't have to wait for the scan. A wrong folder can be fixed afterwards, because the libraries are read again every two minutes.

Then it asks twice for the password of `admin`, eight characters or more, and signs you in. Setup works once. As soon as any account has a password, the setup page goes away, `POST /api/setup` answers 409, and the sign-in form is the only way in.

### The setup key

A new server on the internet could be claimed by whoever opens it first, so the server looks at where the setup request comes from.

From the machine itself or a private network address, the password is enough. The private ranges are 10.x, 172.16.x to 172.31.x, 192.168.x, link-local, and the IPv6 loopback, link-local and unique local ranges. From any other address the page has one more field, the setup key, and the request is refused without it. The key is the contents of `data/token` beside `compose.yaml`, or the value of `UNISON_TOKEN` if you set it. Only someone who can read the server's files has it.

Wrong keys are slowed like wrong passwords. After five from one address the wait doubles each time. The setup and every refusal go in the audit log with the caller's address.

Until the setup is done the same key also signs in to the API as `admin`, and it's listed among the admin's devices as `server`. Finishing the setup signs that device out and deletes `data/token`, and a restart doesn't make a new one. A server first started before 0.12.0 keeps its key until its `server` device is signed out on the Account page.

### Behind a proxy or Docker Desktop

The server can only judge the address it's shown. Behind a reverse proxy it sees the proxy, so it relies on the proxy naming the caller in `X-Forwarded-For`, `X-Real-IP` or `Forwarded`. Caddy, Traefik and Nginx Proxy Manager send one of these as they come. A hand-written nginx `proxy_pass` doesn't until you add `proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;`.

A request counts as local only when the connection and every address named in those headers are private, so a caller can't make an outside request look local by inventing a header.

Two arrangements hide the caller completely: a proxy that sends none of those headers, and Docker Desktop or rootless Docker and Podman, which can hand every connection to the container from a private address of their own. The server then can't tell inside from outside. On those, give `admin` its password before you forward a port or point a proxy at the server.

## People and devices

The Admin page adds the other people in the house. Each has a role, admin or member, and a password they can change on the Account page. Members read, listen, keep their own shelf and places, and ask for books. Admins also pair books, correct details, run scans and manage accounts. An admin can't change their own role, the built-in admin's role, or the last admin's.

Each signed-in device holds its own token, listed on the Account page, where any device can be signed out. A browser's token expires after thirty idle days, the app's after a year. Changing a password signs that person out of their other devices and keeps the one used for the change. An admin's reset of someone's password signs out all of them. An admin can also sign a person out everywhere, or start someone over: their shelf, places, bookmarks, highlights and statistics are removed and the account stays.

Sign-ins, the setup, failures, lockouts, device sign-outs and account changes are recorded in an audit log that admins see on the Account page. Sign-in is throttled: five misses from one address or for one name bring a lockout that doubles from 30 seconds to 15 minutes. There is no second factor yet, so think before you put the server on the open internet.

### A forgotten admin password

Version 0.13.0 added this. Earlier versions can't do it. If nobody can sign in as an admin any more, make an empty file named `reset-admin` in the data folder and restart the container:

```sh
touch data/reset-admin
docker compose restart
```

In Windows PowerShell the first line is `New-Item data\reset-admin`. On Linux it may need `sudo` when the data folder belongs to root. At start the server deletes the file, removes the built-in `admin`'s password and signs that account out everywhere. The other accounts and the admin's own shelf, places, bookmarks and highlights stay.

The web client then shows the setup page again. Because other people may already be using the server, it asks for the setup key from every address, local ones included. The server writes `data/token` again at that start. Choosing the password ends the key and deletes the file, as after the first setup. People with other accounts stay signed in, and the page has a "Sign in with another account" link for them.

The reset is written to the audit log. The file is acted on once, so make it again to reset again, and again if the server restarts before the new password is chosen. If another admin can still sign in, they can give `admin` a new password on the Admin page instead.

## Fixing what the scan got wrong

The server pairs an audiobook with an ebook by title, author and series. The Admin page lists what it couldn't pair. An admin can pair an audiobook with an ebook by hand, mark it as audio-only so it stops waiting for an ebook, or undo either. Manual pairings survive rescans.

An admin can also correct a book's title, authors, series, description or cover. The correction is stored in the server's own database, laid over what Calibre and the audiobook folders say, and nothing is written to the libraries. Looking a book up for this, or for a wanted-list request, sends the words typed to Audible's catalogue and Open Library, and nothing else.

A sync that ends as `Failed: only N% of the text was found in the audio` means the audiobook is another book or edition, or the book isn't in English. The book stays on the Getting ready shelf. Sync again tries it over; it needs an admin.

The libraries are read at start, every two minutes, and when an admin presses rescan. If a folder can't be read, or comes back empty or much smaller than before, the server changes nothing and says so on the Admin page. Press "It is empty on purpose" or "They were removed on purpose" there if that is true. A mount that is down needs fixing, not accepting. [SERVER_DESIGN.md](SERVER_DESIGN.md) has the rules.

## The wanted list

Anyone can ask for a book the library doesn't have, and the request is marked as arrived when a scan finds it. Anyone can see the list. The person who asked, or an admin, can remove a request, and an admin can settle or decline one by hand.

With `UNISON_WANTED_WEBHOOK` set, each new request is also posted to that Discord channel as one line of text. The server reads nothing back from Discord. Whatever is still wanted is also written to `data/wanted.json`, after every change, for another program on the same host to read. [SERVER_DESIGN.md](SERVER_DESIGN.md) gives both formats.

## Updating

Pull the image again and run `docker compose up -d` in the stack's folder. The container is replaced and the data folder is left alone. To stay on one release, set `UNISON_IMAGE` to the image with that release's tag, `ghcr.io/wandering-wampa/unison-reader:<version>`.

If you built the image yourself, rebuild it first with the command under "Building the image from source".

## Backups and restoring

The server writes a consistent copy of its database to `data/backups/catalog-<date>.db` at every start and every night at 02:30, and keeps the newest seven. The Admin page shows the latest and can write one on request.

These copies sit on the same disk as the database, so include the data folder in whatever backs up the host. The two libraries hold nothing of the server's. Accounts, shelves, places, bookmarks and statistics live only in the database.

To restore, stop the stack, replace `data/catalog.db` with a backup file, and delete `catalog.db-wal` and `catalog.db-shm` if they're there. Then start it again.

## Behind a reverse proxy

To reach the server from outside the house, put a reverse proxy that terminates HTTPS in front of the published port (Nginx Proxy Manager, Caddy and Traefik all do) and give the server a hostname. That address goes into the app's sign-in screen and the browser. Audio is streamed with HTTP range requests, which a proxy passes as they are.

The proxy has to name the caller, as described under "Behind a proxy or Docker Desktop". The server trusts `X-Forwarded-For` only when the request arrives from a private address, so the sign-in throttle counts the real caller and not the proxy.

## Comics

Comics are optional. Set `UNISON_COMICS` in `.env` to a folder on the host and the server lists them too. Without it nothing changes, and `GET /api/comics` answers `{"enabled":false,"series":[]}`. The folder is mounted read-only and never written to. Series and issues are kept in the server's own database, apart from the books.

### Layout and formats

Two layouts are understood, and they can be mixed:

```
/comics/Night Owl (2020)/Night Owl 001 (2020).cbz            Series/issue files
/comics/Fable House/Night Owl (2020)/Night Owl 001.cbz       Publisher/Series/issue files
```

A folder that holds comic files directly is a series. A trailing year, `(2020)` or `(2020-2023)`, is taken off the name and kept as the series' year. A top-level folder with no files of its own is a publisher, and its folders are series. Folders below a series that hold files are groups inside it, such as `Extras` or `Collected Editions`. The series folder's own files are its main run.

A folder under a publisher that holds no files but has subfolders that do is one series when the subfolders are called something like Extras, Collected Editions, Omnibus or Specials. Otherwise each subfolder is a series of its own. A file directly in the comics folder belongs to the series its name gives. Folders starting with a dot and `__MACOSX` are skipped.

The server reads `.cbz`, `.cbr`, `.zip` and `.rar` files. It decides what a file is from its first bytes, not its extension, so a RAR renamed `.cbz` is read as a RAR. ZIP and RAR4 archives are read one page at a time. RAR5 archives, solid RAR4 archives and RAR4 archives the built-in reader can't handle are unpacked with `bsdtar`, which the image includes. The first request for such an issue extracts it into `data/comic-cache`. Without `bsdtar` those issues are listed as unsupported and the scan goes on.

A page is any `.jpg`, `.jpeg`, `.png`, `.webp`, `.gif` or `.avif` file in the archive, in natural order of its path (`p2` before `p10`). Pages are sent as stored. The server decodes a picture only to make a cover and to find panels, and only JPEG, PNG and WebP.

### Numbers, titles and identity

Issue numbers and titles come from `ComicInfo.xml` inside the archive when there is one. It supplies Number, Title, Summary, Writer, Year and Month, and `Manga` set to `YesAndRightToLeft` makes the series read right to left. Otherwise they come from the file name: `Night Owl 012`, `#12`, `v03`, `Vol 3` or `012.5`. A year in brackets is never taken for the number. A file with no number comes after the numbered ones.

An issue keeps its identity, and so each person's place in it, when the file is renamed, its bracketed tags change, or a `.cbr` is converted to `.cbz`. Moving it to another series folder, or renaming that folder, makes a new issue.

### Scanning

Comics are scanned after the books, at start and every two minutes, and by a rescan. A file is opened again only when its size or time changed. An archive that can't be read is listed with the reason, and the scan goes on.

The same protections apply as for books. A comics folder that can't be read changes nothing. One that has become empty changes nothing until an admin accepts it on the Admin page (or with `POST /api/scan/accept-empty?library=comics`). A scan that would hide at least five issues, and more than a quarter of those listed, is held back until an admin accepts it. An issue whose file has gone is hidden, and removed with its places after 30 days. If the file returns before then, it comes back as it was.

### Panels

The server finds panels from the page gutters and saves the rectangles in its database. A server with the Inkwell detector installed automatically takes a second look at pages with no detected panels or unusually small rectangles. Both passes run locally. Covers and pages with no accepted split are shown whole.

When a reader opens an issue, that issue goes to the front of the queue. With `UNISON_COMIC_PANELS=all`, the default, the server also works through the whole library in the background on one low-priority thread. It starts two minutes after the server does and pauses during a library scan.

On a first pass over a large library this takes hours. A full-size page takes about 0.2 to 0.35 seconds of one core, so 60,000 pages is four to five hours, and a library on a network mount may take longer. Results are kept across restarts. To limit the work, set `UNISON_COMIC_PANELS=open`, which finds panels only for issues someone opens, or `off`, which turns the feature off.

Installing the supported model in the persistent data folder enables the second pass at startup. The server refreshes older panel results automatically. Overlapping panels and dark artwork can still produce imperfect crops. See the [model file and attribution](THIRD_PARTY.md#comic-panel-recognition).

### Direction and statistics

A series reads left to right unless its files say otherwise. Anyone signed in can set a series' direction by hand. The choice is kept once for the whole household and survives scans, and setting it to empty follows the files again.

Reading a comic counts as reading time. The per-book lists in the statistics group comics by series, under the series name, and the finished-book count counts books only. Resetting someone's progress removes their comic places along with the rest.

## When something goes wrong

If Compose refuses to start and names a variable, that line of `.env` is missing or empty.

If the setup page says a folder is empty, check the path in `.env`. On Windows, paths need forward slashes.

If the container exits at start, `docker compose logs` says why. The usual causes are a library folder that isn't mounted, or a comics folder that doesn't exist.

If the library shows fewer books than it should, or the Admin page says books were not found, a folder may be unmounted or only partly readable. The server held the scan back and hid nothing. Fix the mount and the next scan puts things right.

If a sign-in answers 429, there were too many wrong tries. Wait out the time shown, at most 15 minutes.

If nobody can sign in as an admin, use the reset above.

If a RAR comic is listed as unsupported, the server couldn't find `bsdtar`. The published image has it. A server run outside Docker needs `libarchive-tools` or its equivalent.

If comic panels are slow to appear on a new library, the background pass hasn't reached them yet. An issue a reader opens jumps the queue.

## Deploying from Windows over SSH

For development, `Deploy-Server.ps1` builds the server on a Windows machine and puts it on a Docker host over SSH. The tools it needs are in [BUILD.md](BUILD.md). The image it builds on the host comes from `server/deploy/Dockerfile`, which adds only a Java runtime, ffmpeg and bsdtar to the distribution it's given.

1. Run `.\Bootstrap.ps1` once. It fetches the pinned third-party sources and the speech model.
2. In `local.properties` at the top of the checkout, a file Git ignores, say where the libraries are on the Docker host.

   ```properties
   unison.audiobooks=/path/on/the/host/audiobooks
   unison.ebooks=/path/on/the/host/calibre-library
   unison.comics=/path/on/the/host/comics
   ```

   `unison.comics` is optional. `unison.timezone` and `unison.wantedWebhook` can be set the same way, and become `TZ` and `UNISON_WANTED_WEBHOOK`.
3. Run `.\Deploy-Server.ps1 -Target <ssh host>`. The script builds the distribution with `gradlew :server:installDist`, copies it with the model and `server/deploy/` to `/opt/stacks/unisonserver` on the host, and writes the stack's `.env` from step 2 with `UNISON_IMAGE=unisonserver:local`. It then builds the image there, runs `docker compose up -d` and prints the server's health answer. The SSH user needs `sudo` and Docker.

The script puts the data folder at `/opt/stacks/unisonserver/data` and the host port at 8095. To use another place, change the path in the script. Running it again updates the stack and leaves the data folder alone.

`local.properties` may also carry `unison.defaultServer`. That one is for the app, not the server: the address the sign-in form starts with in builds you make yourself.
