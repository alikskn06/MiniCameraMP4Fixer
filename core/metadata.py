"""EXIF / GPS / tarih / kamera bilgisi aktarımı ve doğrulaması (ExifTool).

Tüm ExifTool çağrıları UTF-8 argfile (`-charset filename=UTF8 -@ <argfile>
-api LargeFileSupport=1`) kullanılarak yapılır; böylece Türkçe karakterli ve
boşluklu yollar sorunsuz çalışır.

İki geçişli aktarım:
  Geçiş 1: Tüm etiketlerin kopyalanması (`-all:all>all:all` + hedefli eşlemeler)
  Geçiş 2: Tarih etiketlerinin yazılması + Google Fotoğraflar saat dilimi düzeltmesi
"""

from __future__ import annotations

import datetime as dt
import json
import os
import re
import subprocess
import tempfile
from dataclasses import dataclass, field
from typing import Callable, Dict, List, Optional, Tuple

from .media_engine import decode_bytes, run_hidden

# --------------------------------------------------------------------------- #
# Sabitler
# --------------------------------------------------------------------------- #

# Gömülü tarih öncelik sırası (ilk bulunan kullanılır)
DATE_PRIORITY: Tuple[str, ...] = (
    "EXIF:DateTimeOriginal",
    "QuickTime:DateTimeOriginal",
    "Keys:CreationDate",
    "RIFF:DateTimeOriginal",
    "XMP-exif:DateTimeOriginal",
    "XMP-photoshop:DateCreated",
    "EXIF:CreateDate",
    "QuickTime:CreateDate",
    "QuickTime:MediaCreateDate",
    "QuickTime:TrackCreateDate",
    "XMP-xmp:CreateDate",
    "RIFF:CreateDate",
    "RIFF:IDIT",
    "QuickTime:ModifyDate",
    "XMP-xmp:ModifyDate",
)

# Öncelik listesindekiler bulunamazsa denenecek ek tarih etiketleri
DATE_FALLBACKS: Tuple[str, ...] = (
    "RIFF:DateCreated",
    "XMP:DateCreated",
    "Keys:DateTimeOriginal",
)

# Kapsayıcıyı bozabilecek, kopyalanmaması gereken etiketler
COPY_EXCLUDES: Tuple[str, ...] = (
    "File:all",
    "System:all",
    "MajorBrand",
    "MinorVersion",
    "CompatibleBrands",
    "MediaDataSize",
    "MediaDataOffset",
    "Orientation",
    "Rotation",
)

# MP4/QuickTime oynatıcıları ve Google Fotoğraflar için hedefli eşlemeler
TARGET_MAPPINGS: Tuple[str, ...] = (
    "-XMP:All<XMP:All",
    "-Keys:Make<Make",
    "-Keys:Model<Model",
    "-UserData:Make<Make",
    "-UserData:Model<Model",
    "-Keys:Software<Software",
    "-Keys:Artist<Artist",
    "-UserData:Description<Description",
    "-UserData:Comment<Comment",
    "-Keys:GPSCoordinates<GPSCoordinates",
    "-UserData:GPSCoordinates<GPSCoordinates",
    "-Keys:GPSCoordinates<Composite:GPSPosition",
    "-UserData:GPSCoordinates<Composite:GPSPosition",
)

# Yazılacak tarih etiketleri: (etiket, tür)
#   "utc"   -> UTC değer (+00:00) yazılır (QuickTime)
#   "local" -> yerel saat + açık ofset yazılır (Keys / XMP)
QUICKTIME_DATE_TAGS: Tuple[str, ...] = (
    "QuickTime:CreateDate",
    "QuickTime:ModifyDate",
    "QuickTime:MediaCreateDate",
    "QuickTime:MediaModifyDate",
    "QuickTime:TrackCreateDate",
    "QuickTime:TrackModifyDate",
    "QuickTime:DateTimeOriginal",
)

# Kaynakta tarih yoksa kullanıcıya/loga yazılacak kaynak etiketi
FILE_TIME_SOURCE_LABEL = "Dosya tarihi (oluşturma/değiştirme)"

# Fabrika / sıfırlanmış sahte kamera tarihi (ör. 29.06.2010 00:00:00)
BOGUS_CAMERA_YEAR_LIMIT = 2018
BOGUS_CAMERA_DATE = (2010, 6, 29)

# UI için tarih kaynağı seçenekleri: (etiket, değer)
DATE_SOURCE_CHOICES: Tuple[Tuple[str, str], ...] = (
    ("Akıllı (Sahte tarihi atla → Dosya tarihi)", "smart"),
    ("Her Zaman Dosya Tarihi (Oluşturma / Değiştirme)", "file"),
    ("Her Zaman Gömülü Metadata (EXIF / RIFF)", "embedded"),
)

# UI için saat dilimi seçenekleri: (etiket, değer)
TIMEZONE_CHOICES: Tuple[Tuple[str, str], ...] = (
    ("Sistem Saat Dilimi", "system"),
    ("UTC (GMT+0)", "UTC"),
    ("+03:00 (Türkiye)", "+03:00"),
    ("+02:00", "+02:00"),
    ("+01:00", "+01:00"),
    ("+04:00", "+04:00"),
    ("+05:00", "+05:00"),
    ("-05:00 (Doğu ABD)", "-05:00"),
    ("-08:00 (Pasifik ABD)", "-08:00"),
)

