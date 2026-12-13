"""Procedural selfie scene: a room background and a face layer, in linear light.

Everything is generated from a seed so runs are repeatable. Values are linear RGB in 0..1,
already "exposed" (auto exposure has scaled the scene to a normal brightness); low light is
modelled by the noise in capture.py, not by darker pixels.
"""
import torch
import torch.nn.functional as F
from PIL import Image, ImageDraw, ImageFont


def fractal(h, w, gen, octaves=6, base=4, persistence=0.55):
    """Fractal value noise in roughly -1..1."""
    out = torch.zeros(1, 1, h, w)
    amp, total = 1.0, 0.0
    size = base
    for _ in range(octaves):
        grid = torch.randn(1, 1, size, size, generator=gen)
        out += amp * F.interpolate(grid, size=(h, w), mode="bicubic", align_corners=False)
        total += amp
        amp *= persistence
        size *= 2
    return (out / total)[0, 0].clamp(-1, 1)


def _srgb_to_linear(c):
    return [((v / 255) ** 2.2) for v in c]


def background(h, w, gen):
    """A room: lit wall gradient, a shelf with books, a window frame, a poster with text."""
    img = Image.new("RGB", (w, h), (150, 138, 120))
    d = ImageDraw.Draw(img)
    # window with bright sky and frame bars
    d.rectangle([int(w * 0.62), int(h * 0.08), int(w * 0.92), int(h * 0.45)], fill=(205, 215, 225))
    for t in (0.77,):
        d.rectangle([int(w * t) - 4, int(h * 0.08), int(w * t) + 4, int(h * 0.45)], fill=(90, 80, 70))
    d.rectangle([int(w * 0.62), int(h * 0.26) - 4, int(w * 0.92), int(h * 0.26) + 4], fill=(90, 80, 70))
    # shelf with books of different colours
    shelf_y = int(h * 0.62)
    d.rectangle([int(w * 0.05), shelf_y, int(w * 0.45), shelf_y + 10], fill=(70, 50, 35))
    x = int(w * 0.06)
    colors = [(160, 40, 40), (40, 70, 140), (200, 170, 60), (50, 110, 60), (120, 60, 130), (30, 30, 30)]
    i = 0
    while x < int(w * 0.44):
        bw = 10 + (i * 7) % 15
        bh = 50 + (i * 13) % 40
        d.rectangle([x, shelf_y - bh, x + bw, shelf_y], fill=colors[i % len(colors)])
        x += bw + 2
        i += 1
    # poster with fine text (detail that denoising must not wipe out)
    px0, py0 = int(w * 0.08), int(h * 0.12)
    d.rectangle([px0, py0, px0 + int(w * 0.25), py0 + int(h * 0.3)], fill=(235, 230, 215))
    try:
        font = ImageFont.truetype("arial.ttf", max(10, h // 45))
    except OSError:
        font = ImageFont.load_default()
    for row in range(9):
        d.text((px0 + 8, py0 + 8 + row * (h // 36)), "noise test line %d ABC" % row, fill=(30, 30, 30), font=font)
    t = torch.tensor(list(img.getdata()), dtype=torch.float32).view(h, w, 3).permute(2, 0, 1) / 255
    lin = t ** 2.2
    # soft lighting falloff and wall texture
    yy, xx = torch.meshgrid(torch.linspace(-1, 1, h), torch.linspace(-1, 1, w), indexing="ij")
    light = 1.0 - 0.35 * (xx * 0.6 + 0.3) ** 2 - 0.25 * yy ** 2
    lin = lin * light.clamp(0.4, 1.2)
    lin = lin * (1 + 0.06 * fractal(h, w, gen, base=8))
    return lin.clamp(0, 1)


def face(h, w, gen):
    """Face layer, RGBA at h x w (alpha = coverage). Skin texture, eyes, brows, hair, mouth."""
    yy, xx = torch.meshgrid(torch.linspace(-1, 1, h), torch.linspace(-1, 1, w), indexing="ij")
    head = ((xx / 0.62) ** 2 + ((yy - 0.05) / 0.8) ** 2)
    alpha = (1 - head).mul(30).clamp(0, 1)
    skin = torch.tensor(_srgb_to_linear((214, 160, 128))).view(3, 1, 1)
    shade = (1.05 - 0.35 * (xx + 0.2).pow(2) - 0.2 * yy.pow(2)).clamp(0.3, 1.2)
    pores = 0.05 * fractal(h, w, gen, octaves=7, base=16, persistence=0.7)
    blotch = 0.06 * fractal(h, w, gen, octaves=3, base=4)
    rgb = skin * shade * (1 + pores + blotch)
    # hair on top: dark with fine strands (high-frequency, oriented)
    hair = ((xx / 0.66) ** 2 + ((yy + 0.35) / 0.55) ** 2 < 1) & (yy < -0.35 + 0.25 * xx.abs() ** 2)
    strands = 0.5 + 0.5 * torch.sin(xx * 220 + 6 * fractal(h, w, gen, base=6))
    hair_col = torch.tensor(_srgb_to_linear((60, 42, 30))).view(3, 1, 1) * (0.6 + 0.8 * strands)
    rgb = torch.where(hair, hair_col, rgb)
    alpha = torch.where(hair, torch.ones_like(alpha), alpha)
    for ex in (-0.25, 0.25):
        eye = ((xx - ex) / 0.11) ** 2 + ((yy + 0.08) / 0.05) ** 2
        rgb = torch.where(eye < 1, torch.tensor(_srgb_to_linear((235, 235, 230))).view(3, 1, 1), rgb)
        iris = ((xx - ex) / 0.045) ** 2 + ((yy + 0.08) / 0.045) ** 2
        rgb = torch.where(iris < 1, torch.tensor(_srgb_to_linear((70, 50, 35))).view(3, 1, 1), rgb)
        glint = ((xx - ex - 0.015) / 0.012) ** 2 + ((yy + 0.095) / 0.012) ** 2
        rgb = torch.where(glint < 1, torch.ones(3, 1, 1), rgb)
        brow = ((xx - ex) / 0.14) ** 2 + ((yy + 0.2) / 0.025) ** 2
        rgb = torch.where(brow < 1, torch.tensor(_srgb_to_linear((55, 40, 30))).view(3, 1, 1), rgb)
    nose = ((xx / 0.06) ** 2 + ((yy - 0.15) / 0.03) ** 2) < 1
    rgb = torch.where(nose, rgb * 0.75, rgb)
    return rgb.clamp(0, 1), alpha


def mouth(h, w, openness):
    """Mouth mask on the face layer grid; openness 0..1 changes its shape (local motion)."""
    yy, xx = torch.meshgrid(torch.linspace(-1, 1, h), torch.linspace(-1, 1, w), indexing="ij")
    return (((xx / 0.2) ** 2 + ((yy - 0.38) / (0.025 + 0.07 * openness)) ** 2) < 1)
