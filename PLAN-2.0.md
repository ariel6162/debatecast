# DebateCast 2.0 — Plan (synthesis, 2026-12-25)

Vision (Ariel): think of a topic, name ANY hosts (actor/podcaster/YouTuber/politician, open-ended), app finds hosts + voice samples + show style itself, produces episode. Personal use only. **English-first** (Ariel dropped Hebrew for now); Hebrew phase later (e.g. מה יש בזה — קובי מלמד ואלעד יצחקיאן, names verified via Wikipedia/Apple Podcasts).

Consulted: Antigravity gemini-4-neon-high (86k tokens, Gemini weekly 94%→91%) and Codex gpt-6.3-astra (27.8k tokens). Full proposals: PROPOSAL-antigravity.md, PROPOSAL-codex.md. Brief: BRIEF-2.0.md.

## Current POC (ariel6162/debatecast, public, 2026-12-14)
More built than "minimal" suggests, but debate-shaped and catalogue-centric:
- Native Kotlin, Galaxy S25. On-device Gemma 4 E2B (LiteRT-LM, 2.41GB) script LLM, unloads before voicing.
- Wikipedia/Wikiquote research, per-line [S#] citations, grounding check.
- On-device ZipVoice Distill INT8 + Vocos (sherpa-onnx, 162MB) zero-shot cloning, Pocket TTS fallback.
- voice_catalog.json: 20 verified figures w/ byte-range clips; OnlineVoiceFinder: Wikimedia → Archive → Apple Podcasts, fixed trims, NO diarization/speaker verification (identity contamination risk), no style profiling, episodes 2/4/7 min, debate format only.

## Where both agents agree (high confidence)
1. **Keep the POC core** (Kotlin, Gemma E2B, ZipVoice/PocketTTS, catalogue). Investment goes to orchestration, identity, style, production — not replacing TTS first.
2. **Separate "create host" from "create episode"**: first use researches/verifies/caches host+show profile; later episodes reuse. Growing personal host library.
3. **Phone-first, optional home-PC worker**: S25 standalone always works free/no-quota; RTX 4050 laptop (LAN/Tailscale FastAPI) unlocks YouTube harvesting, bigger LLM, expressive voices (Chatterbox-Turbo / Kokoro+Seed-VC / Qwen3-TTS). Graceful fallback.
4. **Sample sourcing waterfall, RSS-first not YouTube-first**: cache/catalogue → podcast RSS (iTunes Search + Podcast Index, HTTP Range slices, studio mics) → Wikimedia/Archive/C-SPAN → YouTube only via PC yt-dlp (PO tokens/403s make on-Android yt-dlp fragile, 60–90MB bloat, breaks every few weeks).
5. **Automatic identity verification = cross-source speaker intersection**: fetch 3 independent clips, VAD + overlap/music rejection (Silero, pyannote-seg, YAMNet), SNR≥18dB, English lang-ID, diarization + speaker embeddings (TitaNet/CAM++/ECAPA); only target recurs across ≥2 sources (cos≥0.65). Ambiguous → one-tap 5s ear-check, never silently clone wrong person. Demucs only last resort (artifacts get cloned).
6. **Style profiling**: deterministic metrics from transcripts (turn length, backchannels, TF-IDF catchphrases, segment skeleton from show notes/chapters) + one cached LLM distillation → compact HostStyleProfile/DuoFormatProfile JSON; catchphrase cap ≤2/15min anti-caricature.
7. **Typed script JSON**: DIALOGUE vs VERBATIM_QUOTE (substring-verified) vs DIRECTION; deterministic checker; script review gate before voicing; synthetic-voice labelling.
8. **Production**: per-turn synthesis + cache/resume, jittered pauses/overlaps, room tone, intro/outro ducking, -16 LUFS, M4A chapters.
9. **Honest ceiling**: recognizable timbre + format, not indistinguishable; flat prosody on phone, no real laughter; 2B LLM = competent, not witty. PC mode ~6.5/10 → 8.5/10.

## Disagreements / nuances
- Codex: bigger emphasis on eval set (30-person acceptance test, ≥95% identity), ECAPA+TitaNet dual verification, 12–17 runs MVP / 35–50 mature. Antigravity: 12–16 MVP, +9–10 PC worker, +6–8 long-form; more specific model sizes/thresholds, Chatterbox-Turbo primary on PC.
- Both independently landed on same architecture — treat as validated direction.

## Recommended architecture
Interfaces: SampleHarvester / ScriptEngine / VoiceEngine / AudioAssembler, two profiles (S25 standalone default; Home Studio auto-detected).
Pipeline: topic+names → Wikidata identity → parallel (evidence+style profiling | sample harvest+verify) → typed script + checker + review → per-turn voicing (unload LLM first; strict RAM phase discipline) → mastering → library (Room + content-addressed files, host/show/episode cache keyed by Wikidata QID).

## Stages
- **MVP (12–16 agent runs)**: any 2 English names + topic → styled ~5-min episode, S25-only. Workstreams: discovery/RSS (2–3), sample verification pipeline (3–4), style profiler + typed script (3–4), assembly/mastering (2–3), caching/hardening (2). Eval set of ~30 names.
- **Phase 2 (9–10 runs)**: PC worker — yt-dlp harvester, expressive voices (Seed-VC path), Ollama 8B+ script quality.
- **Phase 3 (6–8 runs)**: 15/30-min long-form scene writer, host/show library polish, Gemma E4B toggle.
- **Later**: Hebrew phase (מה יש בזה etc.) once Hebrew TTS/conversion quality justifies.

## Open decisions for Ariel
1. PC worker: build in MVP or Phase 2? (Recommendation: Phase 2; MVP proves phone-only.)
2. Default episode length: 5 min MVP, then 15?
3. Script review gate always, or optional one-tap "just produce"?
4. Ear-check fallback acceptable when identity ambiguous, or fully automatic with lower confidence?
