package org.telegram.utils.settings;

import org.telegram.messenger.BuildConfig;
import org.telegram.ui.ActionBar.SimpleActionBarDoneButton;
import org.telegram.utils.recorder.round.RoundVideoSession;
import org.telegram.utils.recorder.audio.AudioRecordingSession;

public final class SharedSettings {

    public static final BooleanSetting audioRecorderV2Enabled =
        BooleanSetting.of("audio_recorder_v2_enabled", BuildConfig.DEBUG_VERSION);

    public static final EnumSetting<AudioRecordingSession.NoiseSuppression> audioRecorderNoiseSuppression =
        EnumSetting.of("audio_recorder_noise_suppression", AudioRecordingSession.NoiseSuppression.DISABLED);

    public static final EnumSetting<RoundVideoSession.OutputResolution> roundVideoOutputResolution =
        EnumSetting.of("pixelfix_round_video_output_resolution", RoundVideoSession.OutputResolution.P640); // pixelfix: 640x640 profile

    public static final EnumSetting<RoundVideoSession.CameraResolution> roundVideoCameraResolution =
        EnumSetting.of("round_video_camera_resolution", RoundVideoSession.CameraResolution.HIGH);

    public static final EnumSetting<RoundVideoSession.FrameRate> roundVideoFrameRate =
        EnumSetting.of("round_video_frame_rate", RoundVideoSession.FrameRate.FPS_30); // pixelfix: 30 so Low Light Boost can work

    /**
     * pixelfix: peak video bitrate. RoundVideoSizeGuard lowers it during long recordings so the
     * file stays under the server's 12 MiB round video limit (above it videos turn square).
     */
    public static final IntSetting roundVideoVideoBitrate =
        IntSetting.of("pixelfix_round_video_peak_bitrate", 2_500_000);

    /** pixelfix: old warm shift, 0..100 (pixelfix4-6). Only read to carry it over to temperature. */
    private static final String LEGACY_WARMTH_KEY = "pixelfix_round_video_warmth2";
    private static final int TEMPERATURE_UNSET = Integer.MIN_VALUE;

    /**
     * pixelfix: colour temperature shift, -100 (cool) to +100 (warm), 1.2 mired per step
     * (RoundVideoWhiteBalance). Read it through {@link #getRoundVideoTemperature()}.
     */
    public static final IntSetting roundVideoTemperature =
        IntSetting.of("pixelfix_round_video_temperature", TEMPERATURE_UNSET);

    /** pixelfix: tint, -100 (green) to +100 (magenta). */
    public static final IntSetting roundVideoTint =
        IntSetting.of("pixelfix_round_video_tint", 0);

    /** pixelfix: camera white balance mode, index into RoundVideoWhiteBalance.Mode (0 = Auto). */
    public static final IntSetting roundVideoWhiteBalanceMode =
        IntSetting.of("pixelfix_round_video_wb_mode", 0);

    /** pixelfix: freeze the camera's auto white balance once recording starts. */
    public static final BooleanSetting roundVideoLockWhiteBalance =
        BooleanSetting.of("pixelfix_round_video_wb_lock", false);

    /** pixelfix: step the profile down (fps, size, bitrate) when the phone gets hot. */
    public static final BooleanSetting roundVideoThermalProtection =
        BooleanSetting.of("pixelfix_round_video_thermal_protection", true);

    /**
     * pixelfix: temperature shift; the first time, carries over the old Warmth slider
     * (Warmth 50% looked like +45, i.e. a ~4750 K white).
     */
    public static int getRoundVideoTemperature() {
        int value = roundVideoTemperature.get();
        if (value != TEMPERATURE_UNSET) return value;
        int legacyWarmth = SettingsPreferences.get().getInt(LEGACY_WARMTH_KEY, 50);
        int migrated = Math.round(Math.max(0, Math.min(100, legacyWarmth)) * 0.94f / 5f) * 5;
        roundVideoTemperature.set(migrated);
        return migrated;
    }

    /** pixelfix: ask the camera for no edge sharpening. */
    public static final BooleanSetting roundVideoNaturalDetail =
        BooleanSetting.of("pixelfix_round_video_natural_detail", true);

    /** pixelfix: camera noise reduction, 0 off, 1 light (FAST), 2 strong (HIGH_QUALITY). */
    public static final IntSetting roundVideoNoiseReduction =
        IntSetting.of("pixelfix_round_video_noise_reduction", 1);

    /** pixelfix: S-curve contrast, 0 (flat camera output) to 100 (full smoothstep curve). */
    public static final IntSetting roundVideoContrast =
        IntSetting.of("pixelfix_round_video_contrast", 30);

    /** pixelfix: GPU softening of the recorded image against over-sharpening, 0 to 100. */
    public static final IntSetting roundVideoSoftness =
        IntSetting.of("pixelfix_round_video_softness", 50);

    /**
     * pixelfix: GPU video denoise strength, 0 (off) to 100. Motion-aware temporal averaging plus
     * an edge-preserving spatial filter, scaled by the sensor ISO (RoundVideoOverlayRenderer).
     */
    public static final IntSetting roundVideoDenoise =
        IntSetting.of("pixelfix_round_video_denoise", 60);

    /**
     * pixelfix: Android's Low Light Boost AE mode. Off by default: in dark rooms it drops the
     * frame rate to as low as 10 fps, which looks like freezing.
     */
    public static final BooleanSetting roundVideoLowLightBoost =
        BooleanSetting.of("pixelfix_round_video_low_light_boost2", false);

    /**
     * pixelfix16: each lens button streams straight from its own physical sensor (back:
     * ultrawide / main / telephoto, front: the real sensor) instead of letting the logical
     * camera pick one. Off = the old logical-camera behaviour.
     */
    public static final BooleanSetting roundVideoPhysicalLens =
        BooleanSetting.of("pixelfix_round_video_physical_lens", true);

    public static final BooleanSetting roundVideoComposition =
        BooleanSetting.of("round_video_composition", true);

    public static final EnumSetting<RoundVideoSession.CameraFacing> roundVideoLastCamera =
        EnumSetting.of("round_video_last_camera", RoundVideoSession.CameraFacing.FRONT);

    public static final EnumSetting<SimpleActionBarDoneButton.Style> headerDoneButtonStyle =
        EnumSetting.of("header_done_button_style", SimpleActionBarDoneButton.Style.GLASS);

    public static final EnumSetting<SimpleActionBarDoneButton.Shape> headerDoneButtonShape =
        EnumSetting.of("header_done_button_shape", SimpleActionBarDoneButton.Shape.TEXT);

    private SharedSettings() {
    }
}
