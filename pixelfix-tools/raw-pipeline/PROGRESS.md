# RAW pipeline — progress log

Running log for the planning chat. Newest entries at the bottom of each section.

## Decisions (2026-12-12)

- **Front camera first** (logical 1, physical 7). Back main comes later.
- **Dark-scene behaviour: build all options as a switch and compare on real clips.**
  Candidates: (a) lower fps / longer exposure (Low-Light-Boost-like, ~24-30 fps),
  (b) 60 fps short exposure + multi-frame merge, (c) 30 fps floor + merge.
- **Existing "Video denoise" ghosts even at low strength** — that is why it was 0 on the
  phone. The RAW merge must reject motion more robustly (Hasinoff 2016 tile-wise
  Wiener-style merge with per-tile alignment, plus Wronski 2019 robustness map) instead of
  the current colour-box clipping. Ghosting is the top quality risk to test against.

## Phase 1 — will RAW10 @ 60 fps work? (in progress)

- **pixelfix12** (built 2026-12-12 21:45, `apk/Warmgram-Dev-13.4.6-pixelfix12.apk`): debug-only
  screen "RAW test (debug)" at the bottom of Round video settings. Code:
  `RoundVideoRawProbe.java` (recorder/round) + `ui/RoundVideoRawProbeActivity.java`; recorder
  untouched. One camera device only; RAW10 ImageReader (+ `setPhysicalCameraId("7")`) + 1920x1080
  preview, `isSessionConfigurationSupported` checked first, lens-shading map mode ON (needed
  for phase 2). Auto test: A front RAW 1920x1368 @60 zoom 0.896 (phys 7 active) 60 s → if pass,
  B same at zoom 1.0 (phys 8 active) 15 s; if A fails → C 1920x1080 @60, D 1920x1368 @30,
  E back logical 0 RAW 2032x1532 @60, stop at first pass. Pass = RAW fps ≥ 95% of target,
  drops < 1%, no failed captures / device errors. Also logs which per-frame metadata
  (noiseProfile, dynamic black level, shading map, ...) arrives on the logical vs physical result.
  Report file: `files/raw-probe/probe-yyyyMMdd.txt`; log tag `pixelfix rawprobe`.
- Baseline before test: 23 camera error traces, newest 2026-12-11 13:27 (`phase1/camera_dump_before.txt`).

### Test 1 — 2026-12-12 21:47 (pixelfix12, indoor, phone cool: thermal 0, battery 27.3 °C)
Files: `phase1/raw-probe/probe-20261212.txt`, `phase1/app_log.txt`, `phase1/camera_dump_after.txt`.

| Test | Result |
|------|--------|
| A front phys7 RAW10 1920x1368 @60 + logical preview | **rejected**: `isSessionConfigurationSupported = false` |
| C front phys7 RAW10 1920x1080 @60 | rejected (same) |
| D front phys7 RAW10 1920x1368 @30 | rejected (same) |
| E back logical 0 RAW10 2032x1532 @60 + preview | **PASS**: 3596 frames in 60.0 s = 59.95 fps, 1 dropped (0.03 %, one 33 ms gap near the start), 0 failed captures, 0 lost buffers, 0 device errors; preview 56.7 fps drawn; exposure 8.3–16.6 ms, ISO 194–1506; active physical 2; no heat change (thermal 0, headroom 0.52→0.55, battery 27.3 °C flat) |

- Back RAW10 buffer: rowStride 2560 (2032*10/8 = 2540, padded), 3.92 MB/frame.
- **All per-frame metadata needed for phase 2 arrives on the logical result** (noiseProfile,
  dynamic black/white level, neutral point, gains, CCM, lens shading map, rolling-shutter
  skew, focus, intrinsics, distortion) with shading-map mode ON at 60 fps.
- No new camera error traces (still 23, newest 11 Dec). Devices were opened strictly one
  after another (cameraserver connect/disconnect log). Only ids 0 and 1 are public, so
  physical 7 cannot be opened directly.
- Open question: why the HAL refuses a physical RAW stream from camera 7 even at 30 fps.
  Untested: RAW-only (no preview), preview also on phys 7, RAW_SENSOR format, physical YUV
  (do physical streams work at all on the front?), no session parameters, and the logical
  front RAW (3440x2448, 30 fps only).

