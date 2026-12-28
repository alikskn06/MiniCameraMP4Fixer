"""Medya motoru: FFprobe analizi, FFmpeg komut üretimi, önizleme (thumbnail)
çıkarma, çıktı doğrulama ve klasör tarama yardımcıları.

Tasarım kuralları
-----------------
* Hiçbir `-map_metadata` argümanında `?` karakteri KULLANILMAZ
  (FFmpeg "Trailing garbage at the end of a stream specifier: ?" hatası verir).
* Video asla kırpılmaz, ölçeklenmez; yalnızca tek piksel boyutlar için
  1 piksellik siyah kenar (pad) eklenir.
* Full-range (pc / yuvj*) kaynaklar yeniden kodlanırken TV aralığına
  ölçeklenir (kontrast/renk bozulması olmadan).
"""

from __future__ import annotations

import datetime as dt
import json
import math
import os
import re
import subprocess
import sys
from dataclasses import dataclass, field
from typing import Callable, Dict, List, Optional, Sequence, Tuple

from core import knocks

# --------------------------------------------------------------------------- #
# Sabitler
# --------------------------------------------------------------------------- #

DEFAULT_VIDEO_EXTENSIONS: Tuple[str, ...] = (".avi",)

EXTRA_VIDEO_EXTENSIONS: Tuple[str, ...] = (
    ".mov", ".mkv", ".wmv", ".mpg", ".mpeg", ".3gp", ".flv", ".mts", ".m2ts",
    ".dv", ".mp4", ".m4v", ".ts", ".webm", ".vob", ".asf", ".ogv",
)

ALL_VIDEO_EXTENSIONS: Tuple[str, ...] = DEFAULT_VIDEO_EXTENSIONS + EXTRA_VIDEO_EXTENSIONS

# Varsayılan çıktı alt klasörü ve dönüştürme sürerken kullanılan geçici uzantı
OUTPUT_SUBDIR_NAME = "MP4_Duzeltildi"
TEMP_OUTPUT_SUFFIX = ".tmp.mp4"

# MP4 kapsayıcısına olduğu gibi kopyalanabilen ses codec'leri
MP4_SAFE_AUDIO_CODECS = ("aac", "mp3")

# FFmpeg / ExifTool için "standart" örnekleme oranları
STANDARD_SAMPLE_RATES = (32000, 44100, 48000)

# Ses düzeltme seviyeleri (Android ile aynı anahtarlar): (etiket, anahtar)
AUDIO_LEVEL_CHOICES: Tuple[Tuple[str, str], ...] = (
    ("Kapalı (Orijinal ses)", "off"),
    ("Hafif (Dip gürültüsü azalt + ses dengele)", "light"),
    ("Güçlü (Mini kamera — çok kötü ses)", "strong"),
)
AUDIO_LEVELS: Tuple[str, ...] = tuple(key for _label, key in AUDIO_LEVEL_CHOICES)
AUDIO_LEVEL_DESCRIPTIONS: Dict[str, str] = {
    "off": "Ses filtrelenmez; kaynaktaki hâliyle aktarılır.",
    "light": ("Takırtılar silinir, uğultu ve hışırtı hafifçe azaltılır, ses "
              "yüksekliği dengelenir. "
              "Doğal tını korunur."),
    "strong": ("Takırtı, uğultu ve hışırtı güçlü biçimde temizlenir, konuşma öne "
               "çıkarılır. Müzik ve ortam sesleri bir miktar zayıflayabilir."),
}

# Dönüştürme modları
# Yalnızca gerekli üç mod: her yerde açılan yavaş/hızlı seçenek ve kayıpsız arşiv.
# İlk mod varsayılandır.
MODES: Dict[str, Dict[str, object]] = {
    "retro_grain": {
        "label": "Retro — Aslına En Yakın (CPU, yavaş)",
        "description": (
            "İzlemek ve paylaşmak için (varsayılan). Her yerde açılır; kameranın retro, "
            "kumlu görüntüsünü korur, aslından farkı gözle görülmez. En yavaş moddur, "
            "dosya .avi'nin yaklaşık 2 katıdır."
        ),
        "warning": None,
        "crf": 13,
        "preset": "fast",
    },
    "retro_fast": {
        "label": "Hızlı Retro — Aslına Çok Yakın (GPU)",
        "description": (
            "Uzun veya çok sayıda video için. Her yerde açılır; Retro'ya çok yakın sonucu "
            "ekran kartıyla birkaç kat hızlı verir. Dosya .avi'nin yaklaşık 2 katıdır. "
            "Ekran kartı yoksa CPU kullanılır."
        ),
        "warning": None,
        "crf": 14,
        "preset": "slow",
    },
    "lossless": {
        "label": "Kayıpsız Arşiv — Her Piksel Aynı (CPU)",
        "description": (
            "Orijinal kaliteyi saklamak için. Görüntü bit düzeyinde aynen aktarılır, hiçbir piksel "
            "değişmez. Dosya çok büyüktür: .avi'nin yaklaşık 6 katı."
        ),
        "warning": (
            "Her yerde açılmaz: Google Fotoğraflar, telefonlar ve bazı oynatıcılar "
            "açmayabilir (VLC açar)."
        ),
        "crf": 0,
        # Kayıpsızda ön ayar yalnızca hızı ve boyutu değiştirir, pikseller hep aynıdır.
        "preset": "superfast",
    },
}

MODE_ORDER: Tuple[str, ...] = ("retro_grain", "retro_fast", "lossless")
DEFAULT_MODE = MODE_ORDER[0]

# Kayıpsız çıktı piksel başına yaklaşık bu kadar bayt tutar (kumlu gerçek kayıtlarda ölçüldü)
_LOSSLESS_BYTES_PER_PIXEL = 0.35

# GPU ile yeniden kodlamaya izin verilen modlar
GPU_ELIGIBLE_MODES: Tuple[str, ...] = ("retro_fast",)

# Yalnızca CPU (x264) ile çalışan modlar — `use_gpu=True` verilse bile GPU kullanılmaz.
CPU_ONLY_MODES: Tuple[str, ...] = ("retro_grain", "lossless")

GPU_ENCODERS: Tuple[str, ...] = ("h264_nvenc", "h264_amf", "h264_qsv")


# --------------------------------------------------------------------------- #
# Alt süreç yardımcıları (konsol penceresi açmadan)
# --------------------------------------------------------------------------- #

def hidden_subprocess_kwargs() -> Dict[str, object]:
    """Windows'ta siyah konsol penceresi açılmasını engelleyen kwargs."""
    kwargs: Dict[str, object] = {}
    if sys.platform == "win32":
        kwargs["creationflags"] = 0x08000000  # CREATE_NO_WINDOW
        si = subprocess.STARTUPINFO()
        si.dwFlags |= subprocess.STARTF_USESHOWWINDOW
        si.wShowWindow = 0  # SW_HIDE
        kwargs["startupinfo"] = si
    return kwargs


