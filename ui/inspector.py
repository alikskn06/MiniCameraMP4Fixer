"""Teknik Bilgi & EXIF Denetleyici penceresi.

Kaynak video ile dönüştürülen MP4'ün codec, çözünürlük, renk aralığı, süre,
boyut, tarih, GPS ve kamera bilgilerini yan yana gösterir.
"""

from __future__ import annotations

import datetime as dt
import os
import queue
import threading
from typing import Dict, List, Optional, Tuple

import customtkinter as ctk

from core import media_engine, metadata as md
from core.file_times import read_times
from core.tools_manager import ToolsManager
from core.worker import Job

from .components import (
    Pill,
    ThemeRegistry,
    _button_roles,
    finish_dialog,
    font,
    format_bytes,
    format_duration,
)

SECTION = "section"
ROW = "row"


def _val(value) -> str:
    if value is None:
        return "—"
    text = str(value).strip()
    return text if text else "—"


def _get(meta: Dict[str, str], *keys: str) -> str:
    """Önce gruplu tam adla, sonra etiket adıyla arar."""
    for key in keys:
        value = md.meta_lookup(meta, key)
        if value:
            return str(value)
    for key in keys:
        value = md.find_tag_by_suffix(meta, key.split(":")[-1])
        if value:
            return str(value)
    return ""


def _time_text(timestamp: Optional[float]) -> str:
    if not timestamp:
        return "—"
    try:
        return dt.datetime.fromtimestamp(timestamp).strftime("%d.%m.%Y %H:%M:%S")
    except (OSError, OverflowError, ValueError):
        return "—"


def _local_date_text(value: str) -> str:
    """ISO-8601 tarih metnini (...Z veya +03:00) yerel '%d.%m.%Y %H:%M' biçimine çevirir.

    Yalnızca görünüm içindir; ayrıştırılamayan değerlerde ham metin korunur.
    """
    text = str(value or "").strip()
    if not text:
        return "—"
    candidate = text
    if candidate[-1:] in ("Z", "z"):
        candidate = candidate[:-1] + "+00:00"
    if " " in candidate and "T" not in candidate:
        candidate = candidate.replace(" ", "T", 1)
    try:
        parsed = dt.datetime.fromisoformat(candidate)
    except ValueError:
        return text
    if parsed.tzinfo is not None:
        parsed = parsed.astimezone()
    return parsed.strftime("%d.%m.%Y %H:%M")


def _best_date(meta: Dict[str, str], tz: dt.tzinfo, fallback_raw: bool = False) -> str:
    candidate = md.pick_date(meta, "", tz, use_file_time=False)
    if candidate is None:
        if fallback_raw:
            raw = _get(meta, "creation_time", "CreationTime")
            if raw:
                return _local_date_text(raw)
        return "—"
    return f"{candidate.display()}  ({candidate.source})"


def _gps_text(meta: Dict[str, str]) -> str:
    pair = md.extract_gps(meta)
    if pair is None:
        return "—"
    return md.format_gps(pair)


