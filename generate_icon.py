"""Mini Kamera MP4 Dönüştürücü için modern uygulama ikonu üretir.

Çıktı: proje kökünde `app_icon.ico` (16, 24, 32, 48, 64, 128, 256 px).
Kullanım: python generate_icon.py
"""

from __future__ import annotations

import os

from PIL import Image, ImageDraw, ImageFilter, ImageFont

BASE = 1024  # yüksek çözünürlükte çiz, sonra ICO boyutlarına küçült


def _diagonal_gradient(size: int, c1, c2) -> Image.Image:
    """Sol üstten sağ alta yumuşak renk geçişi üretir."""
    small = 64
    grad = Image.new("RGB", (small, small))
    px = grad.load()
    for y in range(small):
        for x in range(small):
            t = (x + y) / (2.0 * (small - 1))
            px[x, y] = (
                int(c1[0] + (c2[0] - c1[0]) * t),
                int(c1[1] + (c2[1] - c1[1]) * t),
                int(c1[2] + (c2[2] - c1[2]) * t),
            )
    return grad.resize((size, size), Image.BICUBIC).convert("RGBA")


def _rounded_mask(size: int, radius: int) -> Image.Image:
    mask = Image.new("L", (size, size), 0)
    d = ImageDraw.Draw(mask)
    d.rounded_rectangle((0, 0, size - 1, size - 1), radius=radius, fill=255)
    return mask


def _load_font(px: int) -> ImageFont.FreeTypeFont | ImageFont.ImageFont:
    for name in ("arialbd.ttf", "segoeuib.ttf", "Arial Bold.ttf", "segoeui.ttf"):
        for folder in (os.path.join(os.environ.get("WINDIR", r"C:\Windows"), "Fonts"), ""):
            path = os.path.join(folder, name) if folder else name
            try:
                return ImageFont.truetype(path, px)
            except Exception:
                continue
    return ImageFont.load_default()


def build_icon() -> Image.Image:
    # 1) Yuvarlatılmış koyu slate zemin + mavi-turkuaz geçiş
    bg = _diagonal_gradient(BASE, (37, 99, 235), (34, 211, 238))
    icon = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    icon.paste(bg, (0, 0), _rounded_mask(BASE, 216))

    # 2) İç koyu panel (cam efekti)
    panel = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    pd = ImageDraw.Draw(panel)
    pd.rounded_rectangle((86, 86, BASE - 86, BASE - 86), radius=170, fill=(15, 23, 42, 62))
    pd.rounded_rectangle((86, 86, BASE - 86, BASE - 86), radius=170, outline=(255, 255, 255, 110), width=10)
    icon = Image.alpha_composite(icon, panel)

    # 3) Film şeridi delikleri (sol ve sağ kenarlar)
    holes = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    hd = ImageDraw.Draw(holes)
    hole_w, hole_h, gap = 74, 104, 46
    total = 5 * hole_h + 4 * gap
    y0 = (BASE - total) // 2
    for i in range(5):
        y = y0 + i * (hole_h + gap)
        for x in (150, BASE - 150 - hole_w):
            hd.rounded_rectangle((x, y, x + hole_w, y + hole_h), radius=26, fill=(255, 255, 255, 215))
    icon = Image.alpha_composite(icon, holes)

    # 4) Oynat üçgeni (beyaz, hafif gölgeli)
    shadow = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    sd = ImageDraw.Draw(shadow)
    tri = [(398, 330), (398, 694), (688, 512)]
    sd.polygon(tri, fill=(0, 0, 0, 120))
    shadow = shadow.filter(ImageFilter.GaussianBlur(18))
    icon = Image.alpha_composite(icon, shadow)

    play = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    ply = ImageDraw.Draw(play)
    ply.polygon(tri, fill=(255, 255, 255, 250))
    icon = Image.alpha_composite(icon, play)

    # 5) Alt köşede "MP4" etiketi
    label = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    ld = ImageDraw.Draw(label)
    font = _load_font(178)
    text = "MP4"
    bbox = ld.textbbox((0, 0), text, font=font)
    tw, th = bbox[2] - bbox[0], bbox[3] - bbox[1]
    tx = (BASE - tw) // 2 - bbox[0]
    ty = BASE - th - 150 - bbox[1]
    ld.rounded_rectangle(
        (tx + bbox[0] - 34, ty + bbox[1] - 22, tx + bbox[0] + tw + 34, ty + bbox[1] + th + 22),
        radius=60, fill=(14, 165, 233, 235),
    )
    ld.text((tx, ty), text, font=font, fill=(255, 255, 255, 255))
    icon = Image.alpha_composite(icon, label)

    # 6) İnce dış kenar çizgisi
    edge = Image.new("RGBA", (BASE, BASE), (0, 0, 0, 0))
    ed = ImageDraw.Draw(edge)
    ed.rounded_rectangle((4, 4, BASE - 5, BASE - 5), radius=214, outline=(255, 255, 255, 70), width=8)
    icon = Image.alpha_composite(icon, edge)
    return icon


def main() -> None:
    target = os.path.join(os.path.dirname(os.path.abspath(__file__)), "app_icon.ico")
    icon = build_icon()
    sizes = [(256, 256), (128, 128), (64, 64), (48, 48), (32, 32), (24, 24), (16, 16)]
    icon.save(target, format="ICO", sizes=sizes)
    print(f"İkon oluşturuldu: {target}")


if __name__ == "__main__":
    main()
