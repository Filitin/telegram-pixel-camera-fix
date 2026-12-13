"""Check a RAW burst and write a quick preview of one frame.

    python -I check_burst.py bursts/20261213-010203-front60 [--frame 0]

Prints frame count, timing, drops, exposure/ISO range, which metadata is present and gyro
coverage, then saves preview_frameNNN.png next to the burst: black level, lens shading, the
camera's own white balance gains and colour matrix, sRGB gamma, half resolution, rotated
upright. This is a sanity check, not the phase 3 pipeline.
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
from PIL import Image

sys.path.insert(0, str(Path(__file__).resolve().parent))
from burst_io import CFA_OFFSETS, black_levels, load_burst, split_planes  # noqa: E402

WANTED_KEYS = ["exposureNs", "iso", "frameDurationNs", "noiseProfile", "dynamicBlackLevel",
               "neutralColorPoint", "colorCorrectionGains", "colorCorrectionTransform",
               "lensShadingMap", "rollingShutterSkewNs", "focusDistanceDiopters", "lensIntrinsics",
               "oisSamples"]


def summarize(burst) -> None:
    frames = burst.frames
    ts = np.array([f["timestampNs"] for f in frames], dtype=np.int64)
    fps = burst.static["stream"]["fps"]
    gaps = np.diff(ts) / 1e6
    print(f"burst      {burst.path.name}")
    print(f"stream     {burst.width}x{burst.height} rowStride={burst.row_stride} @{fps} fps,"
          f" CFA {burst.static['colorFilterArrangement']}, white {burst.static['whiteLevel']}")
    print(f"frames     {len(frames)} (summary: {burst.summary.get('frames')} on disk,"
          f" dropped {burst.summary.get('droppedFrames')}, write {burst.summary.get('writeMBps', 0):.0f} MB/s)")
    if len(gaps):
        print(f"spacing    {gaps.mean():.2f} ms mean, {gaps.min():.2f}..{gaps.max():.2f} ms"
              f" (expected {1000 / fps:.2f})")
    exp = [f.get("exposureNs") for f in frames if f.get("exposureNs")]
    iso = [f.get("iso") for f in frames if f.get("iso")]
    if exp:
        print(f"exposure   {min(exp) / 1e6:.2f}..{max(exp) / 1e6:.2f} ms, ISO {min(iso)}..{max(iso)}")
    present = {k: sum(1 for f in frames if f.get(k) is not None) for k in WANTED_KEYS}
    print("metadata   " + ", ".join(f"{k} {v}/{len(frames)}" for k, v in present.items()))
    print(f"source     {sorted({f.get('metadataSource') for f in frames})}")
    g = burst.gyro
    if len(g):
        rate = (len(g) - 1) / ((g[-1, 0] - g[0, 0]) / 1e9) if len(g) > 1 else 0
        covers = g[0, 0] <= ts[0] and g[-1, 0] >= ts[-1]
        print(f"gyro       {len(g)} samples, {rate:.0f} Hz, covers frames: {covers},"
              f" max |w| {np.abs(g[:, 1:]).max():.3f} rad/s")
    else:
        print("gyro       none")


def shading_gains(meta: dict, shape: tuple[int, int]) -> dict[str, np.ndarray] | None:
    sm = meta.get("lensShadingMap")
    if not sm:
        return None
    rows, cols = sm["rows"], sm["columns"]
    gains = np.array(sm["gains"], dtype=np.float32).reshape(rows, cols, 4)
    h, w = shape
    ys = np.linspace(0, rows - 1, h)
    xs = np.linspace(0, cols - 1, w)
    y0 = np.floor(ys).astype(int)
    x0 = np.floor(xs).astype(int)
    y1 = np.minimum(y0 + 1, rows - 1)
    x1 = np.minimum(x0 + 1, cols - 1)
    fy = (ys - y0)[:, None, None]
    fx = (xs - x0)[None, :, None]
    top = gains[y0][:, x0] * (1 - fx) + gains[y0][:, x1] * fx
    bottom = gains[y1][:, x0] * (1 - fx) + gains[y1][:, x1] * fx
    full = top * (1 - fy) + bottom * fy
    return {"R": full[..., 0], "Gr": full[..., 1], "Gb": full[..., 2], "B": full[..., 3]}


def preview(burst, index: int) -> Path:
    meta = burst.frames[index]
    cfa = burst.static["colorFilterArrangement"]
    white = float(burst.static["whiteLevel"])
    planes = split_planes(burst.raw(index).astype(np.float32), cfa)
    black = black_levels(burst, index)
    lin = {k: np.clip((v - black[k]) / (white - black[k]), 0, None) for k, v in planes.items()}
    shade = shading_gains(meta, lin["R"].shape)
    if shade:
        lin = {k: v * shade[k] for k, v in lin.items()}
    gains = meta.get("colorCorrectionGains") or [1, 1, 1, 1]
    r = lin["R"] * gains[0]
    g = (lin["Gr"] * gains[1] + lin["Gb"] * gains[2]) / 2
    b = lin["B"] * gains[3]
    rgb = np.stack([r, g, b], axis=-1)
    ccm = meta.get("colorCorrectionTransform")
    if ccm:
        rgb = rgb @ np.array(ccm, dtype=np.float32).reshape(3, 3).T
    # simple auto exposure for viewing: put the 99th percentile at 0.9
    scale = 0.9 / max(np.percentile(rgb, 99), 1e-6)
    rgb = np.clip(rgb * scale, 0, 1)
    srgb = np.where(rgb <= 0.0031308, 12.92 * rgb, 1.055 * np.power(rgb, 1 / 2.4) - 0.055)
    img = Image.fromarray((srgb * 255 + 0.5).astype(np.uint8))
    turns = (burst.static.get("sensorOrientation") or 0) // 90
    for _ in range(turns):
        img = img.transpose(Image.Transpose.ROTATE_270)
    if burst.static.get("lensFacing") == 0:  # front camera: mirror like a selfie preview
        img = img.transpose(Image.Transpose.FLIP_LEFT_RIGHT)
    out = burst.path / f"preview_frame{index:03d}.png"
    img.save(out)
    return out


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("burst", type=Path)
    ap.add_argument("--frame", type=int, default=0)
    args = ap.parse_args()
    burst = load_burst(args.burst)
    summarize(burst)
    print(f"preview    {preview(burst, args.frame)}")


if __name__ == "__main__":
    main()