_OFFSET_RE = re.compile(r"([+-])(\d{2}):?(\d{2})")


# --------------------------------------------------------------------------- #
# Saat dilimi yardımcıları
# --------------------------------------------------------------------------- #

class _SystemTimezone(dt.tzinfo):
    """Windows'un yerel saat dilimi; ofset her tarih için ayrı hesaplanır.

    Bugünün ofsetini sabitlemek, yaz/kış saati uygulanan ülkelerde diğer mevsimde
    çekilmiş videoları 1 saat kaydırırdı.
    """

    @staticmethod
    def _now_offset() -> dt.timedelta:
        return dt.datetime.now().astimezone().utcoffset() or dt.timedelta(0)

    def utcoffset(self, value: Optional[dt.datetime]) -> dt.timedelta:
        if value is None:
            return self._now_offset()
        try:
            return value.replace(tzinfo=None).astimezone().utcoffset() or dt.timedelta(0)
        except (OSError, OverflowError, ValueError):
            return self._now_offset()

    def dst(self, value: Optional[dt.datetime]) -> Optional[dt.timedelta]:
        return None

    def tzname(self, value: Optional[dt.datetime]) -> str:
        return "system"

    def fromutc(self, value: dt.datetime) -> dt.datetime:
        utc = value.replace(tzinfo=dt.timezone.utc)
        try:
            return utc.astimezone().replace(tzinfo=self)
        except (OSError, OverflowError, ValueError):
            return (value + self._now_offset()).replace(tzinfo=self)


def resolve_timezone(value: str) -> dt.tzinfo:
    """UI değerini ('system', 'UTC', '+03:00') tzinfo nesnesine çevirir."""
    if not value or value.lower() == "system":
        return _SystemTimezone()
    if value.upper() in ("UTC", "Z", "GMT"):
        return dt.timezone.utc
    m = _OFFSET_RE.fullmatch(value.strip())
    if m:
        sign = 1 if m.group(1) == "+" else -1
        minutes = sign * (int(m.group(2)) * 60 + int(m.group(3)))
        return dt.timezone(dt.timedelta(minutes=minutes))
    return _SystemTimezone()


