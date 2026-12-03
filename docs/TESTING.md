# Testing

The repository has four kinds of tests. Unit tests for the server and the shared code run anywhere with a JDK. Python checks exercise a running local server. Instrumentation tests drive the Android app on an emulator. A layout audit walks every phone screen and looks for text and controls that don't fit.

The server tests and the Python checks work on any machine. The emulator scripts are PowerShell and need Windows. Where a step needs a book, you supply it: the repository doesn't carry any commercial book.

## Unit tests

The server's tests need a JDK 21 and no Android SDK. From the top of the repository:

```sh
sh ./bootstrap.sh
sh ./gradlew --configure-on-demand :server:test :server:installDist
```

`bootstrap.sh` fetches the pinned copy of the reader's JavaScript that the server packs into its web client. Skip it if `vendor/foliate-js` is already there. On Windows use `.\Bootstrap.ps1` and `.\gradlew.bat`. The GitHub workflow in `.github/workflows/test.yml` runs the same command on every push and pull request, and also builds both editions of the app.

The tests cover how the scanner pairs ebooks with audiobooks, including conflicting copies and editions, and the held-back scans. They also cover the first-run setup and its key, sign-in and password rules, how sync results are judged, statistics, comics (names, archives, covers, downloads, panels) and what Home offers. Many of them run the server's real routes on Ktor's test host, with no network and no separate process.

The shared code in `core` has its own tests, mostly the rules the app and the server share, such as how comics are shelved and what Continue offers:

```sh
sh ./gradlew :core:test
```

`CatalogReplay`, in the server's test sources, scans a copy of a real database against real library folders and checks that existing work ids and pairings survive. It is a tool for someone with a library, not part of the test run. It takes the data folder, the ebook root and the audiobook root as arguments, and refuses to run unless the data folder holds a `.disposable-replay` marker file. It starts no HTTP server and no workers. Run it with the libraries mounted read-only and the network off.

## Checks against a local server

`.\Start-LocalServer.ps1` runs the server at `http://localhost:8099` on a throwaway library of seven made-up ebooks and two short audiobooks of generated tones, with two test accounts whose passwords are in `build\local-server\credentials.txt`. The ebooks are cut from any one EPUB you put in `test-fixtures\books` first. Nothing syncs on it, because it has no speech model. It is the place to try a server or web change, in a browser with those accounts. With `-Comics <folder>` it also serves a comics folder.

The Python scripts in `server/local/` then check it. Each prints PASS, or the first thing that was wrong.

| Script | What it checks |
|---|---|
| `check_phase9.py` | Lists and Want to read, the wanted list and the metadata corrections. `--online` also asks Audible and Open Library. |
| `check_password.py` | That changing a password needs the current one, and the throttle after wrong tries. |
| `check_comics.py` | The comics routes, against a comics folder laid out as the script's header describes: seven comics in four series, as ZIP, RAR4 and RAR5 archives. |
| `check_panels.py` | The panel routes: the shape of the answers, polling until an issue is complete, the status counts and the download with panels. |
| `check_setup.py` | The first-run setup. It starts short-lived servers of its own on empty folders, because a server can be set up only once. It needs the distribution from `:server:installDist` and `java` on PATH. |

`.\Start-LocalServer.ps1 -Demo` builds a demo library of public-domain books and comics instead. It needs ffmpeg, ffprobe and the speech model from `Bootstrap.ps1`, and downloads about 250 MB the first time. It is the quickest way to see narration follow in a browser. `Test-Compose.ps1` runs the deploy files in a real container, as [SERVER.md](SERVER.md) describes.

## Emulator tests

These need the Android build tools from [BUILD.md](BUILD.md) and an emulator. `.\Start-Emulator.ps1` opens the `HomescreenReader_API36` virtual device, and `-Headless` runs it without a window. The tests use Android's instrumentation and adb, so nothing touches your desktop.

```powershell
. .\Enter-Android.ps1
.\Test-Emulator.ps1 -Modes curl,bookish
.\Test-Emulator.ps1 -Modes server -ServerUrl https://your.server -ServerToken <token>
python Verify-Apk.py
```

Run `.\Bootstrap.ps1` first: the script copies two sample MOBI files from `vendor/libmobi` to the emulator. It builds the app and its test APK, runs the lint check, installs both on the emulator and runs each mode you name, one after another. The default modes are `core`, `reader` and `playback`. Output goes to `test-results/` at the top of the repository, which Git ignores. `-Serial` picks a device when more than one emulator is running. `Verify-Apk.py` checks a built APK on its own: which edition it is, that the default one carries no speech model and no ONNX Runtime, and that the fonts and licences are present.

### A book of your own

