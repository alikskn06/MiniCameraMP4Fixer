"""Otomatik testler: FFmpeg komut kuralları, metadata yardımcıları, dosya
tarihleri ve çıktı yolu kuralları.

Çalıştırma:  python tests\\test_command.py
"""

from __future__ import annotations

import datetime as dt
import array
import os
import sys
import tempfile
import time
import wave

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from core import knocks, media_engine, metadata as md, settings_store  # noqa: E402
from core.file_times import FileTimes, read_times, write_times  # noqa: E402
from core.media_engine import (  # noqa: E402
    MODE_ORDER,
    MediaInfo,
    NoiseProfile,
    build_audio_filter,
    build_ffmpeg_command,
    is_video_copy_mode,
    parse_noise_report,
    scan_folder,
    verify_output,
)
from core.worker import (  # noqa: E402
    Job,
    JobSettings,
    assign_output_paths,
    compute_output_path,
)

PASSED = 0
FAILED = []


def check(condition: bool, message: str) -> None:
    global PASSED
    if condition:
        PASSED += 1
        print(f"  [OK]   {message}")
    else:
        FAILED.append(message)
        print(f"  [FAIL] {message}")


def flag_values(cmd, flag: str):
    return [cmd[i + 1] for i, item in enumerate(cmd) if item == flag and i + 1 < len(cmd)]


def assert_no_question_mark(cmd, label: str) -> None:
    """-map_metadata belirteçlerinde ve değerlerinde '?' olmamalı."""
    bad = [item for item in cmd if item.startswith("-map_metadata") and "?" in item]
    for i, item in enumerate(cmd):
        if item.startswith("-map_metadata") and i + 1 < len(cmd):
            if "?" in cmd[i + 1]:
                bad.append(cmd[i + 1])
    check(not bad, f"{label}: -map_metadata argümanlarında '?' yok")


def mjpeg_pcm_info(**overrides) -> MediaInfo:
    data = dict(
        path="C:/test/Mini Kamera Çekim.avi",
        has_video=True,
        video_codec="mjpeg",
        width=641,
        height=481,
        fps=25.0,
        pix_fmt="yuvj420p",
        color_range="pc",
        has_audio=True,
        audio_codec="pcm_s16le",
        audio_sample_rate=22050,
        audio_channels=1,
        duration=10.5,
        size=1_000_000,
    )
    data.update(overrides)
    return MediaInfo(**data)


def h264_aac_info(**overrides) -> MediaInfo:
    data = dict(
        path="C:/test/kopya.avi",
        has_video=True,
        video_codec="h264",
        width=1920,
        height=1080,
        fps=30.0,
        pix_fmt="yuv420p",
        color_range="tv",
        has_audio=True,
        audio_codec="aac",
        audio_sample_rate=48000,
        audio_channels=2,
        duration=30.0,
        size=5_000_000,
    )
    data.update(overrides)
    return MediaInfo(**data)


