package org.telegram.utils.recorder.round;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.BlackLevelPattern;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.LensShadingMap;
import android.hardware.camera2.params.OisSample;
import android.hardware.camera2.params.RggbChannelVector;
import android.media.Image;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Pair;
import android.util.Rational;
import android.util.SizeF;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * pixelfix (debug only, RAW pipeline phase 2): saves one burst of RAW frames as the sensor
 * delivered them, plus everything needed to develop and merge them on the PC.
 *
 * Folder {@code files/raw-bursts/<yyyyMMdd-HHmmss>-<label>/}:
 * <ul>
 *   <li>{@code frame_NNN.raw10}: packed RAW10 exactly as in the Image plane (rowStride bytes per
 *       row, rows = height), no header;</li>
 *   <li>{@code frames.jsonl}: one JSON object per saved frame (timestamp, exposure, ISO, noise
 *       profile, dynamic black/white level, neutral point, WB gains, CCM, lens shading map,
 *       rolling shutter skew, focus, OIS samples, ...);</li>
 *   <li>{@code static.json}: camera characteristics (CFA, white level, matrices, calibration,
 *       illuminants, intrinsics, distortion, pose, active array...) and the stream layout;</li>
 *   <li>{@code gyro.csv}: gyroscope samples (timestamp_ns,x,y,z in rad/s) on the same clock as
 *       frame timestamps (REALTIME), covering the burst with a margin;</li>
 *   <li>{@code burst.json}: summary (frames saved, drops, write speed).</li>
 * </ul>
 * Frames are written on their own thread straight from the Image buffer (no Java heap copy).
 */
@RequiresApi(api = Build.VERSION_CODES.S)
final class RoundVideoRawBurstWriter {
    interface Callback {
        /** Called on the writer thread once the wanted number of frames is on disk. */
        void onAllFramesWritten();
    }

    private static final long GYRO_MARGIN_NS = 300_000_000L;
    private static final int GYRO_CAPACITY = 4000; // 10 s at 400 Hz

    final File dir;
    private final int wantedFrames;
    private final int fps;
    @Nullable private final String physicalId;
    private final Callback callback;
    private final HandlerThread writerThread;
    private final Handler writerHandler;
    private final Map<Long, TotalCaptureResult> results = new ConcurrentHashMap<>();
    private final List<long[]> savedFrames = new ArrayList<>(); // {timestamp, index}
    private final Object lock = new Object();
    private int acceptedFrames;
    private int writtenFrames;
    private int rejectedBusy;
    private long bytesWritten;
    private long writeNanos;
    private long firstTimestamp;
    private long lastTimestamp;
    private int rowStride;
    private int width;
    private int height;
    private boolean closed;

    // Gyroscope ring, filled from the sensor thread.
    private final SensorManager sensorManager;
    private final long[] gyroTs = new long[GYRO_CAPACITY];
    private final float[] gyroXyz = new float[GYRO_CAPACITY * 3];
    private int gyroCount;
    private int gyroHead;
    private String gyroName = "none";
    private HandlerThread gyroThread;
    private final SensorEventListener gyroListener = new SensorEventListener() {
        @Override
        public void onSensorChanged(SensorEvent event) {
            synchronized (gyroTs) {
                gyroTs[gyroHead] = event.timestamp;
                gyroXyz[gyroHead * 3] = event.values[0];
                gyroXyz[gyroHead * 3 + 1] = event.values[1];
                gyroXyz[gyroHead * 3 + 2] = event.values[2];
                gyroHead = (gyroHead + 1) % GYRO_CAPACITY;
                if (gyroCount < GYRO_CAPACITY) gyroCount++;
            }
        }

        @Override
        public void onAccuracyChanged(Sensor sensor, int accuracy) {
        }
    };

    RoundVideoRawBurstWriter(@NonNull Context context, @NonNull File dir, int wantedFrames, int fps,
            @Nullable String physicalId, @NonNull Callback callback) {
        this.dir = dir;
        this.wantedFrames = wantedFrames;
        this.fps = fps;
        this.physicalId = physicalId;
        this.callback = callback;
        writerThread = new HandlerThread("RawBurstWriter");
        writerThread.start();
        writerHandler = new Handler(writerThread.getLooper());
        sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
    }

