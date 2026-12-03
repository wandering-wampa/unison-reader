# How the alignment works

The engine lives in `core` (`SpeechAlignment.kt`). The server runs it for server books, and the standalone app (`-Pstandalone`, see [BUILD.md](BUILD.md)) runs it on the device for books imported there. It's a chapter-level forced-alignment pipeline in the spirit of [Storyteller's CTC aligner](https://storyteller-platform.dev/blog/20260920_quartznet/) and [Honomiya](https://github.com/Natsume-197/Honomiya).

1. Each audio chapter is a unit. A chapter over 40 minutes is split, with 30 seconds of overlap. A finished unit is committed in one step, and an interrupted one is redone.
2. Audio is decoded to 16 kHz mono, never written to disk, and run through NVIDIA QuartzNet 15x5 (int8, ONNX Runtime) in 38-second windows with 2 seconds of context on each side. One pass gives per-character log-probabilities every 20 ms, with no autoregressive decoding. The model is English, and its alphabet is the letters a to z, the apostrophe and the space. So the method works for English books only.
3. The book's text is normalised: lower-case ASCII, digits spelled out, abbreviations expanded, accents stripped, and every other character dropped, since the model has no others to match. A greedy decode of the audio's emissions gives a rough transcript. The aligner looks for five-word phrases that occur exactly once in the normalised book and also appear in the transcript. Each is an anchor, a point where the text and the audio are known to agree. It keeps the longest chain of anchors that moves forward in both text and audio and implies a plausible narration rate. That chain places the chapter in the book, and it typically anchors every second word.
4. Between anchors, thinned to about one every 30 words, the exact text is aligned to the emissions with CTC Viterbi. That gives a start and end for every word, including words the greedy decode misheard. Headings just before the first anchored sentence are included, so chapter openings are covered.
5. A sentence is stored only if every one of its words aligned, its duration is plausible for its length, and its mean log-probability is above a floor. Otherwise it stays unmatched and isn't guessed. A measured model lag of 270 ms is subtracted from the starts. Consecutive sentences are made contiguous, so following the narration never lands in a gap.

Nothing here estimates from a text percentage or an audio duration. Confidence values are mean per-frame probabilities, and they aren't calibrated certainty about a timestamp.

## Sentence lists

The alignment indexes the server's parse of the EPUB. Android's sentence splitter differs from the JVM's by a few sentences per book, so a server book on the device always takes the server's list (`GET /api/works/{id}/passages`). The reader finds sentences in the page by their text, so highlighting needs nothing more.

## Measured

- On an emulator running the standalone build, a book of 30 hours 40 minutes matched 24,696 of its 24,819 sentences, with no ordering violations. It took 80.8 minutes, which is 23 times real time including decoding.
- On the server, a six-core laptop processor with four workers of three threads each ran at about 100 to 120 times real time per worker.
