# Changelog

All notable changes to **AutoRecDAV** are documented in this file.

## [1.4.3] - 2026-12-28
### Fixed
- **Critical 100% CPU / Overheating / Battery Drain Fix (ReDoS Elimination)** (`AiTextFilter`):
  - Replaced the exponential-backtracking regex `FILLER_ONLY_REGEX` (`^(?:[...]+|嗯+|...|hm+|hmm+|...)+$`, which caused multi-hour 100% userspace CPU stalls on long noisy SenseVoice transcripts) with a strictly linear $O(n)$ single-pass scanner (`isFillerOnly`).
  - Precompiled `WHITESPACE_REGEX` and `CLAUSE_SPLIT_REGEX` and removed duplicate `clean()` passes in `extractMeaningfulSpeech`.
- **Auto-Transcribe Failed-Chunk Loop, Double Transfer & Wi-Fi Enforcement** (`AutoTranscribeManager`, `UploadEngine`, `RecordingService`):
  - Added `selectTargets(..., skipFailed = true)` and `startAutoForDates(...)` so automatic background transcription never re-downloads/re-uploads previously failed chunks on every new upload (failed chunks remain manually retryable via tap or manual batch).
  - Enforced `wifiOnly` during automatic background transcription.
  - Added verified local staging handoff (`UploadEngine.onVerifiedLocalFile` → `AutoTranscribeManager.stageLocalAudio`) with automatic TTL/size cleanup (`6h` / `150 MB`) so newly uploaded chunks are transcribed directly from the local copy instead of being immediately re-downloaded from WebDAV.
  - Batched cloud `transcript_YYYYMMDD.json` syncs (every 5 completed chunks + final flush) using compact JSON serialization to reduce redundant WebDAV uploads and HEAD checks.
  - Added cancel-aware retry sleep and `AsrCancelledException` so stopping a batch cancels promptly without marking cancelled chunks as `FAILED`.
- **Fail-Fast ASR/LLM Retries & Shared OkHttp Connection Pool** (`AsrApiClient`, `LlmApiClient`, `ModelDiscoveryClient`, `WebDavClient`, `SharedHttpClient`):
  - Restricted retries to transient HTTP codes (`408/429/500/502/503/504`) and retryable `IOException`s; stopped retrying `400/403/404/413/415/422` and JSON parsing failures across 3 full large-audio uploads.
  - Disabled OkHttp's implicit `retryOnConnectionFailure` underneath the explicit retry loop for `AsrApiClient`/`LlmApiClient`.
  - Introduced process-wide `SharedHttpClient` so all WebDAV/ASR/LLM/ModelDiscovery/ExoPlayer clients share one connection pool, dispatcher, and TLS session cache.

## [1.4.2] - 2026-12-27
### Added
- **Privacy Screen (Recents Blur / Hide, On by Default)** (`PrivacyScreenHelper`):
  - Added `privacyScreenEnabled` (default `true`) with an instant toggle under **Settings → 安全与隐私** (`swPrivacyScreen`).
  - Android 13+ (API 33+): uses `setRecentsScreenshotEnabled(false)` to block multitasking snapshots without blocking in-app user screenshots.
  - Android 8–12 (API 26–32): applies `WindowManager.LayoutParams.FLAG_SECURE`.
  - Android 12+ (API 31+): applies hardware `RenderEffect` Gaussian blur in `onPause()` (cleared in `onResume()`) for smooth privacy during swipe-up gestures across `MainActivity`, `PlaybackActivity`, and `AiAssistantActivity`.
- **No-Speech Tracking & Persistent Failure Diagnostics** (`AutoTranscribeManager`, `DayTranscriptBundle`):
  - Added `NO_SPEECH` (`empty_files` persisted in `transcript_YYYYMMDD.json`) so silent/noise-only chunks no longer stay `PENDING` forever or re-upload repeatedly (still manually re-runnable on tap).
  - Persisted per-day `failed_files.json` so real failure messages survive refreshes and restarts.
  - Bidirectional `mergeWith(...)` merges local and cloud transcript indexes without dropping completed segments or keeping stale `empty_files` entries.
- Added `PrivacyScreenTest` (3 tests) and `AsrOptimizationTest` (4 tests); **39/39** unit tests passing.