- **pixelfix13** (built 2026-12-12 21:55): adds "Front query" to the RAW test screen. Opens
  front camera 1 once and only *asks* `isSessionConfigurationSupported` for 11 setups (no
  session, nothing streams), closes, then streams the first accepted RAW setup for 60 s.
  Q1 phys7 RAW10 1920x1368 @60 + preview also on phys7; Q2 + logical preview 1280x720;
  Q3 no session params; Q4 RAW_SENSOR; Q5 RAW10 3840x2160; Q6 RAW only (no preview);
  Q11 zoom 1.0; Q7 physical YUV (diagnostic: physical streams at all?); Q8/Q9 logical
  RAW10/RAW_SENSOR 3440x2448 @30 + preview; Q10 logical RAW10 @30 alone.

### Test 2 — 2026-12-13 00:14 (pixelfix13, indoor, thermal 0, battery 28.3 °C)
Files: `phase1/test2/` (report, app log, camera dump).

Query answers (front camera 1):

| Setup | Answer |
|-------|--------|
| Q1 phys7 RAW10 1920x1368 @60 + preview **also on phys7** | **YES** |
| Q6 phys7 RAW10 1920x1368 @60, RAW only | **YES** |
| Q8/Q9 logical RAW10 / RAW_SENSOR 3440x2448 @30 + preview | YES |
| Q10 logical RAW10 3440x2448 @30 alone | YES |
| Q2/Q3/Q4/Q5/Q11 phys7 RAW + **logical** preview (any size, format, zoom, with/without session params) | no |
| Q7 phys7 YUV + logical preview | no |

- **Rule found:** the front HAL refuses any session that mixes logical and physical
  streams. A session where *every* stream is on physical 7 works.
- **Q1 streamed 23.4 s (user stopped it early): 1407 RAW frames = 60.03 fps, 0 dropped,
  max gap 17.0 ms, 0 failed captures, 0 lost buffers, 0 device errors**, preview 53.8 fps
  drawn, active physical 7, ISO 1231 / 16.4 ms (dim room). Heat flat (thermal 0).
  RAW10 rowStride 2432 (1920*10/8 = 2400, padded), 3.33 MB/frame.
- Per-frame metadata is complete on **both** the logical result and the physical-7 result.
- Back logical 0 RAW re-run: 60 s PASS, 59.98 fps, 0 dropped.
- No new camera error traces (still 23). Opens/closes strictly sequential.
- **Phase 1 verdict: GO.** Front: all-physical-7 session (RAW10 1920x1368 @60 + preview on
  phys 7). We lose the HAL's 0.9x/1x switch between 7 and 8, but 8 is only a crop of 7, so
  we crop ourselves. Still to do: one full 60 s front run (Q1 was stopped at 23 s).

### Side finding — 5x lens button (user report 2026-12-13)
- Log 00:17:22: 5x tap glides zoom to 4.998 but the HAL stays on `physicalId=2` even at
  ISO 207–302, subject ~48 cm (tele min focus 30 cm). So it's not only low light.
- "Can't zoom more after 5x": `RoundVideoCameraController` `MAXIMUM_UI_ZOOM_RATIO = 4f` and
  pinch zoom = `base + p * (max(maxZoom, base) - base)` → with base 5 the pinch range is 0.
- Possible fix for 5x, now that all-physical sessions are proven on the front: on 5x,
  reconfigure the back camera with every stream on physical 4 (telephoto).
- **pixelfix14** (built 2026-12-13 00:30): (1) pinch range above 1x now reaches 3x the chosen
  lens (5x → 15x), 1x/0.5x unchanged; (2) the 5x tap reconfigures the session with its one
  stream on the telephoto physical camera (found from focal length / sensor width: phys 4,
  4.29x), after `isSessionConfigurationSupported`; zoom on that stream is set with
  `setPhysicalCameraKey(CONTROL_ZOOM_RATIO, total/4.29)` (zoomRatio is in
  `availablePhysicalCameraRequestKeys`). Tapping 1x/0.5x goes back to the logical session.
  If the HAL refuses, it falls back to the old crop for that camera. Logs:
  `pixelfix telephoto`, `pixelfix tele session`, `pixelfix tele result`.
