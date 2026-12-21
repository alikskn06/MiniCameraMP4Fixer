\# Mini Camera MP4 Converter (`MiniKameraMP4Fixer`)



\[Türkçe](README.md) · \*\*English\*\*



\*\*v1.0.0\*\* · Portable Windows desktop app that converts mini / retro camera \*\*.avi\*\* videos into universally playable \*\*MP4 (H.264 + AAC)\*\* files while preserving grain texture, EXIF/GPS metadata, and file timestamps. \*(Note: The application UI is currently in Turkish.)\*



\## Problem / Solution



Mini and retro digital cameras typically record \*\*MJPEG (`yuvj420p`, full-range)\*\* or \*\*XviD/DivX\*\* video with \*\*PCM/ADPCM\*\* audio inside an `.avi` container. When uploaded to Google Photos, opened in web browsers, or played in Windows Media Player, \*\*audio plays while the video stays black\*\*, or the file fails to upload altogether. The root cause is codec/container incompatibility and full-range color signaling.



This tool converts videos \*\*without cropping, downscaling, or degrading visual quality\*\* into standard MP4 (H.264 High profile + `yuv420p` + TV color range + AAC audio), while preserving \*\*EXIF / GPS / date / camera metadata\*\* and \*\*Windows file timestamps\*\*.



\---



\## Features



\- \*\*Portable single EXE:\*\* `MiniKameraMP4Fixer.exe` is standalone; no Python installation required.

\- \*\*Automatic `tools\\` detection \& non-admin setup:\*\* FFmpeg, FFprobe, and ExifTool are detected in the `tools\\` folder next to the executable; if missing, the app prompts on startup and downloads them in one click. Installation \*\*does not require administrator rights\*\* (falls back to `%LOCALAPPDATA%\\MiniKameraMP4Fixer\\tools\\` if the EXE directory is read-only). Once downloaded, no internet connection is needed.

\- \*\*GPU acceleration + automatic CPU fallback:\*\* NVIDIA \*\*NVENC\*\*, AMD \*\*AMF\*\*, and Intel \*\*QSV\*\* are probed with a quick mini encode test and used only in modes that re-encode. If a GPU encoder fails on a file, the partial `.tmp.mp4` is removed and the file is retried once with \*\*libx264 (CPU)\*\*.

\- \*\*No cropping, quality preserved:\*\* Original resolution, aspect ratio, and FPS are preserved; odd dimensions receive a 1-pixel black `pad` instead of being cropped.

\- \*\*Full-Range → TV color conversion:\*\* `pc` / `yuvj\*` sources are accurately scaled to `color\_range tv` and `yuv420p` without contrast shifting.

\- \*\*Smooth seeking:\*\* Every re-encoded output uses a \*\*1-second keyframe interval (`-g`)\*\* and `-avoid\_negative\_ts make\_zero` for stutter-free scrubbing in Google Photos and local players.

\- \*\*Date source selector:\*\* `smart` / `file` / `embedded`.

&#x20; - `smart` (default): Keeps valid embedded timestamps; skips \*\*fake factory dates\*\* (e.g., `2010:06:29 00:00:00` or years before 2018) and falls back to file creation/modification time.

&#x20; - `file`: Always uses the filesystem timestamp.

&#x20; - `embedded`: Always uses embedded metadata (EXIF / RIFF).

\- \*\*Google Photos UTC / timezone fix:\*\* Writes `QuickTime:CreateDate / ModifyDate / MediaCreateDate / TrackCreateDate` in \*\*UTC (+00:00)\*\* and `Keys:CreationDate` / `XMP` dates with an \*\*explicit local offset\*\* (e.g., `+03:00`) to prevent timezone shifts in Google Photos.

\- \*\*EXIF / GPS / camera info + Windows file dates:\*\* Copies `Make`, `Model`, `Artist`, `Description`, GPS coordinates, and date tags via ExifTool and \*\*verifies\*\* them afterward. Windows creation/modification/access times are cloned verbatim using Win32 `SetFileTime`.

\- \*\*Optional rotation:\*\* 0° / 90° / 180° / 270°. Never rotates automatically; when a rotation angle is chosen, the video is re-encoded even in `smart` mode (cannot be applied in container-copy mode).

\- \*\*Optional light audio cleanup:\*\* Applies `highpass=f=80` + `loudnorm=I=-16:TP=-1.5:LRA=11` to reduce low-end rumble and balance loudness, locking the sample rate to a standard value (32000 / 44100 / 48000 Hz). No audio filter is added for silent videos (`-an`).

\- \*\*Optional post-queue action:\*\* Play notification sound, open output folder, sleep, or shut down PC (60-second cancellable countdown). \*\*Never runs\*\* if the user clicked \*\*Stop\*\*.

\- \*\*Drag-and-drop modern UI:\*\* Dark/light theme toggle, frame thumbnails, technical badges, live speed/ETA, activity log, summary dialog, and a \*\*Technical \& EXIF Inspector\*\* (side-by-side source ↔ output comparison).