def test_mjpeg_pcm_odd_dimensions() -> None:
    print("\n1) MJPEG + PCM + yuvj420p + tek piksel boyut (Hızlı Retro)")
    info = mjpeg_pcm_info()
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/test.tmp.mp4", "ffmpeg.exe")

    check(flag_values(cmd, "-c:v") == ["libx264"], "video libx264 ile kodlanıyor")
    check(flag_values(cmd, "-crf") == ["14"], "CRF 14")
    check(flag_values(cmd, "-preset") == ["slow"], "preset slow")
    check(flag_values(cmd, "-profile:v") == ["high"], "high profile")
    check(flag_values(cmd, "-pix_fmt") == ["yuv420p"], "pix_fmt yuv420p")
    check(flag_values(cmd, "-color_range") == ["tv"], "color_range tv")
    vf = flag_values(cmd, "-vf")
    check(len(vf) == 1, "-vf tek filtre zinciri")
    check("scale=in_range=full:out_range=tv:flags=accurate_rnd+full_chroma_int" in vf[0],
          "full-range → TV aralığı ölçeklemesi var")
    check("pad=ceil(iw/2)*2:ceil(ih/2)*2" in vf[0], "tek piksel için pad var")
    joined = " ".join(cmd)
    check("crop" not in joined and "scale=w=" not in joined, "crop veya küçültme yok")
    check(flag_values(cmd, "-c:a") == ["aac"], "ses AAC'ye kodlanıyor")
    check(flag_values(cmd, "-b:a") == ["128k"], "mono ses 128k")
    check(flag_values(cmd, "-ar") == ["44100"], "22050 Hz → 44100 Hz")
    check(flag_values(cmd, "-movflags") == ["+faststart+use_metadata_tags"], "movflags doğru")
    check(flag_values(cmd, "-fps_mode") == ["vfr"], "fps_mode vfr")
    check(flag_values(cmd, "-map_metadata") == ["0"], "-map_metadata 0")
    check(flag_values(cmd, "-map_metadata:s:v") == ["0:s:v"], "-map_metadata:s:v 0:s:v")
    check(flag_values(cmd, "-map_metadata:s:a") == ["0:s:a"], "-map_metadata:s:a 0:s:a")
    check("-progress" in cmd and "pipe:1" in cmd, "-progress pipe:1")
    check(cmd[-1] == "C:/out/test.tmp.mp4" and cmd[-2] == "-y", "çıktı yolu sonda ve -y ile")
    genpts_positions = [i for i, token in enumerate(cmd) if token == "+genpts"]
    input_position = cmd.index("-i") if "-i" in cmd else -1
    check(
        len(genpts_positions) == 1
        and 0 < genpts_positions[0] < input_position
        and cmd[genpts_positions[0] - 1] == "-fflags",
        "-fflags +genpts yalnızca -i öncesinde ve toplam 1 kez",
    )
    assert_no_question_mark(cmd, "MJPEG senaryosu")

    print("\n2) PCM stereo 48 kHz")
    info = mjpeg_pcm_info(audio_channels=2, audio_sample_rate=48000)
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/test.tmp.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-b:a") == ["192k"], "stereo ses 192k")
    check(flag_values(cmd, "-ar") == [], "standart 48000 Hz korunuyor (-ar yok)")

    print("\n3) ADPCM 44100 Hz stereo ve ADPCM 8000 Hz mono")
    info = mjpeg_pcm_info(audio_codec="adpcm_ima_wav", audio_channels=2, audio_sample_rate=44100)
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/test.tmp.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-ar") == [] and flag_values(cmd, "-b:a") == ["192k"],
          "ADPCM 44100 Hz → AAC 192k, örnekleme korunuyor")
    info = mjpeg_pcm_info(audio_codec="adpcm_ms", audio_channels=1, audio_sample_rate=8000)
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/test.tmp.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-ar") == ["44100"] and flag_values(cmd, "-b:a") == ["128k"],
          "ADPCM 8000 Hz mono → AAC 128k 44100 Hz")


def test_silent_video() -> None:
    print("\n4) Sessiz video (has_audio=False)")
    info = mjpeg_pcm_info(has_audio=False, audio_codec="", audio_channels=0,
                          audio_sample_rate=0)
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/silent.tmp.mp4", "ffmpeg.exe")
    check("-an" in cmd, "-an var")
    check("-map_metadata:s:a" not in cmd, "-map_metadata:s:a yok")
    check(flag_values(cmd, "-c:a") == [], "-c:a yok")
    check(flag_values(cmd, "-map") == ["0:v:0"], "yalnızca video akışı eşleniyor")
    check(flag_values(cmd, "-map_metadata") == ["0"], "-map_metadata 0 var")
    check(flag_values(cmd, "-map_metadata:s:v") == ["0:s:v"], "-map_metadata:s:v var")
    assert_no_question_mark(cmd, "Sessiz senaryo")


def test_h264_copy() -> None:
    print("\n5) H.264 + AAC kopyalama (Hızlı Retro)")
    info = h264_aac_info()
    check(is_video_copy_mode(info, "retro_fast") is True, "Hızlı Retro kopyalama kararı doğru")
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/copy.tmp.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-c:v") == ["copy"], "-c:v copy")
    check(flag_values(cmd, "-c:a") == ["copy"], "-c:a copy")
    check(flag_values(cmd, "-crf") == [], "yeniden kodlama parametresi yok")
    check(flag_values(cmd, "-vf") == [], "-vf yok")
    check(flag_values(cmd, "-pix_fmt") == [], "-pix_fmt yok")
    check(flag_values(cmd, "-map_metadata:s:a") == ["0:s:a"], "ses metadata eşlemesi var")
    assert_no_question_mark(cmd, "H.264 kopya senaryosu")

    print("\n6) H.264 tek piksel boyut → kopyalanmaz")
    info = h264_aac_info(width=1919)
    check(is_video_copy_mode(info, "retro_fast") is False, "tek piksel boyutta kopya yok")
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/odd.tmp.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-c:v") == ["libx264"], "libx264 ile yeniden kodlanıyor")
    check(flag_values(cmd, "-pix_fmt") == ["yuv420p"], "yuv420p")


