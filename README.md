<div align="center">

![DriveMount](docs/banner.png)

<img src="docs/icon.png" width="96" alt="DriveMount icon" />

# DriveMount

**Every cloud you own, in one fast and private Android app.**
Browse, stream, sync and encrypt files across Google Drive, MEGA, pCloud, Terabox and many more, powered by the [rclone](https://rclone.org) engine.

![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84?logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)
![Engine](https://img.shields.io/badge/engine-rclone-1E88E5)
![Build](https://img.shields.io/badge/build-GitHub%20Actions-2088FF?logo=githubactions&logoColor=white)

</div>

---

## Why DriveMount

One app replaces a pile of cloud apps. Add your accounts once, then upload, copy, sync, stream and search all of them the same way. Everything heavy runs in the background, nothing is uploaded twice, and every video gets a thumbnail and a seek bar preview.

## Features

### Clouds and files
- **Many clouds, one place**: Google Drive, MEGA, pCloud, Terabox (our own backend), TeraPlay, S3-compatible, OneDrive, Dropbox, WebDAV, SFTP/FTP and more through rclone
- **Full file browser**: folders, rename, delete, copy, cut and paste, sort, grid and list views, real thumbnails for photos, videos, music and APKs
- **Files app integration**: your clouds show up in the system Files app
- **Global search**: a local index searches every cloud, even offline
- **Offline copies**: pin files or folders to keep them on the phone
- **Library tabs**: Photos, Videos, Music, Docs, APKs and Favorites built from all your clouds

### Fast, smart transfers
- **Background queue** with pause, resume, cancel and automatic retry when the network drops
- **Auto Skip**: if the cloud already has a file with the same name and size, it is skipped at once, with no copy, no thumbnail work and no upload. A banner (and notification) shows its thumbnail, name and size, with a small **Upload anyway** button
- **Same experience everywhere**: *Upload files*, *Copy* and *Sync* all turn folders into per-file transfers, so every file appears in the Transfers tab and shows in the cloud folder in grey, turning to colour as it uploads
- **Adjustable parallelism**: choose 1 to 8 files at once; changes apply immediately, even mid-queue
- **Multi-thread streams** for big files, tuned per provider
- **Sync profiles**: Copy, Mirror or Move, on a schedule
- **Guaranteed previews**: every uploaded video gets a thumbnail and a seek-sheet. Anything missed during upload is rebuilt in the background by streaming from the cloud, with retries and time limits so nothing hangs

### Player
- Instant streaming through a local server, no full download needed
- Playlists, subtitles, audio tracks, playback speed, gestures, Picture-in-Picture, resume where you left off
- Seek-bar thumbnails from the cloud-side seek-sheet
- BitChord-style now-playing screen for music

### Privacy and security
- **Encrypted vaults** (rclone crypt) on any cloud or on the phone, with a recovery code
- **App lock** with biometrics, plus an authenticator (TOTP) gate
- **Three-factor encrypted backup** of all your connections
- Saved logins are encrypted on the device

### Galaxy Drive
- Combine several clouds into one big drive, replicate files across platforms, see replica badges per file, 30-day trash and an import wizard

### Look and feel
- Liquid-glass navigation, Material colour palettes, custom icon styles and a clean English-only interface

## Build the APK

1. Download the source ZIP and extract it.
2. Upload **everything** inside (`.github`, `app`, `engine`, `build.gradle.kts`, ...) to the root of a GitHub repository (branch `main`).
3. Open the **Actions** tab. The *Build DriveMount APK* workflow starts by itself (or press **Run workflow**).
4. When it finishes, download **DriveMount-debug-apk** from the run's **Artifacts**.

The first build takes 20 to 40 minutes while rclone compiles; later builds are much faster thanks to caching.

## Project layout

| Path | What it is |
| --- | --- |
| `app/` | Kotlin and Jetpack Compose app |
| `engine/rclone-master.zip` | Trimmed rclone source (only the packages we use) |
| `engine/terabox`, `engine/dmstream` | Our own rclone backend and stream server (Go) |
| `.github/workflows/build.yml` | APK build pipeline |
| `docs/DEV_LOG.md` | Step-by-step development log |
| `SIZE_BUDGET.md` | Source size rules (the whole source ZIP must stay at or under 30 MB) |

## Contributing

Keep the whole source ZIP at or under 30 MB (`bash tools/check-size.sh`), and keep every user-visible string in English.

---

<div align="center">

Made with care for people who live in more than one cloud.

</div>
