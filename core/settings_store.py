"""Kullanıcı tercihlerinin (ayar paneli) açılışlar arasında saklanması.

Dosya: %LOCALAPPDATA%\\MiniKameraMP4Fixer\\settings.json — okunamaz veya bozuksa
sessizce varsayılanlara dönülür; ayar dosyası uygulamayı asla durdurmaz.
"""

from __future__ import annotations

import json
import os
import tempfile
from typing import Dict

APP_DATA_DIR = "MiniKameraMP4Fixer"
SETTINGS_FILE = "settings.json"


def settings_path() -> str:
    base = os.environ.get("LOCALAPPDATA") or tempfile.gettempdir()
    return os.path.join(base, APP_DATA_DIR, SETTINGS_FILE)


def load_settings(path: str = "") -> Dict[str, object]:
    """Kayıtlı ayarları döndürür; dosya yoksa veya bozuksa boş sözlük."""
    try:
        with open(path or settings_path(), "r", encoding="utf-8") as handle:
            data = json.load(handle)
    except (OSError, ValueError):
        return {}
    return data if isinstance(data, dict) else {}


def save_settings(values: Dict[str, object], path: str = "") -> bool:
    """Ayarları geçici dosya üzerinden yazar (yarım kalan yazma eskisini bozmaz)."""
    target = path or settings_path()
    temporary = target + ".tmp"
    try:
        os.makedirs(os.path.dirname(target), exist_ok=True)
        with open(temporary, "w", encoding="utf-8") as handle:
            json.dump(values, handle, ensure_ascii=False, indent=2)
        os.replace(temporary, target)
        return True
    except (OSError, TypeError, ValueError):
        return False
