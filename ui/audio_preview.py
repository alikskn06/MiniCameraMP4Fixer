"""Ses düzeltmeyi dönüştürmeden önce kısa bir örnekle dinleme (önce / sonra)."""

from __future__ import annotations

import os
import queue
import shutil
import tempfile
import threading
from typing import Dict, List, Tuple

from core import knocks, media_engine

PREVIEW_SECONDS = 10.0


class AudioPreview:
    """Örneği arka planda hazırlar, `winsound` ile çalar.

    Durum metinleri "audio_preview" olayı olarak arayüzün olay kuyruğuna yazılır;
    bu sınıf Tk'ye hiç dokunmaz.
    """

    def __init__(self, events: "queue.Queue[Dict[str, object]]"):
        self._events = events
        self._lock = threading.Lock()
        self._request = 0
        self._active = False
        self._dir = ""
        self._noise: Dict[str, object] = {}
        self._knocks: Dict[str, Tuple[List[knocks.Knock], int]] = {}

    def play(self, path: str, level: str, ffmpeg: str, ffprobe: str) -> None:
        with self._lock:
            self._request += 1
            request = self._request
            self._active = True
        self._silence()
        self._say("Ses örneği hazırlanıyor…")
        threading.Thread(target=self._prepare, name="mkfix-audio-preview", daemon=True,
                         args=(request, path, level, ffmpeg, ffprobe)).start()

    def stop(self) -> None:
        with self._lock:
            self._request += 1
            active, self._active = self._active, False
        self._silence()
        if active:
            self._say("Dinleme durduruldu.")

    def close(self) -> None:
        self.stop()
        if self._dir:
            shutil.rmtree(self._dir, ignore_errors=True)

    # ------------------------- iç yardımcılar ------------------------- #

    def _say(self, message: str) -> None:
        self._events.put({"kind": "audio_preview", "message": message})

    def _say_for(self, request: int, message: str) -> None:
        """Yalnızca hâlâ geçerli isteğin iletisini yazar; eskisi yenisini ezmesin."""
        with self._lock:
            if request == self._request:
                self._say(message)

    @staticmethod
    def _silence() -> None:
        try:
            import winsound
            winsound.PlaySound(None, winsound.SND_PURGE)
        except Exception:
            pass

    def _prepare(self, request: int, path: str, level: str, ffmpeg: str,
                 ffprobe: str) -> None:
        try:
            info = media_engine.analyze_media(path, ffprobe)
            if not info.has_audio:
                self._say_for(request, "Bu videoda ses yok.")
                return
            noise = None
            if level != "off":
                if path not in self._noise:
                    self._noise[path] = media_engine.measure_noise(path, ffmpeg)
                noise = self._noise[path]
                if path not in self._knocks:
                    self._knocks[path] = media_engine.scan_knocks(path, ffmpeg)
            # Uzun videolarda açılıştaki tutma sesini atlamak için biraz içeriden başla
            start = max(0.0, min(info.duration * 0.2, info.duration - PREVIEW_SECONDS))
            with self._lock:
                if not self._dir:
                    self._dir = tempfile.mkdtemp(prefix="mkfix_ses_")
            target = os.path.join(self._dir, f"{request}.wav")
            gain = ""
            found, frames = self._knocks[path] if level != "off" else ([], 0)
            if found:
                gain = os.path.join(self._dir, f"{request}_takirti.wav")
                knocks.write_gain(gain, found, frames, start)
            proc = media_engine.run_hidden(media_engine.build_audio_preview_command(
                path, target, level, noise, start, PREVIEW_SECONDS, ffmpeg, gain), timeout=120)
            if proc.returncode != 0 or not os.path.isfile(target):
                detail = media_engine.decode_bytes(proc.stderr).strip().splitlines()
                raise RuntimeError(detail[-1] if detail else "FFmpeg hatası")
            with self._lock:
                if request != self._request:
                    return  # bu arada durduruldu veya yeni örnek istendi
                import winsound
                winsound.PlaySound(target, winsound.SND_FILENAME | winsound.SND_ASYNC)
            label = "orijinal ses" if level == "off" else "düzeltilmiş ses"
            self._say_for(request, f"Çalıyor: {label} — {os.path.basename(path)}")
        except Exception as exc:
            self._say_for(request, f"Ses örneği çalınamadı: {exc}")