\- \*\*Non-destructive:\*\* Source files are never modified. Output is written to `<name>.tmp.mp4`, verified with FFprobe + ExifTool, and atomically renamed.



\### Option toggles (right panel, English translation)



\- Use GPU acceleration (NVIDIA / AMD / Intel)

\- Transfer all EXIF / Location / Date / Camera metadata (ExifTool)

\- Write file timestamp into metadata if video has no date

\- Prevent Google Photos timezone shift (UTC + TZ)

\- Preserve Windows creation/modification file dates

\- Run FFprobe \& EXIF verification after conversion

\- Skip if output MP4 already exists

\- Light audio enhancement (reduce rumble + normalize loudness)



\---



\## Conversion modes



| Mode (UI label) | What it does | GPU support |

| --- | --- | --- |

| \*\*Birebir Retro — En Sadık Doku (-tune grain · CPU)\*\* \*(default — Faithful Retro)\* | Best preserves retro camera grain/noise: mjpeg → H.264 x264 `-tune grain`, CRF 15, preset slow, high profile, `yuv420p`, `color\_range tv`; stream-copies (`-c:v copy`) if source is already H.264 + `yuv420p` + even dimensions (`rotate == 0`) | No (CPU / x264 only) |

| \*\*Orijinal Doku — Hızlı (Yüksek Bitrate · GPU)\*\* \*(Original Texture — Fast)\* | Preserves texture quickly: NVENC `-preset p6 -rc vbr -cq 14 -b:v 0`, AMF `-rc cqp -qp\_i/-qp\_p/-qp\_b 14`, QSV `-global\_quality 14 -look\_ahead 0`; falls back to libx264 CRF 14 (preset slow, high, `yuv420p`, `tv`) when GPU is off/unavailable; copies compatible H.264 sources | Yes (NVENC / AMF / QSV; disabled on copy) |

| \*\*Akıllı Mod (Önerilen)\*\* \*(Smart Mode)\* | Stream-copies (`-c:v copy`, 0% loss) if already H.264 + `yuv420p` + even dimensions; otherwise encodes with CRF 16 / preset slow / high / `yuv420p` / `color\_range tv` | Yes on re-encode (NVENC / AMF / QSV); disabled on copy |

| \*\*Maksimum Görsel Kalite\*\* \*(Maximum Visual Quality)\* | Always re-encodes: libx264 CRF 14, preset slow, high profile, `yuv420p`, `color\_range tv` | Yes |

| \*\*Dengeli Boyut\*\* \*(Balanced Size)\* | Always re-encodes: libx264 CRF 18, preset medium, high profile, `yuv420p`, `color\_range tv` | Yes |

| \*\*Matematiksel Kayıpsız (Arşiv)\*\* \*(Mathematically Lossless Archive)\* | libx264 CRF 0, preset veryslow; pixel-exact lossless archive | No (CPU / x264) |

| \*\*Sadece Kapsayıcı Değiştir (-c copy)\*\* \*(Remux Only)\* | Copies video untouched into MP4; copies AAC/MP3 audio or converts PCM/ADPCM to AAC | No (remux) |



Common audio rules: AAC audio is copied (`-c:a copy`); other audio codecs are encoded to AAC (128k mono, 192k stereo+). Sample rates of 32000 / 44100 / 48000 Hz (≥ 32000) are preserved; otherwise resampled to 44100 Hz.



> \*\*Note:\*\* The default mode is \*\*Birebir Retro (-tune grain · CPU)\*\*, which runs on CPU only for the most faithful retro grain retention. For much faster conversions and smaller files, switch to \*\*Orijinal Doku — Hızlı (GPU)\*\* (slightly softer on very fine grain). MJPEG / XviD streams copied with `-c copy` may still play black in Google Photos. Google Photos and many players may also fail to open CRF 0 lossless H.264 files.



\---



\## Quick start



1\. Run `MiniKameraMP4Fixer.exe` (available from GitHub \*\*Releases\*\*).

2\. If FFmpeg, FFprobe, or ExifTool are missing, click \*\*Otomatik Kur\*\* (Auto Install) in the startup prompt or click the tool badge in the top bar. No administrator privileges are needed; tools are installed under `tools\\` next to the EXE.

