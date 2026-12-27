# Neo IPTV

Android IPTV player starter project using Kotlin, AndroidX Media3 (ExoPlayer), OkHttp and Material Components.

## Features
- Xtream Codes API login and live stream list loading
- M3U/M3U8 playlist URL parsing
- HLS playback through Media3 ExoPlayer
- Channel search and local favorites
- GitHub Actions workflow to build a debug APK

## Build on GitHub
1. Create a new GitHub repository.
2. Upload the contents of this folder to the repository root (not the enclosing folder).
3. Push to the `main` branch, or open **Actions → Build Neo IPTV APK → Run workflow**.
4. Open the completed workflow run and download the `Neo-IPTV-debug-apk` artifact.

The APK is at `app/build/outputs/apk/debug/app-debug.apk` inside the artifact.

## Build locally
Requires JDK 17, Android SDK platform 35 and Gradle 8.11.1:

```bash
gradle assembleDebug
```

## Project paths
- `app/src/main/java/com/neoiptv/player/MainActivity.kt` — UI, playlist parsing, Xtream API and playback
- `app/src/main/AndroidManifest.xml` — app declaration and internet permission
- `app/src/main/res/values/styles.xml` — dark theme
- `app/build.gradle.kts` — Android dependencies and app configuration
- `.github/workflows/build-apk.yml` — GitHub APK build workflow

Use only playlists and streams you are authorized to access. Credentials are entered locally in the app and are not sent to this project's developer.