def test_modes() -> None:
    print("\n7) Tüm modlar ve yasak karakter kontrolü")
    info = mjpeg_pcm_info()
    for mode in MODE_ORDER:
        cmd = build_ffmpeg_command(info, mode, "C:/out/x.tmp.mp4", "ffmpeg.exe")
        assert_no_question_mark(cmd, f"mod={mode}")
        check(flag_values(cmd, "-movflags") == ["+faststart+use_metadata_tags"],
              f"mod={mode}: movflags")
        check(cmd.count("-map_metadata") == 1, f"mod={mode}: tek -map_metadata 0")

    check(MODE_ORDER == ("retro_grain", "retro_fast", "lossless"), "yalnızca üç mod var")
    copyable = h264_aac_info()
    check(all(is_video_copy_mode(copyable, mode) and not is_video_copy_mode(copyable, mode, 90)
              for mode in MODE_ORDER), "uyumlu H.264 her modda kopyalanıyor, döndürmede kodlanıyor")
    cmd = build_ffmpeg_command(info, "lossless", "C:/out/x.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-crf") == ["0"] and flag_values(cmd, "-preset") == ["superfast"],
          "Kayıpsız: CRF 0 / preset superfast")
    vf_lossless = " ".join(flag_values(cmd, "-vf"))
    cmd = build_ffmpeg_command(info, "retro_grain", "C:/out/x.mp4", "ffmpeg.exe")
    check(flag_values(cmd, "-crf") == ["13"] and flag_values(cmd, "-preset") == ["fast"]
          and flag_values(cmd, "-tune") == ["grain"], "Retro: CRF 13 / fast / grain")
    cmd = build_ffmpeg_command(info, "retro_fast", "C:/out/x.mp4", "ffmpeg.exe",
                               hw_encoder="h264_nvenc")
    check(flag_values(cmd, "-rc") == ["constqp"] and flag_values(cmd, "-qp") == ["14"],
          "Hızlı Retro NVENC: sabit QP 14")
    check("in_range=full" not in vf_lossless, "CRF 0'da full-range ölçeklemesi yok")
    check("pad=ceil(iw/2)*2:ceil(ih/2)*2" in vf_lossless, "CRF 0'da tek piksel pad var")