### Fixed / Improved
- **Noise Salvage for Long Chunks**: Added `AiTextFilter.extractMeaningfulSpeech(...)` to strip filler/emoji/noise sentences individually rather than discarding an entire 30-minute chunk containing valid short speech.
- **ASR Duration & Retry Robustness**: Fixed bogus small `usage.seconds` values reported on long chunks (falling back to estimated audio duration when `< 20%`), sent proper audio MIME types (`audio/mp4`, `audio/mpeg`, `audio/ogg`), and added backoff retries on HTTP `500/502/503/504`.
- **Thinking-Model Summary Truncation**: Tightened ambient Map chunk size (`18k → 12k`), raised Map/Reduce token budgets (`6000 / 16000`), and added `finish_reason == "length"` detection with automatic retry at `16000` tokens in `LlmApiClient.chat()`.

## [1.4.1] - 2026-12-27
### Added
- **Cumulative Recording Duration Tracking**: Added live **Session Recorded** (`sessionRecordedSec`) and persisted **Total Recorded** (`totalRecordedSec`) counters across `AppStats`, `ServiceSnapshot`, `SecurePrefs`, `RecordingService`, and the main dashboard (plus foreground notification summary). Uses timestamp-based live elapsed math (`FormatUtils.computeLiveElapsedSec` / `computeCumulativeRecordedSec`) with zero extra background wakeups and no double-counting across chunk rotations or call pauses.
- **Standardized Clean UI & Bottom Navigation**: Redesigned `MainActivity` with a crisp 3-tab bottom bar (`录音` / `日志` / `设置`), hero recording card, 2×2 metrics grid, compact navigation rows for Playback & AI, conditional keep-alive alert banner, and unified grouped settings. Standardized `PlaybackActivity` and `AiAssistantActivity` headers, segmented tabs, and concise copy; added show/hide toggles for WebDAV password and ASR/LLM API keys.

### Fixed
- **AI API Key Save Wipe Bug**: Fixed two root causes where AI API keys and switches appeared lost after saving — (1) `MainActivity.readConfigFromUi()` now uses `AppConfig.withMainUiSettings(...)` (`copy`) instead of reconstructing a default `AppConfig`, and (2) `SecurePrefs.cachedConfig` is now a synchronized process-wide cache shared across `MainActivity`, `AiAssistantActivity`, and `RecordingService`.

### Security / Privacy
- Removed hardcoded third-party LLM endpoint/model defaults and sanitized personal sample strings in unit tests.
- Added `HANDOFF.md` to `.gitignore`.

## [1.4.0] - 2026-12-26
### Added
- **Live Transcription Progress Dashboard** (`AutoTranscribeManager` + Progress Tab): Visual progress bar (`Done / Total %`) and per-chunk list clearly distinguishing `Done`, `Running`, `Pending`, and `Failed`. Tap any done chunk to read its full plaintext transcript or jump to playback; tap any pending/failed chunk to transcribe it on demand.
- **Independent Auto-Transcribe Switch** (`asrAutoRun`, default `false`): When both `aiEnabled` and `asrAutoRun` are turned on, newly uploaded recordings automatically trigger background incremental ASR transcription without blocking `RecordingService`.
- **One-Tap Model Discovery on Both APIs** (`ModelDiscoveryClient`): Added **Fetch Models** buttons for both `ASR` (prioritizing speech/ASR models for ambient and call inputs) and `LLM` (prioritizing chat models), querying `GET {base}/models` directly.
- **Direct Plaintext Browser**: Added **All Plaintext** button in Search tab to browse the entire day's chronological transcript directly and tap any line to jump straight into the 24h playback timeline.
- Added `ModelsAndProgressTest` unit tests (28 total tests passing).

## [1.3.0] - 2026-12-26
### Added (Additive & Opt-In, Zero Impact on Existing Recording Flow)
- **On-Device AI Summaries & Dual-Mode Search** (`AiAssistantActivity`, `com.autorecdav.ai.*`), disabled by default behind an independent toggle (`aiEnabled = false`):
  - **Separated API Interfaces**: Independent `ASR` (`/audio/transcriptions`) and `LLM` (`/chat/completions`) endpoints, credentials encrypted with Android Keystore `AES-256-GCM`, and automatic secret redaction for `sk-`/`pk-`/`ghp-` tokens in logs.
  - **Distinct Daily Summaries**: Separates **Call Summaries** (`summary_calls_YYYYMMDD.md`), **24h Ambient Summaries** (`summary_ambient_YYYYMMDD.md`, separating real conversations from background media), and **Daily Overview** (`summary_YYYYMMDD.md`), with optional verified WebDAV upload.
  - **Dual-Mode Search with Timeline Jump**: Instant free local keyword search (`keywordSearch`) and LLM-powered Q&A (`aiSearch`) with timestamp citations; tapping any result jumps straight into `PlaybackActivity` at that exact second.
  - **Full Cloud Interop**: Directly reads and displays `transcript_YYYYMMDD.json` and summary Markdown files already uploaded by external workers (`AutoRecDAV-AI`).
- Added `AiPipelineTest` unit test suite (26 total tests passing).

## [1.2.2] - 2026-12-26
### Fixed / Polished
- Added active-call state detection (`AudioManager.mode`: `MODE_RINGTONE` / `MODE_IN_CALL` / `MODE_IN_COMMUNICATION`) in `RecordingService.onWatchdogTick()` to cleanly finalize the current chunk and pause silently during phone/VoIP calls instead of repeatedly restarting every 20s and creating short silent fragments.
- Automatically resumes ambient recording immediately after the call ends and triggers a delayed SAF call-recording scan to pick up the newly saved call file promptly.
- Added unit test coverage for `shouldPauseForAudioMode` (22 tests passing).

## [1.2.1] - 2026-12-25
### Changed / Optimized
- Added in-memory caching in `SecurePrefs` plus lightweight `loadChunkMinutesFast()` / `loadMinFreeMbAlertFast()` accessors to eliminate repeated per-second / per-10s Android Keystore `AES-GCM` decryption IPC calls.
- Added automatic `Partial WakeLock` renewal in `RecordingService.onWatchdogTick()` so continuous recordings safely run past 24 hours without timeout.
- Adaptive watchdog & notification pacing: relaxes watchdog from `10s` to `20s` and notification refresh from `15s` to `60s` when chunk length ≥ 10 minutes, skipping duplicate notification posts when text is unchanged.

## [1.2.0] - 2026-12-25
### Added
- **Internal Audio + Microphone Dual-Track Mixer** (`InternalAudioMixerRecorder`): Captures device playback audio (`AudioPlaybackCapture` + `MediaProjection`) mixed with microphone PCM16 using soft clipping and hardware AAC-LC (`MediaCodec` + `MediaMuxer`) on Android 10+. Single authorization per foreground service session, with graceful fallback to microphone-only mode.
- **System Call Recording Auto-Import** (`CallRecordingImporter`): Uses persistent Android SAF directory permission (`ACTION_OPEN_DOCUMENT_TREE`, one-time authorization across reboots) to watch OEM call recording directories (e.g., `MIUI/sound_recorder/call_rec`), deduplicate by fingerprint, enqueue as `call_YYYYMMDD_HHmmss.<ext>`, upload/verify/delete automatically, and optionally remove source files.
- **3-Color Timeline Distinction**: Highlights call recordings in purple on the 24-hour NVR timeline alongside green (remote WebDAV) and amber (local pending queue).
- Added unit tests (`MixerAndCallTest`, total 21 tests passing).

## [1.1.0] - 2026-12-25
### Added
- **NVR-Style 24-Hour Playback Timeline** (`DayTimelineView`, `TimelinePlanner`, `PlaybackActivity`): Integrated open-source **AndroidX Media3 ExoPlayer 1.5.1** + `media3-datasource-okhttp` to stream private WebDAV audio directly with Basic Auth.
- Pinch-to-zoom & preset windows (`24h / 6h / 1h / 15m`), inertial scrolling, seamless multi-segment playlist stitching, automatic gap skipping, speed control (`1.0x - 2.0x`), date picker, and merged remote + local queue display.
- Added `WebDavClient.listRecordingsInDir` (`PROPFIND Depth: 1`) and `TimelinePlannerTest`.

## [1.0.1] - 2026-12-25
### Fixed
- Replaced `HttpsURLConnection` reflection workaround with **OkHttp 4.12.0** (Apache-2.0) to eliminate the Android `HttpsURLConnectionImpl` delegate bug where `MKCOL`/`PROPFIND` could be sent as `GET` and return `HTTP 404`.
- Fixed Android 15 (targetSdk 35) Edge-to-Edge status bar and display cutout overlap using `WindowInsetsCompat`.
- Added trailing-slash fallback for `MKCOL`, `PROPFIND` existence re-check, response body preview in error messages, and modal dialog display for self-test results.

## [1.0.0] - 2026-12-25
### Added
- Initial open-source native Kotlin Android application: foreground microphone recording (`AAC/Opus`), seamless timed chunk rotation, isolated `recording/` → `queue/` directories, WebDAV streaming upload, secondary `HEAD`/`PROPFIND` byte-size verification before local deletion, Android Keystore `AES-256-GCM` credential storage, wake lock, call-interruption auto-resume watchdog, boot receiver with Android 14+ notification fallback, redacted runtime log, `install.bat`, and GitHub Actions CI workflow.
