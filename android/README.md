# Android native client status

The Android app is a native-first client for the project's core collection workflow, rather than only an offline report viewer.

## Implemented in source

- Collection progress is driven by the running WorkManager worker, not a timer: the operation panel and foreground notification report completed/planned videos and current video-information, comment-page, danmaku-segment, analysis-pass and report-save stages. Stage percentages use observed pages, segments and analysis passes; full comment collection stays indeterminate until Bilibili supplies a total. The task-wide progress combines completed videos with the current stage estimate. An ETA appears after five seconds of determinate progress and linearly extrapolates the remaining time from observed progress; it is an estimate. WorkManager progress writes are throttled at stage/percentage milestones and five-second intervals during long collection runs.

- Bilibili-native visual system for the Android client: pink primary actions, blue data accents, teal success, explicit light/dark color roles, compact chart illustrations and icon-plus-label bottom navigation. The analysis workspace places its source picker with the loaded preview, keeps collection controls in progressive disclosure and anchors the primary action above navigation. Report metrics use a 2×2 phone grid and one selectable ranking surface. Login uses a scan-first bottom sheet while manual SESSDATA stays folded until requested. Tokens and page rules are in `design-system/bilibili-analyzer/`.
- Kotlin/Jetpack Compose UI for a WebView-based Bilibili passport login entry, QR login fallback, advanced manual SESSDATA setup, login checks, weekly-series selection, direct aid/BV input, comment strategy and 20/50/100-page sampling budgets, background task progress/cancel, searchable/sortable report history, adjacent-issue trends, import/export, per-video details, native insight charts, and within-report rankings for views/comments/danmaku/negative share. The passport WebView rendered its login controls through two consecutive close-and-reopen cycles on the OnePlus PJZ110; account, captcha, and password submission in the WebView remain unverified, while real QR login passed.
- OkHttp clients pinned to HTTPS api.bilibili.com with bounded timeouts/response sizes, WBI signing, weekly list/video details, login status, comment page adapters and danmaku protobuf segment adapters. Credentials are stored in AndroidKeyStore-backed AES/GCM envelopes in app-private storage; credentials and raw comment text are never placed in WorkManager input or notifications.
- Sequential WorkManager jobs with persisted progress, foreground notification, cancellation and partial reports. Successfully parsed danmaku segments are atomically cached per work UUID/video/cid/segment with CRC32, 4 MiB per-segment and 32 MiB per-work limits; cache hits skip the network. Network/rate-limit failures receive up to three total worker attempts with exponential backoff. Comment-page checkpoint recovery and explicit-cancel cleanup are implemented. A completed report uses stable Work UUID report/run identities; a restarted Worker validates and returns an already-stored complete report before collection. Report-store lookup failures retry up to three Worker attempts while preserving collection checkpoints. A partial report saved before a later completed report may remain as a separate history snapshot.
- Pure Kotlin comment pager, protobuf danmaku reader, adaptive limiter, dictionary sentiment and per-video statistics/summary builder. Reports use the shared versioned mobile-report JSON contract and are validated on encode/decode. Native insights use v1.1 with at most 160 danmaku timeline buckets per video so 200 videos fit the strict parser node budget; v1.0 reports without insights remain compatible.
- App-private report history uses opaque UUID file keys, a versioned metadata index, checksums and atomic replacement. Import/export uses the Android Storage Access Framework and an 8 MiB limit.

## Remaining desktop feature parity

Optional DeepSeek paid inference, Qwen/BERT/CEmotion/GGUF research pipelines, human annotation experiments, comment-vs-danmaku topic divergence, meme radar, audience overlap, frame capture/MCP prompts, and desktop Markdown/HTML/PNG rendering are not ported. The native token fragments are bounded lexical/ngram counts, not jieba-equivalent keyword extraction. Local period summaries aggregate the latest 20 stored reports, while cross-issue trends compare per-video comments/danmaku and classified negative share; metric rankings use each report's own videos. There is no report-list server API yet. Core workflows passed real-device validation; full unbounded collection and WebView account, captcha, and password submission remain unverified.

## Build and validation

