"""Arka plan kuyruğu: iptal/durdurma, paralel işlem, ETA ve hız hesabı.

Her iş şu boru hattından geçer:
    analiz → (thumbnail) → FFmpeg dönüştürme (.tmp.mp4) → FFprobe doğrulama →
    ExifTool aktarım + doğrulama → atomik taşıma (os.replace) → dosya tarihleri

UI ile iletişim bir `queue.Queue` üzerinden olay sözlükleriyle yapılır.
"""

from __future__ import annotations

import os
import queue
import shutil
import subprocess
import tempfile
import threading
import time
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple

from . import knocks, media_engine, metadata as md
from .file_times import copy_times
from .media_engine import MediaEngineError, MediaInfo

# --------------------------------------------------------------------------- #
# Durumlar
# --------------------------------------------------------------------------- #

STATUS_WAITING = "waiting"
STATUS_ANALYZING = "analyzing"
STATUS_CONVERTING = "converting"
STATUS_METADATA = "metadata"
STATUS_VERIFYING = "verifying"
STATUS_DONE = "done"
STATUS_SKIPPED = "skipped"
STATUS_ERROR = "error"
STATUS_CANCELLED = "cancelled"

ACTIVE_STATUSES = (STATUS_ANALYZING, STATUS_CONVERTING, STATUS_METADATA, STATUS_VERIFYING)
FINAL_STATUSES = (STATUS_DONE, STATUS_SKIPPED, STATUS_ERROR, STATUS_CANCELLED)

DEFAULT_OUTPUT_SUBDIR = media_engine.OUTPUT_SUBDIR_NAME
THUMB_DIR_NAME = "thumbs"


# --------------------------------------------------------------------------- #
# Ayarlar
# --------------------------------------------------------------------------- #

@dataclass
class JobSettings:
    """Bir dönüştürme oturumunun tüm ayarları."""

    mode: str = media_engine.DEFAULT_MODE
    output_dir: str = ""            # boş → kaynak klasör içinde "MP4_Duzeltildi"
    timezone: str = "system"
    parallel: int = 1
    transfer_exif: bool = True
    use_file_time: bool = True
    date_source: str = "smart"      # smart | file | embedded
    fix_google_tz: bool = True
    keep_file_times: bool = True
    verify_output: bool = True
    skip_existing: bool = True
    use_gpu: bool = True
    rotate: int = 0                 # 0 | 90 | 180 | 270
    audio_level: str = "off"        # off | light | strong
    after_queue: str = "none"       # none | beep | open_dir | sleep | shutdown
    ffmpeg_path: str = "ffmpeg"
    ffprobe_path: str = "ffprobe"
    exiftool_path: str = ""


# --------------------------------------------------------------------------- #
# İş nesnesi
# --------------------------------------------------------------------------- #

@dataclass
class Job:
    """Kuyruktaki tek bir video dosyası."""

    id: int
    source_path: str
    base_dir: str
    rel_dir: str = ""

    status: str = STATUS_WAITING
    progress: float = 0.0
    message: str = ""
    error: str = ""

    info: Optional[MediaInfo] = None
    output_path: str = ""
    output_info: Optional[MediaInfo] = None
    source_size: int = 0
    output_size: int = 0

    speed: float = 0.0
    eta: Optional[float] = None
    elapsed: float = 0.0
    copy_mode: bool = False

    thumbnail_path: str = ""
    source_meta: Dict[str, str] = field(default_factory=dict)
    date_hint: str = ""
    date_source_tag: str = ""       # "dosya" | "gömülü"
    source_has_date: bool = False
    meta_result: Optional[md.MetadataTransferResult] = None
    verify_result: Optional[md.MetadataVerifyResult] = None
    exif_badge: str = ""
    skipped_reason: str = ""

    @property
    def file_name(self) -> str:
        return os.path.basename(self.source_path)

    @property
    def duration(self) -> float:
        return float(self.info.duration) if self.info else 0.0

    def reset_for_run(self) -> None:
        """Yeniden başlatmadan önce durumu sıfırlar."""
        self.status = STATUS_WAITING
        self.progress = 0.0
        self.message = ""
        self.error = ""
        self.speed = 0.0
        self.eta = None
        self.elapsed = 0.0
        self.skipped_reason = ""
        self.copy_mode = False
        self.exif_badge = ""
        self.meta_result = None
        self.verify_result = None
        self.output_info = None
        self.output_size = 0


