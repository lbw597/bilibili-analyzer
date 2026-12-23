# Android native client status

The Android app is a native-first client for the project's core collection workflow, rather than only an offline report viewer.

## Implemented in source

- Kotlin/Jetpack Compose UI for encrypted SESSDATA entry, QR login, login checks, weekly-series selection, direct aid/BV input, comment strategy selection, background task progress/cancel, searchable/sortable report history, adjacent-issue trends, import/export, per-video details, native insight charts, and within-report rankings for views/comments/danmaku/negative share.
- OkHttp clients pinned to HTTPS api.bilibili.com with bounded timeouts/response sizes, WBI signing, weekly list/video details, login status, comment page adapters and danmaku protobuf segment adapters. Credentials are stored in AndroidKeyStore-backed AES/GCM envelopes in app-private storage; credentials and raw comment text are never placed in WorkManager input or notifications.
- Sequential WorkManager jobs with persisted progress, foreground notification, cancellation and partial reports. Successfully parsed danmaku segments are atomically cached per work UUID/video/cid/segment with CRC32, 4 MiB per-segment and 32 MiB per-work limits; cache hits skip the network. Network/rate-limit failures receive up to three total worker attempts with exponential backoff, and retry attempts do not create duplicate partial history rows. Comment pages still restart from the first page when a process stops mid-video.
- Pure Kotlin comment pager, protobuf danmaku reader, adaptive limiter, dictionary sentiment and per-video statistics/summary builder. Reports use the shared versioned mobile-report JSON contract and are validated on encode/decode. Native insights use v1.1 with at most 160 danmaku timeline buckets per video so 200 videos fit the strict parser node budget; v1.0 reports without insights remain compatible.
- App-private report history uses opaque UUID file keys, a versioned metadata index, checksums and atomic replacement. Import/export uses the Android Storage Access Framework and an 8 MiB limit.

## Remaining desktop feature parity

Optional DeepSeek paid inference, Qwen/BERT/CEmotion/GGUF research pipelines, human annotation experiments, comment-vs-danmaku topic divergence, meme radar, audience overlap, frame capture/MCP prompts, and desktop Markdown/HTML/PNG rendering are not ported. The native token fragments are bounded lexical/ngram counts, not jieba-equivalent keyword extraction. Local period summaries aggregate the latest 20 stored reports, while cross-issue trends compare per-video comments/danmaku and classified negative share; metric rankings use each report's own videos. There is no report-list server API yet. Real-device validation remains.

## Build and validation

The project pins AGP 8.7.3, Kotlin/Compose/serialization plugin 2.2.10, Gradle 8.9, JDK 17 and Android SDK 35. Android CI runs gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug and uploads a debug APK only after success. The Windows development machine has no Java/Gradle/Android SDK; no emulator or physical-device UX test has been performed.

Latest verified baseline Android CI run [51298853623](https://github.com/lbw597/bilibili-analyzer/actions/runs/51298853623) for commit `e360442` passed 92 JVM tests and `assembleDebug`, and uploaded test reports and a debug APK. The current v1.1 insights, history-navigation, issue-comparison, and segment-resume changes are awaiting their own CI run. No emulator or physical-device UX test has been performed.

See the [Android CI workflow](../.github/workflows/android-ci.yml) for the current build result and the [Android port plan](../android-port-plan.md) for remaining parity work.