The project pins AGP 8.7.3, Kotlin/Compose/serialization plugin 2.2.10, Gradle 8.9, JDK 17 and Android SDK 35. The Gradle 8.9 wrapper is included. From this directory, set `JAVA_HOME` to JDK 17 and run `.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug` on Windows, or `./gradlew` with the same tasks on other platforms. Android CI uploads a debug APK only after successful tests and assembly. A version tag matching Android `versionName` also runs the signed Release build and uploads APK/AAB files to GitHub Releases.

The Windows machine now has Android Studio 2026.2.3, JDK 17 and Android SDK 35. In Android Studio, choose JDK 17 under Settings > Build, Execution, Deployment > Build Tools > Gradle > Gradle JDK. Its bundled JBR 25.0.4.1 fails the current Kotlin tooling with `IllegalArgumentException: 25.0.4.1`; use JDK 17 for Gradle.

Verified Android CI run [51365194693](https://github.com/lbw597/bilibili-analyzer/actions/runs/51365194693) for commit `06d55d7` passed 134 JVM tests and `assembleDebug`; it uploaded the debug APK and test reports. The final local Gradle 8.9/JDK 17 run passed 21 suites and 147 tests with zero failures, errors, or skips. Signed Release APK and AAB artifacts were built after the QR host allowlist, WebView lifecycle, report safe-area, and Gradle gate changes; APK v2 signature verification and `jarsigner -verify` for the AAB passed, and the APK manifest reports `debuggable=false`. On a OnePlus PJZ110 running Android 16/API 36, real QR login succeeded and in-app `checkLogin` reported a valid session. After force-stopping and restarting the app, the encrypted session was restored and online `checkLogin` still reported valid. The passport WebView rendered its login controls through two consecutive close-and-reopen cycles; no account, captcha, or password was submitted. The app loaded weekly issue 404 with 50 videos, and both direct aid and BV input loaded successfully. Real-device MAXIMIZED and TIME runs, each configured for one video and a 20-page budget, both generated partial-sample reports: MAXIMIZED collected 772 comments and 15,155 danmaku; TIME collected 395 comments and 15,175 danmaku. SAF report export, idempotent reimport of the same file, synthetic JSON import, a no-result history search, both sort orders, and delete confirmation all passed on device. A full unbounded collection has not been started on the device; the full collection path is covered by unit tests.

The final signed APK was installed on the OnePlus device after the latest input-validation fix. Invalid BV input (`BV`) and invalid aid input (`0`) each showed a specific format error in the idle operation status, and a follow-up login check still reported the saved session as valid.

For the native GUI refinement, local Gradle tests passed 21 suites / 147 tests with zero failures, errors or skips. The signed release APK passed `apksigner` v2 verification and reports `debuggable=false`; `jarsigner -verify` accepted the AAB, with the expected warning that this locally signed certificate is self-signed. The same signed APK installed over the existing package in an Android 37 emulator without removing app data. The redesigned analysis workspace, empty report library, v1.1 example report import, 2×2 report metrics, selectable ranking, video insights and restored danmaku peak details were exercised there. Light and dark appearances and 1.35× system font scale were checked; the manual session sheet retained its scan, web, check and save controls. No real account or session was entered in this emulator run, and no physical phone was connected for this pass. The synthetic report and temporary Downloads copy were removed after the check; the emulator font scale is back at 1.0 and night mode is set to light.

The repository publishes original project source under [Apache License 2.0](../LICENSE). Android SDK, Gradle plugins, Compose, OkHttp, ZXing and other runtime dependencies remain under their respective third-party licenses and are not relicensed by this project license.

## GitHub signed Release

Release tags build a signed APK for sideloading and a signed AAB for store distribution. The workflow requires the four Actions Secrets below and verifies both signatures before publishing. The tag must equal `v` + `versionName` from `app/build.gradle.kts`; current Android version is `v0.1.0-alpha02` (version code 2).

| GitHub Actions Secret | Contents |
| --- | --- |
| `ANDROID_RELEASE_KEYSTORE_BASE64` | Base64 bytes of the existing `bilibili-analyzer-release.jks` |
| `ANDROID_RELEASE_STORE_PASSWORD` | Existing keystore password |
| `ANDROID_RELEASE_KEY_ALIAS` | Existing `bilibili-analyzer-release` key alias |
| `ANDROID_RELEASE_KEY_PASSWORD` | Existing private-key password |

The workflow pins the current Android signing certificate SHA-256 fingerprint (`a6f7dea7f8d867b6d57c5e47b6f59103b8f129ab990a1dc7289b85d99e526420`) and stops a Release unless both the APK and AAB use this same key.

From the repository root, run `gh auth status`, then `./android/sync-release-secrets.ps1` in PowerShell. The script reads the ignored `.env.release`, resolves the JKS file and feeds each value to GitHub CLI through standard input. It does not print any secret values. Confirm the four names appear with `gh secret list --repo lbw597/bilibili-analyzer`; GitHub never returns secret values.

The Release runner reconstructs the JKS under its temporary directory, builds and signs APK/AAB, verifies the APK v2 signature and bundle signature, then uploads both and `SHA256SUMS.txt`. GitHub Release also receives the source archive. Keep the existing JKS/key alias for every Android update and back up the key and credentials separately from the checkout. See [RELEASE.md](../RELEASE.md) for release checks and downloads.

## Local signed Release APK and AAB

Run these commands from `android/` in PowerShell with JDK 17 and Android SDK Build Tools 35.0.0 installed. Reuse the existing release keystore for every update. Only for a first release with no existing signing key, generate one interactively; `keytool` will prompt for the passwords and certificate details:

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair -v -keystore .\bilibili-analyzer-release.jks -alias bilibili-analyzer-release -keyalg RSA -keysize 4096 -validity 10000
```

Create the local `android/.env.release` with one literal `NAME=value` assignment per line, without `export` or surrounding quotes. It must define all four variables below. Keep passwords out of command history and build logs.

| Variable | Value to store locally |
| --- | --- |
| `ANDROID_RELEASE_STORE_FILE` | Absolute path to the release keystore |
| `ANDROID_RELEASE_STORE_PASSWORD` | Keystore password |
| `ANDROID_RELEASE_KEY_ALIAS` | Alias of the existing signing key |
| `ANDROID_RELEASE_KEY_PASSWORD` | Signing-key password |

Load the file into the current PowerShell process and build both release formats after the JVM tests pass. The loader does not print values:

```powershell
Get-Content -LiteralPath .\.env.release | ForEach-Object {
    if ($_ -match '^(ANDROID_RELEASE_(?:STORE_FILE|STORE_PASSWORD|KEY_ALIAS|KEY_PASSWORD))=(.*)$') {
        [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process')
    } elseif ($_ -notmatch '^\s*(#.*)?$') {
        throw 'Invalid release environment entry; use literal NAME=value lines.'
    }
}
.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease
if ($LASTEXITCODE -ne 0) { throw 'Release build failed.' }
```

The signed outputs are `android/app/build/outputs/apk/release/app-release.apk` and `android/app/build/outputs/bundle/release/app-release.aab`, relative to the repository root. Verify the APK signature before distributing it:

```powershell
$releaseSdk = if ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } elseif ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:LOCALAPPDATA 'Android\Sdk' }
& (Join-Path $releaseSdk 'build-tools\35.0.0\apksigner.bat') verify --verbose --print-certs .\app\build\outputs\apk\release\app-release.apk
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
& "$env:JAVA_HOME\bin\jarsigner.exe" -verify .\app\build\outputs\bundle\release\app-release.aab
if ($LASTEXITCODE -ne 0) { throw 'AAB signature verification failed.' }
```

The repository ignores `*.jks`, `*.keystore`, `*.p12`, and `.env.release`; never force-add or commit them. Back up the keystore, its alias, and both passwords in a private, access-controlled location separate from the working copy before publishing. Keep this signing identity for future updates: losing the key or passwords can prevent updating APKs already installed under this identity.

See the [Android CI workflow](../.github/workflows/android-ci.yml) for the current build result and the [Android port plan](../android-port-plan.md) for remaining parity work.
