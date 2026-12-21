# Mini Camera MP4 Converter (`MiniKameraMP4Fixer`)

[Türkçe](README.md) · **English**

**v1.1.0** · Portable Windows desktop app and offline bilingual Android companion app that convert mini / retro camera **.avi** videos into universally playable **MP4 (H.264 + AAC)** files while preserving grain texture, EXIF/GPS metadata, and file timestamps. *(Note: The Windows desktop UI is currently in Turkish; the Android app supports both Turkish and English.)*

## Problem / Solution

Mini and retro digital cameras typically record **MJPEG (`yuvj420p`, full-range)** or **XviD/DivX** video with **PCM/ADPCM** audio inside an `.avi` container. When uploaded to Google Photos, opened in web browsers, or played in Windows Media Player, **audio plays while the video stays black**, or the file fails to upload altogether. The root cause is codec/container incompatibility and full-range color signaling.

This tool converts videos **without cropping, downscaling, or degrading visual quality** into standard MP4 (H.264 High profile + `yuv420p` + TV color range + AAC audio), while preserving **EXIF / GPS / date / camera metadata** and **Windows file timestamps**.

---

## Features

- **Portable single EXE:** `MiniKameraMP4Fixer.exe` is standalone; no Python installation required.
- **Automatic `tools\` detection & non-admin setup:** FFmpeg, FFprobe, and ExifTool are detected in the `tools\` folder next to the executable; if missing, the app prompts on startup and downloads them in one click. Installation **does not require administrator rights** (falls back to `%LOCALAPPDATA%\MiniKameraMP4Fixer\tools\` if the EXE directory is read-only). Once downloaded, no internet connection is needed.
- **GPU acceleration + automatic CPU fallback:** NVIDIA **NVENC**, AMD **AMF**, and Intel **QSV** are probed with a quick mini encode test and used only in modes that re-encode. If a GPU encoder fails on a file, the partial `.tmp.mp4` is removed and the file is retried once with **libx264 (CPU)**.
- **No cropping, quality preserved:** Original resolution, aspect ratio, and FPS are preserved; odd dimensions receive a 1-pixel black `pad` instead of being cropped.
- **Full-Range → TV & color matrix conversion:** `pc` / `yuvj*` sources are accurately scaled to `color_range tv` and `yuv420p` without contrast shifting. To prevent `color_space=gbr` tagging on re-encode, `in_color_matrix` is set when the source matrix is known and output is tagged as `bt709` (`≥720p`) or `smpte170m` (`<720p`) via `out_color_matrix` and `-color_range tv -colorspace/-color_primaries/-color_trc`.
- **Smooth seeking:** Every re-encoded output uses a **1-second keyframe interval (`-g`)** and `-avoid_negative_ts make_zero` for stutter-free scrubbing in Google Photos and local players.
- **Date source selector:** `smart` / `file` / `embedded`.
  - `smart` (default): Keeps valid embedded timestamps; skips **fake factory dates** (e.g., `2010:06:29 00:00:00` or years before 2018), falls back to file creation/modification time, and prevents old `date` tags from leaking into the MP4 (`-metadata date=<yyyy-MM-dd>` or `date=`).
  - `file`: Always uses the filesystem timestamp.
  - `embedded`: Always uses embedded metadata (EXIF / RIFF).
- **Google Photos UTC / timezone fix:** Enabled by default (`-movflags +faststart+use_metadata_tags`). Writes `QuickTime:CreateDate / ModifyDate / MediaCreateDate / TrackCreateDate` in **UTC (+00:00)**, clean UTC `.000000Z` `creation_time`, and `Keys:CreationDate` / `XMP` dates with an **explicit local offset** (e.g., `+03:00`), keeping `artist`, `copyright`, and `ISRC` tags intact. When disabled (`-movflags +faststart`), classic MP4 atoms are written so `artist` and `copyright` appear directly in Windows Properties (`ISRC` and the TZ offset are omitted).
- **EXIF / GPS / camera info + Windows file dates:** Copies `Make`, `Model`, `Artist`, `Copyright`, `Description`, GPS coordinates, and date tags via ExifTool and **verifies** them afterward. Windows creation/modification/access times are cloned verbatim using Win32 `SetFileTime`.
- **Optional rotation:** 0° / 90° / 180° / 270°. Never rotates automatically; when a rotation angle is chosen, the video is re-encoded even in `smart` mode (cannot be applied in container-copy mode).
- **Optional light audio cleanup:** Applies `highpass=f=80` + `loudnorm=I=-16:TP=-1.5:LRA=11` to reduce low-end rumble and balance loudness, locking the sample rate to a standard value (32000 / 44100 / 48000 Hz). No audio filter is added for silent videos (`-an`).
- **Optional post-queue action:** Play notification sound, open output folder, sleep, or shut down PC (60-second cancellable countdown). **Never runs** if the user clicked **Stop**.
- **Drag-and-drop modern UI:** Dark/light theme toggle, frame thumbnails, technical badges, live speed/ETA, activity log, summary dialog, and a **Technical & EXIF Inspector** (side-by-side source ↔ output comparison).
- **Non-destructive:** Source files are never modified. Output is written to `<name>.tmp.mp4`, verified with FFprobe + ExifTool, and atomically renamed.

### Option toggles (right panel, English translation)

- Use GPU acceleration (NVIDIA / AMD / Intel)
- Transfer all EXIF / Location / Date / Camera metadata (ExifTool)
- Write file timestamp into metadata if video has no date
- Prevent Google Photos timezone shift (UTC + TZ)
- Preserve Windows creation/modification file dates
- Run FFprobe & EXIF verification after conversion
- Skip if output MP4 already exists
- Light audio enhancement (reduce rumble + normalize loudness)

---

## Conversion modes

| Mode (UI label) | What it does | GPU support |
| --- | --- | --- |
| **Birebir Retro — En Sadık Doku (-tune grain · CPU)** *(default — Faithful Retro)* | Best preserves retro camera grain/noise: MJPEG → H.264 `libx264` `-tune grain`, CRF 15, preset slow, high profile, `yuv420p`, `color_range tv`; stream-copies (`-c:v copy`) if source is already H.264 + `yuv420p` + even dimensions (`rotate == 0`) | No (CPU / `libx264` only) |
| **Orijinal Doku — Hızlı (Yüksek Bitrate · GPU)** *(Original Texture — Fast)* | Preserves texture quickly: NVENC `-preset p6 -rc vbr -cq 14 -b:v 0`, AMF `-rc cqp -qp_i/-qp_p/-qp_b 14`, QSV `-global_quality 14 -look_ahead 0`; falls back to `libx264` CRF 14 (preset slow, high, `yuv420p`, `tv`) when GPU is off/unavailable; copies compatible H.264 sources | Yes (NVENC / AMF / QSV; disabled on copy) |
| **Akıllı Mod (Önerilen)** *(Smart Mode)* | Stream-copies (`-c:v copy`, 0% loss) if already H.264 + `yuv420p` + even dimensions; otherwise encodes with CRF 16 / preset slow / high / `yuv420p` / `color_range tv` | Yes on re-encode (NVENC / AMF / QSV); disabled on copy |
| **Maksimum Görsel Kalite** *(Maximum Visual Quality)* | Always re-encodes: `libx264` CRF 14, preset slow, high profile, `yuv420p`, `color_range tv` | Yes |
| **Dengeli Boyut** *(Balanced Size)* | Always re-encodes: `libx264` CRF 18, preset medium, high profile, `yuv420p`, `color_range tv` | Yes |
| **Matematiksel Kayıpsız (Arşiv)** *(Mathematically Lossless Archive)* | `libx264` CRF 0, preset veryslow; pixel-exact lossless archive | No (CPU / `libx264`) |
| **Sadece Kapsayıcı Değiştir (-c copy)** *(Remux Only)* | Copies video untouched into MP4; copies AAC/MP3 audio or converts PCM/ADPCM to AAC | No (remux) |

Common audio rules: AAC audio is copied (`-c:a copy`); other audio codecs are encoded to AAC (128k mono, 192k stereo+). Sample rates of 32000 / 44100 / 48000 Hz (≥ 32000) are preserved; otherwise resampled to 44100 Hz.

> **Note:** The default mode is **Birebir Retro (-tune grain · CPU)**, which runs on CPU only for the most faithful retro grain retention. For much faster conversions and smaller files, switch to **Orijinal Doku — Hızlı (GPU)** (slightly softer on very fine grain). MJPEG / XviD streams copied with `-c copy` may still play black in Google Photos. Google Photos and many players may also fail to open CRF 0 lossless H.264 files.

---

## Quick start

1. Run `MiniKameraMP4Fixer.exe` (available from GitHub **Releases**).
2. If FFmpeg, FFprobe, or ExifTool are missing, click **Otomatik Kur** (Auto Install) in the startup prompt or click the tool badge in the top bar. No administrator privileges are needed; tools are installed under `tools\` next to the EXE.
3. Drag and drop videos/folders into the window (or click **Video Seç** / **Klasör Seç** / **EXE'nin Bulunduğu Klasör**) and click **Başlat** (Start).
4. Default output location: `MP4_Duzeltildi\` inside the source folder (subfolder structure preserved). If the input is already `.mp4`, the output is saved as `<name>_duzeltilmis.mp4` so the original is never overwritten.
5. Click **İncele** (Inspect) on any card to open the **Technical & EXIF Inspector** comparing source and output side by side (codec, resolution, color range, duration, size, date, GPS, camera).

> Dragging files or folders directly onto the EXE icon launches the app with those items queued. Only `.avi` files are scanned by default; enable **Diğer uzantıları dahil et** (Include other extensions) to also scan `.mov, .mkv, .wmv, .mpg, .mpeg, .3gp, .flv, .mts, .m2ts, .dv, .mp4, .m4v, .ts, .webm`.

### Offline (USB) portability

Copy `MiniKameraMP4Fixer.exe` together with its sibling `tools\` directory onto a USB drive to run completely offline on any Windows PC.

---

## Running from source

```powershell
python -m pip install -r requirements.txt
python generate_icon.py
python main.py
```

Tests:

```powershell
python -m compileall -q core ui main.py tests
python tests\test_command.py
```

`tests\test_command.py` verifies FFmpeg command generation rules (MJPEG + PCM + `yuvj420p` + odd dimensions, silent video, H.264 copy, all modes) and metadata/date/file-time helpers, including ensuring no `-map_metadata` specifier contains `?`.

## Rebuilding (`build_exe.bat`)

`build_exe.bat` runs these steps in order:

1. `python -m pip install -r requirements.txt`
2. Runs `python generate_icon.py` if `app_icon.ico` does not exist
3. PyInstaller:

```powershell
python -m PyInstaller --noconfirm --clean --onefile --windowed --name "MiniKameraMP4Fixer" `
  --icon "app_icon.ico" --collect-all customtkinter --collect-all tkinterdnd2 `
  --add-data "app_icon.ico;." main.py
