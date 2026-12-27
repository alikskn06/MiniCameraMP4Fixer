"""Ana pencere: başlık çubuğu, sürükle-bırak alanı, kuyruk kartları, ayar
paneli, ilerleme/kontrol çubuğu, işlem günlüğü ve olay döngüsü.
"""

from __future__ import annotations

import itertools
import os
import queue
import re
import subprocess
import sys
import threading
import time
import tkinter as tk
from tkinter import filedialog
from typing import Dict, List, Optional, Tuple

import customtkinter as ctk

from core import media_engine, metadata as md, settings_store
from core.media_engine import (
    ALL_VIDEO_EXTENSIONS,
    AUDIO_LEVEL_CHOICES,
    AUDIO_LEVEL_DESCRIPTIONS,
    CPU_ONLY_MODES,
    DEFAULT_VIDEO_EXTENSIONS,
    EXTRA_VIDEO_EXTENSIONS,
    MODE_ORDER,
    MODES,
)
from core.tools_manager import ToolsManager
from core.worker import (
    ACTIVE_STATUSES,
    ConversionManager,
    Job,
    JobSettings,
    STATUS_CONVERTING,
    STATUS_DONE,
    STATUS_ERROR,
    default_output_root,
)

from .components import (
    DND_AVAILABLE,
    DND_FILES,
    TkinterDnD,
    DashedDropZone,
    EmptyState,
    JobCard,
    NoticeDialog,
    SummaryDialog,
    ThemeRegistry,
    ToolBadge,
    ToolsDialog,
    _button_roles,
    colors,
    font,
    format_bytes,
    format_eta,
    format_speed,
    human_elapsed,
    show_notice,
)
from .audio_preview import AudioPreview
from .inspector import InspectorWindow

APP_TITLE = "Mini Kamera MP4 Dönüştürücü"
APP_VERSION = "1.1.0"

PARALLEL_OPTIONS: Tuple[Tuple[str, int], ...] = (
    ("1 (Güvenli)", 1),
    ("2 (Hızlı)", 2),
    ("3", 3),
    ("4", 4),
)

ROTATE_OPTIONS: Tuple[Tuple[str, int], ...] = (
    ("Yok (Orijinal)", 0),
    ("90° Saat Yönünde", 90),
    ("180° Ters Çevir", 180),
    ("90° Saat Yönünün Tersine (270°)", 270),
)

QUEUE_ACTION_OPTIONS: Tuple[Tuple[str, str], ...] = (
    ("Hiçbir şey yapma", "none"),
    ("Bildirim sesi çal", "beep"),
    ("Çıktı klasörünü aç", "open_dir"),
    ("Uyku moduna al", "sleep"),
    ("Bilgisayarı kapat (60 sn geri sayım)", "shutdown"),
)

TOOL_NAMES = {"ffmpeg": "FFmpeg", "ffprobe": "FFprobe", "exiftool": "ExifTool"}

DEFAULT_OUTPUT_NOTE = (
    "Varsayılan: kaynak klasör içinde MP4_Duzeltildi\\ (alt klasör yapısı korunur)"
)


class App:
    """Uygulamanın tüm arayüzünü ve durum yönetimini üstlenen sınıf."""

    def __init__(self, root: ctk.CTk, initial_paths: Optional[List[str]] = None):
        self.root = root
        self.theme = ThemeRegistry()
        self.tools = ToolsManager()
        self.events: "queue.Queue[Dict[str, object]]" = queue.Queue()
        self.manager = ConversionManager(self.events)

        self.jobs: List[Job] = []
        self.cards: Dict[int, JobCard] = {}
        self._known_paths = set()
        self._job_counter = itertools.count(1)

        self._custom_output_dir = ""
        self._log_lines: List[str] = []
        self._log_visible = True
        self._inspector: Optional[InspectorWindow] = None
        self._tools_dialog: Optional[ToolsDialog] = None
        self._logo_image: Optional[ctk.CTkImage] = None
        self._add_buttons: List[ctk.CTkButton] = []
        self._switch_widgets: List[ctk.CTkSwitch] = []
        self._run_started_at = 0.0
        self._closing = False
        self._stop_requested = False
        self._hw_encoder = "libx264"
        self._hw_label = "CPU (x264)"
        # Kullanıcının gerçek GPU tercihi (CPU'ya özel modlarda switch kilitli olsa
        # bile bu değer korunur ve GPU destekli moda dönünce geri yüklenir).
        self._gpu_user_pref = True
        self._gpu_detect_text = "Algılanan: algılanıyor…"
        self.audio_preview = AudioPreview(self.events)

        self._configure_root()
        self._build_ui()
        self._restore_settings()
        self._enable_dnd()
        self._refresh_tools(report_missing=True)
        self._detect_gpu_async()
        self.root.after(120, self._poll_events)
        self.root.protocol("WM_DELETE_WINDOW", self._on_close)
        if initial_paths:
            self.root.after(400, lambda: self.add_paths(list(initial_paths), source="argv"))

    # ------------------------- pencere kurulumu ------------------------- #

    def _configure_root(self) -> None:
        self.root.title(f"{APP_TITLE}  v{APP_VERSION}")
        self.theme.register(self.root, fg_color="bg")
        try:
            self.root.geometry("1300x840")
            self.root.minsize(1140, 760)
        except Exception:
            pass
        icon = self._icon_path()
        if icon:
            try:
                self.root.iconbitmap(icon)
            except Exception:
                pass
        self.root.grid_columnconfigure(0, weight=1)
        self.root.grid_rowconfigure(1, weight=1)

    def _icon_path(self) -> str:
        candidates = [os.path.join(str(self.tools.app_dir), "app_icon.ico")]
        meipass = getattr(sys, "_MEIPASS", None)
        if meipass:
            candidates.append(os.path.join(meipass, "app_icon.ico"))
        for path in candidates:
            if os.path.isfile(path):
                return path
        return ""

    def _load_logo(self, size: int) -> Optional[ctk.CTkImage]:
        if self._logo_image is not None:
            return self._logo_image
        path = self._icon_path()
        if not path:
            return None
        try:
            from PIL import Image
            image = Image.open(path).convert("RGBA")
            self._logo_image = ctk.CTkImage(light_image=image, dark_image=image,
                                            size=(size, size))
            return self._logo_image
        except Exception:
            return None

    # ------------------------- arayüz iskeleti ------------------------- #

    def _build_ui(self) -> None:
        self._build_header()
        self._build_body()
        self._build_footer()
        self._build_control_bar()
        self._build_log_console()
        # Kayıtlı tüm renk rolleri ilk açılışta uygulanır
        self.theme.apply()
        self._refresh_mode_text()
        self._sync_gpu_control_state()
        self._refresh_output_label()
        self._update_theme_button()

    def _build_header(self) -> None:
        theme = self.theme
        header = ctk.CTkFrame(self.root, corner_radius=0, height=80)
        theme.register(header, fg_color="panel")
        header.grid(row=0, column=0, sticky="ew")
        header.grid_propagate(False)
        header.grid_columnconfigure(1, weight=1)

        logo_image = self._load_logo(48)
        if logo_image is not None:
            logo = ctk.CTkLabel(header, text="", image=logo_image, width=52, height=52)
        else:
            logo = ctk.CTkLabel(header, text="🎬", font=font(28), width=52, height=52)
            theme.register(logo, text_color="accent")
        logo.grid(row=0, column=0, rowspan=2, padx=(18, 12), pady=14)

        title = ctk.CTkLabel(header, text=APP_TITLE, font=font(21, "bold"), anchor="w")
        title.grid(row=0, column=1, sticky="sw", pady=(14, 0))
        theme.register(title, text_color="text")

        subtitle = ctk.CTkLabel(
            header,
            text=("Mini / retro kamera .avi → her yerde açılan MP4 (H.264 + AAC)  ·  "
                  "EXIF, GPS ve tarih bilgileri korunur"),
            font=font(11), anchor="w")
        subtitle.grid(row=1, column=1, sticky="nw", pady=(0, 14))
        theme.register(subtitle, text_color="text_muted")

        right = ctk.CTkFrame(header, fg_color="transparent")
        right.grid(row=0, column=2, rowspan=2, padx=(10, 16), pady=14, sticky="e")
        self.tool_badges: Dict[str, ToolBadge] = {}
        for key, label in (("ffmpeg", "FFmpeg"), ("ffprobe", "FFprobe"), ("exiftool", "ExifTool")):
            badge = ToolBadge(right, key, label, command=self._open_tools_dialog)
            badge.pack(side="left", padx=(0, 8))
            self.tool_badges[key] = badge
            theme.add_hook(badge.refresh_theme)

        self.theme_btn = ctk.CTkButton(right, text="☀ Açık Tema", width=120, height=30,
                                       corner_radius=15, font=font(12, "bold"),
                                       command=self._toggle_theme)
        self.theme_btn.pack(side="left")
        theme.register(self.theme_btn, fg_color="panel_high", hover_color="card_hover",
                       text_color="text")

    def _build_body(self) -> None:
        body = ctk.CTkFrame(self.root, fg_color="transparent")
        body.grid(row=1, column=0, sticky="nsew", padx=16, pady=(14, 6))
        body.grid_columnconfigure(0, weight=1)
        body.grid_columnconfigure(1, weight=0, minsize=404)
        body.grid_rowconfigure(0, weight=1)

        left = ctk.CTkFrame(body, fg_color="transparent")
        left.grid(row=0, column=0, sticky="nsew", padx=(0, 12))
        left.grid_columnconfigure(0, weight=1)
        left.grid_rowconfigure(2, weight=1)

        self._build_dropzone(left)
        self._build_queue(left)
        self._build_settings_panel(body)

    def _build_dropzone(self, parent) -> None:
        theme = self.theme
        self.dropzone = DashedDropZone(parent, theme, height=200)
        self.dropzone.grid(row=0, column=0, sticky="ew")
        content = self.dropzone.content
        content.grid_columnconfigure(0, weight=1)

        hint_title = ctk.CTkLabel(content, text="Videoları buraya sürükleyip bırakın",
                                  font=font(15, "bold"))
        hint_title.grid(row=0, column=0, pady=(14, 2))
        theme.register(hint_title, text_color="text")

        hint_sub = ctk.CTkLabel(
            content,
            text=("Dosya veya klasör bırakabilirsiniz (alt klasörler dahil)  ·  "
                  ".avi, .mov, .mkv, .wmv, .mpg, .3gp, .flv, .mts, .dv"),
            font=font(11))
        hint_sub.grid(row=1, column=0, pady=(0, 10))
        theme.register(hint_sub, text_color="text_muted")

        buttons = ctk.CTkFrame(content, fg_color="transparent")
        buttons.grid(row=2, column=0, pady=(0, 10))
        button_defs = (
            ("Video Seç", self._on_pick_files, "accent", 124),
            ("Klasör Seç", self._on_pick_folder, "info", 124),
            ("EXE'nin Bulunduğu Klasör", self._on_pick_exe_folder, "purple", 208),
            ("Listeyi Temizle", self._on_clear_list, "neutral", 138),
        )
        for text, command, tone_name, width in button_defs:
            button = ctk.CTkButton(buttons, text=text, width=width, height=34,
                                   corner_radius=10, font=font(12, "bold"), command=command)
            button.pack(side="left", padx=4)
            theme.register(button, **_button_roles(tone_name))
            self._add_buttons.append(button)

        switches = ctk.CTkFrame(content, fg_color="transparent")
        switches.grid(row=3, column=0, pady=(0, 12))
        self.var_subfolders = tk.BooleanVar(value=True)
        self.var_extra_exts = tk.BooleanVar(value=False)
        self.sw_subfolders = ctk.CTkSwitch(
            switches, text="Alt klasörleri tara", variable=self.var_subfolders,
            font=font(12), onvalue=True, offvalue=False)
        self.sw_subfolders.pack(side="left", padx=(0, 18))
        self.sw_extra_exts = ctk.CTkSwitch(
            switches, text="Diğer uzantıları dahil et (MOV, MKV, WMV, MPG, 3GP, FLV, MTS, DV)",
            variable=self.var_extra_exts, font=font(12), onvalue=True, offvalue=False)
        self.sw_extra_exts.pack(side="left")
        for switch in (self.sw_subfolders, self.sw_extra_exts):
            theme.register(switch, fg_color="border", progress_color="accent",
                           button_color="text", text_color="text_muted")

    def _build_queue(self, parent) -> None:
        theme = self.theme
        head = ctk.CTkFrame(parent, fg_color="transparent")
        head.grid(row=1, column=0, sticky="ew", pady=(14, 6))
        head.grid_columnconfigure(0, weight=1)
        self.queue_title = ctk.CTkLabel(head, text="Kuyruk (0 video)", font=font(14, "bold"),
                                        anchor="w")
        self.queue_title.grid(row=0, column=0, sticky="w")
        theme.register(self.queue_title, text_color="text")
        self.queue_info = ctk.CTkLabel(head, text="", font=font(11), anchor="e")
        self.queue_info.grid(row=0, column=1, sticky="e")
        theme.register(self.queue_info, text_color="text_muted")

        self.queue_frame = ctk.CTkScrollableFrame(parent, corner_radius=14, border_width=1,
                                                  fg_color=colors()["panel_alt"])
        theme.register(self.queue_frame, fg_color="panel_alt", border_color="border_soft",
                       scrollbar_button_color="border", scrollbar_button_hover_color="accent")
        self.queue_frame.grid(row=2, column=0, sticky="nsew")
        self.queue_frame.grid_columnconfigure(0, weight=1)
        parent.grid_rowconfigure(2, weight=1)

        self.empty_state = EmptyState(self.queue_frame, theme)
        self.empty_state.grid(row=0, column=0, sticky="ew")

    # ------------------------- ayar paneli ------------------------- #

    def _panel_card(self, parent, title: str) -> ctk.CTkFrame:
        card = ctk.CTkFrame(parent, corner_radius=14, border_width=1)
        self.theme.register(card, fg_color="panel", border_color="border_soft")
        card.pack(fill="x", padx=6, pady=(6, 4))
        label = ctk.CTkLabel(card, text=title.upper(), font=font(11, "bold"), anchor="w")
        label.pack(fill="x", padx=14, pady=(12, 6))
        self.theme.register(label, text_color="accent")
        return card

    def _option_roles(self) -> Dict[str, str]:
        return {
            "fg_color": "panel_high",
            "button_color": "accent",
            "button_hover_color": "accent_hover",
            "text_color": "text",
            "dropdown_fg_color": "panel",
            "dropdown_hover_color": "card_hover",
            "dropdown_text_color": "text",
        }

    def _build_settings_panel(self, parent) -> None:
        theme = self.theme
        self.settings_panel = ctk.CTkScrollableFrame(parent, width=396, corner_radius=14,
                                                     border_width=1,
                                                     fg_color=colors()["panel_alt"])
        theme.register(self.settings_panel, fg_color="panel_alt", border_color="border_soft",
                       scrollbar_button_color="border", scrollbar_button_hover_color="accent")
        self.settings_panel.grid(row=0, column=1, sticky="nsew")

        # ---- Dönüştürme modu ---- #
        card = self._panel_card(self.settings_panel, "Dönüştürme Modu")
        self.mode_menu = ctk.CTkOptionMenu(
            card, values=[str(MODES[key]["label"]) for key in MODE_ORDER],
            height=34, corner_radius=10, font=font(12), command=self._on_mode_change,
            dynamic_resizing=False)
        self.mode_menu.set(str(MODES["retro_grain"]["label"]))
        self.mode_menu.pack(fill="x", padx=14, pady=(0, 8))
        theme.register(self.mode_menu, **self._option_roles())
        self.mode_desc = ctk.CTkLabel(card, text="", font=font(11), justify="left", anchor="w",
                                      wraplength=348)
        self.mode_desc.pack(fill="x", padx=14)
        theme.register(self.mode_desc, text_color="text_muted")
        self.mode_warn = ctk.CTkLabel(card, text="", font=font(11, "bold"), justify="left",
                                      anchor="w", wraplength=348)
        self.mode_warn.pack(fill="x", padx=14, pady=(4, 12))
        theme.register(self.mode_warn, text_color="warn")

        self._build_audio_card()

        # ---- GPU hızlandırma ---- #
        card = self._panel_card(self.settings_panel, "GPU Hızlandırma")
        self.var_use_gpu = tk.BooleanVar(value=True)
        self.sw_use_gpu = ctk.CTkSwitch(
            card, text="GPU hızlandırma kullan (NVIDIA / AMD / Intel)",
            variable=self.var_use_gpu, font=font(11), onvalue=True, offvalue=False,
            switch_width=36, switch_height=18, command=self._on_gpu_toggle)
        self.sw_use_gpu.pack(fill="x", padx=14, pady=(0, 4))
        theme.register(self.sw_use_gpu, fg_color="border", progress_color="accent",
                       button_color="text", text_color="text_muted")
        self._switch_widgets.append(self.sw_use_gpu)
        self.gpu_info_label = ctk.CTkLabel(card, text="Algılanan: algılanıyor…",
                                           font=font(10), justify="left", anchor="w",
                                           wraplength=328)
        self.gpu_info_label.pack(fill="x", padx=14)
        theme.register(self.gpu_info_label, text_color="text_dim")
        gpu_note = ctk.CTkLabel(
            card,
            text=("Birebir Retro (x264 -tune grain), kayıpsız (CRF 0) ve remux seçiliyken "
                  "GPU otomatik kapatılır (CPU / kopyalama kullanılır)."),
            font=font(10), justify="left", anchor="w", wraplength=348)
        gpu_note.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(gpu_note, text_color="text_dim")

        # ---- Çıktı klasörü ---- #
        card = self._panel_card(self.settings_panel, "Çıktı Klasörü")
        self.output_label = ctk.CTkLabel(card, text="", font=font(11), justify="left", anchor="w",
                                         wraplength=328)
        self.output_label.pack(fill="x", padx=14)
        theme.register(self.output_label, text_color="text_muted")
        row = ctk.CTkFrame(card, fg_color="transparent")
        row.pack(fill="x", padx=14, pady=(8, 12))
        btn_pick = ctk.CTkButton(row, text="Klasör Seç", width=118, height=30, corner_radius=9,
                                 font=font(11, "bold"), command=self._on_pick_output_dir)
        btn_pick.pack(side="left")
        theme.register(btn_pick, **_button_roles("info"))
        btn_reset = ctk.CTkButton(row, text="Varsayılana Dön", width=146, height=30,
                                  corner_radius=9, font=font(11, "bold"),
                                  command=self._on_reset_output_dir)
        btn_reset.pack(side="left", padx=(8, 0))
        theme.register(btn_reset, **_button_roles("neutral"))

        # ---- Saat dilimi ---- #
        card = self._panel_card(self.settings_panel, "Saat Dilimi")
        self.tz_menu = ctk.CTkOptionMenu(
            card, values=[label for label, _value in md.TIMEZONE_CHOICES],
            height=34, corner_radius=10, font=font(12), dynamic_resizing=False,
            command=self._on_date_source_change)
        self.tz_menu.set(md.TIMEZONE_CHOICES[0][0])
        self.tz_menu.pack(fill="x", padx=14, pady=(0, 6))
        theme.register(self.tz_menu, **self._option_roles())
        tz_note = ctk.CTkLabel(
            card,
            text=("Google Fotoğraflar saat kaymasını önlemek için QuickTime tarihleri UTC, "
                  "Keys/XMP tarihleri yerel ofsetle yazılır."),
            font=font(10), justify="left", anchor="w", wraplength=328)
        tz_note.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(tz_note, text_color="text_dim")

        # ---- Tarih kaynağı ---- #
        card = self._panel_card(self.settings_panel, "Tarih Kaynağı")
        self.date_source_menu = ctk.CTkOptionMenu(
            card, values=[label for label, _value in md.DATE_SOURCE_CHOICES],
            height=34, corner_radius=10, font=font(12), dynamic_resizing=False,
            command=self._on_date_source_change)
        self.date_source_menu.set(md.DATE_SOURCE_CHOICES[0][0])
        self.date_source_menu.pack(fill="x", padx=14, pady=(0, 6))
        theme.register(self.date_source_menu, **self._option_roles())
        date_note = ctk.CTkLabel(
            card,
            text=("Akıllı modda fabrika sahte tarihi (ör. 29.06.2010 00:00:00) atlanır ve "
                  "dosyanın oluşturma / değiştirme tarihi kullanılır."),
            font=font(10), justify="left", anchor="w", wraplength=328)
        date_note.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(date_note, text_color="text_dim")

        # ---- Döndürme ---- #
        card = self._panel_card(self.settings_panel, "Döndürme")
        self.rotate_menu = ctk.CTkOptionMenu(
            card, values=[label for label, _value in ROTATE_OPTIONS],
            height=34, corner_radius=10, font=font(12), dynamic_resizing=False)
        self.rotate_menu.set(ROTATE_OPTIONS[0][0])
        self.rotate_menu.pack(fill="x", padx=14, pady=(0, 6))
        theme.register(self.rotate_menu, **self._option_roles())
        rotate_note = ctk.CTkLabel(
            card,
            text=("Otomatik döndürme yapılmaz. 90/180/270 seçilirse smart modda bile video "
                  "yeniden kodlanır; kopyalama (remux) modunda uygulanamaz."),
            font=font(10), justify="left", anchor="w", wraplength=328)
        rotate_note.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(rotate_note, text_color="text_dim")

        # ---- Paralel işlem ---- #
        card = self._panel_card(self.settings_panel, "Paralel İşlem")
        self.parallel_menu = ctk.CTkOptionMenu(
            card, values=[label for label, _value in PARALLEL_OPTIONS],
            height=34, corner_radius=10, font=font(12), dynamic_resizing=False)
        self.parallel_menu.set(PARALLEL_OPTIONS[0][0])
        self.parallel_menu.pack(fill="x", padx=14, pady=(0, 6))
        theme.register(self.parallel_menu, **self._option_roles())
        par_note = ctk.CTkLabel(
            card, text="Varsayılan 1 tüm bilgisayarlarda güvenlidir; güçlü PC'lerde 2 seçilebilir.",
            font=font(10), justify="left", anchor="w", wraplength=328)
        par_note.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(par_note, text_color="text_dim")

        # ---- Seçenekler (switch'ler) ---- #
        card = self._panel_card(self.settings_panel, "Seçenekler")
        self.var_transfer_exif = tk.BooleanVar(value=True)
        self.var_use_file_time = tk.BooleanVar(value=True)
        self.var_fix_google_tz = tk.BooleanVar(value=True)
        self.var_keep_file_times = tk.BooleanVar(value=True)
        self.var_verify = tk.BooleanVar(value=True)
        self.var_skip_existing = tk.BooleanVar(value=True)
        switch_defs = (
            (self.var_transfer_exif,
             "Tüm EXIF / Konum / Tarih / Kamera verilerini aktar (ExifTool)"),
            (self.var_use_file_time, "Videoda tarih yoksa dosya tarihini metadata'ya yaz"),
            (self.var_fix_google_tz, "Google Fotoğraflar saat dilimi kaymasını önle (UTC + TZ)"),
            (self.var_keep_file_times, "Windows dosya oluşturma/değiştirme tarihlerini koru"),
            (self.var_verify, "Dönüşüm sonrası FFprobe & EXIF doğrulaması yap"),
            (self.var_skip_existing, "Çıktı MP4 zaten varsa atla"),
        )
        for var, text in switch_defs:
            switch = ctk.CTkSwitch(card, text=text, variable=var, font=font(11),
                                   onvalue=True, offvalue=False,
                                   switch_width=36, switch_height=18)
            if var is self.var_use_file_time:
                switch.configure(command=self._on_date_source_change)
            switch.pack(fill="x", padx=14, pady=5)
            theme.register(switch, fg_color="border", progress_color="accent",
                           button_color="text", text_color="text_muted")
            self._switch_widgets.append(switch)
        tz_note = ctk.CTkLabel(
            card,
            text=("Varsayılan açık: Google Fotoğraflar tam saat dilimini okur. Kapatılırsa "
                  "Windows Özellikler'de sanatçı/telif klasik MP4 atomu olarak görünür "
                  "(ISRC ve saat ofseti düşer)."),
            font=font(10), justify="left", anchor="w", wraplength=328)
        tz_note.pack(fill="x", padx=14, pady=(0, 8))
        theme.register(tz_note, text_color="text_dim")
        spacer = ctk.CTkFrame(card, fg_color="transparent", height=8)
        spacer.pack(fill="x")

        # ---- Kuyruk bitince ---- #
        card = self._panel_card(self.settings_panel, "Kuyruk Bitince")
        self.queue_action_menu = ctk.CTkOptionMenu(
            card, values=[label for label, _value in QUEUE_ACTION_OPTIONS],
            height=34, corner_radius=10, font=font(12), dynamic_resizing=False)
        self.queue_action_menu.set(QUEUE_ACTION_OPTIONS[0][0])
        self.queue_action_menu.pack(fill="x", padx=14, pady=(0, 6))
        theme.register(self.queue_action_menu, **self._option_roles())
        queue_note = ctk.CTkLabel(
            card,
            text="İşlem 'Durdur' ile iptal edildiyse bu aksiyon çalıştırılmaz.",
            font=font(10), justify="left", anchor="w", wraplength=328)
        queue_note.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(queue_note, text_color="text_dim")

    def _build_audio_card(self) -> None:
        """Ses düzeltme seviyesi + önce/sonra dinleme düğmeleri."""
        theme = self.theme
        card = self._panel_card(self.settings_panel, "Ses Düzeltme (İsteğe Bağlı)")
        self.audio_menu = ctk.CTkOptionMenu(
            card, values=[label for label, _value in AUDIO_LEVEL_CHOICES],
            height=34, corner_radius=10, font=font(12), dynamic_resizing=False,
            command=self._on_audio_level_change)
        self.audio_menu.set(AUDIO_LEVEL_CHOICES[0][0])
        self.audio_menu.pack(fill="x", padx=14, pady=(0, 6))
        theme.register(self.audio_menu, **self._option_roles())
        self.audio_desc = ctk.CTkLabel(card, text="", font=font(11), justify="left",
                                       anchor="w", wraplength=348)
        self.audio_desc.pack(fill="x", padx=14)
        theme.register(self.audio_desc, text_color="text_muted")

        row = ctk.CTkFrame(card, fg_color="transparent")
        row.pack(fill="x", padx=14, pady=(8, 4))
        self._preview_buttons: List[ctk.CTkButton] = []
        for text, fixed, tone_name, width in (("▶ Orijinal", False, "neutral", 108),
                                              ("▶ Düzeltilmiş", True, "accent", 126)):
            button = ctk.CTkButton(row, text=text, width=width, height=30, corner_radius=9,
                                   font=font(11, "bold"),
                                   command=lambda f=fixed: self._on_audio_preview(f))
            button.pack(side="left", padx=(0, 6))
            theme.register(button, **_button_roles(tone_name))
            self._preview_buttons.append(button)
        stop = ctk.CTkButton(row, text="■", width=36, height=30, corner_radius=9,
                             font=font(11, "bold"), command=self._on_audio_preview_stop)
        stop.pack(side="left")
        theme.register(stop, **_button_roles("neutral"))
        self.audio_preview_label = ctk.CTkLabel(
            card, text="Kuyruktaki ilk videodan 10 saniyelik örnek dinletir.",
            font=font(10), justify="left", anchor="w", wraplength=348)
        self.audio_preview_label.pack(fill="x", padx=14, pady=(0, 12))
        theme.register(self.audio_preview_label, text_color="text_dim")
        self._on_audio_level_change()

    # ------------------------- ilerleme + kontrol ------------------------- #

    def _build_footer(self) -> None:
        theme = self.theme
        footer = ctk.CTkFrame(self.root, corner_radius=0)
        theme.register(footer, fg_color="panel")
        footer.grid(row=2, column=0, sticky="ew")
        footer.grid_columnconfigure(0, weight=1)
        footer.grid_columnconfigure(1, weight=1)

        left = ctk.CTkFrame(footer, fg_color="transparent")
        left.grid(row=0, column=0, sticky="ew", padx=(18, 12), pady=10)
        left.grid_columnconfigure(0, weight=1)
        self.active_label = ctk.CTkLabel(left, text="Aktif dosya: —", font=font(12, "bold"),
                                         anchor="w")
        self.active_label.grid(row=0, column=0, sticky="ew")
        theme.register(self.active_label, text_color="text")
        self.active_detail = ctk.CTkLabel(left, text="", font=font(11), anchor="e")
        self.active_detail.grid(row=0, column=1, sticky="e", padx=(10, 0))
        theme.register(self.active_detail, text_color="text_muted")
        self.active_bar = ctk.CTkProgressBar(left, height=10, corner_radius=5)
        self.active_bar.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(6, 0))
        theme.register(self.active_bar, fg_color="progress_track", progress_color="accent")
        self.active_bar.set(0)

        right = ctk.CTkFrame(footer, fg_color="transparent")
        right.grid(row=0, column=1, sticky="ew", padx=(12, 18), pady=10)
        right.grid_columnconfigure(0, weight=1)
        self.total_label = ctk.CTkLabel(right, text="Toplam: %0", font=font(12, "bold"),
                                        anchor="w")
        self.total_label.grid(row=0, column=0, sticky="ew")
        theme.register(self.total_label, text_color="text")
        self.total_detail = ctk.CTkLabel(right, text="0/0 dosya", font=font(11), anchor="e")
        self.total_detail.grid(row=0, column=1, sticky="e", padx=(10, 0))
        theme.register(self.total_detail, text_color="text_muted")
        self.total_bar = ctk.CTkProgressBar(right, height=10, corner_radius=5)
        self.total_bar.grid(row=1, column=0, columnspan=2, sticky="ew", pady=(6, 0))
        theme.register(self.total_bar, fg_color="progress_track", progress_color="success")
        self.total_bar.set(0)

    def _build_control_bar(self) -> None:
        theme = self.theme
        bar = ctk.CTkFrame(self.root, fg_color="transparent")
        bar.grid(row=3, column=0, sticky="ew", padx=16, pady=(8, 6))
        bar.grid_columnconfigure(2, weight=1)

        self.btn_start = ctk.CTkButton(bar, text="▶  Başlat", width=150, height=44,
                                       corner_radius=12, font=font(14, "bold"),
                                       command=self._on_start)
        self.btn_start.grid(row=0, column=0, padx=(0, 8))
        theme.register(self.btn_start, fg_color="accent", hover_color="accent_hover",
                       text_color="on_accent")

        self.btn_stop = ctk.CTkButton(bar, text="⏹  Durdur", width=132, height=44,
                                      corner_radius=12, font=font(14, "bold"),
                                      command=self._on_stop, state="disabled")
        self.btn_stop.grid(row=0, column=1, padx=(0, 8))
        theme.register(self.btn_stop, fg_color="danger_bg", hover_color="card_hover",
                       text_color="danger")

        self.control_info = ctk.CTkLabel(
            bar, text="Hazır. Video ekleyip Başlat'a basın.", font=font(11), anchor="w")
        self.control_info.grid(row=0, column=2, sticky="w", padx=10)
        theme.register(self.control_info, text_color="text_muted")

        self.btn_open_output = ctk.CTkButton(bar, text="📂  Çıktı Klasörünü Aç", width=196,
                                             height=44, corner_radius=12, font=font(12, "bold"),
                                             command=self._on_open_output)
        self.btn_open_output.grid(row=0, column=3, padx=(0, 8))
        theme.register(self.btn_open_output, fg_color="panel_high", hover_color="card_hover",
                       text_color="text")

        self.btn_log_toggle = ctk.CTkButton(bar, text="📝  İşlem Günlüğü ▾", width=186,
                                            height=44, corner_radius=12, font=font(12, "bold"),
                                            command=self._toggle_log)
        self.btn_log_toggle.grid(row=0, column=4)
        theme.register(self.btn_log_toggle, fg_color="panel_high", hover_color="card_hover",
                       text_color="text")

    def _build_log_console(self) -> None:
        theme = self.theme
        self.log_frame = ctk.CTkFrame(self.root, corner_radius=0)
        theme.register(self.log_frame, fg_color="panel")
        self.log_frame.grid(row=4, column=0, sticky="ew")
        self.log_frame.grid_columnconfigure(0, weight=1)

        bar = ctk.CTkFrame(self.log_frame, fg_color="transparent")
        bar.grid(row=0, column=0, sticky="ew", padx=16, pady=(10, 4))
        bar.grid_columnconfigure(0, weight=1)
        title = ctk.CTkLabel(bar, text="İşlem Günlüğü", font=font(12, "bold"), anchor="w")
        title.grid(row=0, column=0, sticky="w")
        theme.register(title, text_color="text_muted")

        btn_copy = ctk.CTkButton(bar, text="Log Kopyala", width=112, height=28, corner_radius=8,
                                 font=font(11), command=self._on_copy_log)
        btn_copy.grid(row=0, column=1, padx=(6, 0))
        btn_save = ctk.CTkButton(bar, text="Rapor Kaydet", width=120, height=28, corner_radius=8,
                                 font=font(11), command=self._on_save_report)
        btn_save.grid(row=0, column=2, padx=(6, 0))
        btn_clear = ctk.CTkButton(bar, text="Temizle", width=84, height=28, corner_radius=8,
                                  font=font(11), command=self._on_clear_log)
        btn_clear.grid(row=0, column=3, padx=(6, 0))
        for button in (btn_copy, btn_save, btn_clear):
            theme.register(button, fg_color="panel_high", hover_color="card_hover",
                           text_color="text_muted")

        self.log_box = ctk.CTkTextbox(self.log_frame, height=148, corner_radius=12,
                                      font=ctk.CTkFont(family="Consolas", size=11), wrap="word")
        self.log_box.grid(row=1, column=0, sticky="ew", padx=16, pady=(0, 12))
        theme.register(self.log_box, fg_color="log_bg", text_color="log_text")
        self.log_box.configure(state="disabled")
        self._configure_log_tags()
        theme.add_hook(self._configure_log_tags)

    def _configure_log_tags(self) -> None:
        palette = colors()
        try:
            self.log_box.tag_config("info", foreground=palette["log_text"])
            self.log_box.tag_config("ok", foreground=palette["success"])
            self.log_box.tag_config("warn", foreground=palette["warn"])
            self.log_box.tag_config("error", foreground=palette["danger"])
        except Exception:
            pass

    # ------------------------- sürükle-bırak ------------------------- #

    def _enable_dnd(self) -> None:
        self._dnd_enabled = False
        if not DND_AVAILABLE:
            self._log("Sürükle-bırak eklentisi (tkinterdnd2) yüklenemedi; dosya/klasör "
                      "seçici butonları normal çalışır.", "warn")
            return
        try:
            try:
                version = TkinterDnD.require(self.root)
            except AttributeError:
                version = TkinterDnD._require(self.root)
        except Exception as exc:
            self._log(f"Sürükle-bırak başlatılamadı: {exc}", "warn")
            return
        if not version:
            self._log("Sürükle-bırak başlatılamadı (tkdnd yüklenemedi).", "warn")
            return
        targets = (self.root, self.dropzone, self.dropzone.content, self.queue_frame)
        ok = False
        for widget in targets:
            try:
                widget.drop_target_register(DND_FILES)
                widget.dnd_bind("<<Drop>>", self._on_drop)
                widget.dnd_bind("<<DropEnter>>", self._on_drop_enter)
                widget.dnd_bind("<<DropLeave>>", self._on_drop_leave)
                ok = True
            except Exception:
                continue
        self._dnd_enabled = ok
        if ok:
            self._log("Sürükle-bırak hazır: dosya veya klasör bırakabilirsiniz.", "info")

    def _on_drop_enter(self, event=None):
        self.dropzone.set_drag_active(True)
        return None

    def _on_drop_leave(self, event=None):
        self.dropzone.set_drag_active(False)
        return None

    def _on_drop(self, event):
        self.dropzone.set_drag_active(False)
        paths = self._parse_drop_paths(getattr(event, "data", ""))
        if paths:
            self.add_paths(paths, source="drop")
        try:
            return event.action
        except Exception:
            return None

    def _parse_drop_paths(self, data) -> List[str]:
        text = str(data or "")
        if not text.strip():
            return []
        try:
            return [str(item) for item in self.root.tk.splitlist(text)]
        except Exception:
            pass
        found = re.findall(r"\{([^}]*)\}|(\S+)", text)
        return [first or second for first, second in found if (first or second)]

    # ------------------------- araç durumu ------------------------- #

    def _refresh_tools(self, report_missing: bool = False) -> None:
        statuses = self.tools.detect_all()
        for key, badge in self.tool_badges.items():
            badge.set_status(statuses.get(key))
        missing = self.tools.missing_keys()
        if missing:
            names = ", ".join(TOOL_NAMES.get(key, key) for key in missing)
            self._log(f"Eksik araçlar: {names}. Üst bardaki rozete tıklayıp "
                      "otomatik kurabilirsiniz.", "warn")
            if report_missing:
                self.root.after(600, self._prompt_missing_tools)
        else:
            ffmpeg_version = statuses["ffmpeg"].version if statuses.get("ffmpeg") else ""
            exif_version = statuses["exiftool"].version if statuses.get("exiftool") else ""
            self._log(f"Araçlar hazır — FFmpeg {ffmpeg_version} · ExifTool {exif_version}", "ok")

    def _prompt_missing_tools(self) -> None:
        if self._closing:
            return
        missing = self.tools.missing_keys()
        if not missing:
            return
        names = ", ".join(TOOL_NAMES.get(key, key) for key in missing)
        NoticeDialog(
            self.root, self.theme, "Bazı araçlar eksik",
            f"{names} bulunamadı. Dönüştürme için FFmpeg ve FFprobe zorunludur; "
            "ExifTool ise EXIF / GPS / tarih aktarımı için gereklidir.\n\n"
            "İnternetten otomatik indirip kurmak ister misiniz? (Yönetici izni gerekmez.)",
            tone_name="warn",
            buttons=[("Daha Sonra", "neutral", None),
                     ("Otomatik Kur", "accent", self._open_tools_dialog)])

    def _open_tools_dialog(self) -> Optional[bool]:
        try:
            if self._tools_dialog is not None and self._tools_dialog.winfo_exists():
                self._tools_dialog._refresh_status()
                self._tools_dialog.lift()
                self._tools_dialog.focus_force()
                return None
        except Exception:
            pass
        self._tools_dialog = ToolsDialog(self.root, self.theme, self.tools,
                                         on_changed=self._on_tools_changed)
        return None

    def _on_tools_changed(self) -> None:
        self._refresh_tools(report_missing=False)
        self._detect_gpu_async()

    # ------------------------- kuyruğa ekleme ------------------------- #

    def add_paths(self, paths: List[str], source: str = "user") -> None:
        """Dosya ve/veya klasör yollarını kuyruğa ekler."""
        if self.manager.is_running:
            show_notice(self.root, self.theme, "İşlem sürüyor",
                        "Dönüştürme devam ederken listeye yeni dosya eklenemez. "
                        "Önce 'Durdur' ile işlemi durdurun.", tone_name="warn")
            return

        include_sub = bool(self.var_subfolders.get())
        include_extra = bool(self.var_extra_exts.get())
        extensions = ALL_VIDEO_EXTENSIONS if include_extra else DEFAULT_VIDEO_EXTENSIONS

        added = 0
        empty_folders: List[Tuple[str, List[Tuple[str, int]]]] = []
        unsupported: List[str] = []

        for raw in paths:
            path = str(raw).strip().strip('"').strip("'")
            if not path:
                continue
            if os.path.isdir(path):
                files = media_engine.scan_folder(path, include_subfolders=include_sub,
                                                 extensions=extensions)
                if not files:
                    empty_folders.append((path, media_engine.extension_summary(path, include_sub)))
                    continue
                for file_path in files:
                    if self._add_job_for_file(file_path, path):
                        added += 1
            elif os.path.isfile(path):
                if media_engine.is_video_file(path, ALL_VIDEO_EXTENSIONS):
                    if self._add_job_for_file(path, os.path.dirname(path)):
                        added += 1
                else:
                    unsupported.append(os.path.basename(path))
            else:
                unsupported.append(str(path))

        if added:
            origin = " (sürükle-bırak)" if source == "drop" else ""
            self._log(f"{added} video kuyruğa eklendi{origin}", "ok")
        if unsupported:
            names = ", ".join(unsupported[:6])
            self._log(f"Desteklenmeyen öğeler atlandı: {names}", "warn")
            if not added and not empty_folders:
                supported_extra = ", ".join(EXTRA_VIDEO_EXTENSIONS)
                NoticeDialog(
                    self.root, self.theme, "Desteklenmeyen dosya",
                    f"Seçilen öğe bir video dosyası değil: {names}",
                    detail=f"Desteklenen uzantılar: .avi, {supported_extra}",
                    tone_name="warn")
        if empty_folders:
            self._notify_empty_folders(empty_folders)
        self._refresh_queue_header()
        self._sync_empty_state()

    def _add_job_for_file(self, path: str, base_dir: str) -> bool:
        absolute = os.path.abspath(path)
        key = os.path.normcase(absolute)
        if key in self._known_paths:
            return False
        base = os.path.abspath(base_dir)
        rel = os.path.relpath(os.path.dirname(absolute), base)
        if rel in (".", ""):
            rel = ""
        job = Job(id=next(self._job_counter), source_path=absolute, base_dir=base, rel_dir=rel)
        try:
            job.source_size = os.path.getsize(absolute)
        except OSError:
            job.source_size = 0
        self.jobs.append(job)
        self._known_paths.add(key)
        self._update_job_date_hint(
            job, md.resolve_timezone(self._timezone_value()),
            self._date_source_value(), bool(self.var_use_file_time.get()))

        card = JobCard(self.queue_frame, job, self.theme,
                       on_inspect=self._open_inspector,
                       on_remove=self._remove_job,
                       on_reveal=self._reveal_job)
        card.grid(row=job.id, column=0, sticky="ew", padx=8, pady=5)
        card.set_locked(self.manager.is_running)
        self.cards[job.id] = card
        return True

    def _notify_empty_folders(self, empty_folders: List[Tuple[str, List[Tuple[str, int]]]]) -> None:
        include_extra = bool(self.var_extra_exts.get())
        include_sub = bool(self.var_subfolders.get())
        target = ".avi" if not include_extra else "desteklenen video"
        lines: List[str] = []
        first_line = ""
        hints: List[str] = []

        for folder, summary in empty_folders:
            name = os.path.basename(folder.rstrip("\\/")) or folder
            if summary:
                summary_text = ", ".join(f"{ext} ({count})" for ext, count in summary)
            else:
                summary_text = "(klasör boş)"
            line = f"'{name}' klasöründe {target} bulunamadı — bulunan uzantılar: {summary_text}"
            if not first_line:
                first_line = line
            lines.append(line)
            other_videos = [ext for ext, _count in summary if ext in EXTRA_VIDEO_EXTENSIONS]
            if other_videos and not include_extra:
                hints.append(
                    f"İpucu: '{name}' klasöründe başka video uzantıları var "
                    f"({', '.join(other_videos)}). 'Diğer uzantıları dahil et' anahtarını "
                    "açıp tekrar deneyin.")
            if not include_sub:
                hints.append("İpucu: 'Alt klasörleri tara' anahtarı kapalı; alt klasörlerdeki "
                             "videolar için bu anahtarı açın.")

        message = first_line if len(empty_folders) == 1 else (
            f"{len(empty_folders)} klasörde {target} bulunamadı.")
        detail = "\n".join(lines + [""] + hints).strip() if (len(lines) > 1 or hints) else ""
        self._log("⚠ " + " | ".join(lines + hints), "warn")
        NoticeDialog(self.root, self.theme, "Video bulunamadı", message, detail=detail,
                     tone_name="warn")

    def _remove_job(self, job: Job) -> None:
        if self.manager.is_running:
            self._log("Dönüştürme sürerken liste değiştirilemez.", "warn")
            return
        card = self.cards.pop(job.id, None)
        if card is not None:
            try:
                card.destroy()
            except Exception:
                pass
        if job in self.jobs:
            self.jobs.remove(job)
        self._known_paths.discard(os.path.normcase(job.source_path))
        self._refresh_queue_header()
        self._sync_empty_state()

    def _on_clear_list(self) -> None:
        if self.manager.is_running:
            self._log("Dönüştürme sürerken liste temizlenemez.", "warn")
            return
        if not self.jobs:
            return
        for card in self.cards.values():
            try:
                card.destroy()
            except Exception:
                pass
        self.cards.clear()
        self.jobs.clear()
        self._known_paths.clear()
        self._refresh_queue_header()
        self._sync_empty_state()
        self._log("Kuyruk temizlendi.", "info")

    def _refresh_queue_header(self) -> None:
        count = len(self.jobs)
        total_bytes = sum(job.source_size or 0 for job in self.jobs)
        self.queue_title.configure(text=f"Kuyruk ({count} video)")
        self.queue_info.configure(text=(format_bytes(total_bytes) if count else ""))

    def _sync_empty_state(self) -> None:
        try:
            if self.jobs:
                self.empty_state.grid_remove()
            else:
                self.empty_state.grid()
        except Exception:
            pass

    # ------------------------- seçim ve ayar işleyicileri ------------------------- #

    def _on_pick_files(self) -> None:
        patterns = " ".join(f"*{ext}" for ext in ALL_VIDEO_EXTENSIONS)
        try:
            paths = filedialog.askopenfilenames(
                title="Video dosyaları seç", parent=self.root,
                filetypes=[("Video dosyaları", patterns), ("Tüm dosyalar", "*.*")])
        except Exception as exc:
            self._log(f"Dosya seçici açılamadı: {exc}", "error")
            return
        if paths:
            self.add_paths(list(paths))

    def _on_pick_folder(self) -> None:
        folder = filedialog.askdirectory(title="Video içeren klasörü seç", parent=self.root)
        if folder:
            self.add_paths([folder])

    def _on_pick_exe_folder(self) -> None:
        self.add_paths([str(self.tools.app_dir)])

    def _on_pick_output_dir(self) -> None:
        folder = filedialog.askdirectory(title="Çıktı klasörünü seç", parent=self.root)
        if folder:
            self._custom_output_dir = folder
            self._refresh_output_label()

    def _on_reset_output_dir(self) -> None:
        self._custom_output_dir = ""
        self._refresh_output_label()

    def _refresh_output_label(self) -> None:
        if self._custom_output_dir:
            text = f"Özel klasör: {_short_path(self._custom_output_dir)}"
        else:
            text = DEFAULT_OUTPUT_NOTE
        try:
            self.output_label.configure(text=text)
        except Exception:
            pass

    def _toggle_theme(self) -> None:
        current = str(ctk.get_appearance_mode()).lower()
        new_mode = "Light" if current == "dark" else "Dark"
        ctk.set_appearance_mode(new_mode)
        self.theme.apply()
        self._configure_log_tags()
        self._update_theme_button()
        self._refresh_output_label()
        self._log(f"Tema değiştirildi: {'Açık' if new_mode == 'Light' else 'Koyu'}", "info")

    def _update_theme_button(self) -> None:
        dark = str(ctk.get_appearance_mode()).lower() == "dark"
        try:
            self.theme_btn.configure(text="☀ Açık Tema" if dark else "🌙 Koyu Tema")
        except Exception:
            pass

    def _on_mode_change(self, _value=None) -> None:
        self._refresh_mode_text()
        self._sync_gpu_control_state()

    def _refresh_mode_text(self) -> None:
        mode = MODES.get(self._mode_key(), MODES["retro_grain"])
        try:
            self.mode_desc.configure(text=str(mode.get("description") or ""))
            warning = mode.get("warning")
            self.mode_warn.configure(text=str(warning) if warning else "")
        except Exception:
            pass

    def _mode_key(self) -> str:
        label = self.mode_menu.get()
        for key in MODE_ORDER:
            if str(MODES[key]["label"]) == label:
                return key
        return "retro_grain"

    # ------------------------- GPU anahtarı kilidi (mod bazlı) ------------------------- #

    def _on_gpu_toggle(self, _value=None) -> None:
        """Kullanıcı GPU switch'ine tıkladığında gerçek tercihini kaydeder."""
        try:
            self._gpu_user_pref = bool(self.var_use_gpu.get())
        except Exception:
            pass

    def _gpu_lock_reason(self, mode_key: str) -> str:
        """CPU'ya özel modlarda GPU switch'i altında gösterilecek sebep metni."""
        if mode_key == "retro_grain":
            return ("Bu mod yalnızca CPU (x264 -tune grain) kullanır — "
                    "GPU otomatik kapalı.")
        if mode_key == "lossless":
            return ("Matematiksel kayıpsız mod yalnızca CPU (x264 CRF 0) kullanır — "
                    "GPU otomatik kapalı.")
        return "Sadece kapsayıcı değiştirilir — GPU kullanılmaz."

    def _sync_gpu_control_state(self) -> None:
        """Seçili moda göre GPU switch'ini kilitler / kullanıcı tercihini geri yükler."""
        mode_key = self._mode_key()
        if mode_key in CPU_ONLY_MODES:
            try:
                self.sw_use_gpu.deselect()
                self.sw_use_gpu.configure(state="disabled")
            except Exception:
                pass
            try:
                self.gpu_info_label.configure(text=self._gpu_lock_reason(mode_key))
            except Exception:
                pass
            return
        try:
            if self._gpu_user_pref:
                self.sw_use_gpu.select()
            else:
                self.sw_use_gpu.deselect()
            running = bool(self.manager.is_running)
            self.sw_use_gpu.configure(state="disabled" if running else "normal")
        except Exception:
            pass
        try:
            self.gpu_info_label.configure(text=self._gpu_detect_text)
        except Exception:
            pass

    def _timezone_value(self) -> str:
        label = self.tz_menu.get()
        for name, value in md.TIMEZONE_CHOICES:
            if name == label:
                return value
        return "system"

    def _parallel_value(self) -> int:
        label = self.parallel_menu.get()
        for name, value in PARALLEL_OPTIONS:
            if name == label:
                return value
        return 1

    def _date_source_value(self) -> str:
        label = self.date_source_menu.get()
        for name, value in md.DATE_SOURCE_CHOICES:
            if name == label:
                return value
        return "smart"

    def _rotate_value(self) -> int:
        label = self.rotate_menu.get()
        for name, value in ROTATE_OPTIONS:
            if name == label:
                return value
        return 0

    def _queue_action_value(self) -> str:
        label = self.queue_action_menu.get()
        for name, value in QUEUE_ACTION_OPTIONS:
            if name == label:
                return value
        return "none"

    # ------------------------- GPU algılama + tarih rozetleri ------------------------- #

    def _detect_gpu_async(self, ffmpeg_path: str = "") -> None:
        """GPU kodlayıcıyı arka plan thread'inde algılar ve bilgi satırına yazar."""
        path = ffmpeg_path or self.tools.ffmpeg_path or "ffmpeg"

        def worker() -> None:
            try:
                encoder, label = media_engine.detect_hw_encoder(path)
            except Exception:
                encoder, label = "libx264", "CPU (x264)"

            # Tk'ye yalnızca ana iş parçacığı dokunur: sonuç olay kuyruğuyla iletilir
            self.events.put({"kind": "gpu_detected", "encoder": encoder, "label": label})

        threading.Thread(target=worker, name="mkfix-gpu-detect", daemon=True).start()

    def _handle_gpu_detected(self, encoder: str, label: str) -> None:
        self._hw_encoder = encoder
        self._hw_label = label
        text = (f"Algılanan: {label}" if encoder != "libx264"
                else "GPU bulunamadı — CPU (x264)")
        self._gpu_detect_text = text
        self._sync_gpu_control_state()
        self._log(f"GPU algılama: {text}", "info")

    def _on_date_source_change(self, _value=None) -> None:
        """Tarih kaynağı, saat dilimi veya dosya tarihi anahtarı değişince mevcut kuyruk kartlarının rozetlerini günceller."""
        self._refresh_queue_dates()

    def _update_job_date_hint(self, job: Job, tz, date_source: str,
                              use_file_time: bool) -> None:
        try:
            candidate = md.pick_date(
                job.source_meta or {}, job.source_path, tz,
                use_file_time=use_file_time, date_source=date_source,
                duration_sec=job.duration)
        except Exception:
            candidate = None
        if candidate is None:
            job.source_has_date = False
            job.date_hint = "Tarih Yok"
            job.date_source_tag = ""
        else:
            job.source_has_date = True
            job.date_hint = candidate.local_dt.strftime("%d.%m.%Y %H:%M")
            job.date_source_tag = ("dosya" if candidate.source == md.FILE_TIME_SOURCE_LABEL
                                   else "gömülü")

    def _refresh_queue_dates(self) -> None:
        tz = md.resolve_timezone(self._timezone_value())
        date_source = self._date_source_value()
        use_file_time_setting = bool(self.var_use_file_time.get())
        for job in self.jobs:
            self._update_job_date_hint(job, tz, date_source, use_file_time_setting)
            card = self.cards.get(job.id)
            if card is not None:
                try:
                    card.update_from_job()
                except Exception:
                    pass

    # ------------------------- dönüştürme kontrolü ------------------------- #

    def _collect_settings(self) -> JobSettings:
        mode_key = self._mode_key()
        # CPU'ya özel modlarda (retro_grain, lossless, remux/container) işçiye her zaman
        # use_gpu=False gider; diğerlerinde kullanıcının gerçek GPU tercihi kullanılır.
        use_gpu = False if mode_key in CPU_ONLY_MODES else bool(self._gpu_user_pref)
        return JobSettings(
            mode=mode_key,
            output_dir=self._custom_output_dir,
            timezone=self._timezone_value(),
            parallel=self._parallel_value(),
            transfer_exif=bool(self.var_transfer_exif.get()),
            use_file_time=bool(self.var_use_file_time.get()),
            date_source=self._date_source_value(),
            fix_google_tz=bool(self.var_fix_google_tz.get()),
            keep_file_times=bool(self.var_keep_file_times.get()),
            verify_output=bool(self.var_verify.get()),
            skip_existing=bool(self.var_skip_existing.get()),
            use_gpu=use_gpu,
            rotate=self._rotate_value(),
            audio_level=self._audio_level_value(),
            after_queue=self._queue_action_value(),
            ffmpeg_path=self.tools.ffmpeg_path or "ffmpeg",
            ffprobe_path=self.tools.ffprobe_path or "ffprobe",
            exiftool_path=self.tools.exiftool_path,
        )

    def _on_start(self) -> None:
        if self.manager.is_running:
            return
        if not self.jobs:
            show_notice(self.root, self.theme, "Kuyruk boş",
                        "Önce dönüştürülecek video dosyalarını ekleyin.", tone_name="info")
            return

        statuses = self.tools.detect_all()
        for key, badge in self.tool_badges.items():
            badge.set_status(statuses.get(key))
        if not self.tools.core_ready:
            NoticeDialog(
                self.root, self.theme, "FFmpeg / FFprobe eksik",
                "Dönüştürme için FFmpeg ve FFprobe gereklidir. İnternetten otomatik "
                "indirip kurabilirsiniz (yönetici izni gerekmez).",
                tone_name="danger",
                buttons=[("Vazgeç", "neutral", None),
                         ("Otomatik Kur", "accent", self._open_tools_dialog)])
            return

        self._stop_requested = False
        self._on_audio_preview_stop()
        self._save_settings()
        settings = self._collect_settings()
        self._log("─" * 64)
        self._log(f"Dönüştürme başlatıldı · mod: {MODES[settings.mode]['label']} · "
                  f"paralel: {settings.parallel} · saat dilimi: {self.tz_menu.get()}")
        self._log(
            f"GPU hızlandırma: {'açık (' + self._hw_label + ')' if settings.use_gpu else 'kapalı (CPU)'}"
            f" · döndürme: {settings.rotate}° · ses düzeltme: {self.audio_menu.get()}"
        )
        if not settings.exiftool_path:
            self._log("ExifTool bulunamadı — EXIF / GPS / tarih aktarımı atlanacak.", "warn")
        if not self.manager.start(self.jobs, settings):
            self._log("Dönüştürme başlatılamadı.", "error")
            return

        self._run_started_at = time.time()
        self._set_running(True)
        self.active_bar.set(0)
        self.total_bar.set(0)
        self.active_label.configure(text="Aktif dosya: hazırlanıyor…")
        self.active_detail.configure(text="")
        self.total_label.configure(text="Toplam: %0")
        self.total_detail.configure(text=f"0/{len(self.jobs)} dosya")
        self.control_info.configure(text="Dönüştürme sürüyor…")
        for card in self.cards.values():
            card.update_from_job()

    def _on_stop(self) -> None:
        if not self.manager.is_running:
            return
        self._stop_requested = True
        self.manager.stop()
        self.control_info.configure(text="Durduruluyor…")
        try:
            self.btn_stop.configure(state="disabled")
        except Exception:
            pass

    def _set_running(self, running: bool) -> None:
        state = "disabled" if running else "normal"
        try:
            self.btn_start.configure(state=state)
            self.btn_stop.configure(state="normal" if running else "disabled")
        except Exception:
            pass
        for button in self._add_buttons:
            try:
                button.configure(state=state)
            except Exception:
                pass
        for button in self._preview_buttons:
            button.configure(state=state)
        for widget in (self.mode_menu, self.audio_menu, self.tz_menu, self.parallel_menu,
                       self.date_source_menu, self.rotate_menu, self.queue_action_menu):
            try:
                widget.configure(state=state)
            except Exception:
                pass
        for switch in self._switch_widgets + [self.sw_subfolders, self.sw_extra_exts]:
            try:
                switch.configure(state=state)
            except Exception:
                pass
        for card in self.cards.values():
            try:
                card.set_locked(running)
            except Exception:
                pass
        # GPU switch'i seçili moda göre (kilitli / kullanıcı tercihi) geri senkronize edilir
        self._sync_gpu_control_state()

    # ------------------------- olay döngüsü ------------------------- #

    def _poll_events(self) -> None:
        if self._closing:
            return
        try:
            processed = 0
            while processed < 300:
                try:
                    event = self.events.get_nowait()
                except queue.Empty:
                    break
                self._handle_event(event)
                processed += 1
        except Exception as exc:
            self._log(f"Olay işleme hatası: {exc}", "error")
        try:
            self.root.after(100, self._poll_events)
        except Exception:
            pass

    def _handle_event(self, event: Dict[str, object]) -> None:
        kind = event.get("kind")
        if kind == "log":
            self._log(str(event.get("message") or ""), str(event.get("level") or "info"))
        elif kind == "job_update":
            self._handle_job_update(event)
        elif kind == "finished":
            summary = event.get("summary")
            self._handle_finished(summary if isinstance(summary, dict) else {})
        elif kind == "gpu_detected":
            self._handle_gpu_detected(str(event.get("encoder")), str(event.get("label")))
        elif kind == "audio_preview":
            self.audio_preview_label.configure(text=str(event.get("message") or ""))

    def _find_active_job(self) -> Optional[Job]:
        fallback: Optional[Job] = None
        for job in self.jobs:
            if job.status in ACTIVE_STATUSES:
                if job.status == STATUS_CONVERTING:
                    return job
                if fallback is None:
                    fallback = job
        return fallback

    def _handle_job_update(self, event: Dict[str, object]) -> None:
        job = event.get("job")
        if isinstance(job, Job):
            card = self.cards.get(job.id)
            if card is not None:
                card.update_from_job()

        active_job = self._find_active_job()
        if active_job is not None:
            self.active_label.configure(text=f"Aktif dosya: {active_job.file_name}")
            if active_job.status == STATUS_CONVERTING:
                detail = (f"%{int(active_job.progress * 100)} · "
                          f"hız {format_speed(active_job.speed)} · "
                          f"kalan {format_eta(active_job.eta)}")
            else:
                detail = active_job.message or ""
            self.active_detail.configure(text=detail)
            self.active_bar.set(max(0.0, min(1.0, active_job.progress)))

        overall = float(event.get("overall") or 0.0)
        self.total_bar.set(max(0.0, min(1.0, overall / 100.0)))
        elapsed = float(event.get("elapsed") or 0.0)
        eta = event.get("eta")
        eta_value = float(eta) if isinstance(eta, (int, float)) else None
        done_count = int(event.get("done_count") or 0)
        total_count = int(event.get("total_count") or 0)
        self.total_label.configure(text=f"Toplam: %{overall:.0f}")
        self.total_detail.configure(
            text=(f"{done_count}/{total_count} dosya · geçen {human_elapsed(elapsed)} · "
                  f"kalan {format_eta(eta_value)}"))

    def _handle_finished(self, summary: Dict[str, object]) -> None:
        self._set_running(False)
        self.active_label.configure(text="Aktif dosya: —")
        self.active_detail.configure(text="")
        total = int(summary.get("total", 0) or 0)
        completed = int(summary.get("done", 0) or 0) + int(summary.get("skipped", 0) or 0)
        ratio = completed / total if total else 0.0
        self.active_bar.set(1.0 if total and completed == total else 0.0)
        self.total_bar.set(ratio)
        self.total_label.configure(text=f"Toplam: %{int(ratio * 100)}")

        done = int(summary.get("done", 0) or 0)
        skipped = int(summary.get("skipped", 0) or 0)
        errors = int(summary.get("errors", 0) or 0)
        cancelled = int(summary.get("cancelled", 0) or 0)
        elapsed = human_elapsed(float(summary.get("elapsed", 0) or 0))
        self.control_info.configure(
            text=(f"Bitti · {done} başarılı, {skipped} atlandı, {errors} hatalı, "
                  f"{cancelled} iptal · {elapsed}"))

        error_lines = [f"{job.file_name}: {job.error}" for job in self.jobs
                       if job.status == STATUS_ERROR and job.error]
        SummaryDialog(self.root, self.theme, summary, error_lines=error_lines or None,
                      on_open_output=self._on_open_output)

        # ---- Kuyruk bitince isteğe bağlı aksiyon ---- #
        # Kullanıcı "Durdur" ile iptal ettiyse aksiyon ASLA çalıştırılmaz.
        action = self._queue_action_value()
        if action != "none" and not self._stop_requested and cancelled == 0:
            self.root.after(350, lambda: self._run_after_queue_action(action))

    # ------------------------- dosya işlemleri ------------------------- #

    def _first_output_dir(self) -> str:
        """Var olan ilk çıktı klasörünü döndürür (yoksa boş metin)."""
        candidates: List[str] = []
        if self._custom_output_dir:
            candidates.append(self._custom_output_dir)
        for job in self.jobs:
            if job.output_path:
                candidates.append(os.path.dirname(job.output_path))
            candidates.append(default_output_root(job.base_dir))
        seen = set()
        for path in candidates:
            if not path:
                continue
            key = os.path.normcase(os.path.abspath(path))
            if key in seen:
                continue
            seen.add(key)
            if os.path.isdir(path):
                return path
        return ""

    def _on_open_output(self) -> None:
        path = self._first_output_dir()
        if path:
            self._open_folder(path)
            return
        show_notice(self.root, self.theme, "Çıktı klasörü bulunamadı",
                    "Henüz bir çıktı klasörü oluşturulmadı. Önce dönüştürme yapın.",
                    tone_name="info")

    # ------------------------- kuyruk bitince aksiyonlar ------------------------- #

    def _run_after_queue_action(self, action: str) -> None:
        if self._closing or action == "none":
            return
        self._log(f"Kuyruk bitince aksiyon: {action}")
        if action == "beep":
            self._play_beep()
        elif action == "open_dir":
            path = self._first_output_dir()
            if path:
                self._open_folder(path)
            else:
                self._log("Çıktı klasörü bulunamadı; açma aksiyonu atlandı.", "warn")
        elif action == "sleep":
            self._enter_sleep()
        elif action == "shutdown":
            self._prompt_shutdown()

    def _play_beep(self) -> None:
        try:
            import winsound
            winsound.MessageBeep(winsound.MB_ICONASTERISK)
        except Exception:
            try:
                self.root.bell()
            except Exception:
                pass

    def _enter_sleep(self) -> None:
        if sys.platform != "win32":
            self._log("Uyku modu yalnızca Windows'ta desteklenir.", "warn")
            return
        try:
            import ctypes
            ctypes.windll.powrprof.SetSuspendState(0, 1, 0)
            self._log("Bilgisayar uyku moduna alınıyor.", "info")
        except Exception as exc:
            self._log(f"Uyku moduna alınamadı: {exc}", "error")

    def _prompt_shutdown(self) -> None:
        if sys.platform != "win32":
            self._log("Bilgisayarı kapatma yalnızca Windows'ta desteklenir.", "warn")
            return
        try:
            media_engine.run_hidden(["shutdown", "/s", "/t", "60"], timeout=15)
        except Exception as exc:
            self._log(f"Kapatma komutu çalıştırılamadı: {exc}", "error")
            return
        self._log("Bilgisayar 60 saniye içinde kapatılacak (iptal: 'İptal Et').", "warn")

        def cancel_shutdown():
            try:
                media_engine.run_hidden(["shutdown", "/a"], timeout=15)
                self._log("Kapatma iptal edildi.", "ok")
            except Exception as exc:
                self._log(f"Kapatma iptal edilemedi: {exc}", "error")
            return None

        NoticeDialog(
            self.root, self.theme, "Bilgisayar kapatılıyor",
            "Kuyruk tamamlandı. Bilgisayar 60 saniye içinde kapatılacak.",
            detail="Kapatmayı iptal etmek için 'İptal Et' butonuna basın.",
            tone_name="warn",
            buttons=[("İptal Et", "danger", cancel_shutdown),
                     ("Kapat", "neutral", None)])

    def _open_folder(self, path: str) -> None:
        try:
            if sys.platform == "win32":
                os.startfile(path)  # type: ignore[attr-defined]
            else:
                subprocess.Popen(["xdg-open", path])
        except Exception as exc:
            self._log(f"Klasör açılamadı: {exc}", "error")

    def _reveal_job(self, job: Job) -> None:
        target = job.output_path
        if not target or not os.path.isfile(target):
            show_notice(self.root, self.theme, "Çıktı bulunamadı",
                        "Bu dosyanın çıktısı henüz oluşturulmadı.", tone_name="warn")
            return
        try:
            if sys.platform == "win32":
                subprocess.Popen(["explorer.exe", "/select,", os.path.normpath(target)])
            else:
                self._open_folder(os.path.dirname(target))
        except Exception as exc:
            self._log(f"Dosya gösterilemedi: {exc}", "error")

    def _open_inspector(self, job: Job) -> None:
        try:
            if self._inspector is not None and self._inspector.winfo_exists():
                self._inspector.close()
        except Exception:
            pass
        self._inspector = InspectorWindow(self.root, self.theme, job, self.tools,
                                          tz_value=self._timezone_value())

    # ------------------------- günlük ------------------------- #

    def _log(self, message: str, level: str = "info") -> None:
        if message is None:
            return
        text = str(message)
        if not text:
            return
        if level not in ("info", "ok", "warn", "error"):
            level = "info"
        try:
            line = f"[{time.strftime('%H:%M:%S')}] {text}"
            self._log_lines.append(line)
            if len(self._log_lines) > 5000:
                del self._log_lines[:1000]
            self.log_box.configure(state="normal")
            self.log_box.insert("end", line + "\n", level)
            self.log_box.see("end")
            self.log_box.configure(state="disabled")
        except Exception:
            pass

    def _on_copy_log(self) -> None:
        text = "\n".join(self._log_lines)
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(text)
            self.root.update_idletasks()
            self.control_info.configure(text="İşlem günlüğü panoya kopyalandı.")
        except Exception as exc:
            self._log(f"Panoya kopyalanamadı: {exc}", "error")

    def _on_clear_log(self) -> None:
        self._log_lines.clear()
        try:
            self.log_box.configure(state="normal")
            self.log_box.delete("1.0", "end")
            self.log_box.configure(state="disabled")
        except Exception:
            pass

    def _on_save_report(self) -> None:
        default_name = time.strftime("MiniKameraMP4Fixer_rapor_%Y%m%d_%H%M%S.txt")
        try:
            path = filedialog.asksaveasfilename(
                title="Rapor kaydet", parent=self.root, defaultextension=".txt",
                initialfile=default_name, filetypes=[("Metin dosyası", "*.txt")])
        except Exception as exc:
            self._log(f"Kaydetme penceresi açılamadı: {exc}", "error")
            return
        if not path:
            return
        lines: List[str] = [
            f"{APP_TITLE} v{APP_VERSION} — İşlem Raporu",
            f"Tarih: {time.strftime('%d.%m.%Y %H:%M:%S')}",
            "",
            "Araçlar:",
        ]
        for key in ("ffmpeg", "ffprobe", "exiftool"):
            status = self.tools.status.get(key)
            if status and status.ok:
                lines.append(f"  - {TOOL_NAMES.get(key, key)}: {status.version} ({status.path})")
            else:
                lines.append(f"  - {TOOL_NAMES.get(key, key)}: EKSİK")
        lines += [
            "",
            f"Dönüştürme modu: {self.mode_menu.get()}",
            f"Ses düzeltme: {self.audio_menu.get()}",
            f"Saat dilimi: {self.tz_menu.get()}",
            f"Çıktı klasörü: {self._custom_output_dir or 'Varsayılan (MP4_Duzeltildi)'}",
            "",
            "Kuyruk:",
        ]
        for job in self.jobs:
            lines.append(f"  - {job.source_path}")
            lines.append(f"      çıktı: {job.output_path or '-'} | durum: {job.status} "
                         f"| exif: {job.exif_badge or '-'}")
            if job.error:
                lines.append(f"      hata: {job.error}")
            if job.verify_result is not None:
                for item in job.verify_result.items:
                    lines.append(f"      doğrulama [{item.status}] {item.label}: {item.detail}")
        lines.append("")
        lines.append("Günlük:")
        lines.extend(self._log_lines)
        try:
            with open(path, "w", encoding="utf-8") as handle:
                handle.write("\n".join(lines))
            self.control_info.configure(text="Rapor kaydedildi.")
            self._log(f"Rapor kaydedildi: {path}", "ok")
        except OSError as exc:
            self._log(f"Rapor kaydedilemedi: {exc}", "error")

    def _toggle_log(self) -> None:
        self._log_visible = not self._log_visible
        try:
            if self._log_visible:
                self.log_frame.grid()
                self.btn_log_toggle.configure(text="📝  İşlem Günlüğü ▾")
            else:
                self.log_frame.grid_remove()
                self.btn_log_toggle.configure(text="📝  İşlem Günlüğü ▸")
        except Exception:
            pass

    # ------------------------- kapanış ------------------------- #

    def _on_close(self) -> None:
        if self.manager.is_running:
            NoticeDialog(
                self.root, self.theme, "İşlem sürüyor",
                "Dönüştürme devam ediyor. Çıkmak istediğinizden emin misiniz? "
                "Aktif işlemler iptal edilecek ve yarım dosyalar silinecek.",
                tone_name="warn",
                buttons=[("Vazgeç", "neutral", None),
                         ("Yine de Çık", "danger", self._force_close)])
            return
        self._force_close()

    def _force_close(self) -> None:
        if self._closing:
            return
        self._closing = True
        self._save_settings()
        self.audio_preview.close()
        try:
            self.manager.stop()
        except Exception:
            pass
        # İşçiler FFmpeg'i kapatıp yarım .tmp.mp4 dosyalarını silsin; pencere bu
        # sırada gizlenir, en fazla 10 sn beklenir.
        if self.manager.is_running:
            try:
                self.root.withdraw()
                self.root.update_idletasks()
            except Exception:
                pass
            self.manager.wait_stopped(10.0)
        try:
            self.root.destroy()
        except Exception:
            pass

    # ------------------------- ses düzeltme ------------------------- #

    def _audio_level_value(self) -> str:
        label = self.audio_menu.get()
        for name, value in AUDIO_LEVEL_CHOICES:
            if name == label:
                return value
        return "off"

    def _on_audio_level_change(self, _value=None) -> None:
        self.audio_desc.configure(text=AUDIO_LEVEL_DESCRIPTIONS[self._audio_level_value()])

    def _on_audio_preview(self, fixed: bool) -> None:
        """İlk videonun sesinden 10 sn'lik örneği orijinal / düzeltilmiş çalar."""
        if self.manager.is_running:
            return
        if not self.jobs:
            self.audio_preview_label.configure(text="Dinlemek için önce kuyruğa video ekleyin.")
            return
        level = self._audio_level_value() if fixed else "off"
        if fixed and level == "off":
            self.audio_preview_label.configure(
                text="Düzeltilmiş sesi dinlemek için Hafif veya Güçlü seçin.")
            return
        self.audio_preview.play(self.jobs[0].source_path, level,
                                self.tools.ffmpeg_path or "ffmpeg",
                                self.tools.ffprobe_path or "ffprobe")

    def _on_audio_preview_stop(self) -> None:
        self.audio_preview.stop()

    # ------------------------- ayarların saklanması ------------------------- #

    def _saved_menus(self) -> Dict[str, Tuple[ctk.CTkOptionMenu, List[Tuple[str, object]]]]:
        # "Kuyruk bitince" bilerek saklanmaz: unutulan bir "Bilgisayarı kapat"
        # seçimi sonraki açılışta sürpriz olmasın.
        return {
            "mode": (self.mode_menu, [(str(MODES[k]["label"]), k) for k in MODE_ORDER]),
            "audio_level": (self.audio_menu, list(AUDIO_LEVEL_CHOICES)),
            "timezone": (self.tz_menu, list(md.TIMEZONE_CHOICES)),
            "date_source": (self.date_source_menu, list(md.DATE_SOURCE_CHOICES)),
            "rotate": (self.rotate_menu, list(ROTATE_OPTIONS)),
            "parallel": (self.parallel_menu, list(PARALLEL_OPTIONS)),
        }

    def _saved_switches(self) -> Dict[str, tk.BooleanVar]:
        return {
            "transfer_exif": self.var_transfer_exif,
            "use_file_time": self.var_use_file_time,
            "fix_google_tz": self.var_fix_google_tz,
            "keep_file_times": self.var_keep_file_times,
            "verify_output": self.var_verify,
            "skip_existing": self.var_skip_existing,
            "subfolders": self.var_subfolders,
            "extra_extensions": self.var_extra_exts,
        }

    def _save_settings(self) -> None:
        values: Dict[str, object] = {
            "use_gpu": bool(self._gpu_user_pref),
            "output_dir": self._custom_output_dir,
            "theme": str(ctk.get_appearance_mode()).lower(),
        }
        for key, (menu, options) in self._saved_menus().items():
            values[key] = next((v for label, v in options if label == menu.get()), None)
        for key, var in self._saved_switches().items():
            values[key] = bool(var.get())
        settings_store.save_settings(values)

    def _restore_settings(self) -> None:
        """Son kullanılan ayarları yükler; tanınmayan değerler yok sayılır."""
        saved = settings_store.load_settings()
        if not saved:
            return
        for key, (menu, options) in self._saved_menus().items():
            for label, value in options:
                if key in saved and saved[key] == value:
                    menu.set(label)
        for key, var in self._saved_switches().items():
            if isinstance(saved.get(key), bool):
                var.set(saved[key])
        if isinstance(saved.get("use_gpu"), bool):
            self._gpu_user_pref = saved["use_gpu"]
        output_dir = saved.get("output_dir")
        if isinstance(output_dir, str) and output_dir:
            if os.path.isdir(output_dir):
                self._custom_output_dir = output_dir
            else:
                self._log(f"Kayıtlı çıktı klasörü bulunamadı, varsayılan kullanılıyor: "
                          f"{output_dir}", "warn")
        if saved.get("theme") == "light":
            ctk.set_appearance_mode("Light")
            self.theme.apply()
            self._configure_log_tags()
            self._update_theme_button()
        self._refresh_mode_text()
        self._sync_gpu_control_state()
        self._refresh_output_label()
        self._on_audio_level_change()


def _short_path(path: str, limit: int = 58) -> str:
    if len(path) <= limit:
        return path
    keep = max(10, (limit - 1) // 2)
    return path[:keep] + "…" + path[-keep:]


def run_app(initial_paths: Optional[List[str]] = None) -> int:
    """Uygulamayı başlatır (main.py tarafından çağrılır)."""
    ctk.set_appearance_mode("dark")
    ctk.set_default_color_theme("blue")
    root = ctk.CTk()
    App(root, initial_paths or [])
    root.mainloop()
    return 0