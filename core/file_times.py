"""Windows dosya sistemi tarihleri (Oluşturma / Değiştirme / Erişim).

Kaynak videonun Windows üzerindeki oluşturma zamanı Python'un standart
`os.stat` çağrısındaki `st_ctime` alanında bulunur (Windows'ta ctime =
oluşturma zamanı). Bu modül Win32 `SetFileTime` API'si ile çıktı dosyasına
birebir aynı üç zaman damgasını yazar; API başarısız olursa `os.utime` ile
erişim/değiştirme zamanları yine de uygulanır.
"""

from __future__ import annotations

import ctypes
import os
import sys

__all__ = [
    "FileTimes",
    "read_times",
    "write_times",
    "copy_times",
]

# Windows sabitleri
_FILE_WRITE_ATTRIBUTES = 0x0100
_FILE_SHARE_READ = 0x00000001
_FILE_SHARE_WRITE = 0x00000002
_FILE_SHARE_DELETE = 0x00000004
_OPEN_EXISTING = 3
_FILE_ATTRIBUTE_NORMAL = 0x80
_INVALID_HANDLE_VALUE = ctypes.c_void_p(-1).value

# UNIX epoch (1970-01-01) ile Windows FILETIME epoch (1601-01-01) arasındaki
# 100 nanosaniyelik birim farkı.
_EPOCH_DIFF_100NS = 116444736000000000


class _FILETIME(ctypes.Structure):
    _fields_ = [("dwLowDateTime", ctypes.c_uint32),
                ("dwHighDateTime", ctypes.c_uint32)]


class FileTimes:
    """Bir dosyanın üç zaman damgasını (saniye, float) tutar."""

    __slots__ = ("created", "modified", "accessed")

    def __init__(self, created: float, modified: float, accessed: float):
        self.created = created
        self.modified = modified
        self.accessed = accessed

    def as_tuple(self):
        """(created, modified, accessed)"""
        return (self.created, self.modified, self.accessed)

    def __repr__(self):  # pragma: no cover - hata ayıklama kolaylığı
        return (f"FileTimes(created={self.created!r}, modified={self.modified!r}, "
                f"accessed={self.accessed!r})")


def read_times(path: str) -> FileTimes:
    """Dosyanın oluşturma / değiştirme / erişim zamanlarını okur."""
    st = os.stat(path)
    # POSIX'te st_ctime metadata değişikliği olduğundan oluşturma zamanı
    # olarak st_birthtime (varsa) ya da değiştirme zamanı kullanılır.
    if sys.platform == "win32":
        created = st.st_ctime
    else:
        created = getattr(st, "st_birthtime", st.st_mtime)
    return FileTimes(created, st.st_mtime, st.st_atime)


def _to_filetime(ts: float) -> _FILETIME:
    value = int(round(ts * 10_000_000)) + _EPOCH_DIFF_100NS
    if value < 0:
        value = 0
    return _FILETIME(value & 0xFFFFFFFF, (value >> 32) & 0xFFFFFFFF)


def _apply_win32(path: str, times: FileTimes) -> bool:
    """Win32 SetFileTime ile üç zamanı da yazar. Başarılıysa True döner."""
    if sys.platform != "win32":
        return False
    try:
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        create_file = kernel32.CreateFileW
        create_file.argtypes = [
            ctypes.c_wchar_p, ctypes.c_uint32, ctypes.c_uint32,
            ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint32,
            ctypes.c_void_p,
        ]
        create_file.restype = ctypes.c_void_p
        set_file_time = kernel32.SetFileTime
        set_file_time.argtypes = [
            ctypes.c_void_p, ctypes.POINTER(_FILETIME),
            ctypes.POINTER(_FILETIME), ctypes.POINTER(_FILETIME),
        ]
        set_file_time.restype = ctypes.c_int
        close_handle = kernel32.CloseHandle
        close_handle.argtypes = [ctypes.c_void_p]
        close_handle.restype = ctypes.c_int

        handle = create_file(
            path,
            _FILE_WRITE_ATTRIBUTES,
            _FILE_SHARE_READ | _FILE_SHARE_WRITE | _FILE_SHARE_DELETE,
            None,
            _OPEN_EXISTING,
            _FILE_ATTRIBUTE_NORMAL,
            None,
        )
        if handle is None or handle == _INVALID_HANDLE_VALUE:
            return False
        try:
            c = _to_filetime(times.created)
            a = _to_filetime(times.accessed)
            m = _to_filetime(times.modified)
            ok = set_file_time(handle, ctypes.byref(c), ctypes.byref(a), ctypes.byref(m))
            return bool(ok)
        finally:
            close_handle(handle)
    except Exception:
        return False


def write_times(path: str, times: FileTimes) -> bool:
    """Verilen zaman damgalarını dosyaya uygular.

    Önce Win32 `SetFileTime` denenir (oluşturma zamanı dahil üçü de yazılır),
    olmazsa `os.utime` ile erişim/değiştirme zamanları yazılır.
    Dönüş: Win32 yolu başarılı olduysa True, yalnızca os.utime uygulandıysa False.
    """
    if _apply_win32(path, times):
        return True
    try:
        os.utime(path, (times.accessed, times.modified))
    except OSError:
        pass
    return False


def copy_times(source: str, target: str) -> FileTimes | None:
    """Kaynak dosyanın üç zaman damgasını hedefe kopyalar.

    Kaynak okunamazsa None döner.
    """
    try:
        times = read_times(source)
    except OSError:
        return None
    write_times(target, times)
    return times
