"""Mini Kamera MP4 Dönüştürücü — giriş noktası.

* `multiprocessing.freeze_support()` çağrılır (PyInstaller --onefile için).
* EXE üzerine sürüklenen dosya/klasör yolları `sys.argv` üzerinden alınır.
"""

from __future__ import annotations

import multiprocessing
import os
import sys


def _prepare_frozen_paths() -> None:
    """PyInstaller --onefile ortamında paketlenmiş modül yolunu ayarlar."""
    if getattr(sys, "frozen", False):
        base = getattr(sys, "_MEIPASS", None)
        if base and base not in sys.path:
            sys.path.insert(0, base)
        # EXE'nin yanındaki tools klasörünü DLL/araç araması için ekle
        app_dir = os.path.dirname(os.path.abspath(sys.executable))
        if app_dir not in sys.path:
            sys.path.append(app_dir)


def main() -> int:
    """Uygulamayı başlatır; EXE üzerine bırakılan yolları iletir."""
    multiprocessing.freeze_support()
    _prepare_frozen_paths()

    initial_paths = []
    for arg in sys.argv[1:]:
        value = str(arg).strip().strip('"')
        if value and not value.startswith("-"):
            initial_paths.append(value)

    try:
        from ui.app import run_app
    except Exception as exc:  # arayüz yüklenemezse kullanıcıya bilgi ver
        try:
            import tkinter.messagebox as messagebox
            messagebox.showerror(
                "Mini Kamera MP4 Dönüştürücü",
                "Arayüz başlatılamadı.\n\nHata: " + str(exc),
            )
        except Exception:
            pass
        return 1

    return run_app(initial_paths)


if __name__ == "__main__":
    sys.exit(main())
