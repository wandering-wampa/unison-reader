# Third-party components

## Libraries and tools

Versions are the ones the build pins: `app/build.gradle.kts`, `core/build.gradle.kts`, `server/build.gradle.kts`, `Bootstrap.ps1` and the `Dockerfile`.

| Component | Version | Licence | Used for | Where |
| --- | --- | --- | --- | --- |
| ONNX Runtime for Android, `onnxruntime-android` | 1.31.1 | MIT | Runs the speech model on the phone | Standalone app only |
| ONNX Runtime for the JVM, `onnxruntime` | 1.31.1 | MIT | Runs the speech model on the server | Server |
| Foliate JS | `78914aef4466eb960965702401634c2cb348e9b1` | MIT | EPUB and MOBI rendering, in the app and the web client | App, server (web client) |
| zip.js and fflate | copies pinned by the Foliate revision | BSD-3-Clause and MIT | Archive support in the browser | Server (web client) |
| libmobi | v0.12, `85dcfe803fc2a21020ddcf15c3eb66b93d388add` | LGPL-3.0-or-later | DRM-free MOBI and KF8 reconstruction, as `libmobi.so` | App |
| AndroidX Media3 | 1.8.0 | Apache-2.0 | ExoPlayer, media session, playback notification and headset controls | App |
| Material Components | 1.13.0 | Apache-2.0 | Material 3 widgets and sheets | App |
| AndroidX AppCompat and DocumentFile | 1.7.1 and 1.1.0 | Apache-2.0 | Native UI and the Storage Access Framework | App |
| android-pagecurl (Harri Smatt) | `7a2c8f152bb4f1b0de3b1aa72b3cb79e1fe8e3bd` | Apache-2.0 | The page-curl mesh, texture mapping and shading | App |
| jsoup | 1.21.2 | MIT | EPUB metadata and HTML parsing | `core`, so app and server |
| Ktor | 3.2.3 | Apache-2.0 | HTTP server (Netty engine) and its plugins | Server |
| kotlinx.serialization JSON | 1.9.0 | Apache-2.0 | JSON in the API | Server |
| sqlite-jdbc (Xerial) | 3.50.3.0 | Apache-2.0 | The catalogue database, with its native SQLite libraries | Server |
| org.json | 20250517 | Public domain | JSON parsing | Server (the app uses Android's own) |
| Logback | 1.5.18 | EPL-1.0 or LGPL-2.1, your choice | Logging | Server |
| junrar | 8.1.2 | UnRar licence: free to use and distribute, not to be used to re-create the RAR compression algorithm | Reads RAR4 comic archives one page at a time | Server |
| TwelveMonkeys ImageIO WebP | 3.15.3 | BSD-3-Clause | Decodes WebP comic pages for covers and panel detection | Server |
| libarchive `bsdtar` | `libarchive-tools` from the image's Ubuntu 22.04 | BSD-2-Clause | Reads RAR5 comic archives, and RAR4 ones junrar can't, as a separate program | Server image |
| ffmpeg and ffprobe | the Ubuntu 22.04 package | LGPL-2.1-or-later or GPL-2.0-or-later, depending on how the package is built; see its copyright file | Decode audio for the model, read durations and chapters, extract embedded covers | Server image |
| Eclipse Temurin JRE | 21 | GPL-2.0 with the Classpath Exception | Runs the server | Server image |
| Literata | `0c2761b727a1b3a7cffd313c37f0f5163dfc7a63` | SIL OFL-1.1 | Reading fonts: regular, italic and semibold, original files | App |
| Literata and Inter | the current Google Fonts releases | SIL OFL-1.1 | The web client's fonts | Loaded from Google Fonts by the browser; not bundled |

Ktor also brings in Netty (Apache-2.0), and Logback brings in SLF4J (MIT). Both are in the server's distribution.

Notices for the native and reading-engine components are in `app/src/main/assets/licenses`. libmobi is linked dynamically, and `Bootstrap.ps1` fetches its exact unmodified source. The CMake project in the repository rebuilds it for ARM64 and x86-64, and `adb install -r` accepts a rebuilt debug-signed APK. Nothing restricts modifying these libraries or reverse engineering them to debug a modification. Keep the source and build instructions and the licences with any binary you redistribute. The LGPL text incorporates GPLv3, and both texts are included.

The [android-pagecurl source](https://github.com/harism/android-pagecurl/tree/7a2c8f152bb4f1b0de3b1aa72b3cb79e1fe8e3bd) keeps its copyright headers in `app/src/main/java/fi/harism/curl`. The local changes add GL texture cleanup, linear filtering and optional non-power-of-two textures where the GPU supports them. The app supplies its own TextureView and EGL lifecycle, gesture routing and EPUB preview and commit. The licence is bundled at `assets/licenses/android-pagecurl.txt`.

## The speech model

| | |
| --- | --- |
| Model | NVIDIA QuartzNet 15x5 English, `stt_en_quartznet15x5` 1.0.0rc1, a character-level CTC acoustic model |
| Form | int8 ONNX export with the mel-spectrogram frontend fused into the graph, from the [Honomiya](https://github.com/Natsume-197/Honomiya) release `models-v1` |
| SHA-256 | `98c3918f0c5ee620e9fc894cafc50cbb925bdddb1f153c959c1568d2319228ba` |
| Licence | CC BY 4.0 for the model. Honomiya's export tooling is MIT. |

How the model reaches each build:

- The default APK doesn't contain it. `app/build.gradle.kts` leaves `*.onnx` out of the assets, and the APK carries no ONNX Runtime either.
- The standalone APK (`-Pstandalone`) bundles it as `assets/models/quartznet15x5-en.int8.onnx`, stored uncompressed. `Bootstrap.ps1` or `bootstrap.sh` downloads it into `app/src/main/assets/models` and checks the hash first.
- The server image gets it when the image is built. The `Dockerfile` at the top of the repository downloads the release asset and stops if the SHA-256 doesn't match. `Deploy-Server.ps1` builds from `server/deploy/Dockerfile` instead, which copies in the file `Bootstrap.ps1` fetched.
- Nothing downloads the model at run time.

The model is a derivative of NVIDIA's CC BY 4.0 release. The attribution, the licence text and the list of changes (ONNX conversion, fused mel frontend, int8 quantization) are in `assets/licenses/quartznet-model-CC-BY-4.0.txt`, which the app bundles.

Primary sources: [ONNX Runtime](https://github.com/microsoft/onnxruntime), [QuartzNet on NGC](https://catalog.ngc.nvidia.com/orgs/nvidia/models/quartznet15x5), [Honomiya](https://github.com/Natsume-197/Honomiya), [libmobi](https://github.com/bfabiszewski/libmobi), [Foliate JS](https://github.com/johnfactotum/foliate-js), [Media3](https://github.com/androidx/media), [Material Components](https://github.com/material-components/material-components-android), [jsoup](https://github.com/jhy/jsoup), [Ktor](https://github.com/ktorio/ktor).

## Test material

The tests use `lameenc` to generate sine-wave MP3 fixtures. It isn't packaged in the app. libmobi's repository supplies genuine MOBI 6 and KF8 test files. Books you supply for the emulator tests stay out of Git and out of the APK.

## The demo library

The demo library behind `Start-LocalServer.ps1 -Demo` is used for the README's pictures and isn't shipped or bundled. It holds public-domain works fetched on first use. The ebooks are Standard Ebooks editions, whose texts and cover art are dedicated to the public domain, and the two audiobooks are LibriVox recordings, which are public domain. Each file is pinned by SHA-256 in `server/local/make_demo.py`.

The six comic issues come from the Internet Archive, each from an item whose page carries the Public Domain Mark 1.0. All were published in the United States between 1946 and 1952.

| Comic | Publisher, year | Internet Archive item | Size |
| --- | --- | --- | --- |
| Cowgirl Romances 8 | Fiction House, 1951 | [cowgirl-romances-008](https://archive.org/details/cowgirl-romances-008) | 20.8 MB |
| Cowgirl Romances 9 | Fiction House, 1952 | [cowgirl-romances-009](https://archive.org/details/cowgirl-romances-009) | 26.2 MB |
| Cowgirl Romances 10 | Fiction House, 1952 | [cowgirl-romances-010](https://archive.org/details/cowgirl-romances-010) | 75.4 MB |
| Cowgirl Romances 11 | Fiction House, 1952 | [cowgirl-romances-011](https://archive.org/details/cowgirl-romances-011) | 22.9 MB |
| Pirates Comics 1 | Hillman Periodicals, 1950 | [hillman-pirates-comics-001](https://archive.org/details/hillman-pirates-comics-001) | 20.6 MB |
| Koko and Kola 1 | Magazine Enterprises, 1946 | [koko-and-kola-001](https://archive.org/details/koko-and-kola-001) | 66.7 MB |

The uploaders and the item pages mark the comics public domain. The pages don't state a copyright-renewal search. The scans of Koko and Kola are by Mark Bowen.

## Comic panel recognition

The server recognises the separately installed Inkwell YOLOv8 panel detector in its persistent data folder at `models/inkwell-panels-v1.onnx`. The supported file is `best.onnx` from revision `fa7afba52ba7dc7b0840c7702b767972b5e17a9b`. The publisher licenses these detector weights under AGPL-3.0 and credits Ultralytics YOLOv8. [Model card and license](https://huggingface.co/cedarrapidsboy/inkwell-panel-models/tree/fa7afba52ba7dc7b0840c7702b767972b5e17a9b)

## Video playback

- **hls.js** (`server/src/main/resources/web/hls.min.js`, v1.5.17): Apache-2.0, used by the web client to play HLS streams in browsers without native HLS support.
- **AndroidX Media3** (`media3-exoplayer-hls`, `media3-ui`): Apache-2.0, used by the Android app for Direct Play and HLS video playback.