def test_metadata_helpers() -> None:
    print("\n8) Metadata / tarih / GPS yardımcıları")
    tz3 = md.resolve_timezone("+03:00")
    check(md.format_offset(tz3, dt.datetime(2024, 5, 1, 12, 0)) == "+03:00", "ofset biçimi +03:00")
    check(md.resolve_timezone("system") is not None, "sistem saat dilimi çözülüyor")
    check(md.resolve_timezone("UTC") == dt.timezone.utc, "UTC çözülüyor")

    parsed = md.parse_datetime_value("2023:07:14 18:30:45")
    check(parsed is not None and parsed[0] == dt.datetime(2023, 7, 14, 18, 30, 45),
          "ExifTool tarihi ayrıştırılıyor")
    check(parsed[1] is None, "naive tarihte ofset yok")
    parsed = md.parse_datetime_value("2023-07-14T18:30:45+03:00")
    check(parsed is not None and parsed[1] == 180, "ISO tarih + ofset")
    check(md.parse_datetime_value("0000:00:00 00:00:00") is None, "geçersiz tarih reddediliyor")

    meta = {
        "XMP-xmp:CreateDate": "2020:01:01 10:00:00",
        "QuickTime:CreateDate": "2021:06:15 08:00:00",
        "EXIF:DateTimeOriginal": "2019:03:05 14:20:00",
        "RIFF:DateTimeOriginal": "2018:11:11 11:11:11",
    }
    picked = md.pick_date(meta, "", tz3, use_file_time=False)
    check(picked is not None and picked.source == "EXIF:DateTimeOriginal",
          "Öncelik sırası: EXIF:DateTimeOriginal kazanıyor")
    check(picked.local_dt == dt.datetime(2019, 3, 5, 14, 20, 0), "tarih değeri doğru")

    meta2 = {"RIFF:DateTimeOriginal": "2018:11:11 11:11:11",
             "QuickTime:CreateDate": "2022:02:02 02:02:02"}
    picked2 = md.pick_date(meta2, "", tz3, use_file_time=False)
    check(picked2 is not None and picked2.source == "RIFF:DateTimeOriginal",
          "RIFF:DateTimeOriginal önceliği")

    with tempfile.NamedTemporaryFile(suffix=".avi", delete=False) as handle:
        temp_path = handle.name
    try:
        stamp = dt.datetime(2017, 4, 3, 9, 8, 7).timestamp()
        os.utime(temp_path, (stamp, stamp))
        fallback = md.pick_date({}, temp_path, tz3, use_file_time=True)
        check(fallback is not None and fallback.source == md.FILE_TIME_SOURCE_LABEL,
              "gömülü tarih yokken dosya tarihi kullanılıyor")
        check(fallback is not None and fallback.local_dt.strftime("%Y-%m-%d %H:%M") == "2017-04-03 09:08",
              "dosya tarihi doğru okunuyor")
        check(md.pick_date({}, temp_path, tz3, use_file_time=False) is None,
              "dosya tarihi kapalıyken None dönüyor")
    finally:
        os.remove(temp_path)

    meta3 = {"Keys:CreationDate": "2023:07:14 18:30:45+00:00"}
    picked3 = md.pick_date(meta3, "", tz3, use_file_time=False)
    check(picked3 is not None and picked3.local_dt == dt.datetime(2023, 7, 14, 21, 30, 45),
          "+00:00 değeri +03:00'e çevriliyor")

    check(md.parse_gps_pair("41.0082 28.9784") == (41.0082, 28.9784), "ondalık GPS çifti")
    check(md.parse_gps_pair("41.0082 N, 28.9784 E") == (41.0082, 28.9784), "yön harfli GPS")
    dms = md.parse_gps_pair("41 deg 0' 29.52\" N, 28 deg 58' 42.24\" E")
    check(dms is not None and abs(dms[0] - 41.0082) < 1e-3 and abs(dms[1] - 28.9784) < 1e-3,
          "DMS GPS ayrıştırma")
    check(md.extract_gps({"Keys:GPSCoordinates": "+41.0082+28.9784+12.0/"}) == (41.0082, 28.9784),
          "Keys:GPSCoordinates ayrıştırma")
    check(md.extract_gps({"EXIF:GPSLatitude": "41.0082", "EXIF:GPSLongitude": "28.9784"})
          == (41.0082, 28.9784), "EXIF lat/lon ayrıştırma")

    candidate = md.DateCandidate(local_dt=dt.datetime(2023, 7, 14, 18, 30, 45))
    args = md.build_date_pass_args(candidate, tz3, "C:/out/çıktı dosyası.tmp.mp4",
                                   fix_google_tz=True)
    check("-QuickTime:CreateDate=2023:07:14 15:30:45+00:00" in args, "QuickTime UTC yazılıyor")
    check("-QuickTime:MediaCreateDate=2023:07:14 15:30:45+00:00" in args, "MediaCreateDate UTC")
    check("-QuickTime:TrackCreateDate=2023:07:14 15:30:45+00:00" in args, "TrackCreateDate UTC")
    check("-Keys:CreationDate=2023:07:14 18:30:45+03:00" in args, "Keys yerel ofsetli")
    check("-XMP:DateTimeOriginal=2023-07-14T18:30:45+03:00" in args, "XMP yerel ofsetli")
    check("C:/out/çıktı dosyası.tmp.mp4" in args, "hedef yol argümanlarda")
    args_plain = md.build_date_pass_args(candidate, tz3, "x.mp4", fix_google_tz=False)
    check("-QuickTime:CreateDate=2023:07:14 18:30:45" in args_plain,
          "saat dilimi düzeltmesi kapalıyken ofsetsiz yazılıyor")
    check(any(a.startswith("-Keys:CreationDate=2023:07:14 18:30:45") and "+" not in a
              for a in args_plain), "Keys ofsetsiz")

    copy_args = md.build_copy_pass_args("C:/kaynak/şğüöç ı.avi", "C:/hedef/çıktı.tmp.mp4")
    check("-all:all>all:all" in copy_args, "-all:all>all:all var")
    for exclude in ("--File:all", "--System:all", "--MajorBrand", "--MinorVersion",
                    "--CompatibleBrands", "--MediaDataSize", "--MediaDataOffset",
                    "--Orientation", "--Rotation"):
        check(exclude in copy_args, f"{exclude} hariç tutuluyor")
    for mapping in ("-Keys:Make<Make", "-Keys:Model<Model", "-UserData:Make<Make",
                    "-UserData:Model<Model", "-Keys:Software<Software", "-Keys:Artist<Artist",
                    "-UserData:Description<Description", "-UserData:Comment<Comment",
                    "-Keys:GPSCoordinates<GPSCoordinates",
                    "-UserData:GPSCoordinates<GPSCoordinates",
                    "-Keys:GPSCoordinates<Composite:GPSPosition",
                    "-UserData:GPSCoordinates<Composite:GPSPosition", "-XMP:All<XMP:All",
                    "-TagsFromFile"):
        check(mapping in copy_args, f"{mapping} eşlemesi var")
    check("-overwrite_original" in copy_args, "-overwrite_original var")

    arg_line = md._quote_arg("C:\\Türkçe Klasör\\şarkı ışığı.avi")
    check(arg_line == "C:\\Türkçe Klasör\\şarkı ışığı.avi",
          "argfile satırı olduğu gibi yazılıyor (boşluk + Türkçe karakter korunur)")
    check('"' not in arg_line, "argfile satırında tırnak yok (ExifTool tırnakları kaldırmaz)")

    # Argfile içeriği: UTF-8, satır başına tek argüman
    argfile = md.write_argfile(["-overwrite_original", "-Artist=Çağrı Şen",
                                "C:\\Türkçe Klasör\\şarkı ışığı.avi"])
    try:
        with open(argfile, "r", encoding="utf-8") as handle:
            written = handle.read().split("\n")
        check(written[0] == "-overwrite_original", "argfile 1. satır doğru")
        check(written[1] == "-Artist=Çağrı Şen", "argfile Türkçe karakterler UTF-8 yazılıyor")
        check(written[2] == "C:\\Türkçe Klasör\\şarkı ışığı.avi",
              "argfile boşluklu yol tek satırda")
    finally:
        os.remove(argfile)


