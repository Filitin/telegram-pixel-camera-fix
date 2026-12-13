package org.telegram.utils.recorder.round;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.annotation.NonNull;

import org.telegram.utils.settings.SharedSettings;

/**
 * pixelfix: thermal protection for the 640x640 / 2.5 Mbps round video profile.
 *
 * <p>Recording at 640x640 (and 60 fps) keeps the camera, ISP, GPU denoise and encoder busier
 * than Telegram's default profile, so back-to-back recordings warm the phone. This reads the
 * system thermal state (PowerManager thermal status, API 29, and thermal headroom, API 30) and
 * scales the profile down before Android throttles the whole phone:</p>
 * <ul>
 *   <li>{@link Level#WARM}: 60 fps recordings start at 30 fps.</li>
 *   <li>{@link Level#HOT}: also 480x480 output and at most {@link #HOT_PEAK_BITRATE}; a 60 fps
 *       recording already running drops its camera to 30 fps.</li>
 * </ul>
 * <p>Switched off by {@link SharedSettings#roundVideoThermalProtection}.</p>
 */
public final class RoundVideoThermalGuard {

    /** How warm the phone is, as far as recording is concerned. */
    public enum Level { NORMAL, WARM, HOT }

    /** Peak bitrate while the phone is hot. */
    static final int HOT_PEAK_BITRATE = 1_500_000;

    /** Thermal headroom (forecast 10 s ahead) treated as warm / hot; 1.0 = heavy throttling. */
    private static final float WARM_HEADROOM = 0.85f;
    private static final float HOT_HEADROOM = 1.0f;
    private static final int FORECAST_SECONDS = 10;
    /** getThermalHeadroom() returns NaN when called more often than about once a second. */
    private static final long POLL_INTERVAL_MS = 2_000L;

    private static volatile Level lastLevel = Level.NORMAL;
    private static long lastPollMs;

    private RoundVideoThermalGuard() {}

    /** Reads the thermal state now. Call from any thread, at most every couple of seconds. */
    @NonNull
    public static Level currentLevel(@NonNull Context context) {
        if (!SharedSettings.roundVideoThermalProtection.get()
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            lastLevel = Level.NORMAL;
            return Level.NORMAL;
        }
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (power == null) return Level.NORMAL;
        int status = power.getCurrentThermalStatus();
        float headroom = Float.NaN;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            headroom = power.getThermalHeadroom(FORECAST_SECONDS);
        }
        Level level;
        if (status >= PowerManager.THERMAL_STATUS_SEVERE
                || !Float.isNaN(headroom) && headroom >= HOT_HEADROOM) {
            level = Level.HOT;
        } else if (status >= PowerManager.THERMAL_STATUS_MODERATE
                || !Float.isNaN(headroom) && headroom >= WARM_HEADROOM) {
            level = Level.WARM;
        } else {
            level = Level.NORMAL;
        }
        lastPollMs = SystemClock.elapsedRealtime();
        lastLevel = level;
        return level;
    }

    /** Like {@link #currentLevel} but re-reads at most every {@link #POLL_INTERVAL_MS}. */
    @NonNull
    static synchronized Level pollLevel(@NonNull Context context) {
        if (SystemClock.elapsedRealtime() - lastPollMs < POLL_INTERVAL_MS) return lastLevel;
        return currentLevel(context);
    }

    /** Last level read by anyone; cheap, for the encoder thread. */
    @NonNull
    static Level lastKnownLevel() {
        return lastLevel;
    }

    @NonNull
    public static RoundVideoSession.FrameRate frameRateFor(
            @NonNull Level level,
            @NonNull RoundVideoSession.FrameRate requested
    ) {
        return level == Level.NORMAL ? requested : RoundVideoSession.FrameRate.FPS_30;
    }

    @NonNull
    public static RoundVideoSession.OutputResolution outputFor(
            @NonNull Level level,
            @NonNull RoundVideoSession.OutputResolution requested
    ) {
        return level == Level.HOT && requested == RoundVideoSession.OutputResolution.P640
                ? RoundVideoSession.OutputResolution.P480
                : requested;
    }

    public static int peakBitrateFor(@NonNull Level level, int requested) {
        return level == Level.HOT ? Math.min(requested, HOT_PEAK_BITRATE) : requested;
    }
}
