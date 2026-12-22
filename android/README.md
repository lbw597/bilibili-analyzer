# Android offline viewer (M1 starter)

This is an early, offline-only Kotlin/Jetpack Compose client for mobile-report-v1.json. It has no INTERNET permission. The importer uses Android's Storage Access Framework, reads at most 8 MiB, and passes the bytes to the pure Kotlin strict decoder before replacing the in-memory report. The UI provides a report summary, video list, and video detail view. It does not cache imports across process restarts yet and does not include the synthetic report-list API.

## Toolchain

The current development host was checked on 2026-12-21 and has no java, gradle, adb, sdkmanager, or Kotlin compiler command, and no Android SDK directory. No Android SDK or Gradle distribution was downloaded. The project is therefore not compiled or emulator-tested in this change.

The project pins Android Gradle Plugin 8.7.3 and Kotlin/Compose compiler plugin 2.2.10, and targets Gradle 8.9, JDK 17, and Android SDK 35. On an Android Studio machine with SDK 35 installed, open this directory as a Gradle project and run the Android Studio Sync/build/test actions. From a shell after installing Gradle 8.9: gradle --version; gradle wrapper --gradle-version 8.9; ./gradlew.bat :app:testDebugUnitTest :app:assembleDebug.

The first gradle wrapper command creates wrapper scripts and JAR locally. Commit those generated wrapper files only after verifying their Gradle distribution checksum. No app data or report is uploaded; selecting a report grants this app temporary read access to the selected document only.

## M1 boundaries

- Import only one bilibili-analyzer.mobile-report v1 file at a time.
- Enforce 8 MiB, 2000 videos, depth 32, duplicate-key rejection, known keys, and cross-field totals.
- Open outbound video links only after validating the Bilibili HTTPS host and URL pattern.
- A failed parse leaves the current in-memory report unchanged.
- Persistent Room storage, an import history screen, list-response generation, online API, and APK publication remain future work.