def test_output_paths() -> None:
    print("\n9) Çıktı yolu kuralları")
    job = Job(id=1, source_path=os.path.abspath("C:/Kamera/alt/klip.avi"),
              base_dir=os.path.abspath("C:/Kamera"), rel_dir="alt")
    out = compute_output_path(job, JobSettings())
    check(out.endswith(os.path.join("MP4_Duzeltildi", "alt", "klip.mp4")),
          "varsayılan çıktı: kaynak klasör/MP4_Duzeltildi + alt klasör")
    out2 = compute_output_path(job, JobSettings(output_dir=os.path.abspath("C:/Sabit")))
    check(out2.endswith(os.path.join("Sabit", "alt", "klip.mp4")), "özel çıktı klasörü")

    same = Job(id=2, source_path=os.path.abspath("C:/Kamera/klip.mp4"),
               base_dir=os.path.abspath("C:/Kamera"), rel_dir="")
    out3 = compute_output_path(same, JobSettings(output_dir=os.path.abspath("C:/Kamera")))
    check(out3.endswith("klip_duzeltilmis.mp4"), "orijinal mp4 ezilmiyor (yeniden adlandırma)")


def test_file_times() -> None:
    print("\n10) Windows dosya tarihleri")
    fd, path = tempfile.mkstemp(suffix=".bin")
    os.close(fd)
    try:
        wanted = FileTimes(created=1_500_000_000.0, modified=1_600_000_000.0,
                           accessed=1_550_000_000.0)
        ok = write_times(path, wanted)
        current = read_times(path)
        check(abs(current.modified - wanted.modified) < 2, "değiştirme zamanı yazıldı")
        check(abs(current.accessed - wanted.accessed) < 2, "erişim zamanı yazıldı")
        if sys.platform == "win32":
            check(ok, "Win32 SetFileTime başarılı")
            check(abs(current.created - wanted.created) < 2, "oluşturma zamanı yazıldı")
    finally:
        try:
            os.remove(path)
        except OSError:
            pass


# Gerçek bir mini kameradan ölçülen gürültü (AudioRepairTest.kt ile aynı değerler)
CAMERA_NOISE = NoiseProfile((-41.7, -40.3, -41.2, -41.5, -42.7, -42.0, -41.3, -42.5,
                             -50.7, -62.9, -67.9), 19.0)
CAMERA_BANDS = "22|23|20|18|15|14|13|10|0|-14|-24|-24|-24|-24|-24"


def knock_levels():
    """-60 dB zemin; 100-103 takırtı, 300-339 uzun "ş" sesi, 500 zayıf, 700/702 bitişik."""
    levels = [-60.0] * 1000
    levels[100:104] = [-10.0] * 4
    levels[300:340] = [-20.0] * 40
    levels[500] = -39.0
    levels[700] = levels[702] = -15.0
    return levels


