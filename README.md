# Blackhole

A local batch video compressor for Android 10–16 (ARM64 and x86-64). Built with Material 3, Kotlin and FFmpeg. The app does not request internet access or broad storage access.

## Install

Open [Android APK builds](https://github.com/sameert89/blackhole/actions/workflows/android.yml), choose a successful run that includes the Android 16 test and APK artifact, and download **Blackhole-debug** while signed in. Extract the archive and open **Blackhole.apk**. CI uses ephemeral debug keys. Android may require uninstalling an earlier debug build before installing another.

## Compress a batch

1. Open **Compress** and select videos. Tap a thumbnail for playback. The screen shows approximate output sizes for individual videos and the selection.
2. Choose **Presets** for fixed settings or **Custom** to edit a copy of a preset. Custom controls include the size ceiling, quality, bitrate and codec. Estimates for CRF depend heavily on content.
3. Leave **Replace originals** off to save new MP4s to **Movies/Blackhole**. Turning it on requires confirmation each time. Read the replacement section below.
4. Start compression. Open **Queue** for progress and the estimated finish time. Switch to **Compress** to add more videos with different settings. Each queued item keeps its own settings. You can remove a waiting video without stopping the rest.
5. Tap an output thumbnail to play it or use **Share**. Clearing history only removes entries from the app.

### Parallel encoding and battery

In **Settings**, choose one to three simultaneous videos. One is the default. Extra jobs can be slower on a phone with limited encoder capacity. Battery Saver restricts new starts to a single slot while ongoing jobs finish. For longer batches, follow the link in Settings to the Android app info screen, then choose the unrestricted battery option if available.

Queue estimates use observed processing speeds and the number of available slots. They can change after a retry, when switching codecs, or if the phone gets hot. CPU is the app process time divided by elapsed time across all available cores. Memory is proportional set size in MiB.

### Replace originals

Only opt in for videos you are willing to lose. Replacement requires a writable, seekable MP4 with a known size. Blackhole saves a separate copy for unsupported inputs. It checks a temporary backup in **Movies/Blackhole/Backups** before writing and verifies the replacement with SHA-256 before removing the backup. An interrupted write can leave a backup there. If that happens, recover it before deleting the backup. Allow enough free space for the original backup and encoded file for every concurrent job. Keep separate backups of important videos.

### Presets

| Preset | Video | Short edge | Audio | Per-file ceiling |
| --- | --- | --- | --- | --- |
| Balanced | AVC, medium | 1080 | AAC 128 kb/s | None |
| YouTube | AVC, high | 2160 | AAC 192 kb/s | None |
| Archival | HEVC software, CRF 16 | Original | AAC 256 kb/s | None |
| WhatsApp | AVC, up to 30 fps | 720 | AAC 96 kb/s | 16 MB |
| Discord | AVC, up to 30 fps | 720 | AAC 96 kb/s | 10 MB |

These are editable starting points. MB means 1,000,000 bytes. A ceiling reserves muxing overhead and audio, reduces resolution for tight budgets, and allows up to three size retries. The app checks actual bytes before publishing to **Movies/Blackhole**. Some short videos finish well below the ceiling. If the budget is impossible, increase it or mute the audio.

Hardware-first encoding uses Android MediaCodec with a bitrate derived from resolution, frame rate, codec and quality. A failed encode retries with x264 or x265. For constant quality, enable software encoding and clear both numeric targets. A lower CRF generally keeps more detail. Custom bitrate and size modes override CRF. CRC32 is an optional checksum computed when saving the output.

## Limits

- MP4, 8-bit video, first video track and optional first audio track. No subtitle transfer or HDR preservation guarantee. Archival is lossy. Keep originals.
- Encoding can increase file size. Allow space for a temporary output plus a saved copy. Device encoders, thermal limits and input formats affect speed.
- The foreground service can continue while the UI is closed. Queue state lives in memory and does not survive process death or system time limits.

## Development

Use JDK 17, Gradle 8.13 and Android SDK 36. Run `gradle :app:testDebugUnitTest :app:assembleDebug`. Run `gradle :app:connectedDebugAndroidTest` with an Android 16 emulator to test a concurrent batch, a late addition and replacement through MediaStore. The workflow also checks the APK signature and 16 KB ZIP alignment.

The native dependency is [FFmpegKit Min GPL](https://github.com/ffmpegkit-maintained/ffmpeg) 8.1.7 with x264 and x265. Review its GPLv3 license and corresponding source requirements before redistributing builds.