The `reader` mode and a few others need one English ebook and its audiobook, and the repository doesn't carry them. Put an EPUB in `test-fixtures/books/` and a zip of its audio in `test-fixtures/audiobooks/`. Both folders are ignored by Git. Then point the two `Push-TestFile` lines under `if ($ImportFixtures)` near the top of `Test-Emulator.ps1` at your file names and pass `-ImportFixtures`. The script copies the files into the app's storage on the emulator and never removes them. The tests were written against one particular novel, so a different book can trip checks that depend on its chapters or length.

### Modes

| Mode | What it checks |
|---|---|
| `reader` | EPUB rendering and the highlight following narration. It plays, pauses and resumes from the reader's own controls and turns pages while sampling the screen every 50 ms. It fails on any movement of the text that isn't narration following or a page turn the test made. |
| `server` | Signs in to the server you name, adds its smallest synced book, streams it, saves a place, creates and removes a member account, posts reading sessions and reads the statistics back. Needs `-ServerUrl` and `-ServerToken`, the `token` that `POST /api/login` returns. |
| `curl` | The page-curl turn: first-drag latency, cached pages, committing and cancelling a turn. |
| `bookish` | The eight page-turn styles, gestures, appearance settings and what happens when the activity is recreated. |
| `playback` | Audio in the foreground, in the background and with the screen off, with media-session commands. |
| `sleep`, `sleepshake` | The sleep timer: stopping at the end of a chapter with a fade, extending a timer by shaking the phone. `sleepshake` waits 25 seconds for a shake that you send from the host with `adb -e emu sensor set acceleration 28:4:9.8`, then `-27:-3:9.8`, a few times, then `0:9.81:0`. |
| `auto` | Android Auto's view of the app, using the platform's media browser: the tabs and their lists with covers, playing the active book from its saved place, pausing, and playing again from a spoken search. `-e browse only` reads the lists without playing. |
| `comic` | The comic reader, on an install signed in to a server that has comics. It turns pages, steps through panels where the server has them, checks that the saved place and the pages held in memory agree, then goes offline and checks that the place and one reading session are kept and sent when the server returns. |
| `rotation` | That rotating the phone keeps the place in a list, typed text, an open dialog, the page in the reader and the playback, and that the bottom bar fits at large text. |
| `layout` | The layout audit (below). |
| `shelves`, `cleanup` | `shelves` stages sample books in every shelf state, and `cleanup` removes them. |
| `core`, `samples`, `formats`, `failure`, `saf`, `service`, `resume`, `benchmark` | Importing books, format handling, synthetic audio, failures, the document picker and syncing on the device. They need the standalone build (`-Pstandalone`, see [BUILD.md](BUILD.md)), not the default one. |

The `Capture-*.ps1` scripts take adb screenshots of the library, the sync sheet and the reader's states. With the reader's controls hidden, a tap in the right quarter of the page turns it, which matters when you drive the app by hand with `.\Tap-Emulator.ps1`.

## The layout audit

`.\Test-Layout.ps1` walks every phone screen of an emulator that is signed in to a server. It runs each screen at two text sizes (the system font at 1.0 and 1.5 times), in portrait and landscape, in the light and dark themes. It fails on wrapped labels, cut text, controls outside the screen or overlapping, and tap targets under 48 dp. A full run takes about 13 minutes.

```powershell
.\Test-Layout.ps1 -Serial emulator-5554
.\Test-Layout.ps1 -Sizes small,tablet10
```

`-Sizes` repeats the audit at named screen sizes, one instrumentation run each, from one build. The sizes are:

| Name | Screen | Width |
|---|---|---|
| `small` | 720x1560 at 320 dpi | 360 dp |
| `owner` | 1080x2410 at 420 dpi | 411 dp, a common large phone |
| `large` | 1344x2992 at 480 dpi | 448 dp |
| `tablet7` | 1200x1920 at 320 dpi | 600 dp |
| `tablet10` | 1600x2560 at 320 dpi | 800 dp |

`-Sizes all` runs the five, and `-Sizes quick` runs `owner`, `small` and `tablet10`. Under `all`, `owner` and `tablet10` run all eight combinations of text size, orientation and theme, and the others run the four dark ones. Under `quick`, every size runs the four dark ones. Name your own combinations with `-Settings 1.5-portrait-dark,1.0-landscape-light`, one screen with `-Screens home,settings`, and a single custom size with `-Size 1080x2410 -Density 420`. `-NoBuild` uses the APKs already installed.

Screenshots, `failures.txt` and contact sheets from `Make-ContactSheets.ps1` land in `test-results\layout-audit\`. With `-Sizes` each size gets its own folder and a combined `failures.txt` names the size on every line. The emulator's screen size and density are put back as they were found, and the script exits non-zero unless every run passed. Emulator timings are not phone timings.
