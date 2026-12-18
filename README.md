# StreamDroplet

On-device Android video and audio downloader powered by `yt-dlp` and `FFmpeg`. Share a link from any app or paste URLs directly to download video, audio, playlists, and channels straight to your Android Movies and Music folders.

<p align="center">
  <a href="https://github.com/YinXuanYX/StreamDropMobile/releases/latest/download/StreamDroplet-arm64-v8a.apk">
    <img src="https://img.shields.io/badge/Download%20APK-Android%2010%2B%20(arm64)-2ea44f?style=for-the-badge&logo=android&logoColor=white" alt="Direct download StreamDroplet APK for Android 10+">
  </a>
  <a href="https://github.com/YinXuanYX/StreamDropMobile/releases/latest">
    <img src="https://img.shields.io/github/v/release/YinXuanYX/StreamDropMobile?display_name=tag&label=Release&style=for-the-badge" alt="Latest GitHub release">
  </a>
  <a href="https://github.com/YinXuanYX/StreamDropMobile/actions/workflows/ci.yml">
    <img src="https://img.shields.io/github/actions/workflow/status/YinXuanYX/StreamDropMobile/ci.yml?branch=main&label=CI&style=for-the-badge" alt="CI status">
  </a>
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-GPLv3-blue?style=for-the-badge" alt="GPL-3.0 license">
  </a>
</p>

## Download and install

Tap below to download the signed APK straight to your phone.