def format_offset(tz: dt.tzinfo, reference: Optional[dt.datetime] = None) -> str:
    """'+03:00' biçiminde ofset metni üretir."""
    ref = reference or dt.datetime.now()
    try:
        off = ref.replace(tzinfo=tz).utcoffset()
    except Exception:
        off = None
    if off is None:
        off = dt.timedelta(0)
    total = int(off.total_seconds() // 60)
    sign = "+" if total >= 0 else "-"
    total = abs(total)
    return f"{sign}{total // 60:02d}:{total % 60:02d}"


# --------------------------------------------------------------------------- #
# Tarih ayrıştırma
# --------------------------------------------------------------------------- #

_DATE_PATTERNS: Tuple[re.Pattern, ...] = (
    # 2023:05:01 12:34:56+03:00 / 2023-05-01T12:34:56Z / 2023:05:01 12:34:56.123
    re.compile(
        r"^\s*(\d{4})[:\-](\d{2})[:\-](\d{2})[ T](\d{2}):(\d{2}):(\d{2})"
        r"(?:[.,]\d+)?\s*(Z|[+-]\d{2}:?\d{2})?\s*$",
        re.IGNORECASE,
    ),
    # 2023:05:01 (saat yok)
    re.compile(r"^\s*(\d{4})[:\-](\d{2})[:\-](\d{2})\s*$"),
)


@dataclass
class DateCandidate:
    """Gömülü tarih değerinden çıkarılan sonuç."""

    local_dt: dt.datetime          # seçilen saat diliminde duvar saati (naive)
    source: str = ""               # etiket adı, ör. "EXIF:DateTimeOriginal"
    had_offset: bool = False       # değerde açık saat dilimi ofseti var mıydı
    raw_value: str = ""

    def display(self) -> str:
        return self.local_dt.strftime("%d.%m.%Y %H:%M:%S")


def parse_datetime_value(value: str) -> Optional[Tuple[dt.datetime, Optional[int]]]:
    """ExifTool tarih metnini (naive datetime, ofset dakikası) ikilisine çevirir.

    Ofset yoksa ikinci değer None olur. Geçersiz tarihlerde (0000:00:00) None.
    """
    if value is None:
        return None
    text = str(value).strip()
    if not text or text.startswith("0000"):
        return None

    for idx, pattern in enumerate(_DATE_PATTERNS):
        m = pattern.match(text)
        if not m:
            continue
        year, month, day = int(m.group(1)), int(m.group(2)), int(m.group(3))
        hour = minute = second = 0
        offset_minutes: Optional[int] = None
        if idx == 0:
            hour, minute, second = int(m.group(4)), int(m.group(5)), int(m.group(6))
            tz_part = m.group(7)
            if tz_part:
                if tz_part.upper() == "Z":
                    offset_minutes = 0
                else:
                    sign = 1 if tz_part[0] == "+" else -1
                    digits = tz_part[1:].replace(":", "")
                    offset_minutes = sign * (int(digits[:2]) * 60 + int(digits[2:4]))
        try:
            parsed = dt.datetime(year, month, day, hour, minute, second)
        except ValueError:
            return None
        if parsed.year < 1900:
            return None
        return parsed, offset_minutes
    return None


def normalize_date_to_tz(parsed: dt.datetime, offset_minutes: Optional[int],
                         tz: dt.tzinfo) -> dt.datetime:
    """Açık ofsetli değeri hedef saat dilimine çevirir; naive değeri olduğu gibi bırakır."""
    if offset_minutes is None:
        return parsed
    aware = parsed.replace(tzinfo=dt.timezone(dt.timedelta(minutes=offset_minutes)))
    return aware.astimezone(tz).replace(tzinfo=None)


def is_bogus_camera_date(dt_value, source_key: str = "") -> bool:
    """Sahte / sıfırlanmış kamera tarihi mi?

    Yıl < 2018 ise VEYA tarih 2010-06-29 ve saat 00:00:00 ise True döner.
    `dt_value` datetime, DateCandidate veya tarih metni olabilir.
    """
    candidate = dt_value
    if isinstance(dt_value, DateCandidate):
        candidate = dt_value.local_dt
    if isinstance(candidate, str):
        parsed = parse_datetime_value(candidate)
        if not parsed:
            return False
        candidate = parsed[0]
    if not isinstance(candidate, dt.datetime):
        return False
    if candidate.year < BOGUS_CAMERA_YEAR_LIMIT:
        return True
    if ((candidate.year, candidate.month, candidate.day) == BOGUS_CAMERA_DATE
            and candidate.hour == 0 and candidate.minute == 0 and candidate.second == 0):
        return True
    return False


def _best_file_timestamp(src_stat, duration_sec: float = 0.0) -> Optional[float]:
    """ctime (oluşturma) veya mtime (değiştirme) damgasından en doğrusunu seçer."""
    ctime = getattr(src_stat, "st_ctime", None)
    mtime = getattr(src_stat, "st_mtime", None)
    if ctime is None and mtime is None:
        return None
    if ctime is None:
        return float(mtime)
    if mtime is None:
        return float(ctime)
    window = max(float(duration_sec or 0.0) + 300.0, 600.0)
    if ctime <= mtime and (mtime - ctime) <= window:
        return float(ctime)
    return float(mtime)


def pick_best_file_date(src_stat, duration_sec: float = 0.0) -> Optional[dt.datetime]:
    """Dosya tarihlerinden en doğrusunu (yerel naive datetime) döndürür.

    * ctime <= mtime ve fark makul ise ctime (gerçek kayıt başlangıcı).
    * Aksi halde (kopyalama ctime'ı sıfırladıysa veya ctime > mtime) mtime.
    """
    timestamp = _best_file_timestamp(src_stat, duration_sec)
    if timestamp is None:
        return None
    try:
        return dt.datetime.fromtimestamp(timestamp)
    except (OverflowError, OSError, ValueError):
        return None


def _file_date_candidate(file_path: str, tz: dt.tzinfo,
                         duration_sec: float = 0.0) -> Optional["DateCandidate"]:
    """Dosyanın ctime/mtime bilgisinden DateCandidate üretir."""
    if not file_path or not os.path.isfile(file_path):
        return None
    try:
        stat = os.stat(file_path)
    except OSError:
        return None
    timestamp = _best_file_timestamp(stat, duration_sec)
    if timestamp is None:
        return None
    try:
        naive_local = dt.datetime.fromtimestamp(timestamp)
        aware = naive_local.astimezone().astimezone(tz)
        raw = dt.datetime.fromtimestamp(timestamp).isoformat()
    except (OverflowError, OSError, ValueError):
        return None
    return DateCandidate(local_dt=aware.replace(tzinfo=None),
                         source=FILE_TIME_SOURCE_LABEL, had_offset=False,
                         raw_value=raw)


def meta_lookup(meta: Dict[str, str], tag: str) -> Optional[str]:
    """Meta sözlüğünde etiketi büyük/küçük harf duyarsız arar."""
    if not meta:
        return None
    if tag in meta:
        return meta[tag]
    lowered = tag.lower()
    for key, value in meta.items():
        if key.lower() == lowered:
            return value
    return None


def find_tag_by_suffix(meta: Dict[str, str], *suffixes: str) -> Optional[str]:
    """Meta sözlüğünde gruplu ada göre (ör. 'Make') etiket arar."""
    if not meta:
        return None
    wanted = [s.lower() for s in suffixes]
    for key, value in meta.items():
        low = key.lower()
        name = low.split(":", 1)[-1]
        if low in wanted or name in wanted:
            return value
    return None


def pick_date(meta: Dict[str, str], file_path: str, tz: dt.tzinfo,
              use_file_time: bool = True, date_source: str = "smart",
              duration_sec: float = 0.0,
              log: Optional[Callable[[str], None]] = None) -> Optional[DateCandidate]:
    """Öncelik sırasına göre en iyi tarihi seçer.

    `date_source`:
      * "smart"    → gömülü tarih sahte ise (ör. 29.06.2010 00:00:00) atlanır
                     ve dosyanın ctime/mtime tarihi kullanılır (varsayılan).
      * "file"     → her zaman dosya tarihi (ctime/mtime) kullanılır.
      * "embedded" → her zaman gömülü metadata (EXIF / RIFF) kullanılır;
                     gömülü tarih yoksa ve `use_file_time` açıksa dosya tarihi.
    """
    source_mode = (date_source or "smart").lower()
    if source_mode not in ("smart", "file", "embedded"):
        source_mode = "smart"

    bogus_info: Optional[Tuple[str, dt.datetime]] = None

    if source_mode != "file":
        for tag in DATE_PRIORITY + DATE_FALLBACKS:
            raw = meta_lookup(meta, tag)
            if not raw:
                continue
            parsed = parse_datetime_value(raw)
            if not parsed:
                continue
            value_dt, offset_minutes = parsed
            local_dt = normalize_date_to_tz(value_dt, offset_minutes, tz)
            if source_mode == "smart" and is_bogus_camera_date(local_dt, tag):
                if bogus_info is None:
                    bogus_info = (tag, local_dt)
                continue
            return DateCandidate(local_dt=local_dt, source=tag,
                                 had_offset=offset_minutes is not None, raw_value=str(raw))

    allow_file = (source_mode == "file") or use_file_time
    if allow_file:
        file_candidate = _file_date_candidate(file_path, tz, duration_sec)
        if file_candidate is not None:
            if bogus_info is not None and log is not None:
                _tag, bogus_dt = bogus_info
                log("  Sahte gömülü tarih atlandı ("
                    + bogus_dt.strftime("%d.%m.%Y %H:%M:%S")
                    + "), dosya tarihi kullanıldı: "
                    + file_candidate.local_dt.strftime("%d.%m.%Y %H:%M:%S"))
            return file_candidate
    if bogus_info is not None and log is not None:
        _tag, bogus_dt = bogus_info
        log("  Sahte gömülü tarih atlandı ("
            + bogus_dt.strftime("%d.%m.%Y %H:%M:%S")
            + "); dosya tarihi kullanılamadı.")
    return None


# --------------------------------------------------------------------------- #
# ExifTool çalıştırma (UTF-8 argfile)
# --------------------------------------------------------------------------- #

class ExifToolError(RuntimeError):
    """ExifTool kaynaklı hatalar."""


def _quote_arg(arg: str) -> str:
    """Argfile satırına yazılacak argümanı hazırlar.

    ExifTool'un `-@` argfile biçimi her SATIRI tek bir argüman olarak alır ve
    tırnak karakterlerini kaldırmaz (tırnaklanan argümanlar dosya adının bir
    parçası sayılır). Bu yüzden boşluklu / Türkçe karakterli yollar dahil tüm
    argümanlar olduğu gibi, tek satır olarak yazılır.
    """
    return str(arg).replace("\r", " ").replace("\n", " ")


def write_argfile(args: List[str], prefix: str = "mkfix_args_") -> str:
    """Argümanları UTF-8 kodlamalı geçici bir ExifTool argfile'a yazar."""
    fd, path = tempfile.mkstemp(prefix=prefix, suffix=".txt")
    with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
        for arg in args:
            handle.write(_quote_arg(arg) + "\n")
    return path


def run_exiftool_argfile(exiftool_path: str, args: List[str],
                         timeout: float = 300.0) -> Tuple[int, str, str]:
    """ExifTool'u UTF-8 argfile ile çalıştırır: (returncode, stdout, stderr)."""
    argfile = write_argfile(args)
    try:
        cmd = [
            exiftool_path,
            "-charset", "filename=UTF8",
            "-api", "LargeFileSupport=1",
            "-@", argfile,
        ]
        try:
            proc = run_hidden(cmd, timeout=timeout)
        except FileNotFoundError as exc:
            raise ExifToolError(f"ExifTool çalıştırılamadı: {exc}") from exc
        except subprocess.TimeoutExpired as exc:
            raise ExifToolError("ExifTool zaman aşımına uğradı.") from exc
        return (proc.returncode, decode_bytes(proc.stdout), decode_bytes(proc.stderr))
    finally:
        try:
            os.remove(argfile)
        except OSError:
            pass


def get_exiftool_version(exiftool_path: str, timeout: float = 20.0) -> Optional[str]:
    """ExifTool sürümünü ('13.69' gibi) döndürür; çalışmıyorsa None."""
    try:
        proc = run_hidden([exiftool_path, "-ver"], timeout=timeout)
    except Exception:
        return None
    if proc.returncode != 0:
        return None
    lines = decode_bytes(proc.stdout).strip().splitlines()
    return lines[0].strip() if lines else None


def read_metadata(exiftool_path: str, file_path: str,
                  timeout: float = 180.0) -> Dict[str, str]:
    """Bir dosyanın tüm meta verisini gruplu etiket adlarıyla okur.

    Dönen sözlük örnek anahtarlar: 'EXIF:DateTimeOriginal',
    'QuickTime:CreateDate', 'Keys:GPSCoordinates', 'RIFF:DateTimeOriginal'...

    Okuma da UTF-8 argfile ile yapılır; çünkü ExifTool'un Windows başlatıcısı
    doğrudan verilen komut satırı argümanlarını sistem kod sayfasına çevirir ve
    Türkçe karakterli yollar bozulur.
    """
    if not file_path or not os.path.isfile(file_path):
        return {}

    # İki grup ailesi birlikte okunur ve birleştirilir:
    #   -G0 → QuickTime:MediaCreateDate, QuickTime:TrackCreateDate, EXIF:...,
    #         RIFF:..., Composite:... (aile 0 adları)
    #   -G1 → Keys:CreationDate, Keys:Make, UserData:Description,
    #         XMP-exif:DateTimeOriginal, Track1:MediaCreateDate ... (aile 1 adları)
    # Öncelik listesi her iki adlandırmayı da kullandığı için birleşik sözlük gerekir.
    result: Dict[str, str] = {}
    for family in ("-G0", "-G1"):
        args = ["-j", family, "-a", "-s", file_path]
        _rc, stdout_raw, _stderr = run_exiftool_argfile(exiftool_path, args, timeout=timeout)
        stdout = stdout_raw.strip()
        if not stdout:
            continue
        try:
            payload = json.loads(stdout)
        except json.JSONDecodeError:
            continue
        if not isinstance(payload, list) or not payload:
            continue
        first = payload[0]
        if not isinstance(first, dict):
            continue
        for key, value in first.items():
            if key == "SourceFile":
                continue
            if isinstance(value, list):
                result[str(key)] = ", ".join(str(v) for v in value)
            else:
                result[str(key)] = str(value)
    return result


# --------------------------------------------------------------------------- #
# Argüman üreticileri
# --------------------------------------------------------------------------- #

def build_copy_pass_args(source_path: str, target_path: str) -> List[str]:
    """Geçiş 1: tüm etiketleri kaynaktan hedefe kopyalayan argümanlar.

    `--File:all --System:all` gibi kapsayıcıyı bozabilecek etiketler hariç
    tutulur; MP4 oynatıcıları ve Google Fotoğraflar için hedefli eşlemeler
    ayrıca eklenir.
    """
    args: List[str] = [
        "-overwrite_original",
        "-m",
        "-TagsFromFile", source_path,
        "-all:all>all:all",
    ]
    args += ["--" + tag for tag in COPY_EXCLUDES]
    args += list(TARGET_MAPPINGS)
    args.append(target_path)
    return args


def _offset_text(offset: dt.timedelta) -> str:
    total = int(offset.total_seconds() // 60)
    sign = "+" if total >= 0 else "-"
    total = abs(total)
    return f"{sign}{total // 60:02d}:{total % 60:02d}"


def build_date_pass_args(candidate: DateCandidate, tz: dt.tzinfo, target_path: str,
                         fix_google_tz: bool = True) -> List[str]:
    """Geçiş 2: tarih etiketlerini (ve Google Fotoğraflar saat dilimi
    düzeltmesini) yazan argümanlar.

    * QuickTime tarih etiketleri UTC olarak (+00:00) yazılır.
    * Keys:CreationDate, XMP:DateTimeOriginal ve XMP:CreateDate açık yerel
      ofsetle (+03:00 gibi) yazılır.
    """
    local_dt = candidate.local_dt
    aware = local_dt.replace(tzinfo=tz)
    offset = aware.utcoffset() or dt.timedelta(0)
    utc_dt = aware.astimezone(dt.timezone.utc).replace(tzinfo=None)

    args: List[str] = ["-overwrite_original", "-m"]

    if fix_google_tz:
        utc_value = utc_dt.strftime("%Y:%m:%d %H:%M:%S") + "+00:00"
        for tag in QUICKTIME_DATE_TAGS:
            args.append(f"-{tag}={utc_value}")
        local_value = local_dt.strftime("%Y:%m:%d %H:%M:%S") + _offset_text(offset)
        args.append(f"-Keys:CreationDate={local_value}")
        xmp_value = local_dt.strftime("%Y-%m-%dT%H:%M:%S") + _offset_text(offset)
        args.append(f"-XMP:DateTimeOriginal={xmp_value}")
        args.append(f"-XMP:CreateDate={xmp_value}")
        args.append(f"-XMP:ModifyDate={xmp_value}")
    else:
        plain_value = local_dt.strftime("%Y:%m:%d %H:%M:%S")
        for tag in QUICKTIME_DATE_TAGS:
            args.append(f"-{tag}={plain_value}")
        args.append(f"-Keys:CreationDate={plain_value}")
        xmp_value = local_dt.strftime("%Y-%m-%dT%H:%M:%S")
        args.append(f"-XMP:DateTimeOriginal={xmp_value}")
        args.append(f"-XMP:CreateDate={xmp_value}")
        args.append(f"-XMP:ModifyDate={xmp_value}")

    args.append(target_path)
    return args


# --------------------------------------------------------------------------- #
# GPS yardımcıları
# --------------------------------------------------------------------------- #

_GPS_PAIR_KEYS: Tuple[str, ...] = (
    "Composite:GPSPosition",
    "Keys:GPSCoordinates",
    "UserData:GPSCoordinates",
    "XMP:GPSPosition",
    "QuickTime:GPSCoordinates",
    "GPSCoordinates",
    "GPSPosition",
)


def _parse_single_coord(text) -> Optional[float]:
    """'41 deg 0' 29.52" N' / '41.0082' / '41.0082 N' → ondalık derece."""
    if text is None:
        return None
    s = str(text).strip()
    if not s:
        return None
    m = re.match(
        r"^\s*([+-]?\d+(?:\.\d+)?)\s*(?:deg)?\s*(?:(\d+(?:\.\d+)?)\s*'\s*)?"
        r"(?:(\d+(?:\.\d+)?)\s*\"\s*)?([NSEWnsew])?\s*$",
        s,
    )
    if not m:
        return None
    try:
        deg = float(m.group(1))
        minutes = float(m.group(2)) if m.group(2) else 0.0
        seconds = float(m.group(3)) if m.group(3) else 0.0
    except ValueError:
        return None
    value = abs(deg) + minutes / 60.0 + seconds / 3600.0
    hemi = (m.group(4) or "").upper()
    if deg < 0 or hemi in ("S", "W"):
        value = -value
    return value


def parse_gps_pair(text) -> Optional[Tuple[float, float]]:
    """'41.0082 28.9784' / '41.0082 N, 28.9784 E' / DMS → (enlem, boylam)."""
    if not text:
        return None
    s = str(text).strip()
    if not s:
        return None

    # "+41.0082+28.9784" veya "-33.8688+151.2093"
    m = re.match(r"^\s*([+-]\d+(?:\.\d+)?)\s*([+-]\d+(?:\.\d+)?)", s)
    if m:
        return float(m.group(1)), float(m.group(2))

    # Virgülle ayrılmış ikili (yön harfli ya da ondalık)
    if "," in s:
        parts = [p.strip() for p in s.split(",") if p.strip()]
        if len(parts) >= 2:
            lat_v = _parse_single_coord(parts[0])
            lon_v = _parse_single_coord(parts[1])
            if lat_v is not None and lon_v is not None:
                return lat_v, lon_v

    # Boşlukla ayrılmış ondalık ikili: "41.0082 28.9784" / "41.0082 N 28.9784 E"
    tokens = s.replace(",", " ").split()
    nums = [t for t in tokens if re.fullmatch(r"[+-]?\d+(?:\.\d+)?", t)]
    if len(nums) >= 2:
        try:
            return float(nums[0]), float(nums[1])
        except ValueError:
            return None
    return None


def extract_gps(meta: Dict[str, str]) -> Optional[Tuple[float, float]]:
    """Meta sözlüğünden (enlem, boylam) çıkarır; yoksa None."""
    if not meta:
        return None
    for key in _GPS_PAIR_KEYS:
        value = meta_lookup(meta, key)
        if value:
            pair = parse_gps_pair(value)
            if pair:
                return pair
    lat_v = find_tag_by_suffix(meta, "Composite:GPSLatitude", "GPSLatitude")
    lon_v = find_tag_by_suffix(meta, "Composite:GPSLongitude", "GPSLongitude")
    if lat_v is not None and lon_v is not None:
        lat_f = _parse_single_coord(lat_v)
        lon_f = _parse_single_coord(lon_v)
        if lat_f is not None and lon_f is not None:
            return lat_f, lon_f
    return None


def format_gps(pair: Optional[Tuple[float, float]]) -> str:
    """(enlem, boylam) → '41.008200, 28.978400'."""
    if not pair:
        return "—"
    return f"{pair[0]:.6f}, {pair[1]:.6f}"


# --------------------------------------------------------------------------- #
# Metadata aktarımı
# --------------------------------------------------------------------------- #

@dataclass
class MetadataTransferResult:
    ok: bool = False
    pass1_ok: bool = False
    pass2_ok: bool = False
    date: Optional[DateCandidate] = None
    date_used_file_time: bool = False
    date_written: bool = False
    messages: List[str] = field(default_factory=list)
    warnings: List[str] = field(default_factory=list)
    source_meta: Dict[str, str] = field(default_factory=dict)


def _collect_warnings(text: str, limit: int = 8) -> List[str]:
    found: List[str] = []
    for line in (text or "").splitlines():
        s = line.strip()
        if s.lower().startswith("warning:") and s not in found:
            found.append(s)
        if len(found) >= limit:
            break
    return found


def transfer_metadata(exiftool_path: str, source_path: str, target_path: str, *,
                      tz: dt.tzinfo,
                      use_file_time: bool = True,
                      fix_google_tz: bool = True,
                      transfer_all: bool = True,
                      write_dates: bool = True,
                      date_source: str = "smart",
                      duration_sec: float = 0.0,
                      source_meta: Optional[Dict[str, str]] = None,
                      timeout: float = 300.0,
                      log: Optional[Callable[[str], None]] = None) -> MetadataTransferResult:
    """İki geçişli ExifTool aktarımını çalıştırır.

    Geçiş 1: tüm etiketler (transfer_all=True ise)
    Geçiş 2: tarih etiketleri + Google Fotoğraflar saat dilimi düzeltmesi
    """
    result = MetadataTransferResult()
    log = log or (lambda _msg: None)

    meta = source_meta
    if meta is None:
        try:
            meta = read_metadata(exiftool_path, source_path)
        except ExifToolError as exc:
            result.messages.append(f"Kaynak metadata okunamadı: {exc}")
            meta = {}
    result.source_meta = meta or {}

    candidate = pick_date(result.source_meta, source_path, tz, use_file_time,
                          date_source=date_source, duration_sec=duration_sec,
                          log=log)
    result.date = candidate
    result.date_used_file_time = bool(
        candidate and candidate.source == FILE_TIME_SOURCE_LABEL
    )
    if candidate:
        origin = "dosya tarihinden" if result.date_used_file_time else f"kaynaktan ({candidate.source})"
        log(f"  Seçilen tarih: {candidate.display()} — {origin}")

    # ---------------- Geçiş 1: tüm verilerin kopyalanması ---------------- #
    if transfer_all:
        try:
            args = build_copy_pass_args(source_path, target_path)
            rc, out, err = run_exiftool_argfile(exiftool_path, args, timeout=timeout)
            combined = f"{out}\n{err}"
            result.warnings += _collect_warnings(combined)
            result.pass1_ok = rc == 0
            if rc == 0:
                copied = [ln for ln in out.splitlines() if "image files updated" in ln.lower()]
                log("  ExifTool geçiş 1 tamam: " + (copied[0].strip() if copied else "etiketler kopyalandı"))
            else:
                detail = (err or out).strip().splitlines()
                msg = detail[-1] if detail else f"ExifTool çıkış kodu {rc}"
                result.messages.append(f"Geçiş 1 uyarısı: {msg}")
                log(f"  ExifTool geçiş 1 uyarısı: {msg}")
        except ExifToolError as exc:
            result.messages.append(f"Geçiş 1 hatası: {exc}")
            log(f"  ExifTool geçiş 1 hatası: {exc}")
        except Exception as exc:  # beklenmedik hata işlemi durdurmasın
            result.messages.append(f"Geçiş 1 beklenmeyen hata: {exc}")
            log(f"  ExifTool geçiş 1 beklenmeyen hata: {exc}")
    else:
        result.pass1_ok = True
        log("  ExifTool geçiş 1 atlandı (tüm verileri aktar seçeneği kapalı)")

    # ---------------- Geçiş 2: tarih + saat dilimi düzeltmesi ---------------- #
    if write_dates:
        if candidate is None:
            result.pass2_ok = True
            result.warnings.append(
                "Uyarı: Gömülü tarih bulunamadı ve dosya tarihi kullanımı kapalı; "
                "tarih etiketleri yazılmadı."
            )
            log("  Tarih bilgisi bulunamadı — geçiş 2 atlandı")
        else:
            try:
                args = build_date_pass_args(candidate, tz, target_path, fix_google_tz=fix_google_tz)
                rc, out, err = run_exiftool_argfile(exiftool_path, args, timeout=timeout)
                combined = f"{out}\n{err}"
                result.warnings += _collect_warnings(combined)
                result.pass2_ok = rc == 0
                result.date_written = rc == 0
                if rc == 0:
                    log("  ExifTool geçiş 2 tamam: tarih etiketleri yazıldı"
                        + (" (UTC + yerel ofset)" if fix_google_tz else ""))
                else:
                    detail = (err or out).strip().splitlines()
                    msg = detail[-1] if detail else f"ExifTool çıkış kodu {rc}"
                    result.messages.append(f"Geçiş 2 uyarısı: {msg}")
                    log(f"  ExifTool geçiş 2 uyarısı: {msg}")
            except ExifToolError as exc:
                result.messages.append(f"Geçiş 2 hatası: {exc}")
                log(f"  ExifTool geçiş 2 hatası: {exc}")
            except Exception as exc:
                result.messages.append(f"Geçiş 2 beklenmeyen hata: {exc}")
                log(f"  ExifTool geçiş 2 beklenmeyen hata: {exc}")
    else:
        result.pass2_ok = True

    result.ok = ((not transfer_all or result.pass1_ok)
                 and (not write_dates or candidate is None or result.pass2_ok))
    return result


# --------------------------------------------------------------------------- #
# Doğrulama (kaynak vs çıktı)
# --------------------------------------------------------------------------- #

@dataclass
class MetaCheckItem:
    label: str
    status: str          # "ok" | "warn" | "missing" | "info"
    detail: str = ""


@dataclass
class MetadataVerifyResult:
    ok: bool = False
    items: List[MetaCheckItem] = field(default_factory=list)
    output_meta: Dict[str, str] = field(default_factory=dict)


def _norm(value: Optional[str]) -> str:
    return re.sub(r"\s+", " ", str(value or "")).strip().lower()


def verify_metadata(exiftool_path: str, source_meta: Dict[str, str], output_path: str,
                    expected_date: Optional[DateCandidate], tz: dt.tzinfo,
                    timeout: float = 180.0) -> MetadataVerifyResult:
    """Çıktı MP4'ü ExifTool ile okuyup tarih, GPS, Make, Model alanlarını
    kaynakla karşılaştırır."""
    result = MetadataVerifyResult()
    try:
        out_meta = read_metadata(exiftool_path, output_path, timeout=timeout)
    except ExifToolError as exc:
        result.items.append(MetaCheckItem("ExifTool okuma", "warn", str(exc)))
        return result
    result.output_meta = out_meta
    source_meta = source_meta or {}

    # ---- Tarih ---- #
    target_date = pick_date(out_meta, output_path, tz, use_file_time=False)
    if expected_date is None:
        if target_date is not None:
            result.items.append(MetaCheckItem(
                "Tarih", "ok",
                f"Çıktı tarihi: {target_date.display()} ({target_date.source})"))
        else:
            result.items.append(MetaCheckItem("Tarih", "info", "Tarih bilgisi yok"))
    elif target_date is None:
        result.items.append(MetaCheckItem(
            "Tarih", "missing",
            f"Beklenen tarih ({expected_date.display()}) çıktıda bulunamadı"))
    else:
        delta = (target_date.local_dt - expected_date.local_dt).total_seconds()
        if abs(delta) <= 120:
            result.items.append(MetaCheckItem(
                "Tarih", "ok",
                f"{target_date.display()} ({target_date.source})"))
        elif abs(abs(delta) - round(abs(delta) / 3600.0) * 3600.0) <= 120 and abs(delta) >= 3000:
            hours = delta / 3600.0
            result.items.append(MetaCheckItem(
                "Tarih", "warn",
                f"Saat dilimi kayması: çıktı {target_date.display()}, beklenen "
                f"{expected_date.display()} ({hours:+.1f} saat)"))
        else:
            result.items.append(MetaCheckItem(
                "Tarih", "warn",
                f"Çıktı {target_date.display()} ({target_date.source}), beklenen "
                f"{expected_date.display()}"))

    # ---- GPS ---- #
    src_gps = extract_gps(source_meta)
    out_gps = extract_gps(out_meta)
    if src_gps is None:
        result.items.append(MetaCheckItem("GPS / Konum", "info", "Kaynakta GPS bilgisi yok"))
    elif out_gps is None:
        result.items.append(MetaCheckItem(
            "GPS / Konum", "missing", f"Kaynakta vardı ({format_gps(src_gps)}), çıktıya aktarılamadı"))
    elif abs(src_gps[0] - out_gps[0]) <= 1e-3 and abs(src_gps[1] - out_gps[1]) <= 1e-3:
        result.items.append(MetaCheckItem("GPS / Konum", "ok", format_gps(out_gps)))
    else:
        result.items.append(MetaCheckItem(
            "GPS / Konum", "warn",
            f"Kaynak {format_gps(src_gps)} ≠ çıktı {format_gps(out_gps)}"))

    # ---- Kamera marka / model ---- #
    for label, keys in (("Kamera marka (Make)", ("Make",)),
                        ("Kamera model (Model)", ("Model",))):
        src_val = find_tag_by_suffix(source_meta, *keys)
        out_val = find_tag_by_suffix(out_meta, *keys)
        if not src_val:
            if out_val:
                result.items.append(MetaCheckItem(label, "ok", str(out_val)))
            else:
                result.items.append(MetaCheckItem(label, "info", "Kaynakta bilgi yok"))
        elif not out_val:
            result.items.append(MetaCheckItem(label, "missing", f"'{src_val}' çıktıda yok"))
        elif _norm(src_val) == _norm(out_val):
            result.items.append(MetaCheckItem(label, "ok", str(out_val)))
        else:
            result.items.append(MetaCheckItem(
                label, "warn", f"Kaynak '{src_val}' ≠ çıktı '{out_val}'"))

    # ---- Diğer etiketler ---- #
    out_tag_count = len(out_meta)
    src_tag_count = len(source_meta)
    if out_tag_count > 0:
        result.items.append(MetaCheckItem(
            "Etiket sayısı", "ok", f"Çıktıda {out_tag_count} etiket (kaynakta {src_tag_count})"))

    result.ok = not any(item.status in ("missing", "warn") for item in result.items)
    return result


def summarize_verify(result: MetadataVerifyResult) -> str:
    """Doğrulama sonucunu tek satırlık rozet metnine çevirir."""
    if result.ok:
        checks = [i for i in result.items if i.status == "ok"]
        if checks:
            return "EXIF ✔"
        return "EXIF ✔ (veri yok)"
    bad = [i for i in result.items if i.status in ("missing", "warn")]
    if bad:
        return "EXIF ⚠ " + bad[0].label
    return "EXIF ⚠"