# --------------------------------------------------------------------------- #
# Çıktı yolu kuralları
# --------------------------------------------------------------------------- #

def default_output_root(base_dir: str) -> str:
    return os.path.join(base_dir, DEFAULT_OUTPUT_SUBDIR)


def compute_output_path(job: Job, settings: JobSettings) -> str:
    """Çıktı MP4 yolunu hesaplar (alt klasör yapısını korur).

    Çıktı yolu kaynak dosyanın kendisine denk gelirse (ör. .mp4 kaynağı ve
    çıktı klasörü = kaynak klasör) orijinali ezmemek için dosya adına
    "_duzeltilmis" eklenir.
    """
    root = (settings.output_dir or "").strip() or default_output_root(job.base_dir)
    folder = os.path.join(root, job.rel_dir) if job.rel_dir else root
    stem = os.path.splitext(os.path.basename(job.source_path))[0]
    candidate = os.path.join(folder, stem + ".mp4")
    if os.path.normcase(os.path.abspath(candidate)) == os.path.normcase(
            os.path.abspath(job.source_path)):
        candidate = os.path.join(folder, stem + "_duzeltilmis.mp4")
    return candidate


def assign_output_paths(jobs: List[Job], settings: JobSettings) -> None:
    """Her işe benzersiz bir çıktı yolu atar.

    Aynı ada sahip kaynaklar (a.avi + a.mov veya farklı klasörlerdeki aynı adlar)
    birbirinin çıktısını ezmesin / atlatmasın diye sonrakilere kaynak uzantısı,
    o da doluysa sıra numarası eklenir: a.mp4, a_mov.mp4, a_mov_2.mp4.
    Kaynak dosyaların kendi yolları da dolu sayılır.
    """
    def key(path: str) -> str:
        return os.path.normcase(os.path.abspath(path))

    taken = {key(job.source_path) for job in jobs}
    for job in jobs:
        base = compute_output_path(job, settings)
        candidate = base
        stem = os.path.splitext(base)[0]
        ext = os.path.splitext(job.source_path)[1].lstrip(".").lower()
        number = 1
        while key(candidate) in taken:
            suffix = f"_{ext}" if ext else ""
            candidate = f"{stem}{suffix}" + (f"_{number}" if number > 1 else "") + ".mp4"
            number += 1
        taken.add(key(candidate))
        job.output_path = candidate


def temp_output_path(output_path: str) -> str:
    return os.path.splitext(output_path)[0] + media_engine.TEMP_OUTPUT_SUFFIX


def thumb_dir() -> str:
    base = os.environ.get("LOCALAPPDATA") or tempfile.gettempdir()
    path = os.path.join(base, "MiniKameraMP4Fixer", THUMB_DIR_NAME)
    try:
        os.makedirs(path, exist_ok=True)
    except OSError:
        path = os.path.join(tempfile.gettempdir(), "MiniKameraMP4Fixer_" + THUMB_DIR_NAME)
        os.makedirs(path, exist_ok=True)
    return path


# --------------------------------------------------------------------------- #
# Kuyruk yöneticisi
# --------------------------------------------------------------------------- #

