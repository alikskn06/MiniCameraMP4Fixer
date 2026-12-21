"""FFmpeg / FFprobe / ExifTool algılama, sağlık kontrolü ve otomatik kurulum.

Araçlar önce EXE'nin yanındaki `tools\\` klasöründe aranır; oraya yazma izni
yoksa `%LOCALAPPDATA%\\MiniKameraMP4Fixer\\tools\\` klasörüne düşülür. Ayrıca
EXE klasörü, PyInstaller `_MEIPASS` ve sistem PATH kontrol edilir.

Kurulum internetten admin izni gerektirmeden yapılır; ilerleme, hız ve iptal
desteği vardır. EXE + `tools\\` klasörü USB ile taşındığında internetsiz
tam portable çalışır.
"""

from __future__ import annotations

import html as html_lib
import os
import re
import shutil
import sys
import tempfile
import time
import urllib.request
import zipfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable, Dict, List, Optional, Tuple

from .media_engine import decode_bytes, popen_hidden, run_hidden

# --------------------------------------------------------------------------- #
# Sabitler
# --------------------------------------------------------------------------- #

APP_NAME = "MiniKameraMP4Fixer"

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36 MiniKameraMP4Fixer/1.0"
)

FFMPEG_URLS: Tuple[str, ...] = (
    "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
    "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/"
    "ffmpeg-master-latest-win64-gpl.zip",
)

EXIFTOOL_VER_URL = "https://exiftool.org/ver.txt"
EXIFTOOL_HOMEPAGE = "https://exiftool.org/"
OLIVER_VERSION_URL = (
    "https://oliverbetz.de/cms/files/Artikel/ExifTool-for-Windows/"
    "exiftool_latest_version.txt"
)
OLIVER_ZIP_TEMPLATE = (
    "https://oliverbetz.de/cms/files/Artikel/ExifTool-for-Windows/"
    "exiftool-{ver}_64.zip"
)
SF_PAGE_TEMPLATE = (
    "https://sourceforge.net/projects/exiftool/files/exiftool-{ver}_64.zip/download"
)
SF_DIRECT_TEMPLATE = (
    "https://downloads.sourceforge.net/project/exiftool/"
    "exiftool-{ver}_64.zip?use_mirror=autoselect"
)
EXIFTOOL_DIRECT_TEMPLATE = "https://exiftool.org/exiftool-{ver}_64.zip"

TOOL_LABELS = {
    "ffmpeg": "FFmpeg",
    "ffprobe": "FFprobe",
    "exiftool": "ExifTool",
}

ProgressFn = Callable[[Dict[str, object]], None]


# --------------------------------------------------------------------------- #
# Hatalar
# --------------------------------------------------------------------------- #

class DownloadError(RuntimeError):
    """İndirme / kurulum kaynaklı hatalar."""


class InstallCancelled(Exception):
    """Kullanıcı indirmeyi iptal etti."""


# --------------------------------------------------------------------------- #
# Durum nesnesi
# --------------------------------------------------------------------------- #

@dataclass
class ToolStatus:
    key: str
    label: str = ""
    path: str = ""
    version: str = ""
    ok: bool = False
    detail: str = ""

    def __post_init__(self):
        if not self.label:
            self.label = TOOL_LABELS.get(self.key, self.key)


def _emit(progress: Optional[ProgressFn], stage: str, phase: str, **kwargs) -> None:
    """İlerleme geri çağrısını güvenle tetikler."""
    if not progress:
        return
    payload: Dict[str, object] = {
        "stage": stage,
        "phase": phase,
        "percent": None,
        "downloaded": 0,
        "total": 0,
        "speed": 0.0,
        "message": "",
    }
    payload.update(kwargs)
    try:
        progress(payload)
    except Exception:
        pass


# --------------------------------------------------------------------------- #
# İndirme yardımcıları (urllib + curl yedeği)
# --------------------------------------------------------------------------- #

def _read_content_length(header_file: Path) -> int:
    try:
        text = header_file.read_text(encoding="iso-8859-1", errors="replace")
    except OSError:
        return 0
    total = 0
    for m in re.finditer(r"(?im)^content-length:\s*(\d+)", text):
        total = int(m.group(1))
    return total