def test_knocks() -> None:
    print("\n17) Takırtı temizleme")
    found = knocks.find_knocks(knock_levels())
    check(found == [(99, 105), (699, 704)], "kısa patlamalar bulunuyor, uzun sesler korunuyor")
    check(knocks.find_knocks([]) == [], "boş kayıtta takırtı yok")
    quiet, loud = b"\0" * 64, b"\0\x80" * 32
    levels = knocks.frame_levels(quiet + loud + b"\0")
    check(len(levels) == 2 and levels[0] < -99 and abs(levels[1]) < 0.01, "kare seviyeleri doğru")
    with tempfile.TemporaryDirectory() as folder:
        path = os.path.join(folder, "g.wav")
        knocks.write_gain(path, [(10, 12)], 20, start=0.01)
        with wave.open(path) as handle:
            curve = array.array("h", handle.readframes(handle.getnframes()))
        check(len(curve) == 20 * 8 - 40 + 5 * 4000 and curve[40] == curve[55] == 32767
              and curve[33] == curve[62] == 0 and 0 < curve[36] < 32767,
              "kısma eğrisi doğru yerde ve yumuşak geçişli")
    check(knocks.escape_filter_path("C:\\a'b [1].wav") == "C\\\\:/a\\\\\\'b \\[1\\].wav",
          "filtre içindeki dosya yolu kaçışlı")
    chain = build_audio_filter("light", CAMERA_NOISE, "g.wav")
    check(chain.startswith("aresample=48000,acrossover=") and "amovie=g.wav" in chain
          and chain.index("amix") < chain.index("afftdn"), "takırtı gürültüden önce temizleniyor")
    check("amovie" not in build_audio_filter("off", CAMERA_NOISE, "g.wav"), "kapalıyken uygulanmıyor")
    h264 = h264_aac_info()
    check(media_engine.is_video_copy_mode(h264, "lossless")
          and media_engine.estimate_output_bytes(h264, "lossless") == 0,
          "birebir mod uyumlu H.264'ü kopyalıyor")
    check(media_engine.estimate_output_bytes(mjpeg_pcm_info(), "lossless") > 0
          and media_engine.DEFAULT_MODE == MODE_ORDER[0] == "retro_grain", "varsayılan mod her yerde açılan Retro")


def noise_report(levels) -> str:
    """Her pencerede bütün bantları aynı seviyede olan örnek tarama çıktısı."""
    return "\n".join(f"lavfi.astats.{band}.RMS_level={level}"
                     for level in levels for band in range(1, 12))


def test_audio_levels() -> None:
    print("\n11) Ses düzeltme seviyeleri")
    info = h264_aac_info()
    tail = "loudnorm=I=-16:TP=-1.5:LRA=11,aresample=async=1:first_pts=0"
    cmd = build_ffmpeg_command(info, "retro_fast", "x.mp4")
    check(flag_values(cmd, "-c:a") == ["copy"] and "-af" not in cmd,
          "varsayılan kapalı: AAC ses kopyalanıyor")

    noise = CAMERA_NOISE
    cmd = build_ffmpeg_command(info, "retro_fast", "x.mp4", audio_level="light", noise=noise)
    check(flag_values(cmd, "-c:v") == ["copy"] and flag_values(cmd, "-c:a") == ["aac"],
          "hafif: video kopyalanırken ses yeniden kodlanıyor")
    check(flag_values(cmd, "-af") == [
        "highpass=f=100,highpass=f=100,aresample=48000,afftdn=nr=12:nf=-33:rf=-80:nt=custom:"
        f"bn={CAMERA_BANDS},asetpts=PTS-0.025/TB," + tail],
        "hafif zincir doğru")
    check(flag_values(cmd, "-ar") == ["48000"], "loudnorm sonrası örnekleme sabitleniyor")
    check(build_audio_filter("strong", noise) == (
        "adeclick,highpass=f=100,highpass=f=100,aresample=48000,afftdn=nr=24:nf=-30:rf=-80:"
        f"nt=custom:bn={CAMERA_BANDS},asetpts=PTS-0.025/TB,equalizer=f=2800:t=q:w=0.9:g=3," + tail), "güçlü zincir doğru")
    check("nf=-40:tn=1" in build_audio_filter("strong"),
          "ölçüm yoksa gürültü izleme kullanılıyor")
    check("nf=-42:" in build_audio_filter("strong", NoiseProfile((-60.0,) * 11, 1.5)),
          "sürekli sesli kayıtta gürültü tabanı fazla yükseltilmiyor")
    check("nf=-20:" in build_audio_filter("strong", NoiseProfile((-10.0,) * 11))
          and "nf=-80:" in build_audio_filter("light", NoiseProfile((-100.0,) * 11)),
          "gürültü tabanı afftdn sınırlarında kalıyor")
    silent = mjpeg_pcm_info(has_audio=False)
    cmd = build_ffmpeg_command(silent, "retro_fast", "x.mp4", audio_level="strong")
    check("-an" in cmd and "-af" not in cmd, "sessiz videoda ses filtresi yok")

    profile = parse_noise_report(
        noise_report(["-inf"] * 50 + [-50.0] * 20 + [-20.0] * 20))
    check(profile is not None and profile.floors == (-50.0,) * 11
          and round(profile.spread, 3) == 30.0, "dijital sessizlik ölçüme katılmıyor")
    check(parse_noise_report(noise_report(["-inf"] * 50)) is None, "tam sessiz kayıtta profil yok")



