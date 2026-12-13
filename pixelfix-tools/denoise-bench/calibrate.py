"""Prints the simulated output noise per ISO and saves sample frames to out/."""
import os

import torch
from PIL import Image

import capture

os.makedirs("out", exist_ok=True)


def save(x, name):
    a = (x.clamp(0, 1) * 255).round().byte().permute(1, 2, 0).numpy()
    Image.fromarray(a).save(os.path.join("out", name))


cam = capture.Camera()
for iso in (100, 800, 3200):
    seq = capture.sequence("still", iso, seconds=0.1, camera=cam)
    noisy, clean = next(seq)
    d = (noisy - clean) * 255
    y = 0.299 * d[0] + 0.587 * d[1] + 0.114 * d[2]
    chroma = (d - y).pow(2).mean().sqrt()
    print(f"ISO {iso:4d}: luma noise {y.std():.2f}/255, chroma noise {chroma:.2f}/255")
    save(noisy, f"noisy_iso{iso}.png")
save(clean, "clean.png")
