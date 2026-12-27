"""Modern CustomTkinter bileşenleri: tema kaydı, rozetler, kuyruk kartları,
kesikli sürükle-bırak alanı ve diyaloglar (bildirim, özet, araç kurulumu).
"""

from __future__ import annotations

import os
import queue
import threading
import time
import tkinter as tk
from typing import Callable, Dict, List, Optional, Tuple

import customtkinter as ctk
from PIL import Image

from core.tools_manager import InstallCancelled, TOOL_LABELS, ToolStatus, ToolsManager
from core.worker import (
    Job,
    STATUS_ANALYZING,
    STATUS_CANCELLED,
    STATUS_CONVERTING,
    STATUS_DONE,
    STATUS_ERROR,
    STATUS_METADATA,
    STATUS_SKIPPED,
    STATUS_VERIFYING,
    STATUS_WAITING,
)

try:  # sürükle-bırak isteğe bağlıdır; yoksa uygulama normal çalışır
    from tkinterdnd2 import DND_FILES, TkinterDnD  # type: ignore
    DND_AVAILABLE = True
except Exception:  # pragma: no cover - ortama bağlı
    DND_FILES = None  # type: ignore
    TkinterDnD = None  # type: ignore
    DND_AVAILABLE = False

FONT_FAMILY = "Segoe UI"

# --------------------------------------------------------------------------- #
# Renk paleti (Koyu / Açık)
# --------------------------------------------------------------------------- #

DARK_PALETTE: Dict[str, str] = {
    "bg": "#0b1220",
    "panel": "#111b2f",
    "panel_alt": "#0e1728",
    "panel_high": "#152238",
    "card": "#131f36",
    "card_hover": "#182745",
    "border": "#26365a",
    "border_soft": "#1c2a47",
    "dash": "#3d5a8f",
    "text": "#e8eefb",
    "text_muted": "#95a7c4",
    "text_dim": "#6d7f9d",
    "accent": "#3b82f6",
    "accent_hover": "#2563eb",
    "accent_soft": "#16233d",
    "on_accent": "#ffffff",
    "success": "#22c55e",
    "success_bg": "#0f2e1f",
    "warn": "#f5a524",
    "warn_bg": "#3a2809",
    "danger": "#f87171",
    "danger_bg": "#3a1518",
    "info": "#38bdf8",
    "info_bg": "#0e2a3c",
    "purple": "#b39bfc",
    "purple_bg": "#241d44",
    "log_bg": "#060b15",
    "log_text": "#c7d6ee",
    "input_bg": "#0d1626",
    "progress_track": "#1b2942",
}

LIGHT_PALETTE: Dict[str, str] = {
    "bg": "#eef2f8",
    "panel": "#ffffff",
    "panel_alt": "#f6f8fc",
    "panel_high": "#eff4fb",
    "card": "#ffffff",
    "card_hover": "#f2f6fd",
    "border": "#d3ddeb",
    "border_soft": "#e4eaf3",
    "dash": "#9db2d4",
    "text": "#0f1c33",
    "text_muted": "#51617a",
    "text_dim": "#7c8ba1",
    "accent": "#2563eb",
    "accent_hover": "#1d4ed8",
    "accent_soft": "#e6eefc",
    "on_accent": "#ffffff",
    "success": "#12803c",
    "success_bg": "#e2f6e9",
    "warn": "#a85c00",
    "warn_bg": "#fdf0da",
    "danger": "#c81e2b",
    "danger_bg": "#fde6e7",
    "info": "#0369a1",
    "info_bg": "#e0f1fb",
    "purple": "#6236c9",
    "purple_bg": "#ece5fd",
    "log_bg": "#0f172a",
    "log_text": "#d5e2f5",
    "input_bg": "#ffffff",
    "progress_track": "#dde5f0",
}


def colors() -> Dict[str, str]:
    """Aktif görünüm moduna göre renk paletini döndürür."""
    try:
        mode = ctk.get_appearance_mode().lower()
    except Exception:
        mode = "dark"
    return DARK_PALETTE if mode == "dark" else LIGHT_PALETTE


def tone(tone_name: str) -> Tuple[str, str]:
    """Anlamsal ton → (arka plan, yazı rengi)."""
    c = colors()
    mapping = {
        "neutral": (c["panel_high"], c["text_muted"]),
        "info": (c["info_bg"], c["info"]),
        "success": (c["success_bg"], c["success"]),
        "warn": (c["warn_bg"], c["warn"]),
        "danger": (c["danger_bg"], c["danger"]),
        "purple": (c["purple_bg"], c["purple"]),
        "accent": (c["accent"], c["on_accent"]),
    }
    return mapping.get(tone_name, mapping["neutral"])


def font(size: int = 13, weight: str = "normal") -> ctk.CTkFont:
    return ctk.CTkFont(family=FONT_FAMILY, size=size, weight=weight)


# --------------------------------------------------------------------------- #
# Tema kaydı
# --------------------------------------------------------------------------- #

class ThemeRegistry:
    """Tema değişince renkleri yenilenecek widget'ları ve kancaları tutar."""

    def __init__(self) -> None:
        self._items: List[Tuple[tk.Misc, Dict[str, str]]] = []
        self._hooks: List[Callable[[], None]] = []

    def register(self, widget, **roles: str):
        """Widget'ı tema kaydına ekler ve rolleri hemen uygular."""
        self._items.append((widget, roles))
        self._apply_roles(widget, roles, colors())
        return widget

    def add_hook(self, callback: Callable[[], None]) -> None:
        self._hooks.append(callback)

    @staticmethod
    def _apply_roles(widget, roles: Dict[str, str], palette: Dict[str, str]) -> None:
        kwargs: Dict[str, object] = {}
        for option, role in roles.items():
            kwargs[option] = palette.get(role, role)
        try:
            widget.configure(**kwargs)  # type: ignore[attr-defined]
        except Exception:
            pass

    def apply(self) -> None:
        palette = colors()
        alive: List[Tuple[tk.Misc, Dict[str, str]]] = []
        for widget, roles in self._items:
            try:
                if not widget.winfo_exists():
                    continue
            except Exception:
                continue
            alive.append((widget, roles))
            self._apply_roles(widget, roles, palette)
        self._items = alive
        self._hooks = [hook for hook in self._hooks if self._hook_alive(hook)]
        for hook in list(self._hooks):
            try:
                hook()
            except Exception:
                pass

    @staticmethod
    def _hook_alive(hook: Callable[[], None]) -> bool:
        """Silinmiş kartların / pencerelerin kancaları listede birikmesin."""
        owner = getattr(hook, "__self__", None)
        if not isinstance(owner, tk.Misc):
            return True
        try:
            return bool(owner.winfo_exists())
        except Exception:
            return False