- **pixelfix14 test (2026-12-13 00:32, dim room)**: the telephoto session works technically:
  `isSessionConfigurationSupported=true`, active physical **4**, session swap 165–220 ms each
  way. But the user found it not useful: (a) the tele needs ISO 1916 at 16.5 ms in that room
  (main lens: ISO ~1100–1500 at 8.3 ms), so it looks noisy/dark, which is likely why the HAL
  avoids it in dim light; (b) the swap is a hard cut, no smooth 1→5 glide; (c) pinch zoom on
  the logical session never hands over to the tele (stays on physical 2). Also the physical
  zoom key was not honoured (`teleZoom=1.0`, so 5x = native 4.29x). Open: keep the tele
  session for 5x in good light only, add a pinch hand-over (with the same hard cut), or try a
  session with phys 2 + phys 4 streams together and cross-fade in GL. Committed as `9208355`.

## Phase 2 — RAW burst capture tool

- **pixelfix15** (built 2026-12-13 00:44, commit `8983125`): "RAW burst (1 s)" button on the
  debug RAW test screen. Presets: front 60 / front 30 (all streams on phys 7, RAW10 1920x1368,
  preview on phys 7), back 60 / back 30 (logical 0, RAW10 2032x1532). 1.5 s warm-up, then 60
  (or 30) frames written straight from the Image buffer on a writer thread (ImageReader 16
  deep). Folder `files/raw-bursts/<yyyyMMdd-HHmmss>-<tag>/`: `frame_NNN.raw10` (rowStride
  bytes/row, no header), `frames.jsonl` (per frame; metadata taken from the physical result
  when the stream is physical), `static.json`, `gyro.csv` (±300 ms margin, REALTIME clock),
  `burst.json` (frames, drops, write MB/s). OIS samples recorded where the camera offers them.
- PC side (`raw-pipeline/`): `burst_io.py` (RAW10 unpack, verified exact on a synthetic
  round trip), `check_burst.py` (summary + preview PNG: black level, shading map, camera WB
  gains and CCM, gamma, rotation/mirror), `pull_bursts.py` (adb pull of new bursts).
  Copies committed under `pixelfix-tools/raw-pipeline/`.
- Open: real write speed on the phone (60 × 3.3 MB = 200 MB/s); if it drops frames, save
  fewer frames or buffer more.

## Lens fix — every lens button on its own physical sensor (2026-12-13)

- User report: the app records from whatever physical camera the HAL picks, not the sensor the
  lens button names. Logs agree: the logical camera picks the lens itself. Log 12 Dec 21:06:
  back camera on the **1x button streamed from the ultrawide (physical 3)**; 5x never reached the
  telephoto until pixelfix14's special case. Front 1x streamed from virtual camera 8 (a crop).
- **pixelfix16** (built 2026-12-13 01:04, `apk/Warmgram-Dev-13.4.6-pixelfix16.apk`, not committed):
  pixelfix14's telephoto-only session is now used for every lens. The physical cameras are read
  from focal length / sensor width (back 3 = 0.51x, 2 = 1x, 4 = 4.29x; front 7 = 0.90x, 8 = 1x;
  two cameras with the same lens = real sensor + crop, keep the larger sensor, so front uses 7).
  Each session has one stream on that physical camera, checked with
  `isSessionConfigurationSupported`; refused or failed → next lens / logical session.
  The HAL ignores zoom on physical streams, so zoom past the lens (front 1x = 7 + 1.116 crop,
  back 5x = tele + 1.165 crop, pinch) is done in GL by shrinking the square crop
  (`RoundVideoGlProcessor.setDigitalZoom`). Lens taps on another sensor = hard cut (~200 ms);
  same sensor = smooth glide. Pinching from 0.5x past ~1x swaps to the main sensor.
  New setting "Lens buttons use the real sensor" (on; off = old logical behaviour).
  Logs: `pixelfix physical lenses`, `pixelfix lens session`, `pixelfix lens result`,
  `pixelfix active lens ... lensSession=`.
- To check on the phone: each button's `logicalActive`/`lensSession` id, 60 fps held on each
  sensor, Low Light Boost (aeMode 6) on the physical main sensor, no new camera error traces.
- Known trade-off: GL zoom upsamples the 1920x1080 stream, so pinch zoom is softer than the
  HAL's sensor crop (main at 4x: 270 px of source per 640 px output).
- This also lines up with the RAW plan: RAW at 60 fps needs physical streams anyway.