- **[Download StreamDroplet APK (Android 10+, arm64-v8a, ~83 MB)](https://github.com/YinXuanYX/StreamDropMobile/releases/latest/download/StreamDroplet-arm64-v8a.apk).** Recommended for most modern Android phones.
- **[Download Universal APK (all ABIs, ~221 MB)](https://github.com/YinXuanYX/StreamDropMobile/releases/latest/download/StreamDroplet-universal.apk).** For older 32-bit ARM, x86, or x86_64 devices.
- **[All releases and SHA-256 checksums](https://github.com/YinXuanYX/StreamDropMobile/releases/latest)**

**Install on Android 10 (API 29) or newer**

1. Tap the download link above on your phone.
2. Open the downloaded `.apk` from your browser downloads or file manager.
3. Allow **Install unknown apps** when Android prompts you.
4. Open StreamDroplet, or tap **Share** in YouTube, TikTok, SoundCloud, or your browser and choose **StreamDroplet**.

> [!NOTE]
> The APK bundles an embedded Python runtime, `yt-dlp`, and `FFmpeg` so extraction and muxing happen locally on your phone with no external server. That is why the `arm64-v8a` APK is ~83 MB and the `universal` APK (containing all CPU ABIs) is ~221 MB.

## Screenshots

| Video quality picker | Audio extraction | Playlist batch review | Engine and defaults |
| :---: | :---: | :---: | :---: |
| <img src="docs/screenshots/download-sheet.png" width="210" alt="Video download sheet showing format and resolution choices"> | <img src="docs/screenshots/audio-sheet.png" width="210" alt="Audio download sheet showing original audio and format choices"> | <img src="docs/screenshots/playlist-review.png" width="210" alt="Playlist review screen with item checkboxes and batch download button"> | <img src="docs/screenshots/settings.png" width="210" alt="Settings screen with yt-dlp engine update, rollback, and download defaults"> |

## Features

- **Share sheet and paste input.** Share links straight from other apps into a compact download sheet, or paste single URLs, multi-line link lists, and playlists on the Home screen.
- **1,700+ sites on device.** Uses bundled `youtubedl-android` (`yt-dlp` + `FFmpeg`) directly on the phone, paired with a fast YouTube InnerTube extractor and parallel chunked downloader that falls back to `yt-dlp` automatically.
- **Video and audio formats.** Supports `MP4`, `MKV`, and `WebM` video alongside `M4A`, `MP3`, `Opus`, `FLAC`, and `WAV` audio, with automatic no-re-encode recommendations and cover art or metadata embedding.
- **Playlist and batch review.** Loads playlists in pages, lets you select or deselect individual items, applies one format and quality across the batch, and flags duplicates already in the queue.
- **Background download queue.** Persists jobs in Room, runs inside a foreground service with live progress and cancel notifications, recovers incomplete work after process death, and supports Wi-Fi-only pause and resume.
- **MediaStore library with batch delete.** Saves videos to `Movies/StreamDroplet` and audio to `Music/StreamDroplet` so Gallery and music players index them automatically. Filter by video or audio, search by title or uploader, open or share files, and tap-and-hold any item to select and delete multiple files at once.
- **In-app engine updates and rollback.** Check for new upstream `yt-dlp` builds from Settings, apply updates on device, and switch back to the previous working version in one tap if an upstream change breaks a site.
- **Optional YouTube sign-in.** Sign in through an in-app WebView when a video requires an account or age verification. Session cookies stay encrypted at rest with Android Keystore.
- **Material 3 theming.** Supports light, dark, and system themes.

## Architecture

StreamDroplet is split into two Gradle modules.

- `domain/` is a pure JVM Kotlin module with no Android dependencies. It handles URL parsing (`Links.kt`), format selection (`FormatSelector.kt`), `yt-dlp` command assembly (`Argv.kt`), failure classification (`Failures.kt`), progress parsing (`Progress.kt`), and playlist or link review state machines.
- `app/` is the Jetpack Compose Android application (`minSdk 29`, `targetSdk 36`).
  - `data/` holds the Room database, DAOs, schema exports, and DataStore preferences.
  - `engine/` wraps `youtubedl-android`, the fast YouTube extractor, chunked HTTP downloader, extraction cache, process reaper, and `yt-dlp` updater with rollback.
  - `queue/` manages the foreground `DownloadService`, WorkManager kick worker, network monitor, queue rules, and notifications.
  - `signin/` encrypts and exports optional YouTube WebView cookies via Android Keystore.
  - `storage/` publishes finished media into Android `MediaStore` and handles single and batch deletion.
  - `ui/` implements Home, Download Sheet, Link and Playlist Review, Downloads, Library, and Settings in Compose Material 3.

## Build from source

**Prerequisites**

- JDK 17 or newer
- Android SDK with platform 36 (`compileSdk = 36`, `targetSdk = 36`)
- `ANDROID_HOME` set to your Android SDK directory (or `sdk.dir` in `local.properties`)

**Run tests and build debug APKs**

```bash
./gradlew :domain:test :app:testDebugUnitTest :app:assembleDebug
```

Debug APKs are written to `app/build/outputs/apk/debug/`.

**Build signed release APKs**

Release signing reads credentials from either environment variables (`SIGNING_KEYSTORE_PATH`, `SIGNING_KEYSTORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`) or a gitignored `keystore.properties` file at the repository root.

```properties
storeFile=/path/to/release.jks
storePassword=your-store-password
keyAlias=your-key-alias
keyPassword=your-key-password
```

Then build the signed split and universal APKs.

```bash
./gradlew :app:assembleRelease
```

Signed APKs are written to `app/build/outputs/apk/release/`. Without signing credentials, `:app:assembleRelease` still succeeds and produces unsigned APKs.

## Permissions

- `INTERNET` and `ACCESS_NETWORK_STATE` to fetch media metadata, download streams, check `yt-dlp` updates, and enforce the Wi-Fi-only setting.
- `FOREGROUND_SERVICE` and `FOREGROUND_SERVICE_DATA_SYNC` to keep active downloads running when you leave the app.
- `POST_NOTIFICATIONS` to show active download progress, inline cancel buttons, and completion status.

StreamDroplet writes saved media through Android `MediaStore` and does not request broad filesystem permissions.

## Third-party software

- [yt-dlp](https://github.com/yt-dlp/yt-dlp) (Unlicense)
- [youtubedl-android](https://github.com/junkfood02/youtubedl-android) (GPL-3.0)
- [FFmpeg](https://ffmpeg.org/) (LGPL / GPL)
- Bundled fonts (Outfit, Plus Jakarta Sans, JetBrains Mono) under the SIL Open Font License 1.1; see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md).

## License

StreamDroplet is licensed under the [GNU General Public License v3.0](LICENSE).