def collect_rows(job: Job, tools: ToolsManager, tz_value: str) -> List[Tuple[str, ...]]:
    """Denetleyici tablosunun satırlarını üretir (arka plan iş parçacığı için)."""
    tz = md.resolve_timezone(tz_value)
    ffprobe = tools.ffprobe_path or "ffprobe"
    exiftool = tools.exiftool_path

    src_info = job.info
    out_info = job.output_info
    src_meta = dict(job.source_meta or {})
    out_meta: Dict[str, str] = {}
    if job.verify_result and job.verify_result.output_meta:
        out_meta = dict(job.verify_result.output_meta)

    if src_info is None and os.path.isfile(job.source_path):
        try:
            src_info = media_engine.analyze_media(job.source_path, ffprobe)
        except Exception:
            src_info = None

    output_exists = bool(job.output_path) and os.path.isfile(job.output_path)
    if out_info is None and output_exists:
        try:
            out_info = media_engine.analyze_media(job.output_path, ffprobe)
        except Exception:
            out_info = None

    if not src_meta and exiftool:
        try:
            src_meta = md.read_metadata(exiftool, job.source_path)
        except Exception:
            src_meta = {}
    if not out_meta and exiftool and output_exists:
        try:
            out_meta = md.read_metadata(exiftool, job.output_path)
        except Exception:
            out_meta = {}

    rows: List[Tuple[str, ...]] = []
    rows.append((SECTION, "Dosya ve Kapsayıcı"))

    src_size = job.source_size or (src_info.size if src_info else 0)
    out_size = job.output_size or (out_info.size if out_info else 0)
    rows.append((ROW, "Dosya adı", job.file_name,
                 os.path.basename(job.output_path) if job.output_path else "—"))
    rows.append((ROW, "Boyut", format_bytes(src_size) if src_size else "—",
                 format_bytes(out_size) if out_size else "—"))
    rows.append((ROW, "Süre",
                 format_duration(src_info.duration) if src_info else "—",
                 format_duration(out_info.duration) if out_info else "—"))
    rows.append((ROW, "Kapsayıcı",
                 _val(src_info.format_name if src_info else ""),
                 _val(out_info.format_name if out_info else "")))
    rows.append((ROW, "Toplam bit hızı",
                 f"{src_info.bit_rate // 1000} kb/sn" if src_info and src_info.bit_rate else "—",
                 f"{out_info.bit_rate // 1000} kb/sn" if out_info and out_info.bit_rate else "—"))
    rows.append((ROW, "Çıktı yolu", "—",
                 _val(job.output_path) if output_exists else "Henüz dönüştürülmedi"))

    # ---- Video ---- #
    rows.append((SECTION, "Video Akışı"))
    if src_info:
        rows.append((ROW, "Codec", _val(src_info.video_codec.upper()),
                     _val(out_info.video_codec.upper()) if out_info else "—"))
        rows.append((ROW, "Profil", _val(src_info.video_profile),
                     _val(out_info.video_profile) if out_info else "—"))
        rows.append((ROW, "Çözünürlük", _val(src_info.resolution_text),
                     _val(out_info.resolution_text) if out_info else "—"))
        rows.append((ROW, "FPS",
                     f"{src_info.fps:g}" if src_info.fps else "—",
                     f"{out_info.fps:g}" if out_info and out_info.fps else "—"))
        rows.append((ROW, "Piksel formatı", _val(src_info.pix_fmt),
                     _val(out_info.pix_fmt) if out_info else "—"))
        range_src = src_info.color_range or ("full (yuvj)" if src_info.is_full_range else "")
        rows.append((ROW, "Renk aralığı", _val(range_src),
                     _val(out_info.color_range) if out_info else "—"))
        rows.append((ROW, "Video bit hızı",
                     f"{src_info.video_bit_rate // 1000} kb/sn" if src_info.video_bit_rate else "—",
                     f"{out_info.video_bit_rate // 1000} kb/sn"
                     if out_info and out_info.video_bit_rate else "—"))
        if job.status == "done":
            method = "Kopyalandı (yeniden kodlanmadı)" if job.copy_mode else "Yeniden kodlandı"
        else:
            method = "—"
        rows.append((ROW, "Dönüşüm türü", "—", method))
    else:
        rows.append((ROW, "Video akışı", "Okunamadı", "—"))

    # ---- Ses ---- #
    rows.append((SECTION, "Ses Akışı"))
    if src_info and src_info.has_audio:
        rows.append((ROW, "Codec", _val(src_info.audio_codec.upper()),
                     _val(out_info.audio_codec.upper()) if out_info else "—"))
        rows.append((ROW, "Profil", _val(src_info.audio_profile),
                     _val(out_info.audio_profile) if out_info else "—"))
        rows.append((ROW, "Örnekleme oranı", f"{src_info.audio_sample_rate} Hz",
                     f"{out_info.audio_sample_rate} Hz" if out_info else "—"))
        rows.append((ROW, "Kanal",
                     f"{src_info.audio_channels} ({src_info.audio_channel_layout or '—'})",
                     f"{out_info.audio_channels} ({out_info.audio_channel_layout or '—'})"
                     if out_info else "—"))
        rows.append((ROW, "Ses bit hızı",
                     f"{src_info.audio_bit_rate // 1000} kb/sn" if src_info.audio_bit_rate else "—",
                     f"{out_info.audio_bit_rate // 1000} kb/sn"
                     if out_info and out_info.audio_bit_rate else "—"))
    else:
        rows.append((ROW, "Ses akışı", "Ses yok" if src_info else "Okunamadı", "—"))

    # ---- Tarih & metadata ---- #
    rows.append((SECTION, "Tarih ve Metadata (ExifTool)"))
    rows.append((ROW, "En iyi tarih (öncelikli)", _best_date(src_meta, tz),
                 _best_date(out_meta, tz, fallback_raw=True)))
    for label, keys in (
        ("DateTimeOriginal",
         ("EXIF:DateTimeOriginal", "QuickTime:DateTimeOriginal",
          "XMP-exif:DateTimeOriginal", "RIFF:DateTimeOriginal")),
        ("CreateDate (QuickTime)", ("QuickTime:CreateDate",)),
        ("Keys:CreationDate", ("Keys:CreationDate",)),
        ("XMP:CreateDate", ("XMP:CreateDate", "XMP-xmp:CreateDate")),
        ("ModifyDate (QuickTime)", ("QuickTime:ModifyDate",)),
        ("Media/Track CreateDate",
         ("QuickTime:MediaCreateDate", "QuickTime:TrackCreateDate")),
    ):
        rows.append((ROW, label, _val(_get(src_meta, *keys)),
                     _local_date_text(_get(out_meta, *keys))))

    # ---- Kamera & konum ---- #
    rows.append((SECTION, "Kamera ve Konum"))
    rows.append((ROW, "Kamera marka (Make)",
                 _val(_get(src_meta, "Keys:Make", "EXIF:Make", "RIFF:Make", "Make")),
                 _val(_get(out_meta, "Keys:Make", "UserData:Make", "Make"))))
    rows.append((ROW, "Kamera model (Model)",
                 _val(_get(src_meta, "Keys:Model", "EXIF:Model", "RIFF:Model", "Model")),
                 _val(_get(out_meta, "Keys:Model", "UserData:Model", "Model"))))
    rows.append((ROW, "Yazılım (Software)",
                 _val(_get(src_meta, "Keys:Software", "EXIF:Software", "RIFF:ISFT", "Software")),
                 _val(_get(out_meta, "Keys:Software", "UserData:Software", "Software"))))
    rows.append((ROW, "Sanatçı (Artist)",
                 _val(_get(src_meta, "Keys:Artist", "EXIF:Artist", "RIFF:IART", "Artist")),
                 _val(_get(out_meta, "Keys:Artist", "UserData:Artist", "Artist"))))
    rows.append((ROW, "Açıklama / Yorum",
                 _val(_get(src_meta, "UserData:Description", "EXIF:ImageDescription",
                           "RIFF:ICMT", "Description", "Comment")),
                 _val(_get(out_meta, "UserData:Description", "Keys:Comment",
                           "Description", "Comment"))))
    rows.append((ROW, "GPS (enlem, boylam)", _gps_text(src_meta), _gps_text(out_meta)))
    rows.append((ROW, "GPSCoordinates (ham)",
                 _val(_get(src_meta, "Keys:GPSCoordinates", "UserData:GPSCoordinates",
                           "Composite:GPSPosition", "GPSCoordinates")),
                 _val(_get(out_meta, "Keys:GPSCoordinates", "UserData:GPSCoordinates",
                           "GPSCoordinates"))))

    # ---- Dosya sistemi tarihleri ---- #
    rows.append((SECTION, "Windows Dosya Sistemi Tarihleri"))
    try:
        src_times = read_times(job.source_path) if os.path.isfile(job.source_path) else None
    except OSError:
        src_times = None
    try:
        out_times = read_times(job.output_path) if output_exists else None
    except OSError:
        out_times = None
    for label, attr in (("Oluşturma", "created"), ("Değiştirme", "modified"),
                        ("Erişim", "accessed")):
        rows.append((ROW, label,
                     _time_text(getattr(src_times, attr) if src_times else None),
                     _time_text(getattr(out_times, attr) if out_times else None)))

    # ---- Özet ---- #
    rows.append((SECTION, "Özet"))
    rows.append((ROW, "ExifTool etiket sayısı", str(len(src_meta)), str(len(out_meta))))
    return rows