    /** Starts the gyroscope ring (call when the stream starts, before the burst). */
    void startGyro() {
        if (sensorManager == null) return;
        Sensor gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (gyro == null) return;
        gyroName = gyro.getName() + " / " + gyro.getVendor() + " minDelayUs=" + gyro.getMinDelay();
        gyroThread = new HandlerThread("RawBurstGyro");
        gyroThread.start();
        sensorManager.registerListener(gyroListener, gyro, SensorManager.SENSOR_DELAY_FASTEST,
                new Handler(gyroThread.getLooper()));
    }

    private boolean recording;

    /** From now on, frames are saved until wantedFrames are taken. */
    void startRecording() {
        synchronized (lock) {
            recording = true;
        }
    }

    /**
     * Raw thread: takes ownership of the image (and closes it) when it is part of the burst.
     * Returns false if the caller must close the image itself.
     */
    boolean offer(@NonNull Image image) {
        final int index;
        synchronized (lock) {
            if (!recording || closed || acceptedFrames >= wantedFrames) return false;
            index = acceptedFrames++;
            long ts = image.getTimestamp();
            if (index == 0) {
                firstTimestamp = ts;
                Image.Plane plane = image.getPlanes()[0];
                rowStride = plane.getRowStride();
                width = image.getWidth();
                height = image.getHeight();
            }
            lastTimestamp = ts;
            savedFrames.add(new long[]{ts, index});
        }
        boolean posted = writerHandler.post(() -> writeFrame(image, index));
        if (!posted) {
            synchronized (lock) {
                rejectedBusy++;
            }
            image.close();
        }
        return true;
    }

    private void writeFrame(@NonNull Image image, int index) {
        long t0 = SystemClock.elapsedRealtimeNanos();
        File file = new File(dir, String.format(Locale.US, "frame_%03d.raw10", index));
        long written = 0;
        try (FileOutputStream out = new FileOutputStream(file); FileChannel channel = out.getChannel()) {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            buffer.rewind();
            while (buffer.hasRemaining()) written += channel.write(buffer);
        } catch (Exception e) {
            FileLog.e(e);
        } finally {
            image.close();
        }
        boolean done;
        synchronized (lock) {
            writtenFrames++;
            bytesWritten += written;
            writeNanos += SystemClock.elapsedRealtimeNanos() - t0;
            done = writtenFrames >= wantedFrames;
        }
        if (done) callback.onAllFramesWritten();
    }

    /** Camera thread: keep results for the frames of the burst window. */
    void onResult(@NonNull TotalCaptureResult result) {
        Long ts = result.get(CaptureResult.SENSOR_TIMESTAMP);
        if (ts == null) return;
        synchronized (lock) {
            if (!recording || closed) return;
        }
        results.put(ts, result);
    }

    boolean isRecording() {
        synchronized (lock) {
            return recording;
        }
    }

    /**
     * Writes metadata, gyro and summary and stops the threads. Call on the camera thread at
     * least ~300 ms after the last frame so results and gyro samples have arrived.
     */
    @NonNull
    String finish(@NonNull CameraCharacteristics streamChars, @NonNull CameraCharacteristics logicalChars,
            @NonNull String label, int format) {
        synchronized (lock) {
            closed = true;
        }
        if (sensorManager != null) sensorManager.unregisterListener(gyroListener);
        if (gyroThread != null) gyroThread.quitSafely();
        writerThread.quitSafely();
        try {
            writerThread.join(3000);
        } catch (InterruptedException ignore) {
        }
        int frames;
        long first;
        long last;
        List<long[]> saved;
        synchronized (lock) {
            frames = writtenFrames;
            first = firstTimestamp;
            last = lastTimestamp;
            saved = new ArrayList<>(savedFrames);
        }
        int withMeta = 0;
        try {
            withMeta = writeFrameMetadata(saved);
            writeStatic(streamChars, logicalChars, label, format);
        } catch (Exception e) {
            FileLog.e(e);
        }
        int gyroSamples = writeGyro(first - GYRO_MARGIN_NS, last + GYRO_MARGIN_NS);
        long period = 1_000_000_000L / Math.max(1, fps);
        int dropped = 0;
        for (int i = 1; i < saved.size(); i++) {
            long gap = saved.get(i)[0] - saved.get(i - 1)[0];
            if (gap > period * 3 / 2) dropped += (int) (Math.round((double) gap / period) - 1);
        }
        double spanMs = (last - first) / 1e6;
        double mbps = writeNanos > 0 ? bytesWritten / 1e6 / (writeNanos / 1e9) : 0;
        String summary = String.format(Locale.US,
                "burst saved: %s%n  %d frames on disk (%d with metadata), span %.1f ms, dropped %d,"
                        + " busy %d, %.1f MB written at %.0f MB/s, %d gyro samples",
                dir.getName(), frames, withMeta, spanMs, dropped, rejectedBusy,
                bytesWritten / 1e6, mbps, gyroSamples);
        try {
            JSONObject json = new JSONObject();
            json.put("label", label);
            json.put("frames", frames);
            json.put("framesWithMetadata", withMeta);
            json.put("wantedFrames", wantedFrames);
            json.put("fps", fps);
            json.put("spanMs", spanMs);
            json.put("droppedFrames", dropped);
            json.put("busyRejected", rejectedBusy);
            json.put("bytesWritten", bytesWritten);
            json.put("writeMBps", mbps);
            json.put("gyroSamples", gyroSamples);
            json.put("gyroSensor", gyroName);
            writeText(new File(dir, "burst.json"), json.toString(2));
        } catch (Exception e) {
            FileLog.e(e);
        }
        return summary;
    }

