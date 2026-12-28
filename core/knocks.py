"""Takırtı temizleme: kameraya dokunma / çarpma seslerini bulur ve o anları kısar.

Mini kameralarda takırtı, 3-20 ms süren ve 1-8 kHz'i tam şiddetle dolduran bir
patlamadır. Tık filtreleri bu uzunluğu onaramaz; sürekli bir sınırlayıcı da konuşmayı
boğar. Bu yüzden önce patlamaların yeri bulunur, sonra yalnızca o anlarda orta ve tiz
bantlar kısılır (konuşmanın ana gövdesi olan kalın bant kısılmaz).

Android'deki KnockRepair.kt ile birebir aynı kurallar.
"""

from __future__ import annotations

import array
import math
import sys
import wave
from typing import List, Sequence, Tuple

SCAN_RATE = 16000
FRAME = 32                 # 2 ms
SCAN_FILTER = "highpass=f=2500,highpass=f=2500,aresample=16000,aformat=channel_layouts=mono"

_THRESHOLD_DB = 18.0       # çevresindeki sesten en az bu kadar güçlü olmalı
_MIN_LEVEL_DB = -36.0      # bundan zayıf patlamalar duyulmaz
_MAX_FRAMES = 12           # daha uzun olaylar "s", "ş" gibi konuşma sesleridir
_GAP = 2                   # bu kadar kısa ara aynı olaya sayılır
_BLOCK = 25                # çevre seviyesi 50 ms'de bir güncellenir
_REACH = 75                # çevre: önceki ve sonraki 150 ms

GAIN_RATE = 4000
_RAMP = 6                  # kısılmaya giriş / çıkış (1,5 ms)
_GAIN_TAIL_SECONDS = 5
_DUCK_MID_DB = -20
_DUCK_HIGH_DB = -35

Knock = Tuple[int, int]    # (ilk kare, son kare + 1)


def frame_levels(pcm: bytes) -> List[float]:
    """16 bit mono PCM'in 2 ms'lik karelerinin seviyesi (dB)."""
    samples = array.array("h")
    samples.frombytes(pcm[:len(pcm) // (2 * FRAME) * (2 * FRAME)])
    if sys.byteorder == "big":
        samples.byteswap()
    scale = FRAME * 32768.0 * 32768.0
    levels = []
    for start in range(0, len(samples), FRAME):
        power = sum(v * v for v in samples[start:start + FRAME])
        levels.append(10 * math.log10(power / scale + 1e-10))
    return levels


def find_knocks(levels: Sequence[float]) -> List[Knock]:
    """Kare seviyelerinden takırtıların yerini bulur."""
    count = len(levels)
    loud = []
    for block in range(0, count, _BLOCK):
        around = sorted(levels[max(0, block - _REACH):block + _BLOCK + _REACH])
        limit = max(_MIN_LEVEL_DB, around[len(around) // 2] + _THRESHOLD_DB)
        loud.extend(level > limit for level in levels[block:block + _BLOCK])
    knocks: List[Knock] = []
    index = 0
    while index < count:
        if not loud[index]:
            index += 1
            continue
        end = index + 1
        while any(loud[end:end + _GAP + 1]):
            end += 1
        if end - index <= _MAX_FRAMES:
            first, last = max(0, index - 1), min(count, end + 1)
            if knocks and first <= knocks[-1][1]:
                first = knocks.pop()[0]
            knocks.append((first, last))
        index = end
    return knocks


def write_gain(path: str, knocks: Sequence[Knock], total_frames: int, start: float = 0.0) -> None:
    """Takırtıda 1, diğer anlarda 0 olan kısma eğrisini WAV olarak yazar."""
    step = GAIN_RATE * FRAME // SCAN_RATE
    shift = int(start * GAIN_RATE)
    length = max(0, total_frames * step - shift) + _GAIN_TAIL_SECONDS * GAIN_RATE
    curve = array.array("h", bytes(2 * length))
    for first, last in knocks:
        low, high = first * step - shift, last * step - shift
        for i in range(max(0, low - _RAMP), min(length, high + _RAMP)):
            distance = max(low - i, i - high + 1, 0)
            curve[i] = max(curve[i], 32767 * (_RAMP - distance) // _RAMP)
    if sys.byteorder == "big":
        curve.byteswap()
    with wave.open(path, "wb") as out:
        out.setnchannels(1)
        out.setsampwidth(2)
        out.setframerate(GAIN_RATE)
        out.writeframes(curve.tobytes())


def escape_filter_path(path: str) -> str:
    """Dosya yolunu FFmpeg filtre grafiğinde kullanılacak biçime getirir."""
    text = path.replace("\\", "/")
    for char in "':":
        text = text.replace(char, "\\" + char)
    return "".join("\\" + c if c in "\\'[],;" else c for c in text)


def repair_filter(gain_path: str) -> str:
    """Kısma eğrisini orta ve tiz bantlara uygulayan filtre."""
    mid = 1 - 10 ** (_DUCK_MID_DB / 20)
    high = 1 - 10 ** (_DUCK_HIGH_DB / 20)
    return (f"aresample=48000,acrossover=split=900 2500:order=4th[kl][km][kh];"
            f"amovie={escape_filter_path(gain_path)},aresample=48000,asplit[g1][g2];"
            f"[km]asplit[km1][km2];[kh]asplit[kh1][kh2];"
            f"[km2][g1]amultiply,volume=-{mid:.4f}[kmx];[kh2][g2]amultiply,volume=-{high:.4f}[khx];"
            "[kl][km1][kmx][kh1][khx]amix=inputs=5:normalize=0:duration=first")