```

Output: `dist\MiniKameraMP4Fixer.exe`

`requirements.txt`: `customtkinter`, `pillow`, `tkinterdnd2`, `pyinstaller`.

---

## Project structure

```text
main.py                  Entry point (freeze_support + sys.argv drag-and-drop)
build_exe.bat            Dependencies + icon + PyInstaller build script
generate_icon.py         Generates app_icon.ico using Pillow
requirements.txt         customtkinter, pillow, tkinterdnd2, pyinstaller
core/
  media_engine.py        FFprobe analysis, FFmpeg command builder, thumbnails, verification, scanning
  metadata.py            ExifTool UTF-8 argfile handling, date priority, timezone fix, verification
  worker.py              Background queue, cancel, parallelism, ETA/speed, atomic .tmp.mp4 flow
  file_times.py          Windows file timestamps via Win32 SetFileTime
  tools_manager.py       FFmpeg / FFprobe / ExifTool detection, health check, auto install
ui/
  app.py                 Main window, settings panel, event loop
  components.py          Cards, badges, drop zone, dialogs, theming
  inspector.py           Technical Info & EXIF Inspector window
tests/
  test_command.py        FFmpeg command rules + metadata / date / file-time tests
android/                 Android version (Kotlin + Jetpack Compose Material 3, TR/EN, links FFmpeg AAR)
```

Generated at runtime (ignored by Git): `tools\` (FFmpeg, FFprobe, ExifTool), `dist\` (EXE), `MP4_Duzeltildi\` (default output folder), `build\` (PyInstaller temp files).

---

## Troubleshooting

| Symptom | Fix |
| --- | --- |
| Windows SmartScreen warns "Unknown publisher" | Normal for an unsigned EXE: click **More info → Run anyway** |
| Tool badges in the top bar show "Eksik" (Missing) | Click the badge and select **İndir / Güncelle** or **Eksik Olanları Kur** |
| Tool download blocked by proxy/firewall | Manual install: extract `ffmpeg.exe` + `ffprobe.exe` into `tools\ffmpeg\`, and `exiftool.exe` + the `exiftool_files\` folder into `tools\exiftool\` |
| Dates/times shift in Google Photos | Select your timezone (e.g., `+03:00 (Türkiye)`) and keep the Google Photos timezone fix toggle enabled |
| Videos show a 2010 date | Keep date source set to **Akıllı** (`smart`); fake `2010:06:29 00:00:00` tags are skipped and file timestamps are used |
| Slow conversion on older PCs | Automatically falls back to **CPU (`libx264`)** when no supported GPU is found; choose **Dengeli Boyut** (Balanced) |
| Output files are too large | Switch from Lossless (CRF 0) to **Birebir Retro** (default), or **Dengeli Boyut** for smaller files |
| Drag-and-drop does not work | `tkinterdnd2` may have failed to load; file/folder picker buttons always work without crashing |

### Known behaviors

- ExifTool cannot write to RIFF AVI files (read-only). Metadata is read from the AVI source and written to the resulting MP4; source files are never altered.
- ExifTool's `-@` argfile reads one raw argument per line without stripping quotes; arguments are therefore written unquoted in UTF-8, one per line (handles spaces and Turkish/Unicode paths cleanly).
- Upstream tool sources: [FFmpeg](https://www.gyan.dev/ffmpeg/builds/), [ExifTool](https://exiftool.org).

---

## Android Version (`android/`)

The offline Android app lives in `android/` (Kotlin + Jetpack Compose, Material 3, `minSdk 26`, `applicationId = com.albus.minicameramp4fixer`) and uses the **same conversion engine** as the Windows app. **v1.1.0**

### Same conversion engine & modes

- **7 modes:** `Birebir Retro — En Sadık Doku (-tune grain · CPU)` (default), `Orijinal Doku — Hızlı` (`h264_mediacodec` GPU; if a file fails, the partial output is deleted and the file is retried **once** with `libx264`), `Akıllı Mod` (Smart), `Maksimum Görsel Kalite`, `Dengeli Boyut`, `Matematiksel Kayıpsız (Arşiv)` (CRF 0, never adds `-profile:v high`) and `Sadece Kapsayıcı Değiştir (-c copy)`.
- **No cropping / scaling:** original resolution, aspect ratio and FPS are preserved; odd dimensions get a one-pixel black `pad`. Rotation is optional (0/90/180/270, never automatic).
- **`yuvj*` → TV & color matrix:** full-range (`pc` / `yuvj*`) sources are converted to `color_range tv` + `yuv420p`; re-encodes avoid `color_space=gbr` tagging by setting `bt709` (`≥720p`) or `smpte170m` (`<720p`) via `in_color_matrix` / `out_color_matrix` and `-color_range tv -colorspace/-color_primaries/-color_trc`.
- **Smooth seeking:** 1-second keyframe (`-g`) and `-avoid_negative_ts make_zero`.
- **Audio enhancement:** `highpass=f=80` + `loudnorm=I=-16:TP=-1.5:LRA=11`; the sample rate is locked to a standard Hz value (32000 / 44100 / 48000). Silent videos use `-an`.
- **Date & metadata:** No ExifTool; FFprobe + a lightweight Kotlin RIFF/AVI reader (`LIST/INFO`, `IDIT`, `strh`/`strf`) + `MediaMetadataRetriever` / `MediaExtractor`. `smart` / `file` / `embedded` / manual date sources, fake factory date skipping (`2010-06-29 00:00:00`, year < 2018, `-metadata date=<yyyy-MM-dd>` or `date=`), Google Photos UTC/TZ fix (on by default: `+faststart+use_metadata_tags` with clean UTC `.000000Z` `creation_time`, local-offset `com.apple.quicktime.creationdate`, `artist`, `copyright`, and `ISRC`; when off, `+faststart` writes classic MP4 atoms so artist/copyright appear in Windows Properties), never using `?` in `-map_metadata` specifiers and FFprobe verification (EXIF ✔ / warning).

### UI & practical features

- **3 tabs:** `Queue / Settings / Log`; a **Sun/Moon** theme toggle in the top bar (Dark / Light / System).
- **Collapsible Quick Settings card:** mode, output folder, rotation, date source, GPU switch (auto-off on CPU-only modes) and light audio enhancement in one place.
- **Completion Summary:** full-width stacked action buttons (`Share All`, `Open Folder` with fallback chain + Toast path, retry/copy failed items when present, `OK`) and localized size delta formatting (`-18%` / `+53%`).
- **Sequential conflict handling:** Rename (default: `name_1.mp4`, `name_2.mp4`, `name_3.mp4`…), Skip or Overwrite.
- **Custom output folder / SD card:** SAF tree picker (`OpenDocumentTree`) with read+write persistable permission via `takePersistableUriPermission`; direct read/write on SD cards, "Reset to Default: Movies/MiniKameraMP4". (On SD cards, `DATE_TAKEN` may not update; embedded MP4 date tags are always written.)
- **Share from Gallery:** `ACTION_SEND` / `ACTION_SEND_MULTIPLE` queues videos directly; Select Videos / Select Folder use SAF (`OpenDocument`) and folder trees are scanned with `DocumentsContract` cursors.
- **Date tools:** `± hours` shift, manual date/time picker (platform date/time dialogs), `Date_Name` naming.
- **FFmpeg command preview + 5-second test:** the Inspect dialog shows the full command (target name + Copy) and converts the first 5 seconds into `<name>_test.mp4`.
- **Queue:** retry failed items, queue recovery ("Restore X remaining videos"), sorting (Added/Name/Date/Size), thumbnail cache.
- **Optional delete-original-after-verify:** the source is deleted only when conversion and verification succeed 100% and SAF delete permission exists (two-step confirmation).
- **Background, battery and API 35:** conversions run in a foreground service (`dataSync` + `WakeLock`, `stopWithTask="false"`); `onTimeout` is handled for API 35 and conversion can be cancelled from the notification. The battery optimization status is shown and the app routes to the battery settings; API 33+ notification permission is requested (conversion continues if denied). "Keep Screen On" only applies during an active conversion.
- **Bilingual:** the app is called **MiniKameraMP4Fixer** when the system language is Turkish and **MiniCameraMP4Fixer** otherwise (Automatic / Türkçe / English; Android 13+ `LocaleManager`, Android 8–12 `attachBaseContext` + `recreate`).
- **Output location:** `Movies/MiniKameraMP4/` (Android 10+ MediaStore `IS_PENDING` + `DATE_TAKEN`; Android 8–9 direct file + media scan). Source files are never modified; `.mp4` sources are written as `<name>_duzeltilmis.mp4`.
- **Install:** install the APK from GitHub **Releases** (`*.apk` files are not committed).

### License note (IMPORTANT)

- The **source code** of this project is licensed under **MIT** ([LICENSE](LICENSE)).
- However, **prebuilt Android APKs compiled with the `ffmpeg-kit-full-gpl` AAR (`libx264`) contain a GPL-3.0 component**; GPL-3.0 obligations apply when distributing those APKs.
- Upstream source: [ffmpegkit-maintained/ffmpeg](https://github.com/ffmpegkit-maintained/ffmpeg) — the `.aar` file is **not** committed (`.gitignore`); it is placed into `android/app/libs/` at build time.

### Build steps

1. Open the `android/` folder in **Android Studio**.
2. Put the `ffmpegkit-maintained` **full-gpl** `.aar` (e.g. `ffmpeg-kit-full-gpl-<version>-arm64-v8a-x86_64.aar`) into `android/app/libs/`.
3. **Sync** Gradle: the `fileTree(libs)` dependency in `app/build.gradle.kts` picks the AAR up automatically; `com.arthenica:smart-exception-java:0.2.1` (a required dependency of the AAR) is resolved from Maven Central.
4. Build with **Build APK** / **Generate Signed APK**.

Without the AAR the app never crashes: the top bar shows "FFmpeg Not Connected" and conversion is not started (`StubFfmpegRunner` fallback). The AAR ships only `arm64-v8a` + `x86_64`; on an unsupported ABI the engine simply stays disabled instead of crashing.

---

## License

The source code of this project is licensed under the **MIT License** — see [LICENSE](LICENSE) for details. (Prebuilt Android APKs bundling `ffmpeg-kit-full-gpl` include a **GPL-3.0** component; see **License note** above.)