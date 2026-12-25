# DebateCast MVP status · 2026-12-25

The working tree contains Stages 1, 2, and 3. App version is bumped to `2.0.0` (`versionCode = 7`) in `app/build.gradle.kts`, and the working tree is uncommitted.

## Stage 1 · Host library

The implementation covers Wikidata selection, catalogue and RSS sample harvesting with online fallbacks, audio segmentation, cross-source speaker matching, ear-check fallback, verified reference storage, and host management.

- **Fixed in Stage 3**: `RssFeedParser` in `SampleHarvester.kt` now explicitly rejects `video/*`, `image/*`, `text/*`, and non-audio enclosures (both in DOM parsing and in the malformed-XML regex fallback) instead of matching `"mp4"` inside `video/mp4`. All 7 Stage 1 tests now pass.
- Live harvesting, speaker-embedding model download, and on-device speaker verification still need device testing.

## Stage 2 · Host episodes

- In Studio choose **Host episode**, select two verified library hosts and enter a topic. **Create or manage hosts** opens the Hosts tab. **Debate** retains the catalogue flow and its existing script parser. Older JSON defaults to ordinary dialogue with no host-episode metadata.
- The first draft profiles each uncached host using reference transcripts, Wikiquote, RSS notes and research excerpts. Measured turn length, question rate and recurring phrases accompany one Gemma distillation per host. Both the style and preferred two-host format are stored in the host JSON. Drafting blends the two formats. Re-verification replaces the profile and triggers fresh profiling on next use.
- Gemma drafts three sections targeting 750 English words, using separate conversations in one model session. A single-turn rewrite keeps the episode’s original source IDs and excerpts. The model closes before review. Invalid typed JSON fails generation. Check failures on a parsed script appear in the editable draft.
- Review supports editing text, type, speaker and citations, adding, moving, deleting and regenerating turns, and re-drafting. Approval rechecks the displayed revision, disclosure, speaker alternation, 700–800 spoken words, 100-word maximum per turn, citations, exact quote substrings, likely unsupported biography and at most two recognized catchphrase uses across both hosts. Directions stay silent. Script changes invalidate previous audio, chapters, and loudness metadata for the host episode.

## Stage 3 · Audio assembly, mastering, library, and release

- **Per-turn synthesis & cache/resume**: `EpisodeAudioAssembler` + `VoiceCloningEngine.synthesizeAndMasterEpisode` synthesize each spoken turn via the existing ZipVoice Distill INT8 (+ Pocket TTS fallback) engines lazily on cache miss and persist content-addressed per-turn WAV caches under `files/episodes/turn_cache/<episodeId>/`. Interrupted voicing resumes from cached turns; editing a turn invalidates only that turn's hash while keeping unchanged turns cached.
- **Mastering**: Deterministic seeded jittered pauses (`280–560 ms`, plus extra beat after silent `DIRECTION` cues and around `VERBATIM_QUOTE` turns) with subtle room tone; studio intro/outro chime beds ducked beneath spoken `"AI-generated voices"` disclosures (using the bundled studio announcer voice when available, falling back to the first speaker); ITU-R BS.1770-4 K-weighted integrated loudness normalization (`LoudnessNormalizer`) to `-16.0 LUFS` with a `-1.0 dBTP` soft-knee peak limiter; MediaCodec AAC M4A export (with 16-bit WAV fallback) plus Podcasting 2.0-compatible chapters sidecar JSON (`<episodeId>.chapters.json`).
- **Episode library & player**: `EpisodesScreen` lists all episodes with explicit synthetic-voice disclosure badge, host names, topic, creation date, duration, and measured LUFS, with Play/Pause, Share (via `FileProvider` with synthetic-voice text disclosure), Script review, and guarded Delete (cleaning up M4A/WAV, chapters sidecar, and turn cache). `EpisodePlayerScreen` adds clickable chapter jump chips from the chapters sidecar and displays intro/outro AI-voice status during playback.
- **Update check & release bump**: `UpdateManifestParser` and `AppUpdateManager` check `https://raw.githubusercontent.com/ariel6162/debatecast-downloads/main/update-manifest.json` (`BuildConfig.UPDATE_MANIFEST_URL`) comparing both `versionCode` and `versionName`, with GitHub Releases fallback when the manifest returns 404, plus voice catalog updates. `app/build.gradle.kts` is set to `versionName = "2.0.0"`, `versionCode = 7`.

## Validation and limits

- Standalone JUnit 4.13.2 ran **36 tests — 36 passed, 0 failed**:
  - 7/7 `Stage1HostUnitTests` (RSS video enclosure bug fixed)
  - 11/11 `Stage2ScriptUnitTests`
  - 6/6 `Stage3AssemblyUnitTests` (end-to-end fixture hosts + fixture script -> assembled WAV with sane duration, `-16 LUFS` K-weighted loudness, peak `<= 0.92`, chapters sidecar JSON + synthetic label; cache/resume & single-turn invalidation; deterministic jittered pauses; quiet/loud K-weighted LUFS normalization at 24 kHz & 48 kHz; update-manifest parser for `2.0.0`/code `7`; RSS regex-fallback video rejection)
  - 12/12 `DebateCastUnitTests`
- Standalone Kotlin syntax check found **0 errors across 46 `.kt` files**. Core (`model`, `data`, `engine`, `util`, `UpdateManifestParser`, tests) and Compose UI (`model`, `ui`, `ui/theme`, `service`, `update`, `MainActivity`, `DebateCastApp`) both compiled cleanly with local JDK 17 + Kotlin 2.0.21 compiler (`K2JVMCompiler`) + serialization/Compose plugins + temporary `BuildConfig` matching `2.0.0` / code `7`. `git diff --check` passed.
- **Limits (honest status)**:
  - No Gradle build (`./gradlew testDebugUnitTest assembleDebug`) or APK assembly was run because Java proxy dependency resolution is broken in this environment. Standalone compilation uses different tooling versions from Gradle and does not verify Android resource/manifest merging, R8/packaging, or runtime behavior on hardware.
  - `https://raw.githubusercontent.com/ariel6162/debatecast-downloads/main/update-manifest.json` currently returns HTTP 404 (not yet published), so live update download/install could not be exercised against a live manifest; parser & comparison behavior were verified via unit fixtures.
  - No live on-device Gemma, ZipVoice/PocketTTS inference, MediaCodec AAC M4A encoding, or Android playback trial was run here; end-to-end audio assembly was verified with deterministic synthetic speech waveforms exported as 16-bit PCM WAV.