def _download_urllib(url: str, dest: Path, stage: str,
                     progress: Optional[ProgressFn],
                     cancel, timeout: float = 45.0) -> int:
    req = urllib.request.Request(url, headers={
        "User-Agent": USER_AGENT,
        "Accept": "*/*",
        "Accept-Language": "tr-TR,tr;q=0.9,en;q=0.8",
    })
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        total = int(resp.headers.get("Content-Length") or 0)
        downloaded = 0
        started = time.time()
        last_emit = 0.0
        with open(dest, "wb") as handle:
            while True:
                if cancel is not None and cancel.is_set():
                    raise InstallCancelled()
                chunk = resp.read(262144)
                if not chunk:
                    break
                handle.write(chunk)
                downloaded += len(chunk)
                now = time.time()
                if now - last_emit >= 0.15:
                    last_emit = now
                    elapsed = max(now - started, 0.001)
                    _emit(progress, stage, "download",
                          percent=(downloaded / total * 100.0) if total else None,
                          downloaded=downloaded, total=total,
                          speed=downloaded / elapsed)
    if total and downloaded < total:
        raise DownloadError(f"İndirme yarım kaldı ({downloaded}/{total} bayt).")
    if downloaded <= 0:
        raise DownloadError("Sunucudan boş yanıt geldi.")
    return downloaded


def _download_curl(url: str, dest: Path, stage: str,
                   progress: Optional[ProgressFn], cancel,
                   curl_path: str, timeout: float = 1200.0) -> int:
    header_file = dest.with_suffix(dest.suffix + ".headers")
    args = [
        curl_path, "-L", "--fail", "--silent", "--show-error",
        "-A", USER_AGENT,
        "-D", str(header_file),
        "-o", str(dest), url,
    ]
    proc = popen_hidden(args)
    started = time.time()
    last_emit = 0.0
    try:
        while True:
            if cancel is not None and cancel.is_set():
                try:
                    proc.terminate()
                except Exception:
                    pass
                raise InstallCancelled()
            rc = proc.poll()
            now = time.time()
            if now - last_emit >= 0.2:
                last_emit = now
                size = dest.stat().st_size if dest.exists() else 0
                total = _read_content_length(header_file)
                elapsed = max(now - started, 0.001)
                _emit(progress, stage, "download",
                      percent=(size / total * 100.0) if total else None,
                      downloaded=size, total=total, speed=size / elapsed)
            if rc is not None:
                break
            if now - started > timeout:
                try:
                    proc.terminate()
                except Exception:
                    pass
                raise DownloadError("İndirme zaman aşımına uğradı.")
            time.sleep(0.1)
        if proc.returncode != 0:
            try:
                err = decode_bytes(proc.stderr.read()).strip()
            except Exception:
                err = ""
            raise DownloadError(f"curl hatası ({proc.returncode}): {err[:200]}")
    finally:
        try:
            proc.kill()
        except Exception:
            pass
        for stream in (proc.stdout, proc.stderr):
            try:
                if stream:
                    stream.close()
            except Exception:
                pass
        try:
            header_file.unlink()
        except OSError:
            pass
    size = dest.stat().st_size if dest.exists() else 0
    if size <= 0:
        raise DownloadError("İndirilen dosya boş.")
    return size


def download_file(url: str, dest: Path, stage: str,
                  progress: Optional[ProgressFn] = None, cancel=None) -> int:
    """Dosyayı indirir. urllib başarısız olursa (403 vb.) curl.exe ile dener."""
    errors: List[str] = []
    try:
        return _download_urllib(url, dest, stage, progress, cancel)
    except InstallCancelled:
        raise
    except Exception as exc:
        errors.append(f"urllib: {exc}")
    curl_path = shutil.which("curl.exe") or shutil.which("curl")
    if curl_path:
        try:
            return _download_curl(url, dest, stage, progress, cancel, curl_path)
        except InstallCancelled:
            raise
        except Exception as exc:
            errors.append(f"curl: {exc}")
    raise DownloadError(" | ".join(errors) or "İndirme başarısız.")


def _fetch_text(url: str, timeout: float = 25.0) -> str:
    """Küçük bir HTML/metin sayfasını indirir (urllib → curl yedeği)."""
    try:
        req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return resp.read().decode("utf-8", errors="replace")
    except Exception:
        pass
    curl_path = shutil.which("curl.exe") or shutil.which("curl")
    if not curl_path:
        return ""
    fd, tmp = tempfile.mkstemp(prefix="mkfix_page_", suffix=".txt")
    os.close(fd)
    try:
        proc = run_hidden(
            [curl_path, "-L", "--fail", "--silent", "--show-error",
             "-A", USER_AGENT, "-o", tmp, url],
            timeout=timeout,
        )
        if proc.returncode == 0 and os.path.exists(tmp):
            with open(tmp, "rb") as handle:
                return handle.read().decode("utf-8", errors="replace")
    except Exception:
        return ""
    finally:
        try:
            os.remove(tmp)
        except OSError:
            pass
    return ""


def _safe_extractall(zf: zipfile.ZipFile, dest: Path) -> int:
    """Zip-slip korumalı ayıklama. Ayıklanan dosya sayısını döndürür."""
    count = 0
    dest_resolved = dest.resolve()
    for member in zf.infolist():
        name = member.filename.replace("\\", "/")
        if name.startswith("/") or ".." in Path(name).parts or re.match(r"^[A-Za-z]:", name):
            continue
        target = (dest / name).resolve()
        if dest_resolved not in target.parents and target != dest_resolved:
            continue
        if member.is_dir():
            target.mkdir(parents=True, exist_ok=True)
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        with zf.open(member) as src, open(target, "wb") as out:
            shutil.copyfileobj(src, out, 1024 * 1024)
        count += 1
    return count


def resolve_sourceforge_link(page_url: str, timeout: float = 30.0) -> str:
    """SourceForge indirme sayfasındaki gerçek (token'lı) bağlantıyı bulur."""
    page = _fetch_text(page_url, timeout=timeout)
    if not page:
        return ""
    m = re.search(r'http-equiv=["\']?refresh["\']?[^>]*url=([^"\'>\s]+)', page, re.I)
    if m:
        return html_lib.unescape(m.group(1)).strip()
    m = re.search(r'href="(https://downloads\.sourceforge\.net/[^"]+)"', page)
    if m:
        return html_lib.unescape(m.group(1)).strip()
    return ""


# --------------------------------------------------------------------------- #
# Araç yöneticisi
# --------------------------------------------------------------------------- #