# --------------------------------------------------------------------------- #
# Biçimlendirme yardımcıları
# --------------------------------------------------------------------------- #

def format_bytes(value: Optional[float]) -> str:
    if value is None:
        return "—"
    size = float(value)
    if size < 1024:
        return f"{int(size)} B"
    for unit in ("KB", "MB", "GB", "TB"):
        size /= 1024.0
        if size < 1024 or unit == "TB":
            return f"{size:.1f} {unit}"
    return f"{size:.1f} TB"


def format_duration(seconds: Optional[float]) -> str:
    if not seconds or seconds <= 0:
        return "—"
    total = int(round(float(seconds)))
    hours, remainder = divmod(total, 3600)
    minutes, secs = divmod(remainder, 60)
    if hours:
        return f"{hours:d}:{minutes:02d}:{secs:02d}"
    return f"{minutes:d}:{secs:02d}"


def format_eta(seconds: Optional[float]) -> str:
    if seconds is None or seconds < 0:
        return "—"
    if seconds < 60:
        return f"{int(round(seconds))} sn"
    return format_duration(seconds)


def format_speed(speed: Optional[float]) -> str:
    if not speed or speed <= 0:
        return "—"
    return f"{speed:.1f}x"


def human_elapsed(seconds: float) -> str:
    total = int(round(seconds))
    if total < 60:
        return f"{total} sn"
    minutes, secs = divmod(total, 60)
    if minutes < 60:
        return f"{minutes} dk {secs} sn"
    hours, minutes = divmod(minutes, 60)
    return f"{hours} sa {minutes} dk {secs} sn"


# --------------------------------------------------------------------------- #
# Küçük bileşenler
# --------------------------------------------------------------------------- #

class Pill(ctk.CTkFrame):
    """Renkli, yuvarlatılmış küçük etiket (rozet)."""

    def __init__(self, master, text: str = "", tone_name: str = "neutral",
                 size: int = 11, padx: int = 9, pady: int = 1):
        self._tone = tone_name
        bg, fg = tone(tone_name)
        super().__init__(master, corner_radius=9, fg_color=bg, height=22)
        self._label = ctk.CTkLabel(self, text=text, text_color=fg,
                                   font=font(size, "bold"), height=18)
        self._label.pack(padx=padx, pady=pady)

    def set(self, text: str, tone_name: Optional[str] = None) -> None:
        if tone_name:
            self._tone = tone_name
        bg, fg = tone(self._tone)
        self.configure(fg_color=bg)
        self._label.configure(text=text, text_color=fg)

    def apply_theme(self) -> None:
        bg, fg = tone(self._tone)
        self.configure(fg_color=bg)
        self._label.configure(text_color=fg)


class ToolBadge(ctk.CTkButton):
    """Üst bardaki araç durum rozeti (yeşil 'Hazır' / kırmızı 'Eksik')."""

    def __init__(self, master, key: str, label: str, command: Callable[[], None]):
        self.key = key
        self.label = label
        self._ok = False
        self._text = f"● {label} · Eksik"
        bg, _fg = tone("danger")
        super().__init__(
            master, text=self._text, command=command,
            height=30, width=150, corner_radius=15, border_width=1,
            font=font(12, "bold"), fg_color=bg, hover_color=bg,
            border_color=bg, text_color=_fg,
        )
        self._paint()

    def set_status(self, status: Optional[ToolStatus]) -> None:
        self._ok = bool(status and status.ok)
        version = (status.version or "") if status else ""
        short = version.split("-")[0].strip()
        if self._ok:
            self._text = f"● {self.label} · Hazır" + (f" {short}" if short else "")
        else:
            self._text = f"● {self.label} · Eksik"
        self._paint()

    def refresh_theme(self) -> None:
        self._paint()

    def _paint(self) -> None:
        c = colors()
        bg, fg = tone("success" if self._ok else "danger")
        self.configure(text=self._text, fg_color=bg, hover_color=c["card_hover"],
                       text_color=fg, border_color=fg)


class DashedDropZone(ctk.CTkFrame):
    """Kesikli çerçeveli sürükle-bırak kartı.

    İçerik `self.content` çerçevesine eklenir.
    """

    def __init__(self, master, theme: ThemeRegistry, height: int = 132):
        palette = colors()
        super().__init__(master, corner_radius=18, border_width=1, height=height,
                         fg_color=palette["panel_alt"], bg_color=palette["bg"])
        self._theme = theme
        theme.register(self, fg_color="panel_alt", border_color="border", bg_color="bg")

        # Not: `_canvas` adı CustomTkinter'ın CTkFrame iç çizim tuvali için
        # kullanılmaktadır; bu yüzden kendi tuvalimiz `_dash_canvas` olarak adlandırılır.
        self._dash_canvas = tk.Canvas(self, height=height - 36, highlightthickness=0, bd=0)
        self._dash_canvas.pack(fill="both", expand=True, padx=18, pady=18)

        self.content = ctk.CTkFrame(self._dash_canvas, corner_radius=0,
                                    fg_color=palette["panel_alt"],
                                    bg_color=palette["panel_alt"])
        theme.register(self.content, fg_color="panel_alt", bg_color="panel_alt")

        self._window = self._dash_canvas.create_window(6, 6, window=self.content, anchor="nw")
        self._dash_canvas.bind("<Configure>", self._on_configure)
        theme.add_hook(self.redraw)

    def _on_configure(self, event) -> None:
        try:
            self._dash_canvas.coords(self._window, 6, 6)
            # Yükseklik içeriğin kendi boyutuna bırakılır; yalnızca genişlik zorlanır.
            self._dash_canvas.itemconfigure(self._window, width=max(event.width - 12, 10))
        except Exception:
            pass
        self.redraw()

    def redraw(self) -> None:
        palette = colors()
        try:
            self._dash_canvas.configure(bg=palette["panel_alt"])
            width = max(self._dash_canvas.winfo_width(), 40)
            height = max(self._dash_canvas.winfo_height(), 40)
            self._dash_canvas.delete("dash")
            self._dash_canvas.create_rectangle(
                1, 1, width - 2, height - 2, dash=(7, 6), width=2,
                outline=palette["dash"], tags="dash",
            )
            self._dash_canvas.tag_lower("dash")
        except Exception:
            pass

    def set_drag_active(self, active: bool) -> None:
        """Sürükleme sırasında çerçeve rengini vurgular."""
        palette = colors()
        try:
            self._dash_canvas.configure(bg=palette["panel_alt"])
            self._dash_canvas.delete("glow")
            if active:
                width = max(self._dash_canvas.winfo_width(), 40)
                height = max(self._dash_canvas.winfo_height(), 40)
                self._dash_canvas.create_rectangle(
                    1, 1, width - 2, height - 2, width=3,
                    outline=palette["accent"], tags="glow",
                )
                self._dash_canvas.tag_lower("glow")
        except Exception:
            pass


