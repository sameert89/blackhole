# Blackhole

A local batch video compressor for Android 10–16 (ARM64 and x86-64). Built with Material 3, Kotlin and FFmpeg. Encoding runs on the phone. The app requests network access for SMB shares and uses the Android picker for local files.

## Install

Open [Android APK builds](https://github.com/sameert89/blackhole/actions/workflows/android.yml), choose a successful run that includes the Android 16 test and APK artifact, and download **Blackhole-debug** while signed in. Extract the archive and open **Blackhole.apk**. CI uses ephemeral debug keys. Android may require uninstalling an earlier debug build before installing another.

## Compress a batch

1. Open **Compress** and select videos. Tap a thumbnail for playback. The screen shows approximate output sizes for individual videos and the selection.
2. Choose **Presets** for fixed settings or **Custom** to edit a copy of a preset. Custom controls include the size ceiling, quality, bitrate and codec. Estimates for CRF depend heavily on content.
3. In **Output**, choose a destination folder and filename pattern. The default is **Movies/Blackhole** and `{name}_BH.mp4`. You can combine `{name}`, `{codec}` and `{preset}`. The app remembers these choices for new jobs. Leave **Replace originals** off to save new MP4s. Turning it on requires confirmation each time. Read the replacement section below.
4. Start compression. Open **Queue** for progress and the estimated finish time. Switch to **Compress** to add more videos with different settings. Each queued item keeps its own settings. You can remove a waiting video without stopping the rest.
5. Tap an output thumbnail to play it or use **Share**. Clearing history only removes entries from the app.

## Network storage

1. Open **Compress → Browse SMB shares**. Enter a path such as `smb://192.168.1.20/Videos` or `smb://nas:445/Videos/Trips`, your username, password and optional domain. Connect on a trusted LAN or VPN. The server must support authenticated SMB 2 or 3 with signing. Turn on **Require SMB 3 encryption** to require encrypted transfers. The default requires signing but does not require encryption.
2. Tap **Connect and save**. Blackhole stores the connection details encrypted with an Android Keystore key. The trash icon forgets that connection. A saved share opens at its root. Search filters the current directory. Selections survive navigation between folders.
3. Select videos, add them, and choose a preset. Blackhole reads the original over SMB as needed. Encoding and picture verification use temporary space on your phone. Keep the network available until the queue finishes.
4. **Save SMB copies beside originals** is on by default. Blackhole adds a number to handle a name collision. Turn it off for local copies or read-only shares. **Replace originals** takes precedence and requires confirmation. Only MP4 files are replaced. Other formats produce an MP4 copy.
5. The account needs create, read, rename and delete permissions for remote exports. Blackhole uploads to a unique `.blackhole-*.part` file, verifies the bytes, checks the original size and last-write time before replacement, and requests one server-side rename. SMB replacements do not keep a backup. Avoid concurrent edits and keep independent backups. A disconnect can leave a partial file or lose the server’s confirmation. Check the folder before retrying. Remove partial files only after stopping the associated job.

The Android 16 CI test uses an authenticated Samba share bound to the runner’s loopback interface. The test covers remote reads, an interrupted upload, remote and local copies, replacement and stale inputs.

### Avoid larger files

**Settings → Skip videos that won’t shrink** is on by default. Each input gets its own estimate including audio and MP4 overhead. The compression screen shows the skip count and excludes those files from the total. Skipped entries appear in the queue without using an encoder slot. For example, a 480p reel in a 720p batch stays at 480p and is skipped if the estimate is at least as large as its source. A higher-bitrate 480p reel can still benefit from compression.

Estimates are approximate, especially for CRF. Blackhole checks the final byte count before saving a copy or replacing a file. If the result is equal or larger, or the original size cannot be verified, it keeps the original and discards the temporary file. Turn the switch off for conversions where the format matters more than saving space. The setting is captured when each job is queued.

### Parallel encoding and battery

In **Settings → Parallel encoding**, automatic mode targets 80% of the CPU capacity available to Blackhole. Adjust the target from 40% to 95%. With jobs waiting, Blackhole starts up to three, then adds a job after two consecutive samples more than four percentage points below target. When usage rises more than four points above target, the scheduler lowers the limit and lets active jobs finish. A single job can exceed the target. The foreground service samples CPU time even when the screen is off.

Turn off **Adjust jobs automatically** for a manual limit. **Max** uses the largest of the available CPU core count and the hardware AVC and HEVC encoder instance counts reported by Android. This is a selectable upper bound. Actual throughput depends on the codecs, video dimensions and device resources. Blackhole stages large batches and estimates memory needs from the largest input. Battery Saver, severe thermal throttling or low memory reduce new starts to one slot. Watch combined speed on the Queue tab to see whether more simultaneous videos improve throughput. Dedicated media hardware can be saturated with low CPU usage.

Queue estimates use observed processing speeds and the number of available slots. They can change after a retry, when switching codecs, or if the phone gets hot. CPU is the app process time divided by elapsed time across all available cores. Memory is proportional set size in MiB.

### Replace originals

For SMB, follow the network storage instructions above. For local files, only opt in for videos you are willing to lose. Replacement requires a writable, seekable MP4 with a known size. Blackhole saves a separate copy for unsupported inputs. It checks a temporary backup in **Movies/Blackhole/Backups** before writing and verifies the replacement with SHA-256 before removing the backup. An interrupted write can leave a backup there. If that happens, recover it before deleting the backup. Allow enough free space for the original backup and encoded file for every concurrent job. Keep separate backups of important videos.

### Presets

| Preset | Video | Short edge | Audio | Per-file ceiling |
| --- | --- | --- | --- | --- |
| Balanced | AVC, medium | 1080 | AAC 128 kb/s | None |
| YouTube | AVC, high | 2160 | AAC 192 kb/s | None |
| Archival | HEVC software, CRF 16 | Original | AAC 256 kb/s | None |
| WhatsApp | AVC, up to 30 fps | 720 | AAC 96 kb/s | 16 MB |
| Discord | AVC, up to 30 fps | 720 | AAC 96 kb/s | 10 MB |

These are editable starting points. MB means 1,000,000 bytes. A ceiling reserves muxing overhead and audio, reduces resolution for tight budgets, and allows up to three size retries. The app checks actual bytes before publishing to your destination. Some short videos finish well below the ceiling. If the budget is impossible, increase it or mute the audio.

Hardware-first encoding uses Media3 to feed MediaCodec through a surface. FFmpeg copies the resulting video track and encodes audio. This requires room for an intermediate video. Custom keyframe intervals and deinterlacing use software. Blackhole compares decoded samples from three points before accepting a surface encode. If export or validation fails, it retries using x264 or x265. The sample check cannot guarantee every frame. Check the result before deleting originals. For constant quality, enable software encoding and clear both numeric targets. A lower CRF generally keeps more detail. Custom bitrate and size modes override CRF. CRC32 is an optional checksum computed when saving the output.

## Limits

- MP4, 8-bit video, first video track and optional first audio track. No subtitle transfer or HDR preservation guarantee. Archival is lossy. Keep originals.
- Encoding can increase file size. Allow space for a temporary output plus a saved copy. Device encoders, thermal limits and input formats affect speed.
- The foreground service can continue while the UI is closed. On first launch, allow notifications for live progress. A separate one-time prompt links to App info. You can also change both choices later in Settings.
- Blackhole saves unfinished jobs and asks Android to restart its foreground service if the process is reclaimed. Interrupted copies restart from the beginning. Reopen Queue and tap **Resume queue** if Android does not restart it. Interrupted replacements require review. Some providers may require picking the source again. System time limits, force-stop and vendor battery controls can still interrupt a job.

## Development

Use JDK 17, Gradle 8.13 and Android SDK 36. Run `gradle :app:testDebugUnitTest :app:assembleDebug`. Run `gradle :app:connectedDebugAndroidTest` with an Android 16 emulator to test a concurrent batch, a late addition and replacement through MediaStore. The workflow also checks the APK signature and 16 KB ZIP alignment.

The native dependency is [FFmpegKit Min GPL](https://github.com/ffmpegkit-maintained/ffmpeg) 8.1.7 with x264 and x265. Review its GPLv3 license and corresponding source requirements before redistributing builds.

## Codec regression tests

CI downloads [Big Buck Bunny](https://www.bigbuckbunny.org/), © 2008 Blender Foundation, [CC BY 3.0](https://creativecommons.org/licenses/by/3.0/). The test changes the duration, resolution, frame rate, compression and soundtrack. It uses a two-second scene with a generated tone so each audio codec has the same input. Run `bash ci/bunny.sh` with FFmpeg before the connected tests. Fixtures are packaged only in the instrumentation APK.

The matrix includes AVC, HEVC, 10-bit HEVC, AV1, VP8, VP9, MPEG-4 Part 2, ProRes and MPEG-2 across ten input files. For each, the Android test requests AVC and HEVC, checks the video and AAC tracks, then decodes all output frames and compares downscaled RGB values against the reference. Separate portrait tests exercise both 720p and 1080p HEVC at 30 fps. Emulators may use software encoders.
