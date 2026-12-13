"""Read RAW bursts saved by Warmgram's debug "RAW burst" button (RoundVideoRawBurstWriter).

A burst folder holds frame_NNN.raw10 (packed RAW10, rowStride bytes per row), frames.jsonl
(per-frame metadata), static.json (camera characteristics), gyro.csv and burst.json.
"""
from __future__ import annotations

import csv
import json
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np


@dataclass
class Burst:
    path: Path
    static: dict
    frames: list[dict]
    summary: dict
    gyro: np.ndarray = field(repr=False)  # (N, 4): timestamp_ns, x, y, z (rad/s)

    @property
    def width(self) -> int:
        return self.static["stream"]["width"]

    @property
    def height(self) -> int:
        return self.static["stream"]["height"]

    @property
    def row_stride(self) -> int:
        return self.static["stream"]["rowStrideBytes"]

    def raw(self, index: int) -> np.ndarray:
        """Frame `index` as uint16 (height, width), values 0..whiteLevel, Bayer mosaic."""
        meta = self.frames[index]
        return unpack_raw10(self.path / meta["file"], self.width, self.height, self.row_stride)


def load_burst(path: str | Path) -> Burst:
    path = Path(path)
    static = json.loads((path / "static.json").read_text(encoding="utf-8"))
    frames = [json.loads(line) for line in (path / "frames.jsonl").read_text(encoding="utf-8").splitlines()
              if line.strip()]
    frames.sort(key=lambda f: f["index"])
    summary_file = path / "burst.json"
    summary = json.loads(summary_file.read_text(encoding="utf-8")) if summary_file.exists() else {}
    gyro_rows = []
    gyro_file = path / "gyro.csv"
    if gyro_file.exists():
        with gyro_file.open(newline="") as f:
            for row in csv.DictReader(f):
                gyro_rows.append([float(row["timestamp_ns"]), float(row["x"]), float(row["y"]), float(row["z"])])
    gyro = np.array(gyro_rows, dtype=np.float64).reshape(-1, 4)
    return Burst(path, static, frames, summary, gyro)


def unpack_raw10(file: str | Path, width: int, height: int, row_stride: int) -> np.ndarray:
    """Android RAW10: 4 pixels in 5 bytes; bytes 0-3 are the high 8 bits, byte 4 the low 2 bits."""
    data = np.fromfile(file, dtype=np.uint8)
    if data.size < row_stride * height:
        raise ValueError(f"{file}: {data.size} bytes, expected {row_stride * height}")
    rows = data[: row_stride * height].reshape(height, row_stride)[:, : width * 5 // 4]
    g = rows.reshape(height, width // 4, 5).astype(np.uint16)
    low = g[..., 4]
    out = np.empty((height, width // 4, 4), dtype=np.uint16)
    out[..., 0] = (g[..., 0] << 2) | (low & 3)
    out[..., 1] = (g[..., 1] << 2) | ((low >> 2) & 3)
    out[..., 2] = (g[..., 2] << 2) | ((low >> 4) & 3)
    out[..., 3] = (g[..., 3] << 2) | ((low >> 6) & 3)
    return out.reshape(height, width)


CFA_OFFSETS = {  # (row, col) of R, Gr(even row green), Gb(odd row green), B in the 2x2 tile
    "RGGB": {"R": (0, 0), "Gr": (0, 1), "Gb": (1, 0), "B": (1, 1)},
    "GRBG": {"R": (0, 1), "Gr": (0, 0), "Gb": (1, 1), "B": (1, 0)},
    "GBRG": {"R": (1, 0), "Gr": (1, 1), "Gb": (0, 0), "B": (0, 1)},
    "BGGR": {"R": (1, 1), "Gr": (1, 0), "Gb": (0, 1), "B": (0, 0)},
}


def split_planes(raw: np.ndarray, cfa: str) -> dict[str, np.ndarray]:
    """Half-resolution R, Gr, Gb, B planes."""
    return {name: raw[r::2, c::2] for name, (r, c) in CFA_OFFSETS[cfa].items()}


def black_levels(burst: Burst, index: int) -> dict[str, float]:
    """Per-channel black level: dynamic if present, else the static pattern (2x2, row-major)."""
    levels = burst.frames[index].get("dynamicBlackLevel") or burst.static["blackLevelPattern"]
    by_pos = {(0, 0): levels[0], (0, 1): levels[1], (1, 0): levels[2], (1, 1): levels[3]}
    return {name: float(by_pos[pos]) for name, pos in CFA_OFFSETS[burst.static["colorFilterArrangement"]].items()}
