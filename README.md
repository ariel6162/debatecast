# DebateCast

Personal Android podcast studio built for **Samsung Galaxy S25 (ARM64-v8a)**.
Pick public figures (including **Barack Obama**, **MrBeast**, **Benjamin Netanyahu**, and 17+ verified voices — or search any public figure online), enter any debate topic, review & edit the strictly source-grounded English script, and generate a full podcast episode with on-device voice cloning.

## Architecture (100% Free, Zero Daily Quotas)
- **On-Device Script LLM:** Google LiteRT-LM (`com.google.ai.edge.litertlm:litertlm-android:0.20.0`) running **Gemma 4 E2B** (2.41 GB, Adreno GPU with CPU fallback; optional Gemma 4 E4B). Unloads immediately after script generation so full RAM is free before voicing.
- **Real Source Research:** Live retrieval from English Wikipedia & Wikiquote with per-line `[S#]` source citations and automatic post-generation grounding verification.
- **On-Device Zero-Shot Voice Cloning:** `sherpa-onnx` v2.0.3 running **ZipVoice Distill INT8 + Vocos 24kHz** (162 MB) with word-spaced English IPA tokenization (`lexicon-en-us.txt` + supplemental modern lexicon) for high speaker likeness (~0.75 TitaNet similarity), plus automatic Kyutai Pocket TTS INT8 fallback for custom unverified voices.
- **Verified Voice Index + Online Finder:** Bundled `voice_catalog.json` (v2) with 20 Whisper-transcribed & TitaNet-verified solo speech clips (fetched via fast ~300 KB HTTP byte ranges), plus automatic Wikimedia Commons / Internet Archive / Apple Podcasts search for any custom name.
- **In-App Update Button:** Checks GitHub Releases (`ariel6162/debatecast`) for newer signed APKs and live `voice_catalog.json` updates.

## Building Locally
```bash
./gradlew testReleaseUnitTest assembleRelease
```
Signed APK output: `app/build/outputs/apk/release/app-release.apk`

## Publishing Updates for the In-App Update Button
Push the repo to `https://github.com/ariel6162/debatecast` and publish a GitHub Release tagged `v1.0.0` (or push a new tag `v1.1.0` to trigger `.github/workflows/release.yml` automatically).
