# Android native client status

The Android app is a native-first client for the project's core collection workflow, rather than only an offline report viewer.

## Implemented in source

- Kotlin/Jetpack Compose UI for encrypted SESSDATA entry, QR login, login checks, weekly-series selection, direct aid/BV input, comment strategy selection, background task progress/cancel, searchable/sortable report history, adjacent-issue trends, import/export, per-video details, native insight charts, and within-report rankings for views/comments/danmaku/negative share.
- OkHttp clients pinned to HTTPS api.bilibili.com with bounded timeouts/response sizes, WBI signing, weekly list/video details, login status, comment page adapters and danmaku protobuf segment adapters. Credentials are stored in AndroidKeyStore-backed AES/GCM envelopes in app-private storage; credentials and raw comment text are never placed in WorkManager input or notifications.
- Sequential WorkManager jobs with persisted progress, foreground notification, cancellation and partial reports. Successfully parsed danmaku segments are atomically cached per work UUID/video/cid/segment with CRC32, 4 MiB per-segment and 32 MiB per-work limits; cache hits skip the network. Network/rate-limit failures receive up to three total worker attempts with exponential backoff. Comment-page checkpoint recovery and explicit-cancel cleanup are implemented. A completed report uses stable Work UUID report/run identities; a restarted Worker validates and returns an already-stored complete report before collection. Report-store lookup failures retry up to three Worker attempts while preserving collection checkpoints. A partial report saved before a later completed report may remain as a separate history snapshot.
- Pure Kotlin comment pager, protobuf danmaku reader, adaptive limiter, dictionary sentiment and per-video statistics/summary builder. Reports use the shared versioned mobile-report JSON contract and are validated on encode/decode. Native insights use v1.1 with at most 160 danmaku timeline buckets per video so 200 videos fit the strict parser node budget; v1.0 reports without insights remain compatible.
- App-private report history uses opaque UUID file keys, a versioned metadata index, checksums and atomic replacement. Import/export uses the Android Storage Access Framework and an 8 MiB limit.

## Remaining desktop feature parity

Optional DeepSeek paid inference, Qwen/BERT/CEmotion/GGUF research pipelines, human annotation experiments, comment-vs-danmaku topic divergence, meme radar, audience overlap, frame capture/MCP prompts, and desktop Markdown/HTML/PNG rendering are not ported. The native token fragments are bounded lexical/ngram counts, not jieba-equivalent keyword extraction. Local period summaries aggregate the latest 20 stored reports, while cross-issue trends compare per-video comments/danmaku and classified negative share; metric rankings use each report's own videos. There is no report-list server API yet. Real-device validation remains.

## Build and validation

The project pins AGP 8.7.3, Kotlin/Compose/serialization plugin 2.2.10, Gradle 8.9, JDK 17 and Android SDK 35. The Gradle 8.9 wrapper is included. From this directory, set `JAVA_HOME` to JDK 17 and run `.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug` on Windows, or `./gradlew` with the same tasks on other platforms. Android CI uploads a debug APK only after successful tests and assembly.

The Windows machine now has Android Studio 2026.2.3, JDK 17 and Android SDK 35. In Android Studio, choose JDK 17 under Settings > Build, Execution, Deployment > Build Tools > Gradle > Gradle JDK. Its bundled JBR 25.0.4.1 fails the current Kotlin tooling with `IllegalArgumentException: 25.0.4.1`; use JDK 17 for Gradle.

Verified Android CI run [51365194693](https://github.com/lbw597/bilibili-analyzer/actions/runs/51365194693) for commit `06d55d7` passed 134 JVM tests and `assembleDebug`; it uploaded the debug APK and test reports. The latest source, including completed-report retry idempotency, passed the full local Gradle 8.9 wrapper build with JDK 17: 20 suites, 139 tests, zero failures, errors, or skips, and `assembleDebug` succeeded. The latest source is awaiting its own remote CI result. The final APK installed and launched successfully on the `Medium_Phone_API_37.0` emulator; the activity was foregrounded and the exported UI hierarchy contained exactly one QR-login button. Physical-device UX and live QR login remain unverified.

See the [Android CI workflow](../.github/workflows/android-ci.yml) for the current build result and the [Android port plan](../android-port-plan.md) for remaining parity work.