class ToolsManager:
    """FFmpeg / FFprobe / ExifTool araçlarını bulur, doğrular ve kurar."""

    def __init__(self):
        self.app_dir: Path = self._detect_app_dir()
        local_appdata = os.environ.get("LOCALAPPDATA") or str(Path.home())
        self.local_tools_root: Path = Path(local_appdata) / APP_NAME / "tools"
        self._tools_dir: Optional[Path] = None
        self.status: Dict[str, ToolStatus] = {}

    # ------------------------- dizin çözümleme ------------------------- #

    @staticmethod
    def _detect_app_dir() -> Path:
        if getattr(sys, "frozen", False):
            return Path(sys.executable).resolve().parent
        return Path(__file__).resolve().parent.parent

    @staticmethod
    def _meipass() -> Optional[Path]:
        base = getattr(sys, "_MEIPASS", None)
        return Path(base) if base else None

    @staticmethod
    def _is_writable_dir(path: Path) -> bool:
        try:
            path.mkdir(parents=True, exist_ok=True)
            probe = path / ".yazma_testi"
            probe.write_text("ok", encoding="utf-8")
            probe.unlink()
            return True
        except OSError:
            return False

    @property
    def tools_dir(self) -> Path:
        """Yazılabilir araç klasörü (EXE yanı → %LOCALAPPDATA% yedeği)."""
        if self._tools_dir is None:
            primary = self.app_dir / "tools"
            if self._is_writable_dir(primary):
                self._tools_dir = primary
            else:
                self.local_tools_root.mkdir(parents=True, exist_ok=True)
                self._tools_dir = self.local_tools_root
        return self._tools_dir

    def _search_dirs(self) -> List[Path]:
        dirs: List[Path] = [self.app_dir / "tools", self.local_tools_root, self.app_dir]
        meipass = self._meipass()
        if meipass:
            dirs += [meipass, meipass / "tools"]
        return dirs

    # ------------------------- aday yollar ------------------------- #

    def _ffmpeg_candidates(self) -> List[Path]:
        paths: List[Path] = []
        for base in self._search_dirs():
            paths += [
                base / "ffmpeg" / "ffmpeg.exe",
                base / "ffmpeg" / "bin" / "ffmpeg.exe",
                base / "ffmpeg.exe",
            ]
        which = shutil.which("ffmpeg.exe") or shutil.which("ffmpeg")
        if which:
            paths.append(Path(which))
        return paths

    def _ffprobe_candidates(self) -> List[Path]:
        paths: List[Path] = []
        ffmpeg_status = self.status.get("ffmpeg")
        if ffmpeg_status and ffmpeg_status.ok and ffmpeg_status.path:
            # ffmpeg bulunduysa önce aynı klasördeki ffprobe'a bak
            paths.append(Path(ffmpeg_status.path).with_name("ffprobe.exe"))
        for base in self._search_dirs():
            paths += [
                base / "ffmpeg" / "ffprobe.exe",
                base / "ffmpeg" / "bin" / "ffprobe.exe",
                base / "ffprobe.exe",
            ]
        which = shutil.which("ffprobe.exe") or shutil.which("ffprobe")
        if which:
            paths.append(Path(which))
        return paths

    def _exiftool_candidates(self) -> List[Path]:
        paths: List[Path] = []
        for base in self._search_dirs():
            paths += [
                base / "exiftool" / "exiftool.exe",
                base / "exiftool.exe",
            ]
        which = shutil.which("exiftool.exe") or shutil.which("exiftool")
        if which:
            paths.append(Path(which))
        return paths

    # ------------------------- sağlık kontrolü ------------------------- #

    @staticmethod
    def _run_version(exe: Path, args: List[str], timeout: float = 20.0) -> Tuple[bool, str]:
        """Aracı çalıştırıp ilk çıktı satırını döndürür: (çalıştı_mı, çıktı)."""
        try:
            proc = run_hidden([str(exe), *args], timeout=timeout)
        except Exception as exc:
            return False, str(exc)
        text = (decode_bytes(proc.stdout) + "\n" + decode_bytes(proc.stderr)).strip()
        first = text.splitlines()[0].strip() if text else ""
        return proc.returncode == 0, first

    def detect_ffmpeg(self) -> ToolStatus:
        status = ToolStatus(key="ffmpeg")
        errors: List[str] = []
        seen = set()
        for candidate in self._ffmpeg_candidates():
            key = str(candidate).lower()
            if key in seen or not candidate.is_file():
                continue
            seen.add(key)
            ok, first = self._run_version(candidate, ["-version"])
            if ok:
                m = re.search(r"version\s+(\S+)", first)
                status.path = str(candidate)
                status.version = m.group(1) if m else ""
                status.ok = True
                status.detail = first
                return status
            errors.append(f"{candidate}: {first[:120]}")
        status.detail = errors[0] if errors else "ffmpeg.exe bulunamadı"
        return status

    def detect_ffprobe(self) -> ToolStatus:
        status = ToolStatus(key="ffprobe")
        errors: List[str] = []
        seen = set()
        for candidate in self._ffprobe_candidates():
            key = str(candidate).lower()
            if key in seen or not candidate.is_file():
                continue
            seen.add(key)
            ok, first = self._run_version(candidate, ["-version"])
            if ok:
                m = re.search(r"version\s+(\S+)", first)
                status.path = str(candidate)
                status.version = m.group(1) if m else ""
                status.ok = True
                status.detail = first
                return status
            errors.append(f"{candidate}: {first[:120]}")
        status.detail = errors[0] if errors else "ffprobe.exe bulunamadı"
        return status

    def detect_exiftool(self) -> ToolStatus:
        status = ToolStatus(key="exiftool")
        errors: List[str] = []
        seen = set()
        for candidate in self._exiftool_candidates():
            key = str(candidate).lower()
            if key in seen or not candidate.is_file():
                continue
            seen.add(key)
            files_dir = candidate.parent / "exiftool_files"
            if not files_dir.is_dir():
                errors.append(f"{candidate}: exiftool_files klasörü eksik")
                continue
            ok, first = self._run_version(candidate, ["-ver"])
            if ok and first:
                status.path = str(candidate)
                status.version = first.strip()
                status.ok = True
                status.detail = f"ExifTool {status.version}"
                return status
            errors.append(f"{candidate}: {first[:120] or 'çalıştırılamadı'}")
        status.detail = errors[0] if errors else "exiftool.exe bulunamadı"
        return status

    def detect_all(self) -> Dict[str, ToolStatus]:
        """Üç aracı da algılar ve sağlık kontrolünden geçirir."""
        self.status = {
            "ffmpeg": self.detect_ffmpeg(),
            "ffprobe": self.detect_ffprobe(),
            "exiftool": self.detect_exiftool(),
        }
        return self.status

    # ------------------------- kolay erişim ------------------------- #

    @property
    def ffmpeg_path(self) -> str:
        st = self.status.get("ffmpeg")
        return st.path if st and st.ok else ""

    @property
    def ffprobe_path(self) -> str:
        st = self.status.get("ffprobe")
        return st.path if st and st.ok else ""

    @property
    def exiftool_path(self) -> str:
        st = self.status.get("exiftool")
        return st.path if st and st.ok else ""

    @property
    def core_ready(self) -> bool:
        """FFmpeg + FFprobe hazır mı? (dönüştürme için zorunlu)"""
        return bool(self.ffmpeg_path and self.ffprobe_path)

    @property
    def all_ready(self) -> bool:
        return bool(self.ffmpeg_path and self.ffprobe_path and self.exiftool_path)

    def missing_keys(self) -> List[str]:
        return [k for k in ("ffmpeg", "ffprobe", "exiftool")
                if not (self.status.get(k) and self.status[k].ok)]

    # ------------------------- otomatik kurulum ------------------------- #

    def install_ffmpeg(self, progress: Optional[ProgressFn] = None, cancel=None) -> ToolStatus:
        """FFmpeg + FFprobe'u indirip tools\\ffmpeg içine kurar."""
        errors: List[str] = []
        for url in FFMPEG_URLS:
            try:
                return self._install_ffmpeg_from(url, progress, cancel)
            except InstallCancelled:
                raise
            except Exception as exc:
                errors.append(f"{url.split('/')[-1]}: {exc}")
        raise DownloadError(
            "FFmpeg indirilemedi veya kurulamadı. İnternet bağlantınızı kontrol edin. "
            + " | ".join(errors)
        )

    def _install_ffmpeg_from(self, url: str, progress: Optional[ProgressFn],
                             cancel) -> ToolStatus:
        tmpdir = Path(tempfile.mkdtemp(prefix="mkfix_ffmpeg_"))
        try:
            zip_path = tmpdir / "ffmpeg.zip"
            _emit(progress, "ffmpeg", "download", percent=0.0,
                  message="FFmpeg arşivi indiriliyor…")
            download_file(url, zip_path, "ffmpeg", progress, cancel)

            _emit(progress, "ffmpeg", "extract", percent=100.0,
                  message="ZIP bütünlüğü kontrol ediliyor…")
            with zipfile.ZipFile(zip_path) as zf:
                bad = zf.testzip()
                if bad:
                    raise DownloadError(f"İndirilen ZIP bozuk: {bad}")
                dest = self.tools_dir / "ffmpeg"
                dest.mkdir(parents=True, exist_ok=True)
                _emit(progress, "ffmpeg", "extract", percent=100.0,
                      message="ffmpeg.exe ve ffprobe.exe çıkarılıyor…")
                extracted = 0
                for member in zf.infolist():
                    base = os.path.basename(member.filename).lower()
                    if base in ("ffmpeg.exe", "ffprobe.exe"):
                        target = dest / base
                        with zf.open(member) as src, open(target, "wb") as out:
                            shutil.copyfileobj(src, out, 1024 * 1024)
                        extracted += 1
                if extracted < 2:
                    raise DownloadError("ZIP içinde ffmpeg.exe / ffprobe.exe bulunamadı.")

            _emit(progress, "ffmpeg", "verify", percent=100.0,
                  message="Kurulum doğrulanıyor…")
            status = self.detect_all()
            if not (status["ffmpeg"].ok and status["ffprobe"].ok):
                raise DownloadError(
                    "Kurulum sonrası FFmpeg/FFprobe çalışmadı: "
                    + (status["ffmpeg"].detail or status["ffprobe"].detail)
                )
            return status["ffmpeg"]
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)

    def fetch_exiftool_version(self) -> str:
        """En güncel ExifTool sürümünü dinamik öğrenir."""
        text = _fetch_text(EXIFTOOL_VER_URL, timeout=20).strip()
        m = re.search(r"(\d+\.\d+)", text)
        if m:
            return m.group(1)
        page = _fetch_text(EXIFTOOL_HOMEPAGE, timeout=25)
        m = re.search(r"exiftool-(\d+\.\d+)_(?:64|32)\.zip", page)
        if m:
            return m.group(1)
        text = _fetch_text(OLIVER_VERSION_URL, timeout=20)
        m = re.search(r"(\d+\.\d+)", text)
        if m:
            return m.group(1)
        raise DownloadError(
            "ExifTool sürüm numarası öğrenilemedi (internet bağlantınızı kontrol edin)."
        )

    def exiftool_source_urls(self, version: str) -> List[str]:
        """ExifTool için sırayla denenecek indirme adresleri."""
        return [
            OLIVER_ZIP_TEMPLATE.format(ver=version),
            SF_DIRECT_TEMPLATE.format(ver=version),
            SF_PAGE_TEMPLATE.format(ver=version),
            EXIFTOOL_DIRECT_TEMPLATE.format(ver=version),
        ]

    def install_exiftool(self, progress: Optional[ProgressFn] = None, cancel=None) -> ToolStatus:
        """ExifTool'u indirip tools\\exiftool içine (exiftool_files dahil) kurar."""
        _emit(progress, "exiftool", "download", percent=0.0,
              message="ExifTool sürümü öğreniliyor…")
        version = self.fetch_exiftool_version()
        errors: List[str] = []
        for url in self.exiftool_source_urls(version):
            try:
                return self._install_exiftool_from(url, version, progress, cancel)
            except InstallCancelled:
                raise
            except Exception as exc:
                errors.append(f"{url.split('/')[-1][:60]}: {exc}")
        raise DownloadError(
            f"ExifTool {version} indirilemedi veya kurulamadı. "
            "Elle kurulum: https://exiftool.org adresinden exiftool-XX_64.zip "
            "indirip tools\\exiftool klasörüne çıkarın ve exiftool(-k).exe dosyasını "
            "exiftool.exe olarak yeniden adlandırın. | " + " | ".join(errors)
        )

    def _install_exiftool_from(self, url: str, version: str,
                               progress: Optional[ProgressFn], cancel) -> ToolStatus:
        tmpdir = Path(tempfile.mkdtemp(prefix="mkfix_exiftool_"))
        try:
            actual_url = url
            if "sourceforge.net/projects/" in url and url.rstrip("/").endswith("/download"):
                _emit(progress, "exiftool", "download", percent=0.0,
                      message="ExifTool indirme bağlantısı çözülüyor…")
                resolved = resolve_sourceforge_link(url)
                if not resolved:
                    raise DownloadError("SourceForge indirme bağlantısı çözülemedi.")
                actual_url = resolved

            zip_path = tmpdir / "exiftool.zip"
            _emit(progress, "exiftool", "download", percent=0.0,
                  message=f"ExifTool {version} arşivi indiriliyor…")
            download_file(actual_url, zip_path, "exiftool", progress, cancel)

            _emit(progress, "exiftool", "extract", percent=100.0,
                  message="ZIP bütünlüğü kontrol ediliyor…")
            stage_dir = tmpdir / "extract"
            stage_dir.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(zip_path) as zf:
                bad = zf.testzip()
                if bad:
                    raise DownloadError(f"İndirilen ZIP bozuk: {bad}")
                _emit(progress, "exiftool", "extract", percent=100.0,
                      message="exiftool_files dahil tüm dosyalar çıkarılıyor…")
                _safe_extractall(zf, stage_dir)

            # Başlatıcı .exe dosyasını bul (exiftool(-k).exe / ExifTool.exe)
            launcher: Optional[Path] = None
            for name in ("exiftool.exe", "exiftool(-k).exe", "ExifTool.exe"):
                candidate = stage_dir / name
                if candidate.is_file():
                    launcher = candidate
                    break
            if launcher is None:
                for item in stage_dir.iterdir():
                    if item.is_file() and item.suffix.lower() == ".exe":
                        launcher = item
                        break
            if launcher is None:
                raise DownloadError("Arşivde ExifTool başlatıcısı (.exe) bulunamadı.")
            if not (stage_dir / "exiftool_files").is_dir():
                raise DownloadError("Arşivde exiftool_files klasörü bulunamadı.")

            target_exe = stage_dir / "exiftool.exe"
            if str(launcher).lower() != str(target_exe).lower():
                os.replace(str(launcher), str(target_exe))

            dest = self.tools_dir / "exiftool"
            if dest.exists():
                shutil.rmtree(dest, ignore_errors=True)
            dest.parent.mkdir(parents=True, exist_ok=True)
            shutil.move(str(stage_dir), str(dest))

            _emit(progress, "exiftool", "verify", percent=100.0,
                  message="Kurulum doğrulanıyor…")
            status = self.detect_all()
            if not status["exiftool"].ok:
                raise DownloadError(
                    "Kurulum sonrası ExifTool çalışmadı: " + status["exiftool"].detail
                )
            return status["exiftool"]
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)