def test_metadata_privacy() -> None:
    print("\n12) Metadata aktarımı kapalı / tarih argümanları")
    info = mjpeg_pcm_info(tags={"artist": "Ali", "location": "+41.0+029.0/"})
    cmd = build_ffmpeg_command(info, "retro_fast", "x.mp4", copy_metadata=False,
                               google_photos_tz_fix=False,
                               resolved_date=dt.datetime(2024, 1, 2, 3, 4, 5),
                               tz_offset="+03:00")
    check(flag_values(cmd, "-map_metadata") == ["-1"] and "-map_metadata:s:v" not in cmd,
          "aktarım kapalıyken kaynak etiketleri kopyalanmıyor")
    joined = " ".join(cmd)
    check("location=" not in joined and "artist=" not in joined, "konum ve sanatçı yazılmıyor")
    check("creation_time=2024-01-02T00:04:05.000000Z" in joined, "tarih yine de UTC yazılıyor")
    check(flag_values(cmd, "-movflags") == ["+faststart"], "TZ düzeltmesi kapalı → klasik atomlar")

    cmd = build_ffmpeg_command(info, "retro_fast", "x.mp4", write_date_tag=False,
                               resolved_date=dt.datetime(2024, 1, 2, 3, 4, 5))
    check("date=" in flag_values(cmd, "-metadata"),
          "ExifTool varken saatsiz 'date' etiketi yazılmıyor")

    system = md.resolve_timezone("system")
    for month in (1, 7):
        naive = dt.datetime(2024, month, 15, 12, 0)
        check(naive.replace(tzinfo=system).utcoffset() == naive.astimezone().utcoffset(),
              f"sistem saat dilimi ofseti tarihe göre hesaplanıyor (ay {month})")
        aware = naive.astimezone(dt.timezone.utc)
        check(aware.astimezone(system).replace(tzinfo=None) == naive,
              f"UTC → sistem saati dönüşümü doğru (ay {month})")


def test_unique_outputs_and_scan() -> None:
    print("\n13) Benzersiz çıktı adları ve klasör tarama")
    base = os.path.abspath("C:/Kamera")
    jobs = [Job(id=i, source_path=os.path.join(base, name), base_dir=base)
            for i, name in enumerate(("a.avi", "a.mov", "a.MOV.avi", "b.avi"), 1)]
    other = os.path.abspath("C:/Baska")
    jobs.append(Job(id=9, source_path=os.path.join(other, "a.avi"), base_dir=other))
    jobs.append(Job(id=10, source_path=os.path.join(other, "alt", "a.avi"),
                    base_dir=os.path.join(other, "alt")))
    assign_output_paths(jobs, JobSettings(output_dir=os.path.abspath("C:/Cikti")))
    names = [os.path.basename(job.output_path) for job in jobs]
    check(names == ["a.mp4", "a_mov.mp4", "a.MOV.mp4", "b.mp4", "a_avi.mp4", "a_avi_2.mp4"],
          f"aynı adlı kaynaklar ayrı çıktı alıyor ({', '.join(names)})")
    same_dir = [Job(id=1, source_path=os.path.join(base, "k.avi"), base_dir=base),
                Job(id=2, source_path=os.path.join(base, "k.mp4"), base_dir=base)]
    assign_output_paths(same_dir, JobSettings(output_dir=base))
    outputs = {job.output_path for job in same_dir}
    check(len(outputs) == 2 and same_dir[1].source_path not in outputs,
          "kuyruktaki kaynak MP4 başka bir işin çıktısıyla ezilmiyor")

    with tempfile.TemporaryDirectory() as folder:
        for rel in ("x.avi", "yarim.tmp.mp4", "MP4_Duzeltildi/x.mp4", "alt/y.mp4"):
            path = os.path.join(folder, rel)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            open(path, "wb").close()
        found = [os.path.relpath(p, folder).replace("\\", "/")
                 for p in scan_folder(folder, extensions=(".avi", ".mp4"))]
        check(found == ["x.avi", "alt/y.mp4"], "kendi çıktıları ve geçici dosyalar taranmıyor")
        check(scan_folder(os.path.join(folder, "MP4_Duzeltildi"), extensions=(".mp4",)) != [],
              "çıktı klasörü açıkça seçilirse taranıyor")