# --------------------------------------------------------------------------- #
# Kuyruk kartı
# --------------------------------------------------------------------------- #

STATUS_META: Dict[str, Tuple[str, str]] = {
    STATUS_WAITING: ("Bekliyor", "neutral"),
    STATUS_ANALYZING: ("Analiz ediliyor", "info"),
    STATUS_CONVERTING: ("Dönüştürülüyor", "accent"),
    STATUS_METADATA: ("EXIF aktarılıyor", "purple"),
    STATUS_VERIFYING: ("Doğrulanıyor", "info"),
    STATUS_DONE: ("Tamam ✔", "success"),
    STATUS_SKIPPED: ("Atlandı", "warn"),
    STATUS_ERROR: ("Hata", "danger"),
    STATUS_CANCELLED: ("İptal edildi", "neutral"),
}


def _shorten(path: str, limit: int = 64) -> str:
    if len(path) <= limit:
        return path
    keep = max(8, (limit - 3) // 2)
    return path[:keep] + "…" + path[-keep:]


class JobCard(ctk.CTkFrame):
    """Kuyruktaki bir videoyu gösteren modern kart."""

    THUMB_SIZE = (152, 86)

    def __init__(self, master, job: Job, theme: ThemeRegistry,
                 on_inspect: Callable[[Job], None],
                 on_remove: Callable[[Job], None],
                 on_reveal: Callable[[Job], None]):
        super().__init__(master, corner_radius=14, border_width=1, height=116)
        self.job = job
        self._theme = theme
        self._on_inspect = on_inspect
        self._on_remove = on_remove
        self._on_reveal = on_reveal
        self._ctk_img: Optional[ctk.CTkImage] = None
        self._hover = False
        self._locked = False

        theme.register(self, fg_color="card", border_color="border_soft")
        self.grid_columnconfigure(1, weight=1)

        # --- Önizleme karesi --- #
        self.thumb = ctk.CTkLabel(
            self, text="🎬", width=self.THUMB_SIZE[0], height=self.THUMB_SIZE[1],
            corner_radius=10, font=font(28),
        )
        self.thumb.grid(row=0, column=0, rowspan=3, padx=(12, 12), pady=12, sticky="n")
        theme.register(self.thumb, fg_color="panel_high", text_color="text_dim")

        # --- Başlık / alt bilgi --- #
        self.name_label = ctk.CTkLabel(self, text=job.file_name, font=font(14, "bold"),
                                       anchor="w", justify="left")
        self.name_label.grid(row=0, column=1, sticky="ew", padx=(0, 8), pady=(12, 0))
        theme.register(self.name_label, text_color="text")

        self.sub_label = ctk.CTkLabel(self, text="", font=font(11), anchor="w", justify="left")
        self.sub_label.grid(row=1, column=1, sticky="ew", padx=(0, 8), pady=(2, 0))
        theme.register(self.sub_label, text_color="text_muted")

        # --- Teknik rozetler --- #
        self.badges_frame = ctk.CTkFrame(self, fg_color="transparent")
        self.badges_frame.grid(row=2, column=1, sticky="w", padx=(0, 8), pady=(8, 12))
        self.badge_video = Pill(self.badges_frame, "Analiz bekliyor", "neutral")
        self.badge_audio = Pill(self.badges_frame, "", "purple")
        self.badge_range = Pill(self.badges_frame, "", "warn")
        self.badge_output = Pill(self.badges_frame, "", "success")
        self.badge_exif = Pill(self.badges_frame, "", "info")
        self._pills = (self.badge_video, self.badge_audio, self.badge_range,
                       self.badge_output, self.badge_exif)
        for idx, pill in enumerate(self._pills):
            pill.grid(row=0, column=idx, padx=(0, 6), sticky="w")
            theme.add_hook(pill.apply_theme)

        # --- Sağ blok: durum + ilerleme + butonlar --- #
        right = ctk.CTkFrame(self, fg_color="transparent")
        right.grid(row=0, column=2, rowspan=3, sticky="ne", padx=(4, 12), pady=(10, 10))
        self.status_pill = Pill(right, "Bekliyor", "neutral")
        self.status_pill.pack(anchor="e")
        theme.add_hook(self.status_pill.apply_theme)

        self.progress = ctk.CTkProgressBar(right, width=178, height=8, corner_radius=4,
                                           mode="determinate")
        self.progress.pack(anchor="e", pady=(10, 8))
        theme.register(self.progress, fg_color="progress_track", progress_color="accent")
        self.progress.set(0)

        buttons = ctk.CTkFrame(right, fg_color="transparent")
        buttons.pack(anchor="e")
        self.btn_reveal = ctk.CTkButton(
            buttons, text="Dosyayı Göster", width=112, height=28, corner_radius=9,
            font=font(11), command=lambda: self._on_reveal(self.job))
        self.btn_inspect = ctk.CTkButton(
            buttons, text="İncele", width=68, height=28, corner_radius=9,
            font=font(11), command=lambda: self._on_inspect(self.job))
        self.btn_remove = ctk.CTkButton(
            buttons, text="✕", width=30, height=28, corner_radius=9,
            font=font(12, "bold"), command=lambda: self._on_remove(self.job))
        self.btn_inspect.pack(side="left", padx=(0, 6))
        self.btn_remove.pack(side="left")
        theme.register(self.btn_reveal, fg_color="success_bg", hover_color="card_hover",
                       text_color="success")
        theme.register(self.btn_inspect, fg_color="accent_soft", hover_color="card_hover",
                       text_color="accent")
        theme.register(self.btn_remove, fg_color="danger_bg", hover_color="card_hover",
                       text_color="danger")

        # --- Etkileşimler --- #
        for widget in (self, self.name_label, self.sub_label, self.thumb, self.badges_frame):
            try:
                widget.bind("<Button-1>", lambda _e: self._on_inspect(self.job))
            except Exception:
                pass
        try:
            self.bind("<Enter>", self._on_enter)
            self.bind("<Leave>", self._on_leave)
        except Exception:
            pass
        theme.add_hook(self._refresh_colors)
        self.update_from_job()

    # ------------------------- görsel durum ------------------------- #

    def _on_enter(self, _event=None) -> None:
        self._hover = True
        self._refresh_colors()

    def _on_leave(self, _event=None) -> None:
        self._hover = False
        try:
            self.after(90, self._maybe_unhover)
        except Exception:
            self._refresh_colors()

    def _maybe_unhover(self) -> None:
        try:
            pointer_x, pointer_y = self.winfo_pointerxy()
            under = self.winfo_containing(pointer_x, pointer_y)
            node = under
            while node is not None:
                if node is self:
                    return
                node = getattr(node, "master", None)
        except Exception:
            return
        self._hover = False
        self._refresh_colors()

    def _refresh_colors(self) -> None:
        palette = colors()
        try:
            self.configure(fg_color=palette["card_hover"] if (self._hover and not self._locked)
                           else palette["card"])
        except Exception:
            pass
        status_tone = STATUS_META.get(self.job.status, ("", "neutral"))[1]
        role = {"success": "success", "danger": "danger", "warn": "warn"}.get(status_tone, "accent")
        try:
            self.progress.configure(progress_color=palette[role])
        except Exception:
            pass

    def set_locked(self, locked: bool) -> None:
        """Çalışma sırasında kaldırma butonunu kilitler."""
        self._locked = locked
        try:
            self.btn_remove.configure(state="disabled" if locked else "normal")
        except Exception:
            pass
        self._refresh_colors()

    # ------------------------- içerik güncelleme ------------------------- #

    def set_thumbnail(self, path: str) -> None:
        if not path or not os.path.isfile(path) or self._ctk_img is not None:
            return
        try:
            image = Image.open(path).convert("RGB")
        except Exception:
            return
        width, height = self.THUMB_SIZE
        image.thumbnail((width, height), Image.LANCZOS)
        dark = ctk.get_appearance_mode().lower() == "dark"
        backdrop = Image.new("RGB", (width, height), (21, 34, 56) if dark else (226, 232, 240))
        backdrop.paste(image, ((width - image.width) // 2, (height - image.height) // 2))
        self._ctk_img = ctk.CTkImage(light_image=backdrop, dark_image=backdrop, size=(width, height))
        self.thumb.configure(image=self._ctk_img, text="")

    def _set_pill(self, pill: Pill, text: str, tone_name: str) -> None:
        if not text:
            pill.grid_remove()
            return
        pill.set(text, tone_name)
        pill.grid()

    def update_from_job(self) -> None:
        job = self.job
        info = job.info

        if job.thumbnail_path:
            self.set_thumbnail(job.thumbnail_path)

        # ---- Alt bilgi satırı ---- #
        if job.status == STATUS_ERROR and job.error:
            subtitle = "⚠ " + _shorten(job.error, 120)
        else:
            parts: List[str] = []
            if info:
                parts.append(format_duration(info.duration))
                if info.fps:
                    parts.append(f"{info.fps:g} fps")
            if job.source_size:
                parts.append(format_bytes(job.source_size))
            location = job.rel_dir.replace("\\", "/") if job.rel_dir else os.path.dirname(job.source_path)
            if location:
                parts.append(_shorten(location, 52))
            subtitle = "  ·  ".join(parts)
        self.sub_label.configure(text=subtitle)

        # ---- Teknik rozetler ---- #
        if info and info.has_video:
            self._set_pill(self.badge_video,
                           f"{info.video_codec.upper() or 'VIDEO'} {info.resolution_text}", "info")
        else:
            self._set_pill(self.badge_video, "Video bilgisi bekleniyor", "neutral")

        if info:
            if info.has_audio:
                audio_label = (info.audio_codec.upper() or "SES")
                if info.audio_channels:
                    audio_label += f" · {info.audio_channels} kanal"
                self._set_pill(self.badge_audio, audio_label,
                               "info" if info.audio_is_mp4_safe else "purple")
            else:
                self._set_pill(self.badge_audio, "Sessiz", "warn")
        else:
            self._set_pill(self.badge_audio, "", "neutral")

        if info and info.is_full_range:
            self._set_pill(self.badge_range, "Full-Range (pc)", "warn")
        elif info and info.has_odd_dimensions:
            self._set_pill(self.badge_range, "Tek piksel → pad", "warn")
        else:
            self._set_pill(self.badge_range, "", "warn")

        out_text = ""
        out_tone = "success"
        if job.status in (STATUS_DONE, STATUS_SKIPPED) and job.output_info is not None:
            oi = job.output_info
            out_text = f"→ {oi.video_codec.upper() or 'MP4'} {oi.resolution_text}"
            out_tone = "success"
        elif job.copy_mode and job.status in (STATUS_CONVERTING, STATUS_VERIFYING, STATUS_METADATA):
            out_text = "Kopyalanıyor (kayıpsız)"
            out_tone = "success"
        self._set_pill(self.badge_output, out_text, out_tone)

        if job.exif_badge:
            if "✔" in job.exif_badge:
                self._set_pill(self.badge_exif, job.exif_badge, "success")
            elif "hata" in job.exif_badge.lower():
                self._set_pill(self.badge_exif, job.exif_badge, "danger")
            else:
                self._set_pill(self.badge_exif, job.exif_badge, "warn")
        elif job.date_hint:
            if job.source_has_date:
                suffix = f" ({job.date_source_tag})" if job.date_source_tag else ""
                self._set_pill(self.badge_exif, f"Tarih: {job.date_hint}{suffix}", "success")
            else:
                self._set_pill(self.badge_exif, "Tarih Yok", "warn")
        elif job.source_meta:
            self._set_pill(self.badge_exif, "EXIF etiketi yok", "neutral")
        else:
            self._set_pill(self.badge_exif, "", "neutral")

        # ---- Durum + ilerleme + butonlar ---- #
        status_text, status_tone = STATUS_META.get(job.status, ("Bekliyor", "neutral"))
        if job.status == STATUS_CONVERTING and job.progress > 0:
            status_text = f"%{int(job.progress * 100)} dönüştürülüyor"
        self.status_pill.set(status_text, status_tone)
        self.progress.set(max(0.0, min(1.0, job.progress)))

        show_reveal = (job.status in (STATUS_DONE, STATUS_SKIPPED)
                       and bool(job.output_path) and os.path.isfile(job.output_path))
        try:
            if show_reveal and not self.btn_reveal.winfo_manager():
                self.btn_reveal.pack(side="left", padx=(0, 6), before=self.btn_inspect)
            elif not show_reveal and self.btn_reveal.winfo_manager():
                self.btn_reveal.pack_forget()
        except Exception:
            pass
        self._refresh_colors()


# --------------------------------------------------------------------------- #
# Boş durum alanı
# --------------------------------------------------------------------------- #

class EmptyState(ctk.CTkFrame):
    """Kuyruk boşken gösterilen karşılama alanı."""

    def __init__(self, master, theme: ThemeRegistry):
        super().__init__(master, fg_color="transparent")
        theme.register(self, fg_color="transparent")
        self.grid_columnconfigure(0, weight=1)

        icon = ctk.CTkLabel(self, text="🎞️", font=font(52))
        icon.grid(row=0, column=0, pady=(46, 6))
        theme.register(icon, text_color="text_dim")

        title = ctk.CTkLabel(self, text="Henüz video eklenmedi", font=font(18, "bold"))
        title.grid(row=1, column=0, pady=(0, 6))
        theme.register(title, text_color="text")

        desc = ctk.CTkLabel(
            self,
            text=("Dosyaları veya klasörleri yukarıdaki alana sürükleyip bırakın.\n"
                  "Ya da 'Video Seç', 'Klasör Seç' veya 'EXE'nin Bulunduğu Klasör' butonlarını kullanın.\n"
                  "Mini kamera .avi dosyaları Google Fotoğraflar'da açılan MP4'e dönüştürülür; "
                  "EXIF, GPS ve tarih bilgileri korunur."),
            font=font(12), justify="center",
        )
        desc.grid(row=2, column=0, pady=(0, 40), padx=24)
        theme.register(desc, text_color="text_muted")


# --------------------------------------------------------------------------- #
# Diyalog yardımcıları
# --------------------------------------------------------------------------- #

def _button_roles(tone_name: str) -> Dict[str, str]:
    if tone_name == "accent":
        return {"fg_color": "accent", "hover_color": "accent_hover", "text_color": "on_accent"}
    if tone_name in ("success", "warn", "danger", "info", "purple"):
        return {"fg_color": f"{tone_name}_bg", "hover_color": "card_hover", "text_color": tone_name}
    return {"fg_color": "panel_high", "hover_color": "card_hover", "text_color": "text"}


def finish_dialog(window: ctk.CTkToplevel, parent, width: int,
                  height: Optional[int] = None, offset_divisor: int = 3) -> None:
    """Diyaloğu ana pencerenin ortasına yerleştirir."""
    try:
        window.update_idletasks()
        real_height = height or window.winfo_reqheight()
        parent_x = parent.winfo_rootx()
        parent_y = parent.winfo_rooty()
        parent_w = parent.winfo_width()
        parent_h = parent.winfo_height()
        x = parent_x + max(0, (parent_w - width) // 2)
        y = parent_y + max(0, (parent_h - real_height) // offset_divisor)
        window.geometry(f"{width}x{real_height}+{x}+{y}")
    except Exception:
        try:
            window.geometry(f"{width}x{height or 400}")
        except Exception:
            pass


class NoticeDialog(ctk.CTkToplevel):
    """Modern, modal bildirim diyaloğu."""

    ICONS = {"info": "ℹ️", "success": "✅", "warn": "⚠️", "danger": "⛔", "neutral": "ℹ️"}

    def __init__(self, parent, theme: ThemeRegistry, title: str, message: str,
                 detail: str = "", tone_name: str = "info",
                 buttons: Optional[List[Tuple[str, str, Optional[Callable[[], object]]]]] = None,
                 width: int = 620):
        super().__init__(parent)
        self._parent = parent
        self._theme = theme
        self.title(title)
        try:
            self.transient(parent.winfo_toplevel())
        except Exception:
            pass
        self.resizable(False, False)
        theme.register(self, fg_color="bg")
        self.protocol("WM_DELETE_WINDOW", self.close)

        body = ctk.CTkFrame(self, corner_radius=16, border_width=1)
        theme.register(body, fg_color="panel", border_color="border")
        body.pack(fill="both", expand=True, padx=16, pady=16)
        body.grid_columnconfigure(1, weight=1)

        icon = ctk.CTkLabel(body, text=self.ICONS.get(tone_name, "ℹ️"), font=font(28),
                            width=54, height=54)
        icon.grid(row=0, column=0, padx=(18, 12), pady=(18, 8), sticky="n")
        theme.register(icon, fg_color="panel_high", corner_radius=16)

        title_label = ctk.CTkLabel(body, text=title, font=font(16, "bold"),
                                   anchor="w", justify="left")
        title_label.grid(row=0, column=1, sticky="ew", padx=(0, 18), pady=(20, 2))
        theme.register(title_label, text_color="text")

        message_label = ctk.CTkLabel(body, text=message, font=font(12), anchor="w",
                                     justify="left", wraplength=width - 170)
        message_label.grid(row=1, column=1, sticky="ew", padx=(0, 18), pady=(0, 12))
        theme.register(message_label, text_color="text_muted")

        row = 2
        if detail:
            box = ctk.CTkTextbox(body, height=150, corner_radius=10, font=font(11), wrap="word")
            theme.register(box, fg_color="input_bg", text_color="text_muted",
                           border_color="border_soft")
            box.grid(row=row, column=0, columnspan=2, sticky="ew", padx=18, pady=(0, 12))
            box.insert("1.0", detail)
            box.configure(state="disabled")
            row += 1

        bar = ctk.CTkFrame(body, fg_color="transparent")
        bar.grid(row=row, column=0, columnspan=2, sticky="e", padx=18, pady=(2, 18))
        for text, btn_tone, callback in (buttons or [("Tamam", "accent", None)]):
            button = ctk.CTkButton(bar, text=text, width=132, height=34, corner_radius=10,
                                   font=font(12, "bold"),
                                   command=lambda cb=callback: self._click(cb))
            button.pack(side="right", padx=(8, 0))
            theme.register(button, **_button_roles(btn_tone))

        finish_dialog(self, parent, width)
        try:
            self.grab_set()
            self.lift()
            self.focus_force()
        except Exception:
            pass

    def _click(self, callback) -> None:
        keep_open = None
        if callback is not None:
            try:
                keep_open = callback()
            except Exception:
                keep_open = None
        if keep_open is False:
            return
        self.close()

    def close(self) -> None:
        try:
            if self.grab_current() is self:
                self.grab_release()
        except Exception:
            pass
        try:
            self.destroy()
        except Exception:
            pass


def show_notice(parent, theme: ThemeRegistry, title: str, message: str, **kwargs) -> NoticeDialog:
    """Kısayol: modal bildirim gösterir."""
    return NoticeDialog(parent, theme, title, message, **kwargs)


class SummaryDialog(ctk.CTkToplevel):
    """İşlem bittiğinde gösterilen özet penceresi."""

    def __init__(self, parent, theme: ThemeRegistry, summary: Dict[str, object],
                 error_lines: Optional[List[str]] = None,
                 on_open_output: Optional[Callable[[], None]] = None,
                 width: int = 660):
        super().__init__(parent)
        self._theme = theme
        self.title("Dönüştürme Özeti")
        try:
            self.transient(parent.winfo_toplevel())
        except Exception:
            pass
        self.resizable(False, False)
        theme.register(self, fg_color="bg")

        body = ctk.CTkFrame(self, corner_radius=16, border_width=1)
        theme.register(body, fg_color="panel", border_color="border")
        body.pack(fill="both", expand=True, padx=16, pady=16)
        body.grid_columnconfigure(0, weight=1)

        done = int(summary.get("done", 0) or 0)
        skipped = int(summary.get("skipped", 0) or 0)
        errors = int(summary.get("errors", 0) or 0)
        cancelled = int(summary.get("cancelled", 0) or 0)
        mark = "✔" if errors == 0 and cancelled == 0 else "⚠"
        head = ctk.CTkLabel(body, text=f"{mark}  İşlem tamamlandı", font=font(18, "bold"),
                            anchor="w")
        head.grid(row=0, column=0, sticky="ew", padx=22, pady=(20, 2))
        theme.register(head, text_color="text")

        sub = ctk.CTkLabel(
            body,
            text=f"{int(summary.get('total', 0) or 0)} dosya işlendi · "
                 f"toplam süre {human_elapsed(float(summary.get('elapsed', 0) or 0))}",
            font=font(12), anchor="w")
        sub.grid(row=1, column=0, sticky="ew", padx=22, pady=(0, 14))
        theme.register(sub, text_color="text_muted")

        # ---- Sayaç kutuları ---- #
        stats = ctk.CTkFrame(body, fg_color="transparent")
        stats.grid(row=2, column=0, sticky="ew", padx=18, pady=(0, 12))
        for col in range(4):
            stats.grid_columnconfigure(col, weight=1)
        counters = (("Başarılı", done, "success"), ("Atlanan", skipped, "warn"),
                    ("Hatalı", errors, "danger"), ("İptal", cancelled, "neutral"))
        for col, (label, value, tone_name) in enumerate(counters):
            box = ctk.CTkFrame(stats, corner_radius=12)
            box.grid(row=0, column=col, sticky="ew", padx=5)
            _bg, fg = tone(tone_name)
            box.configure(fg_color=_bg)
            number = ctk.CTkLabel(box, text=str(value), font=font(24, "bold"), text_color=fg)
            number.pack(padx=10, pady=(10, 0))
            caption = ctk.CTkLabel(box, text=label, font=font(11, "bold"), text_color=fg)
            caption.pack(padx=10, pady=(0, 10))

        # ---- Boyut / süre satırları ---- #
        info_box = ctk.CTkFrame(body, corner_radius=12)
        theme.register(info_box, fg_color="panel_alt", border_color="border_soft", border_width=1)
        info_box.grid(row=3, column=0, sticky="ew", padx=22, pady=(0, 12))
        info_box.grid_columnconfigure(1, weight=1)
        source_bytes = float(summary.get("source_bytes", 0) or 0)
        output_bytes = float(summary.get("output_bytes", 0) or 0)
        diff = output_bytes - source_bytes
        diff_pct = (diff / source_bytes * 100.0) if source_bytes > 0 else 0.0
        diff_text = "—"
        if source_bytes > 0:
            sign = "+" if diff >= 0 else "-"
            diff_text = f"{sign}{format_bytes(abs(diff))} (%{diff_pct:.1f})"
        rows = (
            ("Toplam kaynak boyutu", format_bytes(source_bytes)),
            ("Toplam çıktı boyutu", format_bytes(output_bytes)),
            ("Boyut değişimi", diff_text),
            ("Toplam geçen süre", human_elapsed(float(summary.get("elapsed", 0) or 0))),
        )
        for idx, (label, value) in enumerate(rows):
            left = ctk.CTkLabel(info_box, text=label, font=font(12), anchor="w")
            left.grid(row=idx, column=0, sticky="w", padx=(16, 10), pady=5)
            theme.register(left, text_color="text_muted")
            right = ctk.CTkLabel(info_box, text=value, font=font(12, "bold"), anchor="e")
            right.grid(row=idx, column=1, sticky="e", padx=(0, 16), pady=5)
            theme.register(right, text_color="text")

        row_index = 4
        if error_lines:
            detail = ctk.CTkTextbox(body, height=130, corner_radius=10, font=font(11), wrap="word")
            theme.register(detail, fg_color="input_bg", text_color="text_muted",
                           border_color="border_soft")
            detail.grid(row=row_index, column=0, sticky="ew", padx=22, pady=(0, 12))
            detail.insert("1.0", "\n".join(error_lines[:30]))
            detail.configure(state="disabled")
            row_index += 1

        bar = ctk.CTkFrame(body, fg_color="transparent")
        bar.grid(row=row_index, column=0, sticky="e", padx=22, pady=(2, 20))
        close_btn = ctk.CTkButton(bar, text="Tamam", width=120, height=34, corner_radius=10,
                                  font=font(12, "bold"), command=self.close)
        close_btn.pack(side="right")
        theme.register(close_btn, **_button_roles("accent"))
        if on_open_output is not None:
            open_btn = ctk.CTkButton(bar, text="Çıktı Klasörünü Aç", width=170, height=34,
                                     corner_radius=10, font=font(12, "bold"),
                                     command=on_open_output)
            open_btn.pack(side="right", padx=(0, 8))
            theme.register(open_btn, **_button_roles("success"))

        finish_dialog(self, parent, width, offset_divisor=4)
        try:
            self.grab_set()
            self.lift()
            self.focus_force()
        except Exception:
            pass

    def close(self) -> None:
        try:
            if self.grab_current() is self:
                self.grab_release()
        except Exception:
            pass
        try:
            self.destroy()
        except Exception:
            pass


class ToolsDialog(ctk.CTkToplevel):
    """FFmpeg / FFprobe / ExifTool durum ve otomatik kurulum penceresi."""

    def __init__(self, parent, theme: ThemeRegistry, tools: ToolsManager,
                 on_changed: Optional[Callable[[], None]] = None,
                 width: int = 780):
        super().__init__(parent)
        self._parent = parent
        self._theme = theme
        self._tools = tools
        self._on_changed = on_changed
        self._queue: "queue.Queue[Dict[str, object]]" = queue.Queue()
        self._cancel = threading.Event()
        self._installing: Optional[str] = None
        self._closed = False
        self._rows: Dict[str, Dict[str, object]] = {}

        self.title("Araçlar — FFmpeg, FFprobe ve ExifTool")
        try:
            self.transient(parent.winfo_toplevel())
        except Exception:
            pass
        self.resizable(False, False)
        theme.register(self, fg_color="bg")
        self.protocol("WM_DELETE_WINDOW", self._on_close)

        body = ctk.CTkFrame(self, corner_radius=16, border_width=1)
        theme.register(body, fg_color="panel", border_color="border")
        body.pack(fill="both", expand=True, padx=16, pady=16)

        head = ctk.CTkLabel(body, text="Dönüştürme araçları", font=font(17, "bold"), anchor="w")
        head.pack(fill="x", padx=22, pady=(20, 2))
        theme.register(head, text_color="text")

        desc = ctk.CTkLabel(
            body,
            text=("Araçlar internetten admin izni gerektirmeden indirilir ve uygulamanın yanındaki "
                  "tools klasörüne kurulur. EXE + tools klasörünü USB ile taşırsanız internetsiz çalışır."),
            font=font(12), anchor="w", justify="left", wraplength=width - 90)
        desc.pack(fill="x", padx=22, pady=(0, 12))
        theme.register(desc, text_color="text_muted")

        self._build_section(body, "ffmpeg", "FFmpeg + FFprobe (video dönüştürme)",
                            ("ffmpeg", "ffprobe"))
        self._build_section(body, "exiftool", "ExifTool (EXIF / GPS / tarih aktarımı)",
                            ("exiftool",))

        self.msg_label = ctk.CTkLabel(body, text="", font=font(12, "bold"), anchor="w",
                                      justify="left", wraplength=width - 90)
        self.msg_label.pack(fill="x", padx=22, pady=(4, 0))
        theme.register(self.msg_label, text_color="text_muted")

        bar = ctk.CTkFrame(body, fg_color="transparent")
        bar.pack(fill="x", padx=22, pady=(12, 20))
        self.btn_close = ctk.CTkButton(bar, text="Kapat", width=110, height=34, corner_radius=10,
                                       font=font(12, "bold"), command=self._on_close)
        self.btn_close.pack(side="right")
        theme.register(self.btn_close, **_button_roles("neutral"))
        self.btn_cancel = ctk.CTkButton(bar, text="İptal", width=110, height=34, corner_radius=10,
                                        font=font(12, "bold"), state="disabled",
                                        command=self._cancel_install)
        self.btn_cancel.pack(side="right", padx=(0, 8))
        theme.register(self.btn_cancel, **_button_roles("danger"))
        self.btn_install_all = ctk.CTkButton(bar, text="Eksik Olanları Kur", width=180, height=34,
                                             corner_radius=10, font=font(12, "bold"),
                                             command=lambda: self._start("all"))
        self.btn_install_all.pack(side="left")
        theme.register(self.btn_install_all, **_button_roles("accent"))

        self._refresh_status()
        finish_dialog(self, parent, width)
        try:
            self.grab_set()
            self.lift()
            self.focus_force()
        except Exception:
            pass

    # ------------------------- arayüz kurulumu ------------------------- #

    def _build_section(self, parent, stage: str, title: str, keys: Tuple[str, ...]) -> None:
        theme = self._theme
        frame = ctk.CTkFrame(parent, corner_radius=14, border_width=1)
        theme.register(frame, fg_color="panel_alt", border_color="border_soft")
        frame.pack(fill="x", padx=22, pady=(0, 10))

        header = ctk.CTkLabel(frame, text=title, font=font(13, "bold"), anchor="w")
        header.pack(fill="x", padx=16, pady=(12, 6))
        theme.register(header, text_color="text")

        pills_row = ctk.CTkFrame(frame, fg_color="transparent")
        pills_row.pack(fill="x", padx=16)
        pills: Dict[str, Pill] = {}
        for key in keys:
            pill = Pill(pills_row, TOOL_LABELS.get(key, key), "neutral")
            pill.pack(side="left", padx=(0, 8))
            theme.add_hook(pill.apply_theme)
            pills[key] = pill
        path_label = ctk.CTkLabel(pills_row, text="", font=font(10), anchor="e")
        path_label.pack(side="right")
        theme.register(path_label, text_color="text_dim")

        bar = ctk.CTkProgressBar(frame, height=10, corner_radius=5, mode="determinate")
        bar.pack(fill="x", padx=16, pady=(10, 4))
        theme.register(bar, fg_color="progress_track", progress_color="accent")
        bar.set(0)

        info = ctk.CTkLabel(frame, text="", font=font(11), anchor="w")
        info.pack(fill="x", padx=16)
        theme.register(info, text_color="text_muted")

        button = ctk.CTkButton(frame, text="İndir / Güncelle", width=170, height=30,
                               corner_radius=9, font=font(11, "bold"),
                               command=lambda st=stage: self._start(st))
        button.pack(anchor="w", padx=16, pady=(8, 14))
        theme.register(button, **_button_roles("info"))

        self._rows[stage] = {"frame": frame, "pills": pills, "path": path_label,
                             "bar": bar, "info": info, "button": button}

    # ------------------------- durum ------------------------- #

    def _refresh_status(self) -> None:
        statuses = self._tools.detect_all()
        for row in self._rows.values():
            pills: Dict[str, Pill] = row["pills"]  # type: ignore[assignment]
            first_path = ""
            for key, pill in pills.items():
                status = statuses.get(key)
                ok = bool(status and status.ok)
                if ok and not first_path:
                    first_path = status.path
                version = (status.version or "").split("-")[0] if ok else ""
                text = f"{TOOL_LABELS.get(key, key)} · " + (
                    f"Hazır {version}".strip() if ok else "Eksik")
                pill.set(text, "success" if ok else "danger")
            try:
                row["path"].configure(text=_shorten(first_path, 44) if first_path else "bulunamadı")  # type: ignore[union-attr]
            except Exception:
                pass

    def _set_msg(self, text: str, tone_name: str = "info") -> None:
        try:
            self.msg_label.configure(text=text, text_color=tone(tone_name)[1])
        except Exception:
            pass

    def _set_busy(self, busy: bool) -> None:
        state = "disabled" if busy else "normal"
        for row in self._rows.values():
            try:
                row["button"].configure(state=state)  # type: ignore[union-attr]
            except Exception:
                pass
        try:
            self.btn_install_all.configure(state=state)
            self.btn_cancel.configure(state="normal" if busy else "disabled")
        except Exception:
            pass

    # ------------------------- kurulum ------------------------- #

    def _enqueue(self, payload: Dict[str, object]) -> None:
        item = dict(payload)
        item["kind"] = "progress"
        self._queue.put(item)

    def _start(self, which: str) -> None:
        if self._installing or self._closed:
            return
        self._installing = which
        self._cancel.clear()
        self._set_busy(True)
        self._set_msg("Kurulum başlatılıyor…", "info")
        for row in self._rows.values():
            try:
                row["bar"].set(0)  # type: ignore[union-attr]
                row["info"].configure(text="")  # type: ignore[union-attr]
            except Exception:
                pass

        # "Eksik Olanları Kur" yalnızca gerçekten eksik olanları indirir
        missing = set(self._tools.missing_keys())
        stages = {which}
        if which == "all":
            stages = set()
            if missing & {"ffmpeg", "ffprobe"}:
                stages.add("ffmpeg")
            if "exiftool" in missing:
                stages.add("exiftool")
            if not stages:
                self._installing = None
                self._set_busy(False)
                self._set_msg("Tüm araçlar zaten kurulu ✔", "success")
                return

        def worker() -> None:
            try:
                if "ffmpeg" in stages:
                    self._tools.install_ffmpeg(progress=self._enqueue, cancel=self._cancel)
                if "exiftool" in stages:
                    self._tools.install_exiftool(progress=self._enqueue, cancel=self._cancel)
                self._queue.put({"kind": "done"})
            except InstallCancelled:
                self._queue.put({"kind": "cancelled"})
            except Exception as exc:
                self._queue.put({"kind": "error", "message": str(exc)})

        threading.Thread(target=worker, daemon=True).start()
        self._poll()

    def _poll(self) -> None:
        if self._closed:
            return
        try:
            while True:
                self._handle(self._queue.get_nowait())
        except queue.Empty:
            pass
        except Exception:
            pass
        if not self._installing:
            return  # kurulum bitti; bir sonraki _start döngüyü yeniden başlatır
        try:
            self.after(120, self._poll)
        except Exception:
            pass

    def _handle(self, event: Dict[str, object]) -> None:
        kind = event.get("kind")
        if kind == "progress":
            stage = str(event.get("stage") or "")
            row = self._rows.get(stage)
            if not row:
                return
            percent = event.get("percent")
            if percent is not None:
                try:
                    row["bar"].set(max(0.0, min(1.0, float(percent) / 100.0)))  # type: ignore[union-attr]
                except Exception:
                    pass
            downloaded = float(event.get("downloaded") or 0)
            total = float(event.get("total") or 0)
            speed = float(event.get("speed") or 0)
            parts: List[str] = []
            message = str(event.get("message") or "")
            if message:
                parts.append(message)
            if downloaded or total:
                size_text = format_bytes(downloaded)
                if total:
                    size_text += " / " + format_bytes(total)
                parts.append(size_text)
            if speed > 0:
                parts.append(f"{speed / 1048576:.2f} MB/sn")
            if percent is not None and event.get("phase") == "download":
                parts.append(f"%{float(percent):.0f}")
            try:
                row["info"].configure(text=" · ".join(parts))  # type: ignore[union-attr]
            except Exception:
                pass
        elif kind == "done":
            self._installing = None
            self._set_busy(False)
            for row in self._rows.values():
                try:
                    row["bar"].set(1.0)  # type: ignore[union-attr]
                except Exception:
                    pass
            self._refresh_status()
            self._set_msg("Kurulum tamamlandı ✔", "success")
            if self._on_changed:
                self._on_changed()
        elif kind == "cancelled":
            self._installing = None
            self._set_busy(False)
            self._refresh_status()
            self._set_msg("İndirme iptal edildi.", "warn")
        elif kind == "error":
            self._installing = None
            self._set_busy(False)
            self._refresh_status()
            self._set_msg("Hata: " + str(event.get("message") or "bilinmeyen hata"), "danger")

    def _cancel_install(self) -> None:
        if not self._installing:
            return
        self._cancel.set()
        self._set_msg("İptal ediliyor…", "warn")

    def _on_close(self) -> None:
        if self._installing:
            self._cancel.set()
        self._closed = True
        try:
            if self.grab_current() is self:
                self.grab_release()
        except Exception:
            pass
        try:
            self.destroy()
        except Exception:
            pass