# Android native client status

The Android app is a native-first client for the project's core collection workflow, rather than only an offline report viewer.

## Implemented in source

- Kotlin/Jetpack Compose UI for encrypted SESSDATA entry, login checks, weekly-series selection, direct aid/BV input, comment strategy selection, background task progress/cancel, report history/import/export, and per-video report details.
- OkHttp clients pinned to HTTPS api.bilibili.com with bounded timeouts/response sizes, WBI signing, weekly list/video details, login status, comment page adapters and danmaku protobuf segment adapters. Credentials are stored in AndroidKeyStore-backed AES/GCM envelopes in app-private storage; credentials and raw comment text are never placed in WorkManager input or notifications.
- Sequential WorkManager jobs with persisted progress, foreground notification, cancellation and a saved partial report when a later video fails. Comment-page requests apply classified transport/412/403 backoff; a danmaku transport error stops the job and saves completed videos. Current resume granularity is at the job/video level; a process death during one video's page/segment collection causes that video to be collected again.
- Pure Kotlin comment pager, protobuf danmaku reader, adaptive limiter, dictionary sentiment and per-video statistics/summary builder. Reports use the shared versioned mobile-report-v1 JSON contract and are validated on encode/decode.
- App-private report history uses opaque UUID file keys, a versioned metadata index, checksums and atomic replacement. Import/export uses the Android Storage Access Framework and an 8 MiB limit.

## Remaining desktop feature parity

Optional DeepSeek paid inference, Qwen/BERT/CEmotion/GGUF research pipelines, human annotation experiments, frame capture/MCP prompts, desktop HTML rendering and cross-week meme/owner comparison are not ported yet. QR login is also not ported; users currently enter SESSDATA manually or import a report. The report-list API/sample remains separate from local report history.

## Build and validation

The project pins AGP 8.7.3, Kotlin/Compose/serialization plugin 2.2.10, Gradle 8.9, JDK 17 and Android SDK 35. Android CI runs gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug and uploads a debug APK only after success. The Windows development machine has no Java/Gradle/Android SDK; no emulator or physical-device UX test has been performed.

Current CI status (2026-12-22): the baseline Android run exposed Kotlin source errors, which were fixed in later commits. The latest run [51090944598](https://github.com/lbw597/bilibili-analyzer/actions/runs/51090944598) failed before compilation because Maven Central returned HTTP 429 while resolving dependencies. The workflow now retries only 429/Too Many Requests failures up to three times with bounded waits; the next push must verify the complete JVM test and debug APK build. The separate Python suite passed 374 tests with one existing Matplotlib warning; it does not validate Android. No emulator or physical-device UX test has been performed.

See the [Android CI workflow](../.github/workflows/android-ci.yml) for the current build result and the [Android port plan](../android-port-plan.md) for remaining parity work.