def test_verify_rotation() -> None:
    print("\n14) Döndürülmüş çıktının doğrulanması")
    source = mjpeg_pcm_info(width=641, height=480, duration=0.0)
    original = media_engine.analyze_media
    fd, path = tempfile.mkstemp(suffix=".mp4")
    os.write(fd, b"x")
    os.close(fd)
    try:
        def result(width, height, src=source, **kwargs):
            media_engine.analyze_media = lambda *_a, **_k: h264_aac_info(
                width=width, height=height)
            return verify_output(path, src, **kwargs).ok
        check(result(480, 642, rotate=90), "90°: genişlik/yükseklik yer değiştiriyor")
        check(not result(642, 480, rotate=90), "90° uygulanmamışsa hata veriyor")
        check(result(642, 480, rotate=180), "180°: boyut aynı")
        tagged = mjpeg_pcm_info(width=640, height=480, duration=0.0, rotation=-90)
        check(result(480, 640, tagged), "kaynak dönüş etiketi yeniden kodlamada uygulanıyor")
        check(result(640, 480, tagged, was_copy=True), "kopyada boyut değişmiyor")
        check(result(640, 480, tagged, rotate=270), "etiket + 270° → özgün yönelim")
    finally:
        media_engine.analyze_media = original
        os.remove(path)


def test_settings_store() -> None:
    print("\n15) Ayarların saklanması")
    with tempfile.TemporaryDirectory() as folder:
        path = os.path.join(folder, "alt", "settings.json")
        check(settings_store.load_settings(path) == {}, "dosya yokken boş")
        check(settings_store.save_settings({"audio_level": "strong", "ad": "ığş"}, path)
              and settings_store.load_settings(path) == {"audio_level": "strong", "ad": "ığş"},
              "yazılan ayarlar aynen okunuyor")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("{bozuk")
        check(settings_store.load_settings(path) == {}, "bozuk dosya yok sayılıyor")


def test_noise_scan_process() -> None:
    print("\n16) Gürültü ölçümü süreci")
    original = media_engine.popen_hidden

    def fake(code: str):
        media_engine.popen_hidden = lambda _cmd: original([sys.executable, "-c", code])

    try:
        fake("for i in range(20):\n for b in range(1, 12): "
             "print(f'lavfi.astats.{b}.RMS_level={-60 + i}.0')")
        noise = media_engine.measure_noise("x.avi")
        check(noise is not None and noise.floors == (-58.0,) * 11
              and round(noise.spread, 3) == 16.0, "ölçüm çıktısı okunuyor")
        fake("import time; time.sleep(30)")
        started = time.time()
        noise = media_engine.measure_noise("x.avi", on_start=lambda proc: proc.terminate())
        check(noise is None and time.time() - started < 10, "ölçüm yarıda kesilebiliyor")
        check(media_engine.measure_noise("x.avi", timeout=0.5) is None, "zaman aşımı ölçümsüz sürüyor")
    finally:
        media_engine.popen_hidden = original


def main() -> int:
    print("=" * 70)
    print("Mini Kamera MP4 Dönüştürücü — otomatik testler")
    print("=" * 70)
    test_mjpeg_pcm_odd_dimensions()
    test_silent_video()
    test_h264_copy()
    test_modes()
    test_metadata_helpers()
    test_output_paths()
    test_file_times()
    test_audio_levels()
    test_metadata_privacy()
    test_unique_outputs_and_scan()
    test_verify_rotation()
    test_settings_store()
    test_noise_scan_process()
    test_knocks()

    print("\n" + "=" * 70)
    if FAILED:
        print(f"SONUÇ: {PASSED} test geçti, {len(FAILED)} test BAŞARISIZ:")
        for message in FAILED:
            print("  - " + message)
        return 1
    print(f"SONUÇ: TÜM TESTLER GEÇTİ ({PASSED} kontrol)")
    return 0


if __name__ == "__main__":
    sys.exit(main())