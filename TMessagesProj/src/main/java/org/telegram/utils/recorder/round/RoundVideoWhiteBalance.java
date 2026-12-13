package org.telegram.utils.recorder.round;

import android.hardware.camera2.CameraMetadata;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * pixelfix: colour temperature control for round videos.
 *
 * <p>Two layers:</p>
 * <ol>
 *   <li><b>Camera white balance</b> ({@link Mode}): the camera's own AWB, or one of its fixed
 *       presets (daylight, cloudy, ...). A fixed preset does not drift while you move, and
 *       Cloudy/Shade keep warm light warm instead of neutralising it.</li>
 *   <li><b>Temperature and tint shift</b> on the GPU: a real white balance move along the
 *       black-body (Planckian) curve, done in linear light with the Bradford chromatic adaptation
 *       transform, the same maths photo editors use. Temperature is in steps of 1.2 mired: +45
 *       turns a neutral 6500 K white into the white of ~4750 K light (warmer), -45 into ~10000 K
 *       (cooler). Tint moves across the curve: + is magenta, - is green. Brightness of white
 *       stays the same.</li>
 * </ol>
 * <p>{@link #gradeMatrix} is computed once per recording; the shader applies it per pixel.</p>
 */
public final class RoundVideoWhiteBalance {

    /** Camera white balance mode, stored by index in SharedSettings. */
    public enum Mode {
        AUTO("Auto", CameraMetadata.CONTROL_AWB_MODE_AUTO),
        DAYLIGHT("Daylight", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
        CLOUDY("Cloudy", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT),
        SHADE("Shade", CameraMetadata.CONTROL_AWB_MODE_SHADE),
        TWILIGHT("Twilight", CameraMetadata.CONTROL_AWB_MODE_TWILIGHT),
        INDOOR("Indoor (bulb)", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
        FLUORESCENT("Fluorescent", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT),
        WARM_FLUORESCENT("Warm fluorescent", CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT);

        public final String label;
        final int awbMode;

        Mode(String label, int awbMode) {
            this.label = label;
            this.awbMode = awbMode;
        }

        @NonNull
        public static Mode fromIndex(int index) {
            Mode[] all = values();
            return index >= 0 && index < all.length ? all[index] : AUTO;
        }
    }

    /** Slider range for temperature and tint. */
    public static final int SLIDER_LIMIT = 100;
    /** Mired added per temperature step (positive = warmer picture). */
    private static final double MIRED_PER_STEP = 1.2;
    /** CIE 1960 uv distance per tint step, across the Planckian curve. */
    private static final double DUV_PER_STEP = 0.0002;
    private static final double NEUTRAL_CCT = 6504.0;

    private static final double[][] XYZ_FROM_SRGB = {
            {0.4124564, 0.3575761, 0.1804375},
            {0.2126729, 0.7151522, 0.0721750},
            {0.0193339, 0.1191920, 0.9503041}
    };
    private static final double[][] SRGB_FROM_XYZ = invert(XYZ_FROM_SRGB);
    private static final double[][] BRADFORD = {
            {0.8951, 0.2664, -0.1614},
            {-0.7502, 1.7135, 0.0367},
            {0.0389, -0.0685, 1.0296}
    };
    private static final double[][] BRADFORD_INVERSE = invert(BRADFORD);

    private RoundVideoWhiteBalance() {}

    /** Kelvin of the light whose white a neutral 6500 K white is turned into. */
    public static int targetKelvin(int temperature) {
        return (int) Math.round(kelvinFor(temperature));
    }

    /** Short label for the settings slider, e.g. "+45 warm" or "Neutral". */
    @NonNull
    public static String temperatureLabel(int temperature) {
        if (temperature == 0) return "Neutral";
        return String.format(Locale.US, "%+d %s (%d K)", temperature,
                temperature > 0 ? "warm" : "cool", targetKelvin(temperature));
    }

    @NonNull
    public static String tintLabel(int tint) {
        if (tint == 0) return "Neutral";
        return String.format(Locale.US, "%+d %s", tint, tint > 0 ? "magenta" : "green");
    }

    /**
     * Linear-light sRGB matrix for a temperature and tint shift, column-major for a GLSL mat3,
     * or null when both are 0 (no shift needed).
     */
    @Nullable
    public static float[] gradeMatrix(int temperature, int tint) {
        temperature = clamp(temperature);
        tint = clamp(tint);
        if (temperature == 0 && tint == 0) return null;
        double[] source = whiteXyz(NEUTRAL_CCT, 0.0);
        // + tint is magenta, which lies below the curve (towards -v)
        double[] target = whiteXyz(kelvinFor(temperature), -tint * DUV_PER_STEP);
        double[] lmsSource = multiply(BRADFORD, source);
        double[] lmsTarget = multiply(BRADFORD, target);
        double[][] scale = {
                {lmsTarget[0] / lmsSource[0], 0, 0},
                {0, lmsTarget[1] / lmsSource[1], 0},
                {0, 0, lmsTarget[2] / lmsSource[2]}
        };
        double[][] m = multiply(SRGB_FROM_XYZ,
                multiply(BRADFORD_INVERSE, multiply(scale, multiply(BRADFORD, XYZ_FROM_SRGB))));
        float[] columnMajor = new float[9];
        for (int column = 0; column < 3; column++) {
            for (int row = 0; row < 3; row++) {
                columnMajor[column * 3 + row] = (float) m[row][column];
            }
        }
        return columnMajor;
    }

    private static int clamp(int value) {
        return Math.max(-SLIDER_LIMIT, Math.min(SLIDER_LIMIT, value));
    }

    private static double kelvinFor(int temperature) {
        double mired = 1_000_000.0 / NEUTRAL_CCT + clamp(temperature) * MIRED_PER_STEP;
        return Math.max(1700.0, Math.min(25_000.0, 1_000_000.0 / mired));
    }

    /** XYZ (Y = 1) of a white on the Planckian curve, moved {@code duv} across it. */
    @NonNull
    private static double[] whiteXyz(double kelvin, double duv) {
        double[] xy = planckianXy(kelvin);
        double[] uv = xyToUv(xy[0], xy[1]);
        if (duv != 0.0) {
            double[] next = xyToUv(planckianXy(kelvin + 1.0)[0], planckianXy(kelvin + 1.0)[1]);
            double du = next[0] - uv[0];
            double dv = next[1] - uv[1];
            double length = Math.hypot(du, dv);
            double nu = -dv / length;
            double nv = du / length;
            if (nv < 0) {
                nu = -nu;
                nv = -nv;
            }
            uv[0] += duv * nu;
            uv[1] += duv * nv;
            xy = uvToXy(uv[0], uv[1]);
        }
        return new double[]{xy[0] / xy[1], 1.0, (1.0 - xy[0] - xy[1]) / xy[1]};
    }

    /** Kim et al. cubic spline approximation of the Planckian locus, 1667-25000 K. */
    @NonNull
    private static double[] planckianXy(double t) {
        double t2 = t * t;
        double t3 = t2 * t;
        double x = t < 4000
                ? -0.2661239e9 / t3 - 0.2343589e6 / t2 + 0.8776956e3 / t + 0.179910
                : -3.0258469e9 / t3 + 2.1070379e6 / t2 + 0.2226347e3 / t + 0.240390;
        double x2 = x * x;
        double x3 = x2 * x;
        double y;
        if (t < 2222) {
            y = -1.1063814 * x3 - 1.34811020 * x2 + 2.18555832 * x - 0.20219683;
        } else if (t < 4000) {
            y = -0.9549476 * x3 - 1.37418593 * x2 + 2.09137015 * x - 0.16748867;
        } else {
            y = 3.0817580 * x3 - 5.87338670 * x2 + 3.75112997 * x - 0.37001483;
        }
        return new double[]{x, y};
    }

    @NonNull
    private static double[] xyToUv(double x, double y) {
        double d = -2.0 * x + 12.0 * y + 3.0;
        return new double[]{4.0 * x / d, 6.0 * y / d};
    }

    @NonNull
    private static double[] uvToXy(double u, double v) {
        double d = 2.0 * u - 8.0 * v + 4.0;
        return new double[]{3.0 * u / d, 2.0 * v / d};
    }

    @NonNull
    private static double[] multiply(@NonNull double[][] m, @NonNull double[] v) {
        double[] r = new double[3];
        for (int i = 0; i < 3; i++) r[i] = m[i][0] * v[0] + m[i][1] * v[1] + m[i][2] * v[2];
        return r;
    }

    @NonNull
    private static double[][] multiply(@NonNull double[][] a, @NonNull double[][] b) {
        double[][] r = new double[3][3];
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                r[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
            }
        }
        return r;
    }

    @NonNull
    private static double[][] invert(@NonNull double[][] m) {
        double a = m[0][0], b = m[0][1], c = m[0][2];
        double d = m[1][0], e = m[1][1], f = m[1][2];
        double g = m[2][0], h = m[2][1], i = m[2][2];
        double det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g);
        return new double[][]{
                {(e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det},
                {(f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det},
                {(d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det}
        };
    }
}