def run_hidden(cmd: Sequence[str], timeout: Optional[float] = None,
               cwd: Optional[str] = None) -> subprocess.CompletedProcess:
    """Komutu penceresiz çalıştırır ve tamamlanmasını bekler."""
    kwargs = hidden_subprocess_kwargs()
    return subprocess.run(
        list(cmd),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        stdin=subprocess.DEVNULL,
        timeout=timeout,
        cwd=cwd,
        **kwargs,
    )


def popen_hidden(cmd: Sequence[str], cwd: Optional[str] = None) -> subprocess.Popen:
    """Komutu penceresiz başlatır (Popen)."""
    kwargs = hidden_subprocess_kwargs()
    return subprocess.Popen(
        list(cmd),
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        stdin=subprocess.DEVNULL,
        cwd=cwd,
        **kwargs,
    )


def decode_bytes(data: bytes) -> str:
    """Windows çıktılarını güvenli biçimde metne çevirir."""
    if not data:
        return ""
    for enc in ("utf-8", "cp857", "cp1254"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            continue
    return data.decode("utf-8", errors="replace")


# --------------------------------------------------------------------------- #
# GPU (donanım) kodlayıcı algılama
# --------------------------------------------------------------------------- #

# Denenecek kodlayıcılar: (kodlayıcı adı, kullanıcı etiketi, test piksel formatı)
_HW_ENCODER_CANDIDATES: Tuple[Tuple[str, str, str], ...] = (
    ("h264_nvenc", "NVIDIA NVENC", "yuv420p"),
    ("h264_amf", "AMD AMF", "yuv420p"),
    ("h264_qsv", "Intel QSV", "nv12"),
)

# ffmpeg_path bazlı bellek içi önbellek
_HW_ENCODER_CACHE: Dict[str, Tuple[str, str]] = {}


def detect_hw_encoder(ffmpeg_path: str = "ffmpeg") -> Tuple[str, str]:
    """Çalışan donanım (GPU) H.264 kodlayıcısını mini testle algılar.

    Sırayla NVIDIA NVENC → AMD AMF → Intel QSV denenir; hiçbiri çalışmazsa
    ("libx264", "CPU (x264)") döner. Sonuç ffmpeg_path bazlı önbelleğe alınır.
    """
    key = str(ffmpeg_path or "ffmpeg")
    cached = _HW_ENCODER_CACHE.get(key)
    if cached is not None:
        return cached

    for encoder, label, pix_fmt in _HW_ENCODER_CANDIDATES:
        cmd = [
            key, "-hide_banner", "-nostdin", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=black:s=256x256:d=1",
            "-frames:v", "1",
            "-c:v", encoder,
            "-pix_fmt", pix_fmt,
            "-f", "null", "-",
        ]
        try:
            proc = run_hidden(cmd, timeout=5)
        except Exception:
            continue
        if proc.returncode == 0:
            result = (encoder, label)
            _HW_ENCODER_CACHE[key] = result
            return result

    result = ("libx264", "CPU (x264)")
    _HW_ENCODER_CACHE[key] = result
    return result


def compute_gop(info: "MediaInfo") -> int:
    """1 saniyelik keyframe (GOP) aralığı: max(15, min(60, round(fps)))."""
    fps = info.fps if (info.fps and 0 < info.fps < 1000) else 30.0
    try:
        return max(15, min(60, int(round(float(fps)))))
    except (TypeError, ValueError):
        return 30


# --------------------------------------------------------------------------- #
# Veri sınıfları
# --------------------------------------------------------------------------- #

def _safe_float(value, default: Optional[float] = None) -> Optional[float]:
    try:
        if value is None:
            return default
        f = float(value)
        if f != f:  # NaN
            return default
        return f
    except (TypeError, ValueError):
        return default


def _safe_int(value, default: int = 0) -> int:
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return default


def parse_fps(rate: Optional[str]) -> Optional[float]:
    """'30000/1001' veya '25' biçimindeki oranı ondalık FPS'e çevirir."""
    if not rate:
        return None
    try:
        if "/" in str(rate):
            num, den = str(rate).split("/", 1)
            den_f = float(den)
            if den_f == 0:
                return None
            val = float(num) / den_f
        else:
            val = float(rate)
        if val <= 0 or val > 1000:
            return None
        return round(val, 3)
    except (TypeError, ValueError, ZeroDivisionError):
        return None


@dataclass
class MediaInfo:
    """Bir medya dosyasının FFprobe'dan çıkarılan özeti."""

    path: str = ""
    size: int = 0
    duration: float = 0.0
    format_name: str = ""
    format_long_name: str = ""
    bit_rate: int = 0

    # Video
    has_video: bool = False
    video_codec: str = ""
    video_codec_long: str = ""
    video_profile: str = ""
    width: int = 0
    height: int = 0
    fps: Optional[float] = None
    pix_fmt: str = ""
    color_range: str = ""
    color_space: str = ""
    video_bit_rate: int = 0
    video_tag: str = ""
    rotation: int = 0
    nb_frames: int = 0

    # Ses
    has_audio: bool = False
    audio_codec: str = ""
    audio_profile: str = ""
    audio_sample_rate: int = 0
    audio_channels: int = 0
    audio_channel_layout: str = ""
    audio_bit_rate: int = 0

    # Kapsayıcı etiketleri
    tags: Dict[str, str] = field(default_factory=dict)
    video_tags: Dict[str, str] = field(default_factory=dict)
    audio_tags: Dict[str, str] = field(default_factory=dict)
    raw: Dict[str, object] = field(default_factory=dict)

    # ----- Türetilmiş özellikler ----- #
    @property
    def has_odd_dimensions(self) -> bool:
        return bool(self.width and self.height and (self.width % 2 or self.height % 2))

    @property
    def is_full_range(self) -> bool:
        cr = (self.color_range or "").lower()
        if cr in ("pc", "full", "jpeg"):
            return True
        return (self.pix_fmt or "").lower().startswith("yuvj")

    @property
    def video_is_h264(self) -> bool:
        return (self.video_codec or "").lower() == "h264"

    @property
    def audio_is_aac(self) -> bool:
        return (self.audio_codec or "").lower() == "aac"

    @property
    def audio_is_mp4_safe(self) -> bool:
        return (self.audio_codec or "").lower() in MP4_SAFE_AUDIO_CODECS

    @property
    def audio_sample_rate_ok(self) -> bool:
        return (self.audio_sample_rate >= 32000
                and self.audio_sample_rate in STANDARD_SAMPLE_RATES)

    @property
    def video_copy_safe(self) -> bool:
        """Yeniden kodlamadan MP4'e kopyalanabilir mi?"""
        return (
            self.video_is_h264
            and (self.pix_fmt or "").lower() == "yuv420p"
            and not self.is_full_range
            and not self.has_odd_dimensions
        )

    @property
    def is_quarter_turned(self) -> bool:
        """Kaynakta 90°/270° dönüş etiketi var mı? (yeniden kodlarken FFmpeg uygular)"""
        return abs(int(self.rotation or 0)) % 180 == 90

    @property
    def resolution_text(self) -> str:
        if self.width and self.height:
            return f"{self.width}x{self.height}"
        return "—"

    def short_badge(self) -> str:
        """Kart üzerinde gösterilecek kısa teknik özet, ör. 'MJPEG 2560x1440'."""
        codec = (self.video_codec or "?").upper()
        return f"{codec} {self.resolution_text}"


class MediaEngineError(RuntimeError):
    """FFprobe / FFmpeg kaynaklı hatalar."""


# --------------------------------------------------------------------------- #
# FFprobe analizi
# --------------------------------------------------------------------------- #

def _clean_tags(tags) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for key, value in (tags or {}).items():
        if isinstance(value, (str, int, float)):
            out[str(key)] = str(value)
    return out


def analyze_media(path: str, ffprobe_path: str = "ffprobe",
                  timeout: float = 120.0) -> MediaInfo:
    """Bir medya dosyasını FFprobe ile analiz eder."""
    if not path or not os.path.isfile(path):
        raise MediaEngineError(f"Dosya bulunamadı: {path}")

    cmd = [
        ffprobe_path, "-v", "error", "-hide_banner",
        "-print_format", "json",
        "-show_format", "-show_streams",
        "-i", path,
    ]
    try:
        proc = run_hidden(cmd, timeout=timeout)
    except FileNotFoundError as exc:
        raise MediaEngineError(f"FFprobe çalıştırılamadı: {exc}") from exc
    except subprocess.TimeoutExpired as exc:
        raise MediaEngineError("FFprobe zaman aşımına uğradı.") from exc

    stderr = decode_bytes(proc.stderr).strip()
    stdout = decode_bytes(proc.stdout).strip()
    if proc.returncode != 0 or not stdout:
        raise MediaEngineError(f"FFprobe analiz hatası: {stderr or 'bilinmeyen hata'}")

    try:
        data = json.loads(stdout)
    except json.JSONDecodeError as exc:
        raise MediaEngineError(f"FFprobe çıktısı okunamadı: {exc}") from exc

    return parse_probe_json(data, path)


def parse_probe_json(data: dict, path: str = "") -> MediaInfo:
    """FFprobe JSON çıktısını MediaInfo'ya dönüştürür."""
    info = MediaInfo(path=path, raw=data)
    fmt = data.get("format") or {}
    streams = data.get("streams") or []

    info.format_name = str(fmt.get("format_name") or "")
    info.format_long_name = str(fmt.get("format_long_name") or "")
    info.bit_rate = _safe_int(fmt.get("bit_rate"))
    info.size = _safe_int(fmt.get("size"))
    if not info.size and path and os.path.isfile(path):
        try:
            info.size = os.path.getsize(path)
        except OSError:
            info.size = 0
    info.tags = _clean_tags(fmt.get("tags"))
    info.duration = _safe_float(fmt.get("duration"), 0.0) or 0.0

    video_stream = None
    audio_stream = None
    for st in streams:
        ctype = st.get("codec_type")
        disposition = st.get("disposition") or {}
        if ctype == "video" and not disposition.get("attached_pic"):
            if video_stream is None:
                video_stream = st
        elif ctype == "audio" and audio_stream is None:
            audio_stream = st

    if video_stream is not None:
        v = video_stream
        info.has_video = True
        info.video_codec = str(v.get("codec_name") or "")
        info.video_codec_long = str(v.get("codec_long_name") or "")
        info.video_profile = str(v.get("profile") or "")
        info.width = _safe_int(v.get("width"))
        info.height = _safe_int(v.get("height"))
        info.fps = parse_fps(v.get("avg_frame_rate")) or parse_fps(v.get("r_frame_rate"))
        info.pix_fmt = str(v.get("pix_fmt") or "")
        info.color_range = str(v.get("color_range") or "")
        info.color_space = str(v.get("color_space") or "")
        info.video_bit_rate = _safe_int(v.get("bit_rate"))
        info.video_tag = str(v.get("codec_tag_string") or "")
        info.nb_frames = _safe_int(v.get("nb_frames"))
        info.video_tags = _clean_tags(v.get("tags"))
        rot = _safe_int(v.get("rotation"), 0)
        if not rot:
            for sd in v.get("side_data_list") or []:
                if isinstance(sd, dict) and sd.get("rotation") is not None:
                    rot = _safe_int(sd.get("rotation"))
                    break
        info.rotation = rot
        if not info.duration:
            info.duration = _safe_float(v.get("duration"), 0.0) or 0.0

    if audio_stream is not None:
        a = audio_stream
        info.has_audio = True
        info.audio_codec = str(a.get("codec_name") or "")
        info.audio_profile = str(a.get("profile") or "")
        info.audio_sample_rate = _safe_int(a.get("sample_rate"))
        info.audio_channels = _safe_int(a.get("channels"))
        info.audio_channel_layout = str(a.get("channel_layout") or "")
        info.audio_bit_rate = _safe_int(a.get("bit_rate"))
        info.audio_tags = _clean_tags(a.get("tags"))
        if not info.duration:
            info.duration = _safe_float(a.get("duration"), 0.0) or 0.0

    return info


# --------------------------------------------------------------------------- #
# FFmpeg komut üretimi
# --------------------------------------------------------------------------- #

# scale filtresine yazılabilen (FFmpeg'in tanıdığı) kaynak renk matrisleri
KNOWN_COLOR_MATRICES: Tuple[str, ...] = ("bt470bg", "smpte170m", "bt709", "bt470m")

# Yeniden kodlamada renk filtresi/etiketi uygulanmayan modlar
NO_COLOR_SCALE_MODES: Tuple[str, ...] = ("lossless",)

# Fabrika / sıfırlanmış sahte kamera tarihi (ör. 29.06.2010 00:00:00)
BOGUS_CAMERA_YEAR_LIMIT = 2018
BOGUS_CAMERA_DATE = (2010, 6, 29)

_OFFSET_RE = re.compile(r"^([+-])(\d{2}):?(\d{2})$")
_DATE_TEXT_RE = re.compile(
    r"^(\d{4})[-:/](\d{2})[-:/](\d{2})(?:[ T](\d{2}):(\d{2}):(\d{2}))?")
_CREATION_TEXT_RE = re.compile(
    r"^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})")


def target_color_matrix(info: "MediaInfo") -> str:
    """Hedef renk matrisi: 720p ve üzeri bt709, altı smpte170m."""
    return "bt709" if _safe_int(getattr(info, "height", 0)) >= 720 else "smpte170m"


def source_color_matrix(info: "MediaInfo") -> str:
    """Kaynak color_space geçerli bir matris ise döndürür ('unknown'/'gbr' için boş)."""
    cs = str(getattr(info, "color_space", "") or "").strip().lower()
    return cs if cs in KNOWN_COLOR_MATRICES else ""


def _scale_filter_for(info: "MediaInfo") -> str:
    """color_space=gbr / full-range kaynaklarda renk kaymasını önleyen scale filtresi."""
    target = target_color_matrix(info)
    source = source_color_matrix(info)
    if info.is_full_range:
        scale = "scale=in_range=full:out_range=tv:flags=accurate_rnd+full_chroma_int"
    else:
        scale = "scale=out_range=tv"
    if source:
        scale += f":in_color_matrix={source}"
    scale += f":out_color_matrix={target}"
    # VUI başlığında "unknown" kalmasını önlemek için hedef etiketleri zincire yaz.
    scale += (
        f",setparams=range=tv:color_primaries={target}"
        f":color_trc={target}:colorspace={target}"
    )
    return scale


def _color_tag_arguments(info: "MediaInfo") -> List[str]:
    """Çıktı akışına hedef renk etiketlerini yazar (TV aralığı + hedef matris)."""
    target = target_color_matrix(info)
    return [
        "-color_range", "tv",
        "-colorspace", target,
        "-color_primaries", target,
        "-color_trc", target,
    ]


def _parse_tz_offset(text: str) -> dt.timezone:
    """'+03:00' / '+0300' biçimini tzinfo'ya çevirir; geçersizse UTC."""
    m = _OFFSET_RE.match(str(text or "").strip())
    if not m:
        return dt.timezone.utc
    minutes = int(m.group(2)) * 60 + int(m.group(3))
    if m.group(1) == "-":
        minutes = -minutes
    return dt.timezone(dt.timedelta(minutes=minutes))


def is_bogus_camera_date_text(text) -> bool:
    """Gömülü tarih metni sahte fabrika tarihi mi (yıl < 2018 veya 2010-06-29 00:00:00)?"""
    s = str(text or "").strip()
    if not s:
        return False
    m = _DATE_TEXT_RE.match(s)
    if not m:
        return False
    year, month, day = int(m.group(1)), int(m.group(2)), int(m.group(3))
    hour = int(m.group(4) or 0)
    minute = int(m.group(5) or 0)
    second = int(m.group(6) or 0)
    if year < BOGUS_CAMERA_YEAR_LIMIT:
        return True
    return (year, month, day) == BOGUS_CAMERA_DATE and hour == 0 and minute == 0 and second == 0


def _clean_creation_time(raw) -> str:
    """'...000000Z;...Z' gibi çoklu değerden tek temiz 'yyyy-MM-ddTHH:mm:ss.000000Z' üretir."""
    text = str(raw or "").strip()
    if not text:
        return ""
    first = text.split(";")[0].strip()
    m = _CREATION_TEXT_RE.match(first)
    if not m:
        return ""
    return (f"{m.group(1)}-{m.group(2)}-{m.group(3)}T"
            f"{m.group(4)}:{m.group(5)}:{m.group(6)}.000000Z")


def _utc_creation_time(resolved_date: dt.datetime, tz_offset: str) -> str:
    """Yerel tarih + ofsetten mvhd ile birebir aynı biçimde UTC damgası üretir."""
    local = resolved_date
    if local.tzinfo is None:
        local = local.replace(tzinfo=_parse_tz_offset(tz_offset))
    return local.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000000Z")


def _pick_tag(tags: Dict[str, str], key: str) -> Optional[str]:
    """Etiketi büyük/küçük harf duyarsız arar; 'exif:make' gibi önekler de denenir."""
    target = key.lower()
    for k, v in (tags or {}).items():
        lk = str(k).lower()
        if (lk == target or lk.endswith(":" + target)) and str(v or "").strip():
            return str(v).strip()
    return None


def movflags_for(google_photos_tz_fix: bool = True) -> str:
    """true -> +faststart+use_metadata_tags (Google Fotoğraflar), false -> +faststart."""
    return "+faststart+use_metadata_tags" if google_photos_tz_fix else "+faststart"


def metadata_tag_arguments(
    info: "MediaInfo",
    resolved_date: Optional[dt.datetime] = None,
    tz_offset: str = "+00:00",
    copy_metadata: bool = True,
    write_date_tag: bool = True,
) -> List[str]:
    """FFmpeg -metadata çiftlerini üretir (Android ile birebir aynı kurallar).

    * `date`: çözülen tarih geçerliyse yyyy-MM-dd yazılır; geçerli tarih yoksa ve
      gömülü "date" sahte fabrika tarihiyse (2010-06-29) "-metadata date=" ile boşaltılır.
      `write_date_tag=False` (tam saatli tarihi ExifTool yazacaksa) etiket boş bırakılır;
      yoksa saati olmayan bu değer Keys:DateTimeOriginal olarak ExifTool'unkini gölgeler.
    * `creation_time`: format ve akış için tek temiz değer; biçim mvhd ile birebir
      aynıdır (yyyy-MM-ddTHH:mm:ss.000000Z). Kaynaktaki çift/noktalı virgüllü değer ezilir.
    * `copy_metadata`: artist, copyright, ISRC, comment, description, make, model, location.
    """
    args: List[str] = []
    tags = info.tags or {}

    # 1) date sızıntısı (2010-06-29)
    if resolved_date is not None:
        date_text = resolved_date.strftime("%Y-%m-%d") if write_date_tag else ""
        args += ["-metadata", f"date={date_text}"]
    else:
        source_date = (str(tags.get("date") or "").strip()
                       or str(tags.get("creation_time") or "").strip())
        if is_bogus_camera_date_text(source_date):
            args += ["-metadata", "date="]

    # 2) tek temiz creation_time (format + akış); mvhd ile aynı biçim
    if resolved_date is not None:
        creation_text = _utc_creation_time(resolved_date, tz_offset)
    else:
        creation_text = _clean_creation_time(
            _pick_tag(tags, "creation_time") or _pick_tag(tags, "com.apple.quicktime.creationdate")
        )
    if creation_text:
        args += ["-metadata", f"creation_time={creation_text}"]
        args += ["-metadata:s:v:0", f"creation_time={creation_text}"]
        if info.has_audio:
            args += ["-metadata:s:a:0", f"creation_time={creation_text}"]

    # 3) copyMetadata açıkken klasik MP4 atomları korunur
    if copy_metadata:
        for key in ("artist", "copyright", "isrc", "comment", "description",
                    "make", "model", "location"):
            value = _pick_tag(tags, key)
            if value:
                args += ["-metadata", f"{key}={value}"]
    return args


def build_video_filters(info: MediaInfo, mode_key: str, rotate: int = 0) -> List[str]:
    """Yalnızca yeniden kodlamada uygulanacak video filtrelerini döndürür.

    * Full-range (pc / yuvj*) ve color_space=gbr kaynaklar (CRF 0 / kapsayıcı hariç)
      out_range=tv + hedef renk matrisine ölçeklenir (>=720p bt709, altı smpte170m).
    * İsteğe bağlı 90/180/270 döndürme (full-range ölçeklemeden sonra,
      pad filtresinden önce) eklenir; otomatik döndürme ASLA yapılmaz.
    * Tek sayılık genişlik/yükseklik için 1 piksellik siyah kenar eklenir.
    * ASLA küçültme veya kırpma (crop) eklenmez.
    """
    filters: List[str] = []
    if mode_key not in NO_COLOR_SCALE_MODES:
        filters.append(_scale_filter_for(info))
    try:
        rot = int(rotate or 0)
    except (TypeError, ValueError):
        rot = 0
    if rot == 90:
        filters.append("transpose=1")
    elif rot == 180:
        filters.extend(["hflip", "vflip"])
    elif rot == 270:
        filters.append("transpose=2")
    if info.has_odd_dimensions:
        filters.append("pad=ceil(iw/2)*2:ceil(ih/2)*2")
    return filters


# --------------------------------------------------------------------------- #
# Ses düzeltme (Android AudioRepair.kt ile birebir aynı kurallar)
# --------------------------------------------------------------------------- #

# Gürültü tabanı ölçümü: en fazla bu kadar saniye, 0,1 sn'lik pencerelerle taranır
NOISE_SCAN_SECONDS = 180
_NOISE_SILENCE_DB = -85.0       # dijital sessizlik ölçüme katılmaz
_AFFTDN_FLOOR_MIN = -80.0       # afftdn "nf" sınırları
_AFFTDN_FLOOR_MAX = -20.0
_AFFTDN_BANDS = 15              # afftdn "bn" bant sayısı
_AFFTDN_BAND_LIMIT = 24         # afftdn "bn" sınırı (±dB)
# afftdn bantlarının sınırları (Hz). Mini kamera gürültüsü beyaz değildir: enerjisi
# kalın seslerde toplanır, bu yüzden taban her bantta ayrı ölçülür.
_NOISE_SPLITS = (98, 147, 220, 333, 504, 759, 1141, 1715, 2572, 3868)
NOISE_BANDS = len(_NOISE_SPLITS) + 1
# Seviye → (ölçülen tabana eklenen dB, en fazla azaltma dB)
_DENOISE = {"light": (3.0, 12), "strong": (6.0, 24)}
_AUDIO_HIGHPASS = "highpass=f=100,highpass=f=100"
_BAND_LEVEL_RE = re.compile(r"astats\.(\d+)\.RMS_level=(\S+)")


def _power_sum_db(levels: Sequence[float]) -> float:
    """dB değerlerinin güç toplamı (dB)."""
    return 10 * math.log10(sum(10 ** (v / 10) for v in levels))


@dataclass(frozen=True)
class NoiseProfile:
    """Her frekans bandında ölçülen gürültü tabanı (dB)."""

    floors: Tuple[float, ...]
    spread: float = 60.0  # gür ve sakin anların seviye farkı (dB)

    @property
    def floor_db(self) -> float:
        """Bütün bantların toplam gürültü seviyesi (günlükte gösterilir)."""
        return _power_sum_db(self.floors)


def normalize_audio_level(value) -> str:
    """Ses düzeltme ayarını 'off' / 'light' / 'strong' değerine indirger."""
    if isinstance(value, bool):
        return "light" if value else "off"
    text = str(value or "").strip().lower()
    return text if text in AUDIO_LEVELS else "off"


def noise_scan_filter(report: str = "-") -> str:
    """Sesi bantlara ayırıp her bandın 0,1 sn'lik seviyelerini `report`a yazan filtre."""
    labels = "".join(f"[b{i}]" for i in range(NOISE_BANDS))
    splits = " ".join(str(f) for f in _NOISE_SPLITS)
    return (f"{_AUDIO_HIGHPASS},aresample=16000,aformat=channel_layouts=mono,"
            f"acrossover=split={splits}:order=4th{labels};"
            f"{labels}amerge=inputs={NOISE_BANDS},asetnsamples=n=1600,"
            "astats=metadata=1:reset=1:measure_overall=none:measure_perchannel=RMS_level,"
            f"ametadata=print:file={report}")


def parse_noise_report(report: str) -> Optional[NoiseProfile]:
    """Tarama çıktısından bant başına gürültü tabanını (10. yüzdelik) çıkarır."""
    windows: List[List[float]] = []
    for channel, text in _BAND_LEVEL_RE.findall(report):
        if channel == "1":
            windows.append([])
        try:
            value = float(text)
        except ValueError:
            continue
        if windows:
            # -inf / nan: bantta hiç ses yok
            windows[-1].append(value if value > -120.0 else -120.0)
    windows = [w for w in windows if len(w) == NOISE_BANDS and max(w) > _NOISE_SILENCE_DB]
    if len(windows) < 5:
        return None
    low, high = len(windows) // 10, len(windows) * 9 // 10
    totals = sorted(_power_sum_db(w) for w in windows)
    return NoiseProfile(floors=tuple(sorted(band)[low] for band in zip(*windows)),
                        spread=totals[high] - totals[low])


def _scan_audio(path: str, filters: str, output: Sequence[str], seconds: Optional[int],
                ffmpeg_path: str, timeout: float,
                on_start: Optional[Callable[[subprocess.Popen], None]]) -> Optional[bytes]:
    """Sesi tarama filtresinden geçirip FFmpeg'in yazdığını döndürür; hatada None.

    `on_start` çalışan FFmpeg sürecini alır; çağıran isterse taramayı yarıda kesebilir.
    """
    cmd = [ffmpeg_path, "-hide_banner", "-nostdin", "-loglevel", "error"]
    if seconds is not None:
        cmd += ["-t", str(seconds)]
    cmd += ["-i", path, "-map", "0:a:0", "-vn", "-af", filters, *output, "-"]
    try:
        with popen_hidden(cmd) as proc:
            try:
                if on_start is not None:
                    on_start(proc)
                data, _errors = proc.communicate(timeout=timeout)
            except BaseException:
                proc.kill()
                raise
    except Exception:
        return None
    return data


def measure_noise(path: str, ffmpeg_path: str = "ffmpeg", timeout: float = 180.0,
                  on_start: Optional[Callable[[subprocess.Popen], None]] = None,
                  ) -> Optional[NoiseProfile]:
    """Kaynağın gürültü tabanını ölçer; ölçülemezse None döner (işlem durmaz)."""
    data = _scan_audio(path, noise_scan_filter(), ["-f", "null"], NOISE_SCAN_SECONDS,
                       ffmpeg_path, timeout, on_start)
    return parse_noise_report(decode_bytes(data)) if data else None


def scan_knocks(path: str, ffmpeg_path: str = "ffmpeg", timeout: float = 600.0,
                on_start: Optional[Callable[[subprocess.Popen], None]] = None,
                ) -> Tuple[List[knocks.Knock], int]:
    """Bütün kayıttaki takırtıların yerini ve taranan kare sayısını döndürür."""
    data = _scan_audio(path, knocks.SCAN_FILTER, ["-f", "s16le"], None,
                       ffmpeg_path, timeout, on_start)
    levels = knocks.frame_levels(data or b"")
    return knocks.find_knocks(levels), len(levels)


def _denoise_filter(level: str, noise: Optional[NoiseProfile]) -> str:
    """afftdn filtresi: ölçüldüyse kaydın kendi gürültü profili, yoksa izlemeli."""
    offset, reduction = _DENOISE[level]
    if noise is None:
        return f"afftdn=nr={reduction}:nf=-40:tn=1"
    # Sürekli sesli kayıtlarda (müzik, dalga) seviye farkı küçüktür; tabanı fark kadar
    # yükseltmek asıl sesin gürültü sanılıp silinmesini önler.
    offset = min(offset, max(0.0, noise.spread))
    # afftdn bant seviyesini, aynı yoğunluktaki beyaz gürültünün 0-24 kHz toplamı olarak
    # bekler; bu yüzden önündeki aresample örneklemeyi 48 kHz'e sabitler.
    edges = (60,) + _NOISE_SPLITS + (8000,)
    levels = [value + 10 * math.log10(24000 / (high - low)) + offset
              for value, low, high in zip(noise.floors, edges, edges[1:])]
    levels += [levels[-1]] * (_AFFTDN_BANDS - len(levels))
    # afftdn "bn" değerlerinin ortalamasını kendisi çıkarır; ortalama seviye "nf"dir.
    mean = sum(levels) / len(levels)
    floor = int(max(_AFFTDN_FLOOR_MIN, min(_AFFTDN_FLOOR_MAX, math.floor(mean + 0.5))))
    bands = "|".join(
        str(int(max(-_AFFTDN_BAND_LIMIT, min(_AFFTDN_BAND_LIMIT, math.floor(v - mean + 0.5)))))
        for v in levels)
    return f"aresample=48000,afftdn=nr={reduction}:nf={floor}:rf=-80:nt=custom:bn={bands}"


def build_audio_filter(level: str, noise: Optional[NoiseProfile] = None,
                       knock_gain: str = "") -> str:
    """Seçilen ses düzeltme seviyesinin filtre zincirini üretir.

    afftdn sesi sabit 25 ms geciktirir; `asetpts` bu gecikmeyi geri alır, zincirin
    sonundaki `aresample` da ses başlangıcını 0'a hizalar (dudak senkronu korunur).
    `knock_gain`: takırtı anlarını kısan eğri dosyası (bkz. knocks.py), yoksa boş.
    """
    level = normalize_audio_level(level)
    if level == "off":
        return "aresample=async=1:first_pts=0"
    filters = [_AUDIO_HIGHPASS, _denoise_filter(level, noise),
               "asetpts=PTS-0.025/TB"]
    if level == "strong":
        filters.insert(0, "adeclick")
        filters.append("equalizer=f=2800:t=q:w=0.9:g=3")
    if knock_gain:
        filters.insert(0, knocks.repair_filter(knock_gain))
    filters += ["loudnorm=I=-16:TP=-1.5:LRA=11", "aresample=async=1:first_pts=0"]
    return ",".join(filters)


def build_audio_preview_command(path: str, output_wav: str, level: str,
                                noise: Optional[NoiseProfile] = None,
                                start: float = 0.0, seconds: float = 10.0,
                                ffmpeg_path: str = "ffmpeg",
                                knock_gain: str = "") -> List[str]:
    """Kısa bir ses örneğini (önce/sonra dinleme) WAV olarak çıkaran komut."""
    return [
        ffmpeg_path, "-hide_banner", "-nostdin", "-loglevel", "error",
        "-ss", f"{max(0.0, start):.3f}", "-t", f"{seconds:g}", "-i", path,
        "-map", "0:a:0", "-vn", "-af", build_audio_filter(level, noise, knock_gain),
        "-ar", "44100", "-c:a", "pcm_s16le", "-y", output_wav,
    ]


def build_audio_arguments(info: MediaInfo, audio_level: str = "off",
                          noise: Optional[NoiseProfile] = None,
                          knock_gain: str = "") -> List[str]:
    """Ses akışı için FFmpeg argümanlarını üretir.

    `audio_level` "light" / "strong" ise AAC zaten olsa bile yeniden kodlanır ve
    ses düzeltme zinciri (bkz. `build_audio_filter`) uygulanır.
    """
    if not info.has_audio:
        return ["-an"]

    level = normalize_audio_level(audio_level)
    if level != "off":
        args = ["-c:a", "aac"]
        args += ["-b:a", "128k" if info.audio_channels <= 1 else "192k"]
        # loudnorm dahili olarak 192 kHz'e yükseltir; çıktıyı her zaman
        # standart bir örnekleme oranına sabitle (aksi halde 96000/192000 çıkar).
        if info.audio_sample_rate_ok:
            args += ["-ar", str(int(info.audio_sample_rate))]
        else:
            args += ["-ar", "44100"]
        args += ["-af", build_audio_filter(level, noise, knock_gain)]
        return args

    if info.audio_is_mp4_safe:
        # AAC (veya MP3) zaten MP4 uyumlu → olduğu gibi kopyala
        return ["-c:a", "copy"]

    args = ["-af", "aresample=async=1:first_pts=0", "-c:a", "aac"]
    args += ["-b:a", "128k" if info.audio_channels <= 1 else "192k"]
    if not info.audio_sample_rate_ok:
        args += ["-ar", "44100"]
    return args


def is_video_copy_mode(info: MediaInfo, mode_key: str, rotate: int = 0) -> bool:
    """Seçilen modda video yeniden kodlanmayacak mı?

    * Kaynak zaten H.264 + yuv420p + çift
      boyutluysa ve döndürme (rotate) 0 ise kopyalar (can_copy_video).
    * Döndürme (rotate != 0) seçiliyse kopyalama devre dışı bırakılır ki her
      oynatıcıda kesin doğru açılsın.
    """
    if mode_key in MODES and info.video_copy_safe:
        try:
            rot = int(rotate or 0)
        except (TypeError, ValueError):
            rot = 0
        return rot == 0
    return False


def estimate_output_bytes(info: MediaInfo, mode_key: str, rotate: int = 0) -> int:
    """Kayıpsız çıktının yaklaşık boyutu; diğer modlarda 0 (kaynakla aynı mertebede)."""
    if mode_key != "lossless" or is_video_copy_mode(info, mode_key, rotate):
        return 0
    frames = (info.duration or 0.0) * (info.fps or 30.0)
    return int(info.width * info.height * frames * _LOSSLESS_BYTES_PER_PIXEL)


def _gpu_video_arguments(encoder: str) -> List[str]:
    """GPU kodlayıcı için sabit kalite (QP 14) argümanlarını üretir (ASLA -crf)."""
    if encoder == "h264_nvenc":
        return [
            "-c:v", "h264_nvenc",
            "-preset", "p6", "-rc", "constqp", "-qp", "14",
            "-profile:v", "high", "-pix_fmt", "yuv420p",
        ]
    if encoder == "h264_amf":
        return [
            "-c:v", "h264_amf",
            "-quality", "quality", "-rc", "cqp",
            "-qp_i", "14", "-qp_p", "14", "-qp_b", "14",
            "-profile:v", "high", "-pix_fmt", "yuv420p",
        ]
    if encoder == "h264_qsv":
        return [
            "-c:v", "h264_qsv",
            "-preset", "slow", "-global_quality", "14", "-look_ahead", "0",
            "-profile:v", "high", "-pix_fmt", "nv12",
        ]
    return []


def build_ffmpeg_command(info: MediaInfo, mode_key: str, output_path: str,
                         ffmpeg_path: str = "ffmpeg",
                         with_progress: bool = True,
                         use_gpu: bool = True, hw_encoder: str = "libx264",
                         rotate: int = 0, audio_level: str = "off",
                         noise: Optional[NoiseProfile] = None,
                         knock_gain: str = "",
                         resolved_date: Optional[dt.datetime] = None,
                         tz_offset: str = "+00:00",
                         copy_metadata: bool = True,
                         google_photos_tz_fix: bool = True,
                         write_date_tag: bool = True) -> List[str]:
    """Dönüştürme için FFmpeg komutunu (argüman listesi) üretir.

    * `use_gpu` / `hw_encoder`: yalnızca `retro_fast` yeniden kodlarken GPU kullanılır;
      `CPU_ONLY_MODES` içindeki modlarda `use_gpu=True` verilse bile devre dışıdır.
    * `rotate`: 0/90/180/270 — 0 ise döndürme filtresi eklenmez.
    * `audio_level`: "light" / "strong" ise ses düzeltilip AAC'ye
      yeniden kodlanır; `noise` ölçülen gürültü tabanıdır (bkz. `measure_noise`).
    * `resolved_date` / `tz_offset`: çözülen yerel tarih (+ ofset). Verilirse
      `date=yyyy-MM-dd` ve tek temiz `creation_time` (yyyy-MM-ddTHH:mm:ss.000000Z) yazılır.
    * `copy_metadata`: artist/copyright/ISRC/comment/description/make/model/location korunur;
      kapalıysa kaynaktaki hiçbir etiket (konum dahil) kopyalanmaz, yalnız tarih yazılır.
    * `google_photos_tz_fix`: true -> `+faststart+use_metadata_tags`, false -> `+faststart`.

    Not: `-map_metadata` argümanlarında ASLA `?` kullanılmaz.
    """
    if mode_key not in MODES:
        raise MediaEngineError(f"Bilinmeyen dönüştürme modu: {mode_key}")
    if not info.has_video:
        raise MediaEngineError("Kaynak dosyada video akışı bulunamadı.")

    # CPU'ya özel modlarda (Retro, Kayıpsız Arşiv) GPU asla kullanılmaz.
    if mode_key in CPU_ONLY_MODES:
        use_gpu = False

    mode = MODES[mode_key]
    try:
        rot = int(rotate or 0)
    except (TypeError, ValueError):
        rot = 0
    if rot not in (0, 90, 180, 270):
        rot = 0

    cmd: List[str] = [
        ffmpeg_path, "-hide_banner", "-nostdin", "-loglevel", "error",
        "-fflags", "+genpts",
        "-i", info.path,
    ]

    # Akış seçimi: yalnızca ilk video ve (varsa) ilk ses akışı
    cmd += ["-map", "0:v:0"]
    if info.has_audio:
        cmd += ["-map", "0:a:0"]
    cmd += ["-sn", "-dn"]

    # Metadata aktarımı — '?' karakteri YASAK
    if copy_metadata:
        cmd += ["-map_metadata", "0"]
        cmd += ["-map_metadata:s:v", "0:s:v"]
        if info.has_audio:
            cmd += ["-map_metadata:s:a", "0:s:a"]
    else:
        cmd += ["-map_metadata", "-1"]
    # date sızıntısı / tek temiz creation_time / klasik MP4 atomları (Android ile eşit)
    cmd += metadata_tag_arguments(
        info,
        resolved_date=resolved_date,
        tz_offset=tz_offset,
        copy_metadata=copy_metadata,
        write_date_tag=write_date_tag,
    )

    video_copy = is_video_copy_mode(info, mode_key, rot)
    gpu_active = (
        not video_copy
        and bool(use_gpu)
        and hw_encoder in GPU_ENCODERS
        and mode_key in GPU_ELIGIBLE_MODES
    )
    audio_args = build_audio_arguments(info, normalize_audio_level(audio_level), noise, knock_gain)
    gop = compute_gop(info)

    if video_copy:
        cmd += ["-c:v", "copy"]
        cmd += audio_args
    elif gpu_active:
        cmd += _gpu_video_arguments(hw_encoder)
        cmd += ["-g", str(gop)]
        filters = build_video_filters(info, mode_key, rot)
        if filters:
            cmd += ["-vf", ",".join(filters)]
        cmd += audio_args
        cmd += ["-fps_mode", "vfr"]
    else:
        cmd += [
            "-c:v", "libx264",
            "-crf", str(mode["crf"]),
            "-preset", str(mode["preset"]),
        ]
        if mode_key == "retro_grain":
            # Retro kamera kumlanmasını (grain) koruyan x264 ayarı — yalnızca CPU.
            cmd += ["-tune", "grain"]
        if mode_key != "lossless":
            # CRF 0 (kayıpsız) x264'te "high" profile tarafından desteklenmez;
            # lossless modda profil belirtilmez (x264 otomatik seçer).
            cmd += ["-profile:v", "high"]
        cmd += [
            "-pix_fmt", "yuv420p",
            "-g", str(gop),
            "-keyint_min", str(max(1, gop // 2)),
        ]

        filters = build_video_filters(info, mode_key, rot)
        if filters:
            cmd += ["-vf", ",".join(filters)]

        cmd += audio_args
        cmd += ["-fps_mode", "vfr"]

    # Hedef renk etiketleri: TV aralığı + hedef matris (>=720p bt709, altı smpte170m).
    # Kopyada ve kayıpsız modda uygulanmaz.
    if not video_copy and mode_key not in NO_COLOR_SCALE_MODES:
        cmd += _color_tag_arguments(info)

    cmd += ["-avoid_negative_ts", "make_zero"]
    cmd += ["-max_muxing_queue_size", "4096"]
    cmd += ["-movflags", movflags_for(google_photos_tz_fix)]

    if with_progress:
        cmd += ["-progress", "pipe:1", "-nostats"]

    cmd += ["-y", output_path]
    return cmd


# --------------------------------------------------------------------------- #
# Thumbnail (önizleme karesi)
# --------------------------------------------------------------------------- #

def extract_thumbnail(info: MediaInfo, output_png: str, ffmpeg_path: str = "ffmpeg",
                      max_width: int = 320, timeout: float = 45.0) -> bool:
    """Videodan küçük bir önizleme karesi çıkarır. Başarılıysa True döner."""
    if not info.path:
        return False
    duration = info.duration or 0.0
    # Videonun %20'si (en fazla 5 sn) — ilk kareler siyah olabilir
    seek = min(5.0, max(0.0, duration * 0.2)) if duration > 0 else 0.0
    parent = os.path.dirname(os.path.abspath(output_png))
    os.makedirs(parent, exist_ok=True)
    scale = f"scale=w='min({max_width},iw)':h=-2:flags=lanczos"
    attempts = [
        ["-ss", f"{seek:.3f}", "-i", info.path],
        ["-i", info.path],
    ]
    for input_args in attempts:
        cmd = [ffmpeg_path, "-hide_banner", "-nostdin", "-loglevel", "error"] + input_args + [
            "-frames:v", "1", "-vf", scale, "-q:v", "3", "-y", output_png,
        ]
        try:
            proc = run_hidden(cmd, timeout=timeout)
        except Exception:
            continue
        if proc.returncode == 0 and os.path.isfile(output_png) and os.path.getsize(output_png) > 0:
            return True
    return False


# --------------------------------------------------------------------------- #
# Çıktı doğrulama
# --------------------------------------------------------------------------- #

@dataclass
class VerifyResult:
    ok: bool = False
    messages: List[str] = field(default_factory=list)
    output: Optional[MediaInfo] = None


def verify_output(output_path: str, source: MediaInfo, ffprobe_path: str = "ffprobe",
                  was_copy: bool = False, rotate: int = 0) -> VerifyResult:
    """Dönüştürülen MP4'ü FFprobe ile doğrular.

    Yeniden kodlamada 90°/270° döndürme (kullanıcı seçimi veya kaynağın dönüş
    etiketi) genişlik ile yüksekliğin yer değiştirmesini gerektirir.
    """
    result = VerifyResult()

    if not os.path.isfile(output_path):
        result.messages.append("Çıktı dosyası oluşmadı.")
        return result
    if os.path.getsize(output_path) <= 0:
        result.messages.append("Çıktı dosyası boş (0 bayt).")
        return result

    try:
        out_info = analyze_media(output_path, ffprobe_path)
    except MediaEngineError as exc:
        result.messages.append(f"Çıktı okunamadı: {exc}")
        return result
    result.output = out_info

    ok = True
    if not out_info.has_video:
        result.messages.append("Çıktıda video akışı yok.")
        ok = False
    else:
        if out_info.width <= 0 or out_info.height <= 0:
            result.messages.append("Çıktı çözünürlüğü geçersiz.")
            ok = False
        elif source.width and source.height:
            # Tek piksel pad toleransı dışında çözünürlük aynı kalmalı
            base_w, base_h = source.width, source.height
            if not was_copy and (source.is_quarter_turned != (rotate in (90, 270))):
                base_w, base_h = base_h, base_w
            if (out_info.width not in (base_w, base_w + base_w % 2)
                    or out_info.height not in (base_h, base_h + base_h % 2)):
                result.messages.append(
                    f"Çözünürlük beklenenden farklı: {out_info.resolution_text} "
                    f"(kaynak {source.resolution_text})."
                )
                ok = False
        if not was_copy and out_info.pix_fmt and out_info.pix_fmt != "yuv420p":
            result.messages.append(
                f"Uyarı: piksel formatı yuv420p değil ({out_info.pix_fmt})."
            )

    if source.has_audio and not out_info.has_audio:
        result.messages.append("Kaynakta ses varken çıktıda ses akışı yok.")
        ok = False

    if source.duration > 0:
        tolerance = max(1.0, source.duration * 0.02)
        if out_info.duration <= 0:
            result.messages.append("Çıktı süresi okunamadı.")
            ok = False
        elif abs(out_info.duration - source.duration) > tolerance:
            result.messages.append(
                f"Süre uyumsuzluğu: kaynak {source.duration:.2f} sn, "
                f"çıktı {out_info.duration:.2f} sn."
            )
            ok = False

    result.ok = ok
    return result


# --------------------------------------------------------------------------- #
# Dosya / klasör tarama yardımcıları
# --------------------------------------------------------------------------- #

def extension_summary(folder: str, include_subfolders: bool = True,
                      limit: int = 8) -> List[Tuple[str, int]]:
    """Klasördeki dosya uzantılarını (adet ile) döndürür — bilgi mesajları için."""
    counts: Dict[str, int] = {}

    def _add(name: str) -> None:
        ext = os.path.splitext(name)[1].lower() or "(uzantısız)"
        counts[ext] = counts.get(ext, 0) + 1

    try:
        if include_subfolders:
            for _root, _dirs, files in os.walk(folder):
                for name in files:
                    _add(name)
        else:
            for name in os.listdir(folder):
                if os.path.isfile(os.path.join(folder, name)):
                    _add(name)
    except OSError:
        return []
    ordered = sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))
    return ordered[:limit]


def _is_scannable(name: str, exts: Tuple[str, ...]) -> bool:
    lower = name.lower()
    return os.path.splitext(lower)[1] in exts and not lower.endswith(TEMP_OUTPUT_SUFFIX)


def is_video_file(path: str, extensions: Sequence[str] = ALL_VIDEO_EXTENSIONS) -> bool:
    """Dosya, verilen uzantı listesine göre video mu?"""
    return os.path.splitext(path)[1].lower() in tuple(e.lower() for e in extensions)


def scan_folder(folder: str, include_subfolders: bool = True,
                extensions: Sequence[str] = DEFAULT_VIDEO_EXTENSIONS) -> List[str]:
    """Klasörü (isteğe bağlı alt klasörlerle) tarar ve video dosyalarını döndürür.

    Uygulamanın kendi çıktıları (alt klasörlerdeki MP4_Duzeltildi) ve yarım kalmış
    geçici dosyalar (.tmp.mp4) kaynak sayılmaz.
    """
    exts = tuple(e.lower() for e in extensions)
    found: List[str] = []
    try:
        if include_subfolders:
            for root, dirs, files in os.walk(folder):
                dirs[:] = sorted((d for d in dirs if d.lower() != OUTPUT_SUBDIR_NAME.lower()),
                                 key=lambda s: s.lower())
                for name in sorted(files, key=lambda s: s.lower()):
                    if _is_scannable(name, exts):
                        found.append(os.path.join(root, name))
        else:
            for name in sorted(os.listdir(folder), key=lambda s: s.lower()):
                full = os.path.join(folder, name)
                if os.path.isfile(full) and _is_scannable(name, exts):
                    found.append(full)
    except OSError:
        return found
    return found
