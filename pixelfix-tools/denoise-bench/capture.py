"""Camera simulation: motion, sensor noise, in-camera processing, GPU sampling.

Pipeline per frame, matching what the round-video shaders receive on the phone:
1. render the scene at camera resolution (2x output) with camera shake and head motion;
2. add sensor noise in linear light: variance = a*x + b (shot + read noise), scaled by ISO;
3. the camera's own FAST noise reduction leaves part of the noise, mostly low-frequency
   (blotchy) and more so for colour;
4. gamma, YUV 4:2:0 chroma subsampling, 8-bit quantisation (the external camera texture);
5. 2x2 average down to output resolution (bilinear sampling at output pixel centres).
The clean reference goes through the same steps without noise and without quantisation.
"""
import math
from dataclasses import dataclass

import torch
import torch.nn.functional as F

import scene as scn

OUT = 384
CAM = OUT * 2
PX = 2.0 / OUT  # one output pixel in world units (view half-width = 1)


def blur(x, sigma):
    r = max(1, int(math.ceil(sigma * 3)))
    k = torch.exp(-torch.arange(-r, r + 1, dtype=torch.float32) ** 2 / (2 * sigma * sigma))
    k = (k / k.sum()).view(1, 1, 1, -1)
    c = x.shape[0]
    y = F.conv2d(F.pad(x[None], (r, r, 0, 0), mode="reflect"), k.expand(c, 1, 1, -1), groups=c)
    y = F.conv2d(F.pad(y, (0, 0, r, r), mode="reflect"), k.view(1, 1, -1, 1).expand(c, 1, -1, 1), groups=c)
    return y[0]


@dataclass
class Pose:
    cam_x: float
    cam_y: float
    cam_rot: float
    face_x: float
    face_y: float
    mouth: float


def trajectory(kind, frames, fps, seed):
    g = torch.Generator().manual_seed(seed)
    poses = []
    vx = vy = 0.0
    x = y = 0.0
    per = 30.0 / fps  # motion per frame scales with frame time
    for i in range(frames):
        t = i / fps
        nod_x = 3 * PX * math.sin(2 * math.pi * t / 3.1)
        nod_y = 2 * PX * math.sin(2 * math.pi * t / 2.3 + 1)
        mouth = 0.5 + 0.5 * math.sin(2 * math.pi * 3.7 * t) if (t % 2.0) < 1.4 else 0.0
        if kind == "still":
            rot = 0.0
        elif kind == "handheld":
            # tremor: AR(1) velocity, ~0.8 output px per 1/30 s, plus slow drift
            vx = 0.7 * vx + 0.8 * PX * float(torch.randn(1, generator=g)) * per
            vy = 0.7 * vy + 0.8 * PX * float(torch.randn(1, generator=g)) * per
            x += vx + 0.15 * PX * per
            y += vy
            rot = 0.004 * math.sin(2 * math.pi * t / 1.7)
        elif kind == "walk":
            x += 4.5 * PX * per
            y = 6 * PX * math.sin(2 * math.pi * t * 1.8)
            rot = 0.015 * math.sin(2 * math.pi * t * 0.9)
            nod_x *= 3
            nod_y *= 3
        else:
            raise ValueError(kind)
        poses.append(Pose(x, y, rot, nod_x, nod_y, mouth))
    return poses


class Camera:
    def __init__(self, seed=1):
        g = torch.Generator().manual_seed(seed)
        self.bg_extent = 1.6
        self.bg = scn.background(int(CAM * 1.6), int(CAM * 1.6), g)
        self.face_extent = 0.62
        fs = int(CAM * 0.62)
        self.face_rgb, self.face_alpha = scn.face(fs, fs, g)
        self.mouth_col = torch.tensor([0.25, 0.05, 0.05]).view(3, 1, 1)
        lin = torch.linspace(-1, 1, CAM)
        self.vy, self.vx = torch.meshgrid(lin, lin, indexing="ij")

    def render(self, p: Pose):
        c, s = math.cos(p.cam_rot), math.sin(p.cam_rot)
        wx = c * self.vx - s * self.vy + p.cam_x
        wy = s * self.vx + c * self.vy + p.cam_y
        grid_bg = torch.stack([wx, wy], -1)[None] / self.bg_extent
        img = F.grid_sample(self.bg[None], grid_bg, mode="bilinear", align_corners=False,
                            padding_mode="border")[0]
        fx = (wx - p.face_x) / self.face_extent
        fy = (wy - 0.12 - p.face_y) / self.face_extent
        grid_f = torch.stack([fx, fy], -1)[None]
        m = scn.mouth(self.face_rgb.shape[1], self.face_rgb.shape[2], p.mouth)
        face_rgb = torch.where(m, self.mouth_col, self.face_rgb)
        face = F.grid_sample(torch.cat([face_rgb, self.face_alpha[None]])[None], grid_f,
                             mode="bilinear", align_corners=False, padding_mode="zeros")[0]
        return img * (1 - face[3:]) + face[:3] * face[3:]


def isp(lin, quantise):
    x = lin.clamp(0, 1) ** (1 / 2.2)
    # YUV 4:2:0: chroma at half resolution
    y = 0.299 * x[0] + 0.587 * x[1] + 0.114 * x[2]
    cb = (x[2] - y) * 0.564
    cr = (x[0] - y) * 0.713
    ch = torch.stack([cb, cr])[None]
    ch = F.interpolate(F.avg_pool2d(ch, 2), scale_factor=2, mode="bilinear", align_corners=False)[0]
    if quantise:
        y = torch.round(y * 255) / 255
        ch = torch.round(ch * 255) / 255
    r = y + ch[1] / 0.713
    b = y + ch[0] / 0.564
    gch = (y - 0.299 * r - 0.114 * b) / 0.587
    return torch.stack([r, gch, b]).clamp(0, 1)


def to_output(x):
    return F.avg_pool2d(x[None], 2)[0]


class NoiseModel:
    """Sensor noise for a given ISO, then what the camera's FAST noise reduction leaves."""

    def __init__(self, iso, seed=7):
        gain = iso / 100.0
        self.a = 1.1e-3 * gain ** 0.75
        self.b = 8e-5 * gain ** 1.5
        self.g = torch.Generator().manual_seed(seed)

    def __call__(self, lin):
        std = torch.sqrt(self.a * lin.clamp(0, 1) + self.b)
        n = torch.randn(lin.shape, generator=self.g) * std
        ny = n.mean(0, keepdim=True)
        nc = n - ny
        ny = 0.6 * ny + 1.2 * blur(ny, 1.0)
        nc = 0.35 * nc + 2.0 * blur(nc, 2.0)
        return lin + ny + nc


def sequence(kind, iso, fps=30, seconds=2.5, seed=3, camera=None):
    """Yields (noisy, clean) output-resolution frames in 0..1 sRGB-ish, shape (3, OUT, OUT)."""
    cam = camera or Camera()
    noise = NoiseModel(iso, seed=seed + iso)
    frames = int(seconds * fps)
    for p in trajectory(kind, frames, fps, seed):
        lin = cam.render(p)
        clean = to_output(isp(lin, quantise=False))
        noisy = to_output(isp(noise(lin), quantise=True))
        yield noisy, clean
