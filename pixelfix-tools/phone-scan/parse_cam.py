"""Parse `dumpsys media.camera` static characteristics into {section: {key: [value lines]}}.

Usage: python parse_cam.py camera_dump.txt key1 key2 ...   (key match = substring)
       python parse_cam.py camera_dump.txt --sections
"""
import re
import sys

ENTRY = re.compile(r"^\s+(android\.[\w.]+|com\.[\w.]+|[a-z][\w.]+\.[\w.]+) \(([0-9a-f]+)\): (\w+)\[(\d+)\]")
SEC_LOGICAL = re.compile(r"^== Camera HAL device device@[\d.]+/internal/(\d+) \(v[\d.]+\) (static information|dumpState): ==")
SEC_PHYS = re.compile(r"^\s+Physical camera (\d+) characteristics:")


def parse(path):
    data = {}
    section = None
    key = None
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = SEC_LOGICAL.match(line)
            if m:
                section = f"cam{m.group(1)}" if m.group(2) == "static information" else None
                logical = section
                key = None
                continue
            if line.startswith("== "):
                section = None
                key = None
                continue
            if section is None:
                continue
            m = SEC_PHYS.match(line)
            if m:
                section = f"{logical}/phys{m.group(1)}"
                key = None
                continue
            m = ENTRY.match(line)
            if m:
                key = m.group(1)
                data.setdefault(section, {})[key] = [f"{m.group(3)}[{m.group(4)}]"]
                continue
            s = line.strip()
            if key and s.startswith("["):
                data[section][key].append(s)
            elif s and not s.startswith("["):
                key = None
    return data


def main():
    path = sys.argv[1]
    data = parse(path)
    if sys.argv[2:] == ["--sections"]:
        for sec, keys in data.items():
            print(sec, len(keys))
        return
    wanted = sys.argv[2:]
    only = None
    if wanted and wanted[0].startswith("@"):
        only = wanted[0][1:].split(",")
        wanted = wanted[1:]
    for sec, keys in data.items():
        if only and sec not in only:
            continue
        hits = [(k, v) for k, v in keys.items() if any(w in k for w in wanted)]
        if not hits:
            continue
        print(f"### {sec}")
        for k, v in hits:
            vals = " ".join(v[1:])
            if len(vals) > 1500:
                vals = vals[:1500] + " ...(cut)"
            print(f"  {k} {v[0]}: {vals}")


if __name__ == "__main__":
    main()