def _short(text: str, limit: int = 88) -> str:
    if len(text) <= limit:
        return text
    keep = max(10, (limit - 1) // 2)
    return text[:keep] + "…" + text[-keep:]


class InspectorWindow(ctk.CTkToplevel):
    """Kaynak dosya ile dönüştürülen MP4'ü yan yana karşılaştırır."""

    def __init__(self, parent, theme: ThemeRegistry, job: Job, tools: ToolsManager,
                 tz_value: str = "system", width: int = 1040, height: int = 720):
        super().__init__(parent)
        self._parent = parent
        self._theme = theme
        self._job = job
        self._tools = tools
        self._tz_value = tz_value
        self._closed = False
        self._queue: "queue.Queue[List[Tuple[str, ...]]]" = queue.Queue()

        self.title(f"Teknik Bilgi & EXIF Denetleyici — {job.file_name}")
        theme.register(self, fg_color="bg")
        try:
            self.transient(parent.winfo_toplevel())
        except Exception:
            pass
        try:
            self.minsize(900, 560)
        except Exception:
            pass
        self.protocol("WM_DELETE_WINDOW", self.close)

        body = ctk.CTkFrame(self, corner_radius=16, border_width=1)
        theme.register(body, fg_color="panel", border_color="border")
        body.pack(fill="both", expand=True, padx=14, pady=14)
        body.grid_columnconfigure(0, weight=1)
        body.grid_rowconfigure(2, weight=1)

        # ---- Başlık ---- #
        head = ctk.CTkFrame(body, fg_color="transparent")
        head.grid(row=0, column=0, sticky="ew", padx=20, pady=(18, 6))
        head.grid_columnconfigure(0, weight=1)
        title = ctk.CTkLabel(head, text=job.file_name, font=font(16, "bold"), anchor="w")
        title.grid(row=0, column=0, sticky="w")
        theme.register(title, text_color="text")
        sub = ctk.CTkLabel(head, text=_short(os.path.dirname(job.source_path), 96),
                           font=font(11), anchor="w")
        sub.grid(row=1, column=0, sticky="w", pady=(2, 0))
        theme.register(sub, text_color="text_muted")
        btn_refresh = ctk.CTkButton(head, text="Yenile", width=88, height=30, corner_radius=9,
                                    font=font(11, "bold"), command=self.reload)
        btn_refresh.grid(row=0, column=1, rowspan=2, padx=(10, 8))
        theme.register(btn_refresh, **_button_roles("info"))
        btn_close = ctk.CTkButton(head, text="Kapat", width=88, height=30, corner_radius=9,
                                  font=font(11, "bold"), command=self.close)
        btn_close.grid(row=0, column=2, rowspan=2)
        theme.register(btn_close, **_button_roles("neutral"))

        # ---- Sütun başlıkları ---- #
        cols = ctk.CTkFrame(body, corner_radius=10)
        theme.register(cols, fg_color="panel_high")
        cols.grid(row=1, column=0, sticky="ew", padx=18, pady=(6, 6))
        cols.grid_columnconfigure(0, weight=0, minsize=210)
        cols.grid_columnconfigure(1, weight=1)
        cols.grid_columnconfigure(2, weight=1)
        for idx, text in enumerate(("Alan", "Kaynak Dosya", "Dönüştürülen MP4")):
            label = ctk.CTkLabel(cols, text=text, font=font(12, "bold"), anchor="w")
            label.grid(row=0, column=idx, sticky="w", padx=12, pady=8)
            theme.register(label, text_color="text_muted")

        # ---- Tablo ---- #
        self._table = ctk.CTkScrollableFrame(body, corner_radius=10, fg_color="transparent")
        theme.register(self._table, fg_color="transparent",
                       scrollbar_button_color="border", scrollbar_button_hover_color="accent")
        self._table.grid(row=2, column=0, sticky="nsew", padx=12, pady=(0, 8))
        self._table.grid_columnconfigure(0, weight=0, minsize=210)
        self._table.grid_columnconfigure(1, weight=1)
        self._table.grid_columnconfigure(2, weight=1)

        # ---- Alt doğrulama alanı ---- #
        self._footer = ctk.CTkFrame(body, fg_color="transparent")
        self._footer.grid(row=3, column=0, sticky="ew", padx=20, pady=(0, 16))

        finish_dialog(self, parent, width, height, offset_divisor=8)
        try:
            self.lift()
            self.focus_force()
        except Exception:
            pass
        self.reload()

    # ------------------------- veri yükleme ------------------------- #

    def reload(self) -> None:
        if self._closed:
            return
        self._set_footer_message("Teknik bilgiler ve metadata okunuyor…")
        for child in self._table.winfo_children():
            try:
                child.destroy()
            except Exception:
                pass
        loading = ctk.CTkLabel(self._table, text="Bilgiler okunuyor…", font=font(13, "bold"))
        loading.grid(row=0, column=0, columnspan=3, pady=40)
        self._theme.register(loading, text_color="text_muted")

        def worker() -> None:
            try:
                rows = collect_rows(self._job, self._tools, self._tz_value)
            except Exception as exc:
                rows = [(ROW, "Hata", str(exc), "—")]
            self._queue.put(rows)

        threading.Thread(target=worker, daemon=True).start()
        self._poll()

    def _poll(self) -> None:
        if self._closed:
            return
        try:
            rows = self._queue.get_nowait()
        except queue.Empty:
            try:
                self.after(120, self._poll)
            except Exception:
                pass
            return
        self._render(rows)

    # ------------------------- çizim ------------------------- #

    def _render(self, rows: List[Tuple[str, ...]]) -> None:
        if self._closed:
            return
        for child in self._table.winfo_children():
            try:
                child.destroy()
            except Exception:
                pass
        theme = self._theme
        index = 0
        for item in rows:
            if item[0] == SECTION:
                label = ctk.CTkLabel(self._table, text=str(item[1]).upper(),
                                     font=font(11, "bold"), anchor="w")
                label.grid(row=index, column=0, columnspan=3, sticky="ew", padx=6, pady=(14, 4))
                theme.register(label, text_color="accent")
            else:
                field = ctk.CTkLabel(self._table, text=str(item[1]), font=font(12),
                                     anchor="w", justify="left")
                field.grid(row=index, column=0, sticky="nw", padx=(6, 8), pady=3)
                theme.register(field, text_color="text_muted")

                src_label = ctk.CTkLabel(self._table, text=str(item[2]), font=font(12),
                                         anchor="w", justify="left", wraplength=340)
                src_label.grid(row=index, column=1, sticky="nw", padx=(6, 8), pady=3)
                theme.register(src_label, text_color="text_muted")

                out_label = ctk.CTkLabel(self._table, text=str(item[3]), font=font(12, "bold"),
                                         anchor="w", justify="left", wraplength=340)
                out_label.grid(row=index, column=2, sticky="nw", padx=(6, 8), pady=3)
                theme.register(out_label, text_color="text")
            index += 1
        self._render_footer()

    # ------------------------- alt doğrulama ------------------------- #

    def _clear_footer(self) -> None:
        for child in self._footer.winfo_children():
            try:
                child.destroy()
            except Exception:
                pass

    def _set_footer_message(self, text: str) -> None:
        self._clear_footer()
        label = ctk.CTkLabel(self._footer, text=text, font=font(11), anchor="w")
        label.pack(anchor="w")
        self._theme.register(label, text_color="text_muted")

    def _render_footer(self) -> None:
        self._clear_footer()
        result = self._job.verify_result
        if result is None:
            if self._job.exif_badge:
                self._set_footer_message("EXIF doğrulama özeti: " + self._job.exif_badge)
            else:
                self._set_footer_message("ExifTool doğrulaması henüz yapılmadı.")
            return

        head = ctk.CTkLabel(self._footer, text="ExifTool doğrulaması:", font=font(11, "bold"))
        head.pack(anchor="w", pady=(0, 4))
        self._theme.register(head, text_color="text_muted")

        row = ctk.CTkFrame(self._footer, fg_color="transparent")
        row.pack(anchor="w", fill="x")
        icons = {"ok": "✔", "warn": "⚠", "missing": "✖", "info": "•"}
        tones = {"ok": "success", "warn": "warn", "missing": "danger", "info": "info"}
        details: List[str] = []
        for item in result.items:
            pill = Pill(row, f"{icons.get(item.status, '•')} {item.label}",
                        tones.get(item.status, "neutral"), size=10, padx=8)
            pill.pack(side="left", padx=(0, 6), pady=2)
            self._theme.add_hook(pill.apply_theme)
            if item.status in ("warn", "missing") or (item.status == "ok" and item.detail):
                details.append(f"{item.label}: {item.detail}")
        if details:
            text = _short("  |  ".join(details), 260)
            detail_label = ctk.CTkLabel(self._footer, text=text, font=font(10),
                                        anchor="w", justify="left", wraplength=960)
            detail_label.pack(anchor="w", pady=(6, 0))
            self._theme.register(detail_label, text_color="text_muted")

    def close(self) -> None:
        self._closed = True
        try:
            self.destroy()
        except Exception:
            pass