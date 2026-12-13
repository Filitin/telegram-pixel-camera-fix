# Phone scan — Pixel 11 Pro, 2026-12-12

Read-only scan over wireless adb (nothing on the phone was changed). Phone: Pixel 11 Pro
"grizzly", Android 17 (SDK 37, build CP4A.261205.008.B2), Tensor G6. Warmgram Dev
pixelfix11 installed 21:05. Raw files next to this one: `camera_dump.txt`
(`dumpsys media.camera`), `media_codecs_c2.xml`, `sensors.txt`, and `parse_cam.py`:

```
python -I parse_cam.py camera_dump.txt @cam1 availableNoiseReductionModes tonemap
```

## 1. Things that matter now

| # | Finding | Why it matters |
|---|---------|----------------|
| 1 | **Video denoise is OFF on the phone.** Saved setting `pixelfix_round_video_denoise = 0` (code default is 60). Log: `pixelfix denoise: off, strength=0`. | The motion-aware frame-blending denoise already exists (README goal 5) but every recent recording ran without it. This is the cheapest low-light win. |
| 2 | **5x still crops the main lens in pixelfix11.** Test at 21:05:58–21:06:37: 5x tapped several times with Low Light Boost off (`aeMode=1`), subject ~57 cm, ISO 800–1240 → always `physicalId=2`. Ultrawide (`physicalId=3`) and front 0.9x/1x (`7`/`8`) switch fine. | Low Light Boost was not the only reason. The HAL itself avoids the telephoto at this light level (tele gathers less light). Zoom ratio alone can't force it. |
| 3 | **Frame rate in practice:** back camera 41–57 fps, front with Low Light Boost 21–28 fps (sensor at 41.9 ms = 23.9 fps), although `[60,60]` was requested. Thermal status was 0 (cool), so this is exposure, not the thermal guard. | Expected in dim light (README goal 4), but it shows how much LLB trades motion for light. |
| 4 | **No camera-server errors since 11 Dec 13:27** (23 traces in total, all 10–11 Dec). | The dual-camera crash fix is holding. |

## 2. What the camera offers for our own processing

Front camera = logical `1` = physical `7` (real sensor 3840x2736) + `8` (virtual crop
3440x2448). Back = logical `0` = physical `2` main, `4` tele, `3` ultrawide.
Hardware level FULL on all.

- **RAW at 60 fps (biggest new lever).** Physical front `7`: RAW10 / RAW_SENSOR
  1920x1368 and 1920x1080 at 60 fps, 3840x2160 at 60 fps, no stall. Back main
  (logical 0): RAW10 2032x1532 and 2032x1152 at 60 fps. The logical front camera lists
  RAW only at full size and 30 fps, so this needs a physical stream from camera 7.
  Everything needed to develop RAW ourselves is in the results: `noiseProfile` per frame,
  `lensShadingMap` (lens shading is *not* applied to RAW), `neutralColorPoint`,
  colour and forward matrices, `dynamicBlackLevel`, white level 1023 (10-bit), RGGB.
  This allows merging frames *before* the phone's processor bakes in noise
  (the published HDR+ approach). A big job: black level, shading, white balance, colour
  matrix, demosaic and tone all become ours. Untested whether RAW 60 fps runs together
  with the preview stream.
- **10-bit YUV (P010) at 60 fps** for 1920x1080 and smaller, on front and back. More
  precision for our denoise, contrast and warmth (less banding in dark gradients).
- **Camera noise reduction and sharpening can be switched off** (modes 0/1/2 for both).
  Current build: sharpening off (`edge=0`), noise reduction FAST (`noise=1`).
- **Full manual exposure** (MANUAL_SENSOR): exposure 0.068 ms – 1 s, ISO 55 – 19692.
  The newer AE priority modes are *not* supported (only OFF). A low-light alternative to
  Low Light Boost: our own exposure loop that caps exposure time (less motion blur,
  keeps the frame rate) and leaves the extra noise to our denoise.
- **Custom tone curve in the camera** (CONTRAST_CURVE, 81 points) and colour
  transform/gains (MANUAL_POST_PROCESSING). Our warmth/contrast already run on the GPU,
  so this only matters if we want them done for free in the ISP.
- **Frame timestamps use the same clock as the gyroscope** (`timestampSource REALTIME`),
  plus `rollingShutterSkew` per frame and lens calibration (front focal length 1937.9 px
  at 3840 width). Enough to align frames with gyro data before blending.
- Fps ranges: `[15,15] [15,24] [24,24] [15,30] [24,30] [30,30] [15,60] [60,60]`.
  Low Light Boost (AE mode 6) works from 0.1 to 15 lux. No OIS on the front camera.
  Video stabilisation modes OFF / ON / PREVIEW. Square 1080x1080 streams only at 30 fps.
- **Google vendor keys exposed to apps** (undocumented, may be ignored for non-Google
  apps — there is an `IsCameraApp1P` key — and may change with any update):
  `motionDeblur.enabled`, `SensorBinningMode`, `eisMode`, `lookaheadEisMode`,
  `lobsterLowLightFallback`, `VideoFpsThrottle`, `Video60to30FPSThermalThrottle`,
  `3a.hybrid_ae_enable`. Worth one experiment each at most, never a foundation.

## 3. GPU, encoder, gyroscope

- **GPU:** PowerVR C-Series CXTP-48-1536. OpenGL ES 3.2 (compute shaders available)
  runs through **ANGLE on Vulkan 1.4** (`persist.graphics.egl=angle`; Warmgram's log
  shows `renderer=ANGLE (... Vulkan 1.4.344 ...)`). So our OpenGL code already runs on
  Vulkan. GPU work per frame is ~2 ms of the 16.7 ms budget at 60 fps: lots of room.
  GPU profiling with counters is supported (Android GPU Inspector / Perfetto).
- **Encoder:** `c2.google.avc.encoder` (hardware H.264, what Warmgram uses): VBR/CBR,
  **QP bounds** and **per-frame encoding statistics** supported. Denoising before the
  encoder lets the same bitrate carry detail instead of noise; the size guard could
  read real quality numbers. HEVC and AV1 hardware encoders also exist (with HLG/HDR).
- **Gyroscope:** TDK ICM45631, up to 400 Hz (apps get 200 Hz without the
  `HIGH_SAMPLING_RATE_SENSORS` permission — enough for 60 fps).

## 4. Connection notes

- USB: Windows saw no USB device at all when the phone was plugged in (no PnP event),
  so the cable/port carries no data. Wireless debugging works: the phone was already
  paired, `adb connect <phone-ip>:<port>` from `adb mdns services` was enough.
