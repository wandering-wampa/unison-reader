# UnisonReader

[![Tests](https://github.com/wandering-wampa/unison-reader/actions/workflows/test.yml/badge.svg)](https://github.com/wandering-wampa/unison-reader/actions/workflows/test.yml)

An Android app, a server and a web client for one household's library. At its core it reads an ebook and plays its audiobook as the same book: the server works out when each sentence of the ebook is spoken in the audiobook, so the reader highlights the sentence being narrated, turns pages with it, and lets you stop listening and read on from that sentence. The server also serves optional comics and podcasts libraries, and an optional Theater mode for browsing and watching movies and TV shows from Plex or a local video folder.

I built it for my own household's library and it's shared as it is. The [Status](#status) section lists what's missing for anyone else.

<p align="center">
  <img src="docs/screenshots/shelf.png" width="19%" alt="The Home tab on Android with the Library and Theater switch and continue cards">
  <img src="docs/screenshots/reader-narration.png" width="19%" alt="The reader following the narration: the sentence being spoken is highlighted">
  <img src="docs/screenshots/phone-book.png" width="19%" alt="A single-format book page on Android with Add to my shelf, one-click Request audiobook and a more menu">
  <img src="docs/screenshots/player.png" width="19%" alt="The audiobook player">
  <img src="docs/screenshots/phone-theater.png" width="19%" alt="Theater mode on Android showing recently added movies">
</p>

## Pairing, syncing and reading

You point the server at two folders: a folder of ebooks (a Calibre library, or just EPUB files) and a folder of audiobooks. It reads them and never writes to either. Optional folders of comics (`.cbz`, `.cbr`, `.zip` and `.rar` files) and podcasts (`Show/` or `Show/Season N/` audio folders), and an optional video backend (Plex or a local folder of movies and TV shows), are read-only as well. The server matches each audiobook to its ebook by title, author and series. The ones it can't match show up in a list, and an admin pairs them by hand.

For each pair, the server runs the audio through NVIDIA's QuartzNet 15x5, a small English speech-recognition model, and lines what it hears up against the book's text. That gives a start and end time for nearly every sentence. The model runs on the server's own processor, with no graphics card, and no audio or text leaves the machine. It knows only the English alphabet, so narration follow is for books in English. A thirty-hour audiobook takes about twenty minutes on a six-core laptop processor. A sentence it can't place is left unmatched. Nothing is guessed from page position or elapsed time. [How the alignment works](docs/ALIGNMENT.md) has the method and the measurements.

In the app or the web reader, open the book and press Listen here on any page. Narration starts from that page, the spoken sentence is highlighted, and the page keeps up. Pause and you're looking at the sentence you just heard.

Your place lives on the server, one per person. Read on the phone, then open the book in a browser, and it's at the same sentence. If two devices have both moved since they last synced (a phone that was offline, say), you're shown both places and asked which to keep. Nothing jumps on its own.

<p align="center">
  <img src="docs/screenshots/web-shelf.jpg" width="49%" alt="My Shelf on the web with the Library and Theater switch, continue cards and weekly stats">
  <img src="docs/screenshots/web-reader.jpg" width="49%" alt="The web reader following the narration">
</p>

<p align="center">
  <img src="docs/screenshots/web-book.jpg" width="60%" alt="A single-format book page on the web with Add to my shelf, Request audiobook and an options menu">
</p>

## The pieces

- The Android app reads EPUBs in the publisher's layout, plays audiobooks and podcasts, follows narration and keeps books on the phone for offline use. Home shows up to three continue cards (reading, listening and comics), including books started on another device even before they are downloaded locally. My shelf holds everything you're partway through, and what you've finished folds away at the bottom. Large lists jump by letter, Settings is searchable, and every screen adapts from narrow phones to 10-inch tablets and landscape, keeping your page, typed text and playback across rotations. In a car it shows up in Android Auto with your shelf, recent books and series, and it answers "play … on Unison". Eight audiobook home-screen widget styles are included (Pixel Player, Cover Tile, Listening Strip, Ambient Poster, Aura Dial, Liquid Glass Bar, Cinema Poster and Glow Tile).
- The web client is the same library, reader, player, podcasts view, comics reader and Theater mode in a desktop browser. Books can be browsed as ebooks or as audiobooks, by author, series, narrator or genre, with letter jumping and keyboard navigation across shelves, grids and players. The server serves it; there's nothing extra to install.
- The server is a Kotlin service with a SQLite database, run in Docker. Each person signs in and gets their own shelf, places, bookmarks, highlights, collections, watch history and theme preference. Seven visual and layout themes (`Default`, `Stage`, `Index`, `Deck`, `Kinetic`, `Atmos` and `Lounge`) with light, dark and system colour modes sync across Android and the web. An admin adds people, fixes pairings and corrects a wrong title or cover without touching the files.

Comics are optional. Give the server a comics folder and the app and the web client each get a Comics section with a reader: zoom, one or two pages at a time, left to right or right to left, and panel-by-panel mode by default on pages where the server found clear panels. Servers with the optional Inkwell model installed automatically take a second pass on difficult pages. The phone can keep issues to read without a connection. A series or a single issue goes on My shelf beside the books, and issues of the same series collect into one folder there.

<p align="center">
  <img src="docs/screenshots/phone-comics.png" width="24%" alt="The Comics tab on the phone, showing three series as covers">
  <img src="docs/screenshots/phone-comic-reader.png" width="24%" alt="The phone's comic reader in panel by panel view, showing one panel of a page">
  <img src="docs/screenshots/my-shelf-comics.png" width="24%" alt="My shelf on the phone with a comics folder holding three issues, a comic series and books">
  <img src="docs/screenshots/my-shelf-finished.png" width="24%" alt="My shelf on the phone with the Finished section open, listing three finished books">
</p>

<p align="center">
  <img src="docs/screenshots/web-comics.jpg" width="49%" alt="The Comics section of the web client, showing three series as covers">
  <img src="docs/screenshots/web-comic-reader.jpg" width="49%" alt="The web comic reader showing two pages side by side">
</p>

Theater mode is optional too. Point the server at a Plex server or a read-only folder of movies and TV shows and both Android and the web client gain a Library / Theater switch in the top bar. Library and Theater stay separate: movies, TV shows, collections, per-user watch progress, spoiler blur for unwatched episodes and Theater statistics live in Theater mode, with a Media3 player on Android and an HLS player with audio and subtitle track selection on the web.

<p align="center">
  <img src="docs/screenshots/web-theater.jpg" width="70%" alt="Theater mode on the web showing recently added classic films">
</p>

Anyone in the house can ask for a book the library doesn't have—either from the wanted list or in one click straight from a single-format book page (`Request audiobook` on an ebook-only page, `Request ebook` on an unpaired audiobook page)—and the request is marked as arrived when a scan finds it. Reading and listening time is counted for each person, with streaks and a one-page review of the year that can be saved as a picture.

<p align="center">
  <img src="docs/screenshots/web-year.jpg" width="49%" alt="The year in review on the web">
  <img src="docs/screenshots/web-shelf-finished.jpg" width="49%" alt="My shelf on the web with the Finished section open, listing three finished books">
</p>

<p align="center">
  <img src="docs/screenshots/reader-landscape.png" width="55%" alt="The phone's reader turned to landscape, showing a page of a book">
</p>

The screenshots come from a demo library of public-domain books (Standard Ebooks editions, two with LibriVox recordings), six public-domain comic issues from the Internet Archive, sample public-domain classic film fixtures for Theater mode, and a made-up year of reading. `Start-LocalServer.ps1 -Demo` builds the demo book and comic library if you want to try narration follow before pointing it at your own files.

## Status

It's in daily use here. For anyone else it's early. Before you spend an evening on it:

- The server runs from a published Docker image for x86-64 and ARM64. ARM64 has been started under emulation but not run on real hardware.
- Ebooks are read as EPUBs only. MOBI and AZW3 files are skipped, and a Calibre library is read from its `metadata.db` when there is one.
- Narration follow is for English books. Other languages read and play fine, but their sync ends as failed and says how little of the text matched.
- The app needs Android 15 or later and is sideloaded. The APKs are debug-signed builds, not store releases.
- Sign-in is a password. It's throttled and logged, but there's no second factor, so think before you put a server on the open internet.
- The web client is laid out for desktop browsers, and it loads its fonts from Google Fonts.
- Looking a book up, to ask for it or to fix its details, sends the words you typed to Audible's catalogue and Open Library.

## What you need

- Ebooks as EPUB files in a folder, either a Calibre library (the folder with `metadata.db` in it) or any folder of EPUBs.
- Audiobooks in `Author/Title/` folders, which is how Audiobookshelf lays them out. M4B, MP3 and the other common formats work. Narration follow needs the book to be in English.
- A machine that runs Docker with the Compose plugin, with your media folders mounted read-only. Calibre and Audiobookshelf don't need to be running.
- Optionally, comics in a folder, as `Series/issue` files or `Publisher/Series/issue` files, mounted read-only like the others and set as `UNISON_COMICS` in `.env`.
- Optionally, podcasts in a folder, as `Show/` or `Show/Season N/` audio files, mounted read-only and set as `UNISON_PODCASTS` in `.env`.
- Optionally, video for Theater mode: either a Plex server (`UNISON_VIDEO_BACKEND=plex`, `UNISON_PLEX_URL`, `UNISON_PLEX_TOKEN`) or a local read-only folder (`UNISON_VIDEO_BACKEND=folder`, `UNISON_VIDEO_FOLDER`).
- An Android 15 or later phone for the app, or just a desktop browser.

## Running the server

1. Make an empty folder, open a terminal in it and download the two files (in Windows PowerShell, type `curl.exe` in place of `curl`):

   ```sh
   curl -fsSLO https://raw.githubusercontent.com/wandering-wampa/unison-reader/main/server/deploy/compose.yaml
   curl -fsSL https://raw.githubusercontent.com/wandering-wampa/unison-reader/main/server/deploy/.env.example -o .env
   ```

2. In `.env`, set `UNISON_AUDIOBOOKS` and `UNISON_EBOOKS` to your two folders. On Windows write them with forward slashes, such as `C:/Books/audiobooks`. Uncomment `UNISON_COMICS`, `UNISON_PODCASTS`, or the `UNISON_VIDEO_*` lines if you want Comics, Podcasts, or Theater mode enabled.
3. In that folder, run `docker compose up -d`. The first run pulls the image, about 340 MB.
4. Open `http://<host>:8095` in a browser. A new server has no password: the page shows what it found in the two folders and asks you to choose the admin password. If you open it from outside your own network it also asks for a key, which is the contents of `data/token` beside `compose.yaml`, so a stranger can't get there first. The key stops working once the setup is done.

This needs the Compose plugin (the command is `docker compose`, not `docker-compose`). On Linux, `docker` may need `sudo` or membership of the `docker` group. If port 8095 is taken, set `UNISON_PORT` in `.env`. Other machines can reach the server only if the host's firewall lets that port through. The first scan keeps adding books for a while after the page opens, so the library fills in over the next minutes.

To build the image yourself instead, run `docker build -t unisonserver:local .` in a clone of this repository and set `UNISON_IMAGE=unisonserver:local` in `.env`.

[The server guide](docs/SERVER.md) covers the settings, the first sign-in, people and devices, updating, backups, a reverse proxy and comics.

## Download

The APK is on the [Releases page](https://github.com/wandering-wampa/unison-reader/releases/latest): `UnisonReader-<version>.apk`. Open the file on the phone, or run `adb install -r UnisonReader-<version>.apk` from a computer. Installing over an older version keeps your books and places. Each release lists the SHA-256 of the file.

## Documentation

- [Running the server: setup, settings, people, backups, comics](docs/SERVER.md)
- [The HTTP API](docs/API.md)
- [Why the server behaves as it does](docs/SERVER_DESIGN.md)
- [Building the apps and the server](docs/BUILD.md)
- [How the alignment works](docs/ALIGNMENT.md)
- [Testing](docs/TESTING.md)
- [Changelog](CHANGELOG.md)
- [Third-party licences](docs/THIRD_PARTY.md)

## Licence

MIT, see [LICENSE](LICENSE). The libraries, fonts and speech model it builds on keep their own licences, listed in [Third-party licences](docs/THIRD_PARTY.md).
