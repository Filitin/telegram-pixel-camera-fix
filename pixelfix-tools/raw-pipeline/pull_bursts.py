"""Copy new RAW bursts from the phone (wireless adb) into raw-pipeline/bursts/.

    python -I pull_bursts.py            # pulls every burst folder not already here

Needs `adb connect <ip>:<port>` first (address from `adb mdns services`). Read-only on the
phone: nothing is deleted there.
"""
from __future__ import annotations

import subprocess
from pathlib import Path

REMOTE = "/sdcard/Android/data/com.pixelfix.warmgram.beta/files/raw-bursts"
LOCAL = Path(__file__).resolve().parent / "bursts"


def adb(*args: str) -> str:
    return subprocess.run(["adb", *args], check=True, capture_output=True, text=True).stdout


def main() -> None:
    LOCAL.mkdir(exist_ok=True)
    remote = [name.strip() for name in adb("shell", "ls", REMOTE).splitlines() if name.strip()]
    new = [name for name in remote if not (LOCAL / name / "burst.json").exists()]
    print(f"{len(remote)} bursts on the phone, {len(new)} new")
    for name in new:
        print(f"pulling {name} ...", flush=True)
        subprocess.run(["adb", "pull", f"{REMOTE}/{name}", str(LOCAL)], check=True)


if __name__ == "__main__":
    main()