    private int writeFrameMetadata(@NonNull List<long[]> saved) throws Exception {
        int withMeta = 0;
        StringBuilder sb = new StringBuilder();
        for (long[] frame : saved) {
            TotalCaptureResult total = results.get(frame[0]);
            JSONObject o = new JSONObject();
            o.put("index", frame[1]);
            o.put("file", String.format(Locale.US, "frame_%03d.raw10", frame[1]));
            o.put("timestampNs", frame[0]);
            if (total != null) {
                withMeta++;
                CaptureResult source = total;
                String sourceName = "logical";
                if (physicalId != null) {
                    CaptureResult physical = total.getPhysicalCameraTotalResults().get(physicalId);
                    if (physical != null) {
                        source = physical;
                        sourceName = "physical:" + physicalId;
                    }
                }
                o.put("metadataSource", sourceName);
                putResult(o, source);
                o.put("activePhysicalId", total.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID));
                o.put("logicalZoomRatio", total.get(CaptureResult.CONTROL_ZOOM_RATIO));
                o.put("frameNumber", total.getFrameNumber());
            } else {
                o.put("metadataSource", "missing");
            }
            sb.append(o.toString()).append('\n');
        }
        writeText(new File(dir, "frames.jsonl"), sb.toString());
        return withMeta;
    }

    private static void putResult(@NonNull JSONObject o, @NonNull CaptureResult r) throws JSONException {
        o.put("exposureNs", r.get(CaptureResult.SENSOR_EXPOSURE_TIME));
        o.put("iso", r.get(CaptureResult.SENSOR_SENSITIVITY));
        o.put("postRawSensitivityBoost", r.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST));
        o.put("frameDurationNs", r.get(CaptureResult.SENSOR_FRAME_DURATION));
        o.put("rollingShutterSkewNs", r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW));
        Pair<Double, Double>[] noise = r.get(CaptureResult.SENSOR_NOISE_PROFILE);
        if (noise != null) {
            JSONArray a = new JSONArray();
            for (Pair<Double, Double> p : noise) a.put(new JSONArray().put(p.first).put(p.second));
            o.put("noiseProfile", a); // per CFA channel: [S, O], variance = S * x + O (x in 0..1)
        }
        float[] black = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        if (black != null) o.put("dynamicBlackLevel", floats(black));
        o.put("dynamicWhiteLevel", r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL));
        Rational[] neutral = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
        if (neutral != null) o.put("neutralColorPoint", rationals(neutral));
        RggbChannelVector gains = r.get(CaptureResult.COLOR_CORRECTION_GAINS);
        if (gains != null) {
            o.put("colorCorrectionGains", new JSONArray().put(gains.getRed())
                    .put(gains.getGreenEven()).put(gains.getGreenOdd()).put(gains.getBlue()));
        }
        ColorSpaceTransform ccm = r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        if (ccm != null) o.put("colorCorrectionTransform", transform(ccm));
        o.put("colorCorrectionMode", r.get(CaptureResult.COLOR_CORRECTION_MODE));
        LensShadingMap shading = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP);
        if (shading != null) {
            JSONObject s = new JSONObject();
            s.put("rows", shading.getRowCount());
            s.put("columns", shading.getColumnCount());
            float[] factors = new float[shading.getGainFactorCount()];
            shading.copyGainFactors(factors, 0);
            s.put("gains", floats(factors)); // [R, Geven, Godd, B] per point, row-major
            o.put("lensShadingMap", s);
        }
        o.put("focusDistanceDiopters", r.get(CaptureResult.LENS_FOCUS_DISTANCE));
        o.put("focalLengthMm", r.get(CaptureResult.LENS_FOCAL_LENGTH));
        o.put("aperture", r.get(CaptureResult.LENS_APERTURE));
        o.put("lensState", r.get(CaptureResult.LENS_STATE));
        o.put("afState", r.get(CaptureResult.CONTROL_AF_STATE));
        o.put("aeState", r.get(CaptureResult.CONTROL_AE_STATE));
        o.put("awbState", r.get(CaptureResult.CONTROL_AWB_STATE));
        o.put("aeMode", r.get(CaptureResult.CONTROL_AE_MODE));
        o.put("oisMode", r.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE));
        float[] intrinsics = r.get(CaptureResult.LENS_INTRINSIC_CALIBRATION);
        if (intrinsics != null) o.put("lensIntrinsics", floats(intrinsics));
        float[] distortion = r.get(CaptureResult.LENS_DISTORTION);
        if (distortion != null) o.put("lensDistortion", floats(distortion));
        Rect crop = r.get(CaptureResult.SCALER_CROP_REGION);
        if (crop != null) o.put("cropRegion", rect(crop));
        OisSample[] ois = r.get(CaptureResult.STATISTICS_OIS_SAMPLES);
        if (ois != null && ois.length > 0) {
            JSONArray a = new JSONArray();
            for (OisSample s : ois) {
                a.put(new JSONArray().put(s.getTimestamp()).put(s.getXshift()).put(s.getYshift()));
            }
            o.put("oisSamples", a); // [timestampNs, xShiftPx, yShiftPx]
        }
    }

    private void writeStatic(@NonNull CameraCharacteristics c, @NonNull CameraCharacteristics logical,
            @NonNull String label, int format) throws Exception {
        JSONObject o = new JSONObject();
        o.put("label", label);
        o.put("physicalId", physicalId);
        o.put("device", Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + ")");
        o.put("fingerprint", Build.FINGERPRINT);
        o.put("app", "Warmgram debug, RoundVideoRawBurstWriter v1");
        JSONObject stream = new JSONObject();
        stream.put("format", format == android.graphics.ImageFormat.RAW10 ? "RAW10" : String.valueOf(format));
        stream.put("width", width);
        stream.put("height", height);
        stream.put("rowStrideBytes", rowStride);
        stream.put("fps", fps);
        stream.put("packing", "RAW10: 4 pixels in 5 bytes; bytes 0-3 = high 8 bits of p0..p3,"
                + " byte 4 = low 2 bits (p0 in bits 1:0 ... p3 in bits 7:6)");
        o.put("stream", stream);
        Integer cfaInt = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        o.put("colorFilterArrangement", cfaName(cfaInt));
        o.put("whiteLevel", c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL));
        BlackLevelPattern blp = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN);
        if (blp != null) {
            int[] b = new int[4];
            blp.copyTo(b, 0);
            o.put("blackLevelPattern", new JSONArray().put(b[0]).put(b[1]).put(b[2]).put(b[3]));
        }
        Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (active != null) o.put("activeArraySize", rect(active));
        Rect preCorrection = c.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        if (preCorrection != null) o.put("preCorrectionActiveArraySize", rect(preCorrection));
        android.util.Size pixelArray = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        if (pixelArray != null) {
            o.put("pixelArraySize", new JSONArray().put(pixelArray.getWidth()).put(pixelArray.getHeight()));
        }
        SizeF physicalSize = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (physicalSize != null) {
            o.put("sensorPhysicalSizeMm", new JSONArray().put(physicalSize.getWidth()).put(physicalSize.getHeight()));
        }
        o.put("sensorOrientation", c.get(CameraCharacteristics.SENSOR_ORIENTATION));
        o.put("lensFacing", c.get(CameraCharacteristics.LENS_FACING));
        o.put("timestampSource", c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE));
        o.put("referenceIlluminant1", c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1));
        Byte ill2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2);
        o.put("referenceIlluminant2", ill2 == null ? null : ill2.intValue());
        putTransform(o, "colorMatrix1", c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1));
        putTransform(o, "colorMatrix2", c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2));
        putTransform(o, "forwardMatrix1", c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1));
        putTransform(o, "forwardMatrix2", c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2));
        putTransform(o, "calibrationTransform1", c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1));
        putTransform(o, "calibrationTransform2", c.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2));
        float[] intrinsics = c.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
        if (intrinsics != null) o.put("lensIntrinsics", floats(intrinsics));
        float[] distortion = c.get(CameraCharacteristics.LENS_DISTORTION);
        if (distortion != null) o.put("lensDistortion", floats(distortion));
        float[] rotation = c.get(CameraCharacteristics.LENS_POSE_ROTATION);
        if (rotation != null) o.put("lensPoseRotation", floats(rotation));
        float[] translation = c.get(CameraCharacteristics.LENS_POSE_TRANSLATION);
        if (translation != null) o.put("lensPoseTranslation", floats(translation));
        o.put("lensPoseReference", c.get(CameraCharacteristics.LENS_POSE_REFERENCE));
        float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (focal != null) o.put("focalLengthsMm", floats(focal));
        float[] apertures = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES);
        if (apertures != null) o.put("apertures", floats(apertures));
        o.put("minimumFocusDistanceDiopters", c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE));
        o.put("hyperfocalDistanceDiopters", c.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE));
        int[] ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
        if (ois != null) {
            JSONArray a = new JSONArray();
            for (int m : ois) a.put(m);
            o.put("availableOisModes", a);
        }
        o.put("gyroSensor", gyroName);
        o.put("note", "Lens shading is NOT applied to RAW. Intrinsics are in active-array pixels;"
                + " a 1920x1368 RAW from a 3840x2736 array is 2x2 binned.");
        if (logical != c) {
            Rect logicalActive = logical.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            if (logicalActive != null) o.put("logicalActiveArraySize", rect(logicalActive));
        }
        writeText(new File(dir, "static.json"), o.toString(2));
    }

    private int writeGyro(long fromNs, long toNs) {
        StringBuilder sb = new StringBuilder("timestamp_ns,x,y,z\n");
        int n = 0;
        synchronized (gyroTs) {
            int start = (gyroHead - gyroCount + GYRO_CAPACITY) % GYRO_CAPACITY;
            for (int i = 0; i < gyroCount; i++) {
                int k = (start + i) % GYRO_CAPACITY;
                long ts = gyroTs[k];
                if (ts < fromNs || ts > toNs) continue;
                sb.append(ts).append(',')
                        .append(gyroXyz[k * 3]).append(',')
                        .append(gyroXyz[k * 3 + 1]).append(',')
                        .append(gyroXyz[k * 3 + 2]).append('\n');
                n++;
            }
        }
        try {
            writeText(new File(dir, "gyro.csv"), sb.toString());
        } catch (Exception e) {
            FileLog.e(e);
        }
        return n;
    }

    /** Stops everything without writing metadata (burst aborted). */
    void abort() {
        synchronized (lock) {
            closed = true;
        }
        if (sensorManager != null) sensorManager.unregisterListener(gyroListener);
        if (gyroThread != null) gyroThread.quitSafely();
        writerThread.quitSafely();
    }

    // ---------------------------------------------------------------- JSON helpers

    private static void putTransform(@NonNull JSONObject o, @NonNull String key,
            @Nullable ColorSpaceTransform t) throws JSONException {
        if (t != null) o.put(key, transform(t));
    }

    @NonNull
    private static JSONArray transform(@NonNull ColorSpaceTransform t) throws JSONException {
        JSONArray a = new JSONArray();
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 3; col++) a.put(t.getElement(col, row).doubleValue());
        }
        return a; // row-major 3x3
    }

    @NonNull
    private static JSONArray rationals(@NonNull Rational[] values) throws JSONException {
        JSONArray a = new JSONArray();
        for (Rational r : values) a.put(r.doubleValue());
        return a;
    }

    @NonNull
    private static JSONArray floats(@NonNull float[] values) throws JSONException {
        JSONArray a = new JSONArray();
        for (float v : values) a.put((double) v);
        return a;
    }

    @NonNull
    private static JSONArray rect(@NonNull Rect r) {
        return new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom);
    }

    @NonNull
    private static String cfaName(@Nullable Integer cfa) {
        if (cfa == null) return "unknown";
        switch (cfa) {
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB: return "RGGB";
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG: return "GRBG";
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG: return "GBRG";
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR: return "BGGR";
            case CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB: return "RGB";
            default: return "code" + cfa;
        }
    }

    private static void writeText(@NonNull File file, @NonNull String text) throws Exception {
        try (Writer w = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            w.write(text);
        }
    }
}
