"""Helpers that mirror GLSL behaviour: clamp-to-edge texture taps, bilinear sampling, YCoCg."""
import torch
import torch.nn.functional as F


def ycc(c):
    r, g, b = c[0], c[1], c[2]
    return torch.stack([0.25 * r + 0.5 * g + 0.25 * b, 0.5 * (r - b), -0.25 * r + 0.5 * g - 0.25 * b])


def rgb(y):
    t = y[0] - y[2]
    return torch.stack([t + y[1], y[0] + y[2], t - y[1]])


def tap(x, dx, dy):
    """Texture tap at an integer pixel offset with clamp-to-edge, like texture2D at texel centres."""
    p = max(abs(dx), abs(dy))
    if p == 0:
        return x
    xp = F.pad(x[None], (p, p, p, p), mode="replicate")[0]
    h, w = x.shape[-2:]
    return xp[..., p + dy:p + dy + h, p + dx:p + dx + w]


def smoothstep(e0, e1, x):
    t = ((x - e0) / (e1 - e0)).clamp(0, 1)
    return t * t * (3 - 2 * t)


def warp(x, flow):
    """Bilinear sample x at (pixel + flow), flow in pixels shape (2, H, W) [dx, dy], clamp-to-edge."""
    c, h, w = x.shape
    ys, xs = torch.meshgrid(torch.arange(h, dtype=torch.float32), torch.arange(w, dtype=torch.float32),
                            indexing="ij")
    gx = (xs + flow[0] + 0.5) / w * 2 - 1
    gy = (ys + flow[1] + 0.5) / h * 2 - 1
    grid = torch.stack([gx, gy], -1)[None]
    return F.grid_sample(x[None], grid, mode="bilinear", align_corners=False, padding_mode="border")[0]


def downsample(x, f):
    return F.avg_pool2d(x[None], f)[0]


def upsample(x, size):
    return F.interpolate(x[None], size=size, mode="bilinear", align_corners=False)[0]