3\. Drag and drop videos/folders into the window (or click \*\*Video Seç\*\* / \*\*Klasör Seç\*\* / \*\*EXE'nin Bulunduğu Klasör\*\*) and click \*\*Başlat\*\* (Start).

4\. Default output location: `MP4\_Duzeltildi\\` inside the source folder (subfolder structure preserved). If the input is already `.mp4`, the output is saved as `<name>\_duzeltilmis.mp4` so the original is never overwritten.

5\. Click \*\*İncele\*\* (Inspect) on any card to open the \*\*Technical \& EXIF Inspector\*\* comparing source and output side by side (codec, resolution, color range, duration, size, date, GPS, camera).



> Dragging files or folders directly onto the EXE icon launches the app with those items queued. Only `.avi` files are scanned by default; enable \*\*Diğer uzantıları dahil et\*\* (Include other extensions) to also scan `.mov, .mkv, .wmv, .mpg, .mpeg, .3gp, .flv, .mts, .m2ts, .dv, .mp4, .m4v, .ts, .webm`.



\### Offline (USB) portability



Copy `MiniKameraMP4Fixer.exe` together with its sibling `tools\\` directory onto a USB drive to run completely offline on any Windows PC.



\---



\## Running from source



```powershell

python -m pip install -r requirements.txt

python generate\_icon.py

python main.py

```



Tests:



```powershell

python -m compileall -q core ui main.py tests

python tests\\test\_command.py

```



`tests\\test\_command.py` verifies FFmpeg command generation rules (MJPEG + PCM + `yuvj420p` + odd dimensions, silent video, H.264 copy, all modes) and metadata/date/file-time helpers, including ensuring no `-map\_metadata` specifier contains `?`.



\## Rebuilding (`build\_exe.bat`)



`build\_exe.bat` runs these steps in order:



1\. `python -m pip install -r requirements.txt`

2\. Runs `python generate\_icon.py` if `app\_icon.ico` does not exist

3\. PyInstaller:



```powershell

python -m PyInstaller --noconfirm --clean --onefile --windowed --name "MiniKameraMP4Fixer" `

&#x20; --icon "app\_icon.ico" --collect-all customtkinter --collect-all tkinterdnd2 `

&#x20; --add-data "app\_icon.ico;." main.py

```



Output: `dist\\MiniKameraMP4Fixer.exe`



`requirements.txt`: `customtkinter`, `pillow`, `tkinterdnd2`, `pyinstaller`.



\---



\## Project structure



```text

main.py                  Entry point (freeze\_support + sys.argv drag-and-drop)

build\_exe.bat            Dependencies + icon + PyInstaller build script

generate\_icon.py         Generates app\_icon.ico using Pillow

requirements.txt         customtkinter, pillow, tkinterdnd2, pyinstaller

core/

&#x20; media\_engine.py        FFprobe analysis, FFmpeg command builder, thumbnails, verification, scanning

&#x20; metadata.py            ExifTool UTF-8 argfile handling, date priority, timezone fix, verification

&#x20; worker.py              Background queue, cancel, parallelism, ETA/speed, atomic .tmp.mp4 flow

&#x20; file\_times.py          Windows file timestamps via Win32 SetFileTime

&#x20; tools\_manager.py       FFmpeg / FFprobe / ExifTool detection, health check, auto install

ui/

&#x20; app.py                 Main window, settings panel, event loop

&#x20; components.py          Cards, badges, drop zone, dialogs, theming

&#x20; inspector.py           Technical Info \& EXIF Inspector window

tests/

&#x20; test\_command.py        FFmpeg command rules + metadata / date / file-time tests

```



Generated at runtime (ignored by Git): `tools\\` (FFmpeg, FFprobe, ExifTool), `dist\\` (EXE), `MP4\_Duzeltildi\\` (default output folder), `build\\` (PyInstaller temp files).



\---



\## Troubleshooting



| Symptom | Fix |

| --- | --- |

| Windows SmartScreen warns "Unknown publisher" | Normal for an unsigned EXE: click \*\*More info → Run anyway\*\* |

| Tool badges in the top bar show "Eksik" (Missing) | Click the badge and select \*\*İndir / Güncelle\*\* or \*\*Eksik Olanları Kur\*\* |

| Tool download blocked by proxy/firewall | Manual install: extract `ffmpeg.exe` + `ffprobe.exe` into `tools\\ffmpeg\\`, and `exiftool.exe` + the `exiftool\_files\\` folder into `tools\\exiftool\\` |

| Dates/times shift in Google Photos | Select your timezone (e.g., `+03:00 (Türkiye)`) and keep the Google Photos timezone fix toggle enabled |

| Videos show a 2010 date | Keep date source set to \*\*Akıllı\*\* (`smart`); fake `2010:06:29 00:00:00` tags are skipped and file timestamps are used |

| Slow conversion on older PCs | Automatically falls back to \*\*CPU (x264)\*\* when no supported GPU is found; choose \*\*Dengeli Boyut\*\* (Balanced) |

| Output files are too large | Switch from Lossless (CRF 0) to \*\*Birebir Retro\*\* (default), or \*\*Dengeli Boyut\*\* for smaller files |

| Drag-and-drop does not work | `tkinterdnd2` may have failed to load; file/folder picker buttons always work without crashing |



\### Known behaviors



\- ExifTool cannot write to RIFF AVI files (read-only). Metadata is read from the AVI source and written to the resulting MP4; source files are never altered.

\- ExifTool's `-@` argfile reads one raw argument per line without stripping quotes; arguments are therefore written unquoted in UTF-8, one per line (handles spaces and Turkish/Unicode paths cleanly).

\- Upstream tool sources: FFmpeg (https://www.gyan.dev/ffmpeg/builds/), ExifTool (https://exiftool.org).



\---



\## License



Licensed under the \*\*MIT License\*\* — see \[LICENSE](LICENSE) for details.

