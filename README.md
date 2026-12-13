# Telegram camera fix for Pixel (Warmgram)

An **unofficial** fork of [Telegram for Android](https://github.com/DrKLO/Telegram)
(GPL v2+) with a reworked round-video ("video message") recorder for the Google
Pixel 11 Pro. The official app's round videos come out cold, over-sharpened and noisy
in low light, and on this phone they could stop working or turn square. This fork fixes
that and installs next to official Telegram as **Warmgram**.

Not affiliated with Telegram. Based on upstream 13.4.6 (`4a0740d`); the original README
is in [README.upstream.md](README.upstream.md).

## What changed

All recorder code is in
`TMessagesProj/src/main/java/org/telegram/utils/recorder/round/`.

1. **Low light** — Low Light Boost on the 1x lens, frame rate drops automatically
   (60 → 30 → ~24 fps) when it gets dark.
2. **Warmer, adjustable colour** — camera white balance mode (Auto or a fixed preset),
   optional AWB lock while recording, and a Temperature / Tint shift in linear light along
   the black-body curve (Bradford adaptation). `RoundVideoWhiteBalance`.
3. **No over-sharpening** — camera edge enhancement off.
4. **60 fps** in good light.
5. **GPU video denoise** ("Video denoise" slider) — motion-aware temporal averaging with
   colour-box clipping against ghosting, then an edge-preserving bilateral filter whose
   strength follows the remaining noise and the sensor ISO.
   `RoundVideoOverlayRenderer` (DENOISE_* shaders).
6. **Stays round** — 640x640 at up to 2.5 Mbps. Telegram turns a round video over 12 MiB
   into a square one, so `RoundVideoSizeGuard` lowers the bitrate live during long
   recordings: clips up to ~15 s keep the peak, a full 60 s one ends near 11.8 MB.
7. **Thermal protection** (`RoundVideoThermalGuard`) — warm phone → 30 fps, hot → 480p
   and 1.5 Mbps.
8. **Lens switch** — 0.5 / 1 / 5 buttons while recording with the back camera
   (`RoundVideoLensButtons`), with an eased zoom glide. They set `CONTROL_ZOOM_RATIO` on
   the logical back camera, which picks the ultrawide / main / telephoto itself.
9. **Dual-camera crash fix** — avoids the camera HAL crash that stopped round videos
   from recording on the Pixel 11 Pro.
10. **RAW probe** (experimental, `RoundVideoRawProbe`) — checks what RAW streams the
    camera can deliver for a future RAW pipeline.

Fork housekeeping: own app id `com.pixelfix.warmgram`, update checks and Play billing
off, passkeys off (official app ids only), only `arm64-v8a` is built.

`pixelfix-tools/` has the helper scripts: a synthetic denoise bench (Python) and
the camera capability findings from a read-only scan of the phone
(`phone-scan/FINDINGS.md`; the raw dumps are not included).

## Build

Needs JDK 17, Android SDK platform 36, build-tools 36, NDK 27.2.12479018,
CMake 3.22.1.

1. Get your own `api_id` / `api_hash` at <https://my.telegram.org> (API development tools).
2. Put them, and optionally your signing key, in `local.properties` in the repo root
   (it is git-ignored — never commit keys):

   ```properties
   sdk.dir=C\:\\path\\to\\Android\\Sdk
   PIXELFIX_APP_ID=1234567
   PIXELFIX_APP_HASH=0123456789abcdef0123456789abcdef
   # optional, otherwise the dummy upstream keystore is used
   PIXELFIX_STORE_FILE=C\:\\path\\to\\your.jks
   PIXELFIX_STORE_PASSWORD=...
   PIXELFIX_KEY_ALIAS=...
   ```

3. Build the debug APK:

   ```bash
   ./gradlew :TMessagesProj_App:assembleAfatDebug --console=plain
   ```

   It installs as "Warmgram Dev" (`com.pixelfix.warmgram.beta`).

If Gradle fails on Windows with "Unable to establish loopback connection", point Java's
Unix-socket temp folder at a short path, e.g.
`JAVA_TOOL_OPTIONS="-Djdk.net.unixdomain.tmpdir=C:/tmp"`.

## Tip for the official app

Settings → tap the version line at the bottom twice → Debug menu → Round video
settings: frame rate 60, bitrate 1.2 Mbps, camera resolution High.

## License

GPL v2 or later, same as upstream Telegram — see [LICENSE](LICENSE).
