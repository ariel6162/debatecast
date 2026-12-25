# DebateCast 2.0 MVP — implementation spec (2026-12-25, Ariel approved)
Read PLAN-2.0.md first. Defaults: phone-only, ~5-min English episode, script review gate, 5s ear-check only when identity ambiguous. Personal use. Synthetic-voice labelling in app. Real quotes separate from imagined dialogue.
Keep POC core: Gemma E2B LiteRT script, Wikipedia/Wikiquote research [S#], ZipVoice/PocketTTS, catalogue of 20.
Target: any 2 English host names + topic -> styled ~5min episode. Version 2.0.0/code7 at final stage only.

## Stage 1 (Antigravity): Host creation + sample harvest + identity verification
- Separate "create host" from "create episode": HostProfile persisted (Room or existing storage pattern; cache keyed by Wikidata QID when resolvable, else normalized name).
- Identity resolution: Wikidata search API for name -> QID, description, occupation; disambiguation list if multiple.
- SampleHarvester interface; RSS-first waterfall: catalogue/cache -> iTunes Search API podcast search by host name -> RSS feed parse -> episode audio URL -> HTTP Range slice download (first/middle segments) -> Wikimedia/Archive existing OnlineVoiceFinder as fallback.
- Audio prep: decode to PCM (MediaCodec), VAD/energy segmentation, reject music/overlap-ish segments (energy/ZCR heuristics or Silero if already available), SNR estimate, pick clean 5-15s candidate segments per source, >=3 independent sources when possible.
- Speaker identity verification: speaker embeddings. Prefer sherpa-onnx speaker embedding model (e.g. 3D-Speaker / WeSpeaker ONNX) downloaded on first use via existing ModelDownloadManager pattern; cross-source intersection: cluster candidate segments, only cluster recurring in >=2 independent sources with cosine>=0.65 accepted as host. If model unavailable/download fails: fallback = ear-check flow (never silently clone). Ambiguous -> UI: play 5s candidates, user taps correct one.
- Store verified reference clip(s) + embedding + provenance (source URLs, timestamps) in HostProfile. Host library screen: list, delete, re-verify.
- Unit tests: RSS parse, iTunes JSON parse, cosine/clustering logic, VAD segmentation on synthetic PCM, Wikidata parse. No network in tests (fixtures).
- Do not break existing debate flow. Compile: ./gradlew testDebugUnitTest assembleDebug must pass (download sherpa AAR per workflow if needed; JDK17/21, SDK34 local).

## Stage 2 (Codex): Style profile + typed script + checker + review gate
- StyleProfiler: from research sources + podcast show notes/RSS descriptions/transcripts when available: deterministic metrics (avg turn length, question rate, catchphrase candidates TF-IDF-ish) + one Gemma distillation -> HostStyleProfile/DuoFormatProfile JSON cached in HostProfile. Catchphrase cap <=2 per episode.
- Typed script JSON: turns typed DIALOGUE / VERBATIM_QUOTE (substring-verified against fetched source text) / DIRECTION; checker validates: quote verification, citation presence for factual claims, turn alternation/length for ~5min (~700-800 words), no invented biographical facts flagged, synthetic label present.
- Episode creation flow: pick 2 hosts from library (or create), topic, generate script with style profiles, review gate screen (edit/approve/regenerate turn) before any voicing.
- Unit tests: script JSON parse/checker incl. fake-quote rejection, style metrics on fixture text.

## Stage 3 (Antigravity): Assembly/mastering + library + integration
- Per-turn synthesis with existing engines, cache/resume, jittered pauses, intro/outro (generated tone/voice label "AI-generated voices"), loudness normalize to -16 LUFS (implement K-weighted measurement or RMS approximation documented), export M4A (MediaCodec AAC) with chapters metadata if feasible, else sidecar JSON.
- Episode library: list/play/delete/share file, host names/topic/date/duration, synthetic label.
- Update check against debatecast-downloads update-manifest.json; version 2.0.0/code7.
- End-to-end synthetic test: fixture hosts + fixture script -> assembled audio file exists, duration/loudness sane.
