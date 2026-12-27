# Mini Camera MP4 Converter (`MiniKameraMP4Fixer`)

[Türkçe](README.md) · **English**

**v1.1.0** · Portable Windows desktop app *(Turkish UI)* and offline bilingual Android companion app *(TR/EN)* that convert mini / retro camera **.avi** videos (MJPEG/XviD + PCM/ADPCM) into universally playable **MP4 (H.264 + AAC)** while preserving grain, EXIF/GPS metadata, and timestamps.

> **Problem:** Full-range (`yuvj420p`) `.avi` files often play with black video or fail to upload in Google Photos, browsers, and Windows Media Player. This tool outputs standard `H.264 + yuv420p (TV) + AAC` MP4 without cropping or downscaling.

## Key features

- **Portable & non-admin setup:** Standalone `MiniKameraMP4Fixer.exe` (no Python needed). Missing FFmpeg, FFprobe, and ExifTool install in one click into `tools\` next to the EXE (falls back to `%LOCALAPPDATA%\MiniKameraMP4Fixer\tools\` if read-only). Runs offline afterward and moves cleanly onto USB.
- **GPU acceleration + CPU fallback:** Probes NVIDIA **NVENC**, AMD **AMF**, and Intel **QSV**; on failure, deletes the partial file and retries once with **libx264 (CPU)**.
- **Accurate color, no cropping & smooth seeking:** Converts `pc` / `yuvj*` → `yuv420p` (`color_range tv`, `bt709` for `≥720p` / `smpte170m` for `<720p`), pads odd dimensions by 1 px, and sets 1-second keyframes (`-g`) + `-avoid_negative_ts make_zero`.
- **Smart dates & Google Photos timezone fix:** `smart` (default) skips fake factory dates (`2010:06:29`, `<2018`), falls back to file timestamps, and prevents old `date` leaks. Default-on `+faststart+use_metadata_tags` writes UTC `creation_time` and explicit local-offset tags (`+03:00`, etc.) while keeping `artist`, `copyright`, and `ISRC`; disabling writes classic `+faststart` MP4 atoms.
- **Metadata & safety:** ExifTool copies and verifies EXIF/GPS/camera tags; Win32 `SetFileTime` clones Windows file dates. Non-destructive (`.tmp.mp4` + atomic rename).
- **Optional audio repair:** **Off** (default) / **Light** / **Strong** for the hiss, hum and low volume typical of mini cameras; on Windows you can listen to 10 seconds of the video as **Orijinal** and **Düzeltilmiş** before converting ([details](#audio-repair)).
- **Extras:** Optional rotation (`0/90/180/270°`), remembered settings, post-queue action (sound / open folder / sleep / shutdown), drag-and-drop UI, and side-by-side **Technical & EXIF Inspector**.

## Conversion modes

| Mode (UI label) | Summary | GPU |
| --- | --- | --- |
| **Birebir Retro (-tune grain · CPU)** *(default)* | Best retro grain retention (`libx264` CRF 15, `slow`, High, `yuv420p`, `tv`; copies compatible H.264) | No |
| **Orijinal Doku — Hızlı (GPU)** | NVENC/AMF/QSV (cq/qp 14); `libx264` CRF 14 fallback; copies compatible H.264 | Yes |
| **Akıllı Mod (Smart)** | Stream-copies H.264 + `yuv420p` + even dims; else CRF 16, `slow` | Re-encode only |
| **Maksimum Görsel Kalite (Max Quality)** | Always re-encodes (CRF 14, `slow`) | Yes |
| **Dengeli Boyut (Balanced Size)** | Always re-encodes (CRF 18, `medium`) | Yes |
| **Matematiksel Kayıpsız (Lossless Archive)** | `libx264` CRF 0, `veryslow` (may not play in Google Photos / some players) | No |
| **Sadece Kapsayıcı Değiştir (-c copy)** | Copies video stream untouched (MJPEG/XviD may stay black in Google Photos) | No |

*Audio:* AAC (plus MP3 on Windows) is copied; other codecs convert to AAC (128k mono, 192k stereo+; 32000/44100/48000 Hz preserved, else 44100 Hz).

## Audio repair

| Option | What it does | When to use |
| --- | --- | --- |
| **Off** (*Kapalı*, default) | Leaves the audio alone | The audio is already fine |
| **Light** (*Hafif*) | Slightly reduces hum and hiss, evens out the volume (`highpass` + `afftdn` + `loudnorm`) | Natural ambience matters |
| **Strong** (*Güçlü*) | Removes clicks, cleans noise strongly, brings speech forward (`adeclick` + `highpass` + `afftdn` + `equalizer` + `loudnorm`) | Speech is buried in hiss; music and ambience may get weaker |

The noise level of each video is measured first and the cleanup is tuned to it. When repair is on, AAC audio is re-encoded too. It is not applied in container-only mode or to silent videos.

## Quick start (Windows)

1. Run `MiniKameraMP4Fixer.exe` from GitHub **Releases** and click **Otomatik Kur** if tools are missing.
2. Drag and drop videos/folders (`.avi` by default; optional toggle for other formats) and click **Başlat**.
3. Outputs go to `MP4_Duzeltildi\` inside the source folder (`.mp4` inputs become `<name>_duzeltilmis.mp4`; same-named sources such as `a.avi` and `a.mov` become `a.mp4` and `a_mov.mp4`). Click **İncele** to compare source and output side by side.

## Android app (`android/`)

Offline Kotlin + Jetpack Compose (Material 3, `minSdk 26`, `com.albus.minicameramp4fixer`, TR/EN) companion app sharing the same 7-mode engine and color/date logic (install APK from **Releases**):

- **Engine & metadata:** Uses `h264_mediacodec` for GPU mode (+ one-time `libx264` fallback) and FFprobe + a Kotlin RIFF/AVI reader instead of ExifTool.
- **Features:** `Queue / Settings / Log` tabs, `Movies/MiniKameraMP4/` or custom SAF/SD card output, Share from Gallery, `± hours` / manual date picker, FFmpeg command preview + 5s test, sequential renaming (`_1`, `_2`...), foreground service (API 35 `onTimeout`), and optional delete-original-after-verify.
- **Build:** Open `android/` in Android Studio, place the [ffmpegkit-maintained/ffmpeg](https://github.com/ffmpegkit-maintained/ffmpeg) `full-gpl` `.aar` (`arm64-v8a` + `x86_64`) into `android/app/libs/`, sync Gradle (`smart-exception-java:0.2.1` resolves from Maven Central), and build the APK. Without the AAR, the engine stays safely disabled instead of crashing.

## Running & building from source (Windows)

```powershell
python -m pip install -r requirements.txt
python generate_icon.py
python main.py
```

Tests and EXE build:

```powershell
python -m compileall -q core ui main.py tests
python tests\test_command.py
.\build_exe.bat   # -> dist\MiniKameraMP4Fixer.exe
```

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| SmartScreen warning | Normal for unsigned EXEs: **More info → Run anyway** |
| Missing tools / blocked download | Click the top-bar badge, or extract `ffmpeg.exe`/`ffprobe.exe` → `tools\ffmpeg\` and `exiftool.exe` + `exiftool_files\` → `tools\exiftool\` ([FFmpeg](https://www.gyan.dev/ffmpeg/builds/), [ExifTool](https://exiftool.org)) |
| Wrong / 2010 dates | Keep date source on **Akıllı**, select your timezone, and leave the TZ fix enabled |
| Slow encode / large files | Switch to **Orijinal Doku (GPU)** or **Dengeli Boyut** |

## License

Source code is licensed under **MIT** ([LICENSE](LICENSE)). Prebuilt Android APKs bundling `ffmpeg-kit-full-gpl` (`libx264`) include a **GPL-3.0** component; GPL-3.0 obligations apply when distributing those APKs.