class ConversionManager:
    """Kuyruğu arka planda işleyen yönetici (paralel işlem + iptal destekli)."""

    def __init__(self, event_queue: "queue.Queue[Dict[str, object]]"):
        self.events = event_queue
        self._lock = threading.Lock()
        self._cancel = threading.Event()
        self._running = False
        self._procs: List[subprocess.Popen] = []
        self._jobs: List[Job] = []
        self._settings = JobSettings()
        self._started_at = 0.0
        self._hw_encoder = "libx264"
        self._coordinator: Optional[threading.Thread] = None

    # ------------------------- olay yayını ------------------------- #

    def _emit(self, kind: str, **payload) -> None:
        payload["kind"] = kind
        payload.setdefault("ts", time.time())
        try:
            self.events.put_nowait(payload)
        except Exception:
            pass

    def _log(self, message: str, level: str = "info") -> None:
        self._emit("log", message=message, level=level)

    @property
    def is_running(self) -> bool:
        return self._running

    def is_cancelling(self) -> bool:
        return self._cancel.is_set()

    # ------------------------- ilerleme hesabı ------------------------- #

    def _overall_percent(self) -> float:
        if not self._jobs:
            return 0.0
        total = sum(max(0.0, min(1.0, j.progress)) for j in self._jobs)
        return total / len(self._jobs) * 100.0

    def _overall_eta(self) -> Optional[float]:
        pct = self._overall_percent()
        elapsed = (time.time() - self._started_at) if self._started_at else 0.0
        if pct >= 2.0 and elapsed > 0.5:
            return elapsed * (100.0 - pct) / pct
        return None

    def _emit_job(self, job: Job) -> None:
        finished = sum(1 for j in self._jobs if j.status in FINAL_STATUSES)
        self._emit(
            "job_update",
            job=job,
            overall=self._overall_percent(),
            done_count=finished,
            total_count=len(self._jobs),
            elapsed=(time.time() - self._started_at) if self._started_at else 0.0,
            eta=self._overall_eta(),
            finished=job.status in FINAL_STATUSES,
        )

    def _set_status(self, job: Job, status: str, message: str = "") -> None:
        job.status = status
        if message:
            job.message = message
        self._emit_job(job)

    # ------------------------- başlat / durdur ------------------------- #

    def start(self, jobs: List[Job], settings: JobSettings) -> bool:
        """Kuyruğu işlemeye başlar. Zaten çalışıyorsa veya liste boşsa False."""
        if self._running or not jobs:
            return False
        self._settings = settings
        self._jobs = list(jobs)
        self._cancel.clear()
        self._started_at = time.time()
        self._running = True
        for job in jobs:
            job.reset_for_run()
            job.copy_mode = False
        assign_output_paths(self._jobs, settings)
        self._coordinator = threading.Thread(target=self._run_all, name="mkfix-coordinator",
                                             daemon=True)
        self._coordinator.start()
        return True

    def wait_stopped(self, timeout: float) -> bool:
        """`stop()` sonrası işçilerin geçici dosyaları silip bitmesini bekler."""
        coordinator = self._coordinator
        if coordinator is None:
            return True
        coordinator.join(timeout)
        return not coordinator.is_alive()

    def stop(self) -> None:
        """Aktif dönüşümleri iptal eder ve kuyruğu durdurur."""
        if not self._running:
            return
        self._cancel.set()
        self._log("Durdurma isteği alındı; aktif işlemler iptal ediliyor…", "warn")
        with self._lock:
            procs = list(self._procs)
        for proc in procs:
            try:
                proc.terminate()
            except Exception:
                pass

    # ------------------------- koordinatör ------------------------- #

    def _run_all(self) -> None:
        settings = self._settings
        # GPU kodlayıcıyı oturum başında tek sefer algıla ve loga yaz
        if settings.use_gpu:
            try:
                encoder, label = media_engine.detect_hw_encoder(settings.ffmpeg_path)
            except Exception:
                encoder, label = "libx264", "CPU (x264)"
            self._hw_encoder = encoder
            if encoder == "libx264":
                self._log("GPU kodlayıcı bulunamadı — CPU (x264) kullanılacak.", "warn")
            else:
                self._log(f"GPU kodlayıcı algılandı: {label} ({encoder})", "ok")
        else:
            self._hw_encoder = "libx264"
            self._log("GPU hızlandırma kapalı — CPU (x264) kullanılacak.")

        work: "queue.Queue[Job]" = queue.Queue()
        for job in self._jobs:
            work.put(job)

        worker_count = max(1, min(4, int(settings.parallel or 1)))
        worker_count = min(worker_count, max(1, len(self._jobs)))
        threads: List[threading.Thread] = []
        for idx in range(worker_count):
            t = threading.Thread(target=self._worker_loop, args=(work, settings),
                                 name=f"mkfix-worker-{idx + 1}", daemon=True)
            t.start()
            threads.append(t)
        for t in threads:
            t.join()

        summary = self._build_summary()
        self._running = False
        level = "ok" if summary["errors"] == 0 and summary["cancelled"] == 0 else "warn"
        self._log(
            "İşlem tamamlandı. Başarılı: {done} · Atlanan: {skipped} · "
            "Hatalı: {errors} · İptal: {cancelled}".format(**summary),
            level,
        )
        self._emit("finished", summary=summary)

    def _build_summary(self) -> Dict[str, object]:
        done = [j for j in self._jobs if j.status == STATUS_DONE]
        skipped = [j for j in self._jobs if j.status == STATUS_SKIPPED]
        errors = [j for j in self._jobs if j.status == STATUS_ERROR]
        cancelled = [j for j in self._jobs if j.status in (STATUS_CANCELLED, STATUS_WAITING)]
        source_bytes = 0
        output_bytes = 0
        for job in done + skipped:
            source_bytes += job.source_size or 0
            out_size = job.output_size
            if not out_size and job.output_path and os.path.isfile(job.output_path):
                try:
                    out_size = os.path.getsize(job.output_path)
                except OSError:
                    out_size = 0
            output_bytes += out_size or 0
        return {
            "total": len(self._jobs),
            "done": len(done),
            "skipped": len(skipped),
            "errors": len(errors),
            "cancelled": len(cancelled),
            "source_bytes": source_bytes,
            "output_bytes": output_bytes,
            "elapsed": (time.time() - self._started_at) if self._started_at else 0.0,
        }

    def _worker_loop(self, work: "queue.Queue[Job]", settings: JobSettings) -> None:
        while True:
            try:
                job = work.get_nowait()
            except queue.Empty:
                return
            if self._cancel.is_set():
                self._set_status(job, STATUS_CANCELLED, "İptal edildi (durduruldu)")
                continue
            try:
                self._process_job(job, settings)
            except Exception as exc:  # güvenlik ağı: işçi asla çökmemeli
                self._cleanup_tmp(job)
                self._set_status(job, STATUS_ERROR, f"Beklenmeyen hata: {exc}")
                self._log(f"[{job.file_name}] beklenmeyen hata: {exc}", "error")
            finally:
                self._remove_file(self._knock_gain_path(job))

    # ------------------------- işlem hattı ------------------------- #

    def _process_job(self, job: Job, settings: JobSettings) -> str:
        started = time.time()
        self._log(f"▶ {job.file_name} işleniyor…")
        try:
            job.source_size = os.path.getsize(job.source_path) if os.path.isfile(job.source_path) else 0
        except OSError:
            job.source_size = 0

        try:
            self._set_status(job, STATUS_ANALYZING, "Analiz ediliyor…")
            info = media_engine.analyze_media(job.source_path, settings.ffprobe_path)
            job.info = info

            # Önizleme karesi ve kaynak metadata ipucu (hata işlemi durdurmaz)
            self._make_thumbnail(job, settings)
            self._probe_source_metadata(job, settings)
            self._emit_job(job)

            if not info.has_video:
                raise MediaEngineError("Dosyada video akışı bulunamadı.")

            if (settings.skip_existing and os.path.isfile(job.output_path)
                    and os.path.getsize(job.output_path) > 0):
                job.output_size = os.path.getsize(job.output_path)
                try:
                    job.output_info = media_engine.analyze_media(job.output_path, settings.ffprobe_path)
                except MediaEngineError:
                    job.output_info = None
                job.progress = 1.0
                job.elapsed = time.time() - started
                job.skipped_reason = "Çıktı MP4 zaten var"
                self._set_status(job, STATUS_SKIPPED, "Atlandı — çıktı zaten var")
                self._log(f"⏭ {job.file_name}: çıktı zaten var, atlandı ({job.output_path})", "warn")
                return "skipped"

            os.makedirs(os.path.dirname(job.output_path), exist_ok=True)
            tmp_path = temp_output_path(job.output_path)
            self._remove_file(tmp_path)

            job.copy_mode = media_engine.is_video_copy_mode(
                info, settings.mode, settings.rotate)
            self._warn_low_disk_space(job, info, settings)
            noise, knock_gain = self._scan_audio(job, info, settings)
            if self._cancel.is_set():
                raise MediaEngineError("İptal edildi")

            hw_encoder = self._hw_encoder if settings.use_gpu else "libx264"
            common_args = dict(
                rotate=settings.rotate,
                audio_level=settings.audio_level,
                noise=noise,
                knock_gain=knock_gain,
                copy_metadata=settings.transfer_exif,
                google_photos_tz_fix=settings.fix_google_tz,
                **self._date_arguments(job, settings),
            )
            cmd = media_engine.build_ffmpeg_command(
                info, settings.mode, tmp_path, settings.ffmpeg_path,
                use_gpu=settings.use_gpu, hw_encoder=hw_encoder, **common_args,
            )
            gpu_used = (
                settings.use_gpu
                and hw_encoder != "libx264"
                and not job.copy_mode
                and settings.mode in media_engine.GPU_ELIGIBLE_MODES
            )
            mode_label = str(media_engine.MODES[settings.mode]["label"])
            encode_note = " (video kopyalanıyor)" if job.copy_mode else (
                f" (GPU: {hw_encoder})" if gpu_used else " (yeniden kodlanıyor - CPU)")
            self._log(f"  {job.file_name}: mod = {mode_label}{encode_note}")
            self._set_status(job, STATUS_CONVERTING, "Dönüştürülüyor…")

            ok, err_text = self._run_ffmpeg(job, cmd)
            if self._cancel.is_set():
                self._remove_file(tmp_path)
                job.elapsed = time.time() - started
                self._set_status(job, STATUS_CANCELLED, "İptal edildi")
                self._log(f"✖ {job.file_name}: iptal edildi", "warn")
                return "cancelled"
            if not ok and gpu_used:
                # GPU kodlayıcı başarısız → yarım dosyayı sil, CPU ile 1 kez dene
                self._remove_file(tmp_path)
                self._log("GPU kodlayıcı hata verdi, CPU (libx264) ile yeniden deneniyor...", "warn")
                gpu_used = False
                cmd = media_engine.build_ffmpeg_command(
                    info, settings.mode, tmp_path, settings.ffmpeg_path,
                    use_gpu=False, hw_encoder="libx264", **common_args,
                )
                ok, err_text = self._run_ffmpeg(job, cmd)
                if self._cancel.is_set():
                    self._remove_file(tmp_path)
                    job.elapsed = time.time() - started
                    self._set_status(job, STATUS_CANCELLED, "İptal edildi")
                    self._log(f"✖ {job.file_name}: iptal edildi", "warn")
                    return "cancelled"
            if not ok:
                raise MediaEngineError(err_text or "FFmpeg dönüştürme hatası")

            # Çıktı doğrulama (FFprobe)
            if settings.verify_output:
                self._set_status(job, STATUS_VERIFYING, "Çıktı doğrulanıyor…")
                result = media_engine.verify_output(
                    tmp_path, info, settings.ffprobe_path, was_copy=job.copy_mode,
                    rotate=settings.rotate)
                if not result.ok:
                    detail = "; ".join(result.messages) or "bilinmeyen doğrulama hatası"
                    raise MediaEngineError(f"Çıktı doğrulanamadı: {detail}")
                job.output_info = result.output

            # ExifTool aktarımı + doğrulaması
            self._apply_metadata(job, tmp_path, settings)

            # Atomik taşıma: önce .tmp.mp4, sonra nihai .mp4 (varsa eskisinin yerine geçer)
            os.replace(tmp_path, job.output_path)
            job.output_size = os.path.getsize(job.output_path)

            if settings.keep_file_times:
                if copy_times(job.source_path, job.output_path):
                    self._log(f"  {job.file_name}: Windows dosya tarihleri korundu")

            job.progress = 1.0
            job.eta = 0.0
            job.elapsed = time.time() - started
            self._set_status(job, STATUS_DONE, "Tamamlandı")
            self._log(f"✔ {job.file_name} → {job.output_path} ({job.elapsed:.1f} sn)", "ok")
            return "done"

        except MediaEngineError as exc:
            self._cleanup_tmp(job)
            job.elapsed = time.time() - started
            if self._cancel.is_set():
                self._set_status(job, STATUS_CANCELLED, "İptal edildi")
                return "cancelled"
            job.error = str(exc)
            self._set_status(job, STATUS_ERROR, str(exc))
            self._log(f"✘ {job.file_name}: {exc}", "error")
            return "error"
        except Exception as exc:
            self._cleanup_tmp(job)
            job.elapsed = time.time() - started
            job.error = f"Beklenmeyen hata: {exc}"
            self._set_status(job, STATUS_ERROR, job.error)
            self._log(f"✘ {job.file_name}: {job.error}", "error")
            return "error"

    # ------------------------- metadata ------------------------- #

    @staticmethod
    def _knock_gain_path(job: Job) -> str:
        """Takırtı kısma eğrisinin geçici dosyası (iş bitince silinir)."""
        return os.path.join(tempfile.gettempdir(), f"mkfix_takirti_{os.getpid()}_{job.id}.wav")

    def _warn_low_disk_space(self, job: Job, info: MediaInfo, settings: JobSettings) -> None:
        """Kayıpsız çıktı çok büyüktür; yer yetmeyecek gibiyse önceden uyarır."""
        needed = media_engine.estimate_output_bytes(info, settings.mode, settings.rotate)
        try:
            free = shutil.disk_usage(os.path.dirname(job.output_path)).free
        except OSError:
            return
        if needed > free:
            self._log(f"  Uyarı: {job.file_name} için yaklaşık {needed / 1e9:.1f} GB gerekiyor, "
                      f"diskte {free / 1e9:.1f} GB boş yer var.", "warn")

    def _scan_audio(self, job: Job, info: MediaInfo, settings: JobSettings,
                    ) -> Tuple[Optional[media_engine.NoiseProfile], str]:
        """Ses düzeltme açıksa gürültü tabanını ve takırtıları ölçer, loga yazar.

        (gürültü profili, takırtı eğrisi dosyası) döndürür; takırtı yoksa dosya boştur.
        """
        level = media_engine.normalize_audio_level(settings.audio_level)
        if level == "off" or not info.has_audio:
            return None, ""
        self._set_status(job, STATUS_ANALYZING, "Ses gürültüsü ölçülüyor…")
        running: List[subprocess.Popen] = []

        def register(proc: subprocess.Popen) -> None:
            running.append(proc)
            with self._lock:
                self._procs.append(proc)  # stop() ölçümü de hemen kesebilsin
            if self._cancel.is_set():
                proc.terminate()

        found: List[knocks.Knock] = []
        frames = 0
        try:
            noise = media_engine.measure_noise(job.source_path, settings.ffmpeg_path,
                                               on_start=register)
            if not self._cancel.is_set():
                found, frames = media_engine.scan_knocks(job.source_path, settings.ffmpeg_path,
                                                         on_start=register)
        finally:
            with self._lock:
                for proc in running:
                    self._procs.remove(proc)
        if self._cancel.is_set():
            return None, ""
        gain_path = ""
        if found:
            gain_path = self._knock_gain_path(job)
            knocks.write_gain(gain_path, found, frames)
        label = "güçlü" if level == "strong" else "hafif"
        detail = (f"gürültü tabanı {noise.floor_db:.0f} dB" if noise
                  else "gürültü tabanı ölçülemedi, otomatik izleme kullanılıyor")
        self._log(f"  {job.file_name}: ses düzeltme {label} ({detail}, {len(found)} takırtı)")
        return noise, gain_path

    @staticmethod
    def _pick_date(job: Job, settings: JobSettings) -> Optional[md.DateCandidate]:
        meta = job.source_meta
        if not meta and job.info is not None:
            # ExifTool yoksa kapsayıcıdaki gerçek tarih dosya tarihine tercih edilir
            tags = {str(k).lower(): v for k, v in job.info.tags.items()}
            meta = {"QuickTime:CreateDate": tags.get("creation_time", ""),
                    "RIFF:DateTimeOriginal": tags.get("date", "")}
        return md.pick_date(meta, job.source_path,
                            md.resolve_timezone(settings.timezone),
                            use_file_time=settings.use_file_time,
                            date_source=settings.date_source,
                            duration_sec=job.duration)

    def _date_arguments(self, job: Job, settings: JobSettings) -> Dict[str, object]:
        """Çözülen tarihi FFmpeg etiketleri için hazırlar (ExifTool olmasa da yazılır)."""
        candidate = self._pick_date(job, settings)
        if candidate is None:
            return {}
        tz = md.resolve_timezone(settings.timezone)
        return {"resolved_date": candidate.local_dt,
                "tz_offset": md.format_offset(tz, candidate.local_dt),
                "write_date_tag": not settings.exiftool_path}

    def _probe_source_metadata(self, job: Job, settings: JobSettings) -> None:
        """Kaynak dosyanın metadata'sını analiz aşamasında okur (tarih rozeti için)."""
        if job.source_meta:
            return
        meta: Dict[str, str] = {}
        if settings.exiftool_path:
            try:
                meta = md.read_metadata(settings.exiftool_path, job.source_path)
            except Exception:
                meta = {}
        job.source_meta = meta
        candidate = self._pick_date(job, settings)
        if candidate is not None:
            job.source_has_date = True
            job.date_hint = candidate.local_dt.strftime("%d.%m.%Y %H:%M")
            job.date_source_tag = ("dosya" if candidate.source == md.FILE_TIME_SOURCE_LABEL
                                   else "gömülü")
        else:
            job.source_has_date = False
            job.date_hint = "Tarih Yok"
            job.date_source_tag = ""

    def _apply_metadata(self, job: Job, target_path: str, settings: JobSettings) -> None:
        if not settings.exiftool_path:
            job.exif_badge = "EXIF yok (araç eksik)"
            self._log("  ExifTool bulunamadı — metadata aktarımı atlandı", "warn")
            return

        self._set_status(job, STATUS_METADATA, "EXIF / metadata aktarılıyor…")
        tz = md.resolve_timezone(settings.timezone)
        try:
            res = md.transfer_metadata(
                settings.exiftool_path, job.source_path, target_path,
                tz=tz,
                use_file_time=settings.use_file_time,
                fix_google_tz=settings.fix_google_tz,
                transfer_all=settings.transfer_exif,
                write_dates=True,
                date_source=settings.date_source,
                duration_sec=job.duration,
                source_meta=job.source_meta or None,
                log=lambda message: self._log(message),
            )
            job.meta_result = res
            job.source_meta = res.source_meta
            if res.date is not None:
                job.source_has_date = True
                job.date_hint = res.date.local_dt.strftime("%d.%m.%Y %H:%M")
                job.date_source_tag = ("dosya" if res.date_used_file_time else "gömülü")
            if res.date_used_file_time:
                used = res.date.display() if res.date else ""
                self._log(f"  Not: Dosya tarihi kullanıldı: {used}", "warn")
            for msg in res.messages[:4]:
                self._log("  " + msg, "warn")
            if res.warnings:
                self._log("  " + res.warnings[0], "warn")

            if settings.verify_output:
                self._set_status(job, STATUS_VERIFYING, "EXIF doğrulanıyor…")
                # Aktarım kapalıysa konum/kamera bilgisinin olmaması beklenen sonuçtur
                expected_meta = res.source_meta if settings.transfer_exif else {}
                vres = md.verify_metadata(
                    settings.exiftool_path, expected_meta, target_path, res.date, tz)
                job.verify_result = vres
                job.exif_badge = md.summarize_verify(vres)
                if vres.ok:
                    self._log("  EXIF doğrulama: ✔ başarılı")
                else:
                    problems = [f"{i.label}: {i.detail}" for i in vres.items
                                if i.status in ("missing", "warn")]
                    self._log("  EXIF doğrulama uyarısı: " + "; ".join(problems[:3]), "warn")
            else:
                job.exif_badge = "EXIF ✔" if res.ok else "EXIF ⚠"
        except Exception as exc:
            job.exif_badge = "EXIF hata"
            self._log(f"  Metadata aktarım hatası: {exc}", "error")

    # ------------------------- yardımcılar ------------------------- #

    def _make_thumbnail(self, job: Job, settings: JobSettings) -> None:
        if not job.info:
            return
        try:
            directory = thumb_dir()
            target = os.path.join(directory, f"job_{job.id}.png")
            if media_engine.extract_thumbnail(job.info, target, settings.ffmpeg_path):
                job.thumbnail_path = target
        except Exception:
            pass

    def _cleanup_tmp(self, job: Job) -> None:
        if job.output_path:
            self._remove_file(temp_output_path(job.output_path))

    @staticmethod
    def _remove_file(path: str) -> None:
        try:
            if path and os.path.isfile(path):
                os.remove(path)
        except OSError:
            pass

    @staticmethod
    def _parse_out_time(value: str) -> float:
        """'00:01:23.450000' veya mikrosaniye → saniye."""
        text = (value or "").strip()
        if not text or text.startswith("-"):
            return 0.0
        if ":" in text:
            try:
                hours, minutes, seconds = text.split(":")
                return int(hours) * 3600 + int(minutes) * 60 + float(seconds)
            except ValueError:
                return 0.0
        try:
            # out_time_us / out_time_ms her ikisi de mikrosaniyedir
            return float(text) / 1_000_000.0
        except ValueError:
            return 0.0

    @staticmethod
    def _parse_speed(value: str) -> float:
        text = (value or "").strip().lower().replace("x", "")
        try:
            speed = float(text)
            return speed if speed > 0 else 0.0
        except ValueError:
            return 0.0

    def _run_ffmpeg(self, job: Job, cmd: List[str]) -> Tuple[bool, str]:
        """FFmpeg'i çalıştırır, `-progress pipe:1` akışından ilerleme okur."""
        try:
            proc = media_engine.popen_hidden(cmd)
        except FileNotFoundError as exc:
            raise MediaEngineError(f"FFmpeg çalıştırılamadı: {exc}") from exc

        with self._lock:
            self._procs.append(proc)

        stderr_lines: List[str] = []

        def _read_stderr() -> None:
            try:
                for raw in proc.stderr:
                    text = media_engine.decode_bytes(raw).rstrip()
                    if text:
                        stderr_lines.append(text)
                        if len(stderr_lines) > 80:
                            del stderr_lines[:40]
            except Exception:
                pass

        def _watch_cancel() -> None:
            while proc.poll() is None:
                if self._cancel.is_set():
                    try:
                        proc.terminate()
                    except Exception:
                        pass
                    return
                time.sleep(0.15)

        err_thread = threading.Thread(target=_read_stderr, daemon=True)
        err_thread.start()
        threading.Thread(target=_watch_cancel, daemon=True).start()

        duration = job.duration or 0.0
        last_emit = 0.0
        last_progress = -1.0
        try:
            for raw in proc.stdout:
                line = media_engine.decode_bytes(raw).strip()
                if "=" not in line:
                    continue
                key, _, value = line.partition("=")
                key = key.strip()
                if key in ("out_time_us", "out_time_ms", "out_time"):
                    seconds = self._parse_out_time(value)
                    if seconds > 0 and duration > 0:
                        job.progress = min(0.995, max(job.progress, seconds / duration))
                elif key == "speed":
                    job.speed = self._parse_speed(value)
                elif key == "progress":
                    if duration > 0 and job.speed > 0:
                        remaining = max(0.0, duration * (1.0 - job.progress))
                        job.eta = remaining / job.speed
                    now = time.time()
                    if (now - last_emit >= 0.2
                            or abs(job.progress - last_progress) >= 0.01
                            or value.strip() == "end"):
                        last_emit = now
                        last_progress = job.progress
                        job.message = f"%{int(job.progress * 100)} dönüştürülüyor"
                        self._emit_job(job)
        except Exception as exc:
            stderr_lines.append(str(exc))
        finally:
            try:
                proc.wait(timeout=30)
            except Exception:
                try:
                    proc.kill()
                except Exception:
                    pass
            err_thread.join(timeout=2)
            with self._lock:
                if proc in self._procs:
                    self._procs.remove(proc)
            for stream in (proc.stdout, proc.stderr):
                try:
                    if stream:
                        stream.close()
                except Exception:
                    pass

        if self._cancel.is_set():
            return False, "İptal edildi"
        if proc.returncode != 0:
            tail = " | ".join(stderr_lines[-4:]) if stderr_lines else (
                f"FFmpeg çıkış kodu {proc.returncode}")
            return False, tail
        return True, ""
