package org.telegram.utils.recorder.round;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import org.telegram.messenger.FileLog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * pixelfix (debug only): RAW feasibility probe for the RAW video pipeline, phase 1.
 *
 * Streams RAW10 (optionally from one physical camera of a logical multi-camera) together
 * with a preview stream inside ONE camera device, for a fixed time, and measures real RAW
 * fps, dropped frames, failed captures, lost buffers, device errors and heat. Opens only a
 * single camera device: two open devices crash the Pixel HAL ("Concurrent call detected").
 * Has nothing to do with the recorder; nothing here runs unless the debug screen starts it.
 */
@RequiresApi(api = Build.VERSION_CODES.S)
public final class RoundVideoRawProbe {
    private static final String TAG = "pixelfix rawprobe ";
    private static final int REPORT_INTERVAL_MS = 5_000;
    public static final int PREVIEW_NONE = 0;
    public static final int PREVIEW_LOGICAL = 1;
    public static final int PREVIEW_PHYSICAL = 2;
    /** Use the lowest zoom the logical camera allows (front: 0.896x = full physical 7). */
    public static final float ZOOM_MIN = -1f;

    public interface Listener {
        /** Called on the main thread. */
        void onLine(@NonNull String line);

        /** Called on the main thread once the run is over (passed or not). */
        void onFinished(@NonNull Config config, boolean passed, @NonNull String summary);

        /** Called on the main thread after queryAll; supported[i] is null when the HAL can't say. */
        void onQueryDone(@NonNull Config[] configs, @NonNull Boolean[] supported);
    }

    public static final class Config {
        @NonNull public final String label;
        @NonNull public final String logicalId;
        @Nullable public final String physicalId;
        public final int rawWidth;
        public final int rawHeight;
        public final int fps;
        public final float zoom;
        public final int durationSec;
        /** ImageFormat of the measured stream: RAW10, RAW_SENSOR or YUV_420_888 (diagnostic). */
        public final int format;
        public final int previewMode;
        public final int previewWidth;
        public final int previewHeight;
        /** Pass the request as session parameters (fps range, zoom) when configuring. */
        public final boolean sessionParams;
        /** pixelfix phase 2: save this many RAW frames after the warm-up (0 = probe only). */
        public int burstFrames;
        @NonNull public String burstTag = "";

        public Config(@NonNull String label, @NonNull String logicalId, @Nullable String physicalId,
                int rawWidth, int rawHeight, int fps, float zoom, int durationSec) {
            this(label, logicalId, physicalId, ImageFormat.RAW10, rawWidth, rawHeight, fps, zoom,
                    durationSec, PREVIEW_LOGICAL, 1920, 1080, true);
        }

        public Config(@NonNull String label, @NonNull String logicalId, @Nullable String physicalId,
                int format, int rawWidth, int rawHeight, int fps, float zoom, int durationSec,
                int previewMode, int previewWidth, int previewHeight, boolean sessionParams) {
            this.label = label;
            this.logicalId = logicalId;
            this.physicalId = physicalId;
            this.format = format;
            this.rawWidth = rawWidth;
            this.rawHeight = rawHeight;
            this.fps = fps;
            this.zoom = zoom;
            this.durationSec = durationSec;
            this.previewMode = previewMode;
            this.previewWidth = previewWidth;
            this.previewHeight = previewHeight;
            this.sessionParams = sessionParams;
        }

        @NonNull
        public Config withDuration(int seconds) {
            Config c = new Config(label, logicalId, physicalId, format, rawWidth, rawHeight, fps, zoom,
                    seconds, previewMode, previewWidth, previewHeight, sessionParams);
            c.burstFrames = burstFrames;
            c.burstTag = burstTag;
            return c;
        }

        @NonNull
        Config asBurst(int frames, @NonNull String tag) {
            burstFrames = frames;
            burstTag = tag;
            return this;
        }

        @NonNull
        String formatName() {
            if (format == ImageFormat.RAW10) return "RAW10";
            if (format == ImageFormat.RAW_SENSOR) return "RAW_SENSOR";
            if (format == ImageFormat.YUV_420_888) return "YUV";
            return "fmt" + format;
        }
    }

    /** A: the target. B: same with the logical camera on physical 8. C-E: the fallbacks. */
    public static final Config FRONT_1368_60 = new Config(
            "A front phys7 RAW10 1920x1368 @60, zoom min", "1", "7", 1920, 1368, 60, ZOOM_MIN, 60);
    public static final Config FRONT_1368_60_ZOOM1 = new Config(
            "B front phys7 RAW10 1920x1368 @60, zoom 1.0", "1", "7", 1920, 1368, 60, 1.0f, 15);
    public static final Config FRONT_1080_60 = new Config(
            "C front phys7 RAW10 1920x1080 @60, zoom min", "1", "7", 1920, 1080, 60, ZOOM_MIN, 60);
    public static final Config FRONT_1368_30 = new Config(
            "D front phys7 RAW10 1920x1368 @30, zoom min", "1", "7", 1920, 1368, 30, ZOOM_MIN, 60);
    public static final Config BACK_1532_60 = new Config(
            "E back logical0 RAW10 2032x1532 @60, zoom 1.0", "0", null, 2032, 1532, 60, 1.0f, 60);

    // Front query matrix (pixelfix13). Order = preference for the follow-up 60 s stream.
    // Q7 (physical YUV) is diagnostic only: does the HAL accept physical streams at all?
    private static final int RAW10 = ImageFormat.RAW10;
    private static final int RAW16 = ImageFormat.RAW_SENSOR;
    public static final Config Q1 = new Config("Q1 phys7 RAW10 1920x1368 @60 + preview on phys7",
            "1", "7", RAW10, 1920, 1368, 60, ZOOM_MIN, 60, PREVIEW_PHYSICAL, 1920, 1080, true);
    public static final Config Q2 = new Config("Q2 phys7 RAW10 1920x1368 @60 + logical preview 1280x720",
            "1", "7", RAW10, 1920, 1368, 60, ZOOM_MIN, 60, PREVIEW_LOGICAL, 1280, 720, true);
    public static final Config Q3 = new Config("Q3 phys7 RAW10 1920x1368 @60 + logical preview, no session params",
            "1", "7", RAW10, 1920, 1368, 60, ZOOM_MIN, 60, PREVIEW_LOGICAL, 1920, 1080, false);
    public static final Config Q4 = new Config("Q4 phys7 RAW_SENSOR 1920x1368 @60 + logical preview",
            "1", "7", RAW16, 1920, 1368, 60, ZOOM_MIN, 60, PREVIEW_LOGICAL, 1920, 1080, true);
    public static final Config Q5 = new Config("Q5 phys7 RAW10 3840x2160 @60 + logical preview",
            "1", "7", RAW10, 3840, 2160, 60, ZOOM_MIN, 60, PREVIEW_LOGICAL, 1920, 1080, true);
    public static final Config Q6 = new Config("Q6 phys7 RAW10 1920x1368 @60, RAW only (no preview)",
            "1", "7", RAW10, 1920, 1368, 60, ZOOM_MIN, 60, PREVIEW_NONE, 0, 0, true);
    public static final Config Q7 = new Config("Q7 phys7 YUV 1920x1080 @60 + logical preview (diagnostic)",
            "1", "7", ImageFormat.YUV_420_888, 1920, 1080, 60, ZOOM_MIN, 20, PREVIEW_LOGICAL, 1920, 1080, true);
    public static final Config Q8 = new Config("Q8 logical RAW10 3440x2448 @30 + preview",
            "1", null, RAW10, 3440, 2448, 30, 1.0f, 60, PREVIEW_LOGICAL, 1920, 1080, true);
    public static final Config Q9 = new Config("Q9 logical RAW_SENSOR 3440x2448 @30 + preview",
            "1", null, RAW16, 3440, 2448, 30, 1.0f, 60, PREVIEW_LOGICAL, 1920, 1080, true);
    public static final Config Q10 = new Config("Q10 logical RAW10 3440x2448 @30, RAW only",
            "1", null, RAW10, 3440, 2448, 30, 1.0f, 60, PREVIEW_NONE, 0, 0, true);
    public static final Config Q11 = new Config("Q11 phys7 RAW10 1920x1368 @60 + logical preview, zoom 1.0",
            "1", "7", RAW10, 1920, 1368, 60, 1.0f, 60, PREVIEW_LOGICAL, 1920, 1080, true);

    // Phase 2 bursts: 1 s of RAW after a 1.5 s warm-up (AE/AF/AWB settle, preview to aim).
    public static final Config BURST_FRONT_60 = new Config("Burst front 60 fps (1 s, phys 7)",
            "1", "7", RAW10, 1920, 1368, 60, ZOOM_MIN, 12, PREVIEW_PHYSICAL, 1920, 1080, true)
            .asBurst(60, "front60");
    public static final Config BURST_FRONT_30 = new Config("Burst front 30 fps (1 s, phys 7)",
            "1", "7", RAW10, 1920, 1368, 30, ZOOM_MIN, 12, PREVIEW_PHYSICAL, 1920, 1080, true)
            .asBurst(30, "front30");
    public static final Config BURST_BACK_60 = new Config("Burst back 60 fps (1 s, main lens)",
            "0", null, RAW10, 2032, 1532, 60, 1.0f, 12, PREVIEW_LOGICAL, 1920, 1080, true)
            .asBurst(60, "back60");
    public static final Config BURST_BACK_30 = new Config("Burst back 30 fps (1 s, main lens)",
            "0", null, RAW10, 2032, 1532, 30, 1.0f, 12, PREVIEW_LOGICAL, 1920, 1080, true)
            .asBurst(30, "back30");
    private static final long BURST_WARMUP_MS = 1500;

    @NonNull
    public static Config[] burstPresets() {
        return new Config[]{BURST_FRONT_60, BURST_FRONT_30, BURST_BACK_60, BURST_BACK_30};
    }

    @NonNull
    public static Config[] frontQueryMatrix() {
        return new Config[]{Q1, Q2, Q3, Q4, Q5, Q6, Q11, Q7, Q8, Q9, Q10};
    }

    @NonNull
    public static Config[] presets() {
        return new Config[]{FRONT_1368_60, FRONT_1368_60_ZOOM1, FRONT_1080_60, FRONT_1368_30, BACK_1532_60,
                Q1, Q2, Q3, Q4, Q5, Q6, Q7, Q8, Q9, Q10, Q11};
    }

    private final Context context;
    private final CameraManager cameraManager;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private HandlerThread cameraThread;
    private HandlerThread rawThread;
    private Handler cameraHandler;
    private Executor cameraExecutor;

    // Owned by the camera thread.
    private Config config;
    private SurfaceTexture previewTexture;
    private Surface previewSurface;
    private ImageReader rawReader;
    private Surface rawSurface;
    private CameraDevice device;
    private CameraCaptureSession session;
    private boolean running;
    private boolean querying;
    private boolean finished;
    private final StringBuilder report = new StringBuilder();
    private String failReason;
    private long streamStartMs;
    private boolean loggedMetadataKeys;
    private float zoomUsed = Float.NaN;
    private volatile RoundVideoRawBurstWriter burstWriter;
    private String burstSummary;

    // Shared counters; guarded by "stats".
    private final Object stats = new Object();
    private long rawFrames;
    private long rawFirstTs;
    private long rawLastTs;
    private long rawDropped;
    private long rawMaxGapNs;
    private long rawWindowFrames;
    private long rawWindowStartNs;
    private long previewFrames;
    private long previewWindowFrames;
    private long results;
    private long failures;
    private long rawLost;
    private long previewLost;
    private long otherLost;
    private long sequenceAborts;
    private long lastExposureNs;
    private int lastIso;
    private long lastFrameDurationNs;
    private String lastActivePhysical = "?";
    private long maxExposureNs;
    private int maxIso;
    private String firstFailures = "";
    private int deviceErrors;

    public RoundVideoRawProbe(@NonNull Context context, @NonNull Listener listener) {
        this.context = context.getApplicationContext();
        this.cameraManager = (CameraManager) this.context.getSystemService(Context.CAMERA_SERVICE);
        this.listener = listener;
    }

    /** Starts one run. The texture must stay alive until onFinished. */
    public void start(@NonNull Config config, @NonNull SurfaceTexture texture) {
        ensureThreads();
        cameraHandler.post(() -> startOnCameraThread(config, texture));
    }

    /** Stops the current run early (it is reported as interrupted). */
    public void stop(@NonNull String reason) {
        if (cameraHandler == null) return;
        cameraHandler.post(() -> finish(reason));
    }

    /** Ends the probe threads. Call after stop() when the screen goes away. */
    public void release() {
        if (cameraHandler == null) return;
        cameraHandler.post(() -> {
            finish("screen closed");
            HandlerThread camera = cameraThread;
            HandlerThread raw = rawThread;
            cameraThread = null;
            rawThread = null;
            cameraHandler = null;
            if (raw != null) raw.quitSafely();
            if (camera != null) camera.quitSafely();
        });
    }

    /** The preview TextureView drew a new camera frame (main thread). */
    public void onPreviewFrame() {
        synchronized (stats) {
            previewFrames++;
            previewWindowFrames++;
        }
    }

    private void ensureThreads() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("RawProbeCamera");
        cameraThread.start();
        rawThread = new HandlerThread("RawProbeRaw");
        rawThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        Handler h = cameraHandler;
        cameraExecutor = h::post;
    }

    // ---------------------------------------------------------------- camera thread

    @SuppressLint("MissingPermission")
    private void startOnCameraThread(@NonNull Config config, @NonNull SurfaceTexture texture) {
        if (running) {
            line("busy: a run is already going");
            return;
        }
        resetState(config, texture);
        running = true;
        line("=== " + config.label + " (" + config.durationSec + " s) ===");
        line("time " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        line("heat at start: " + heatLine());
        try {
            String problem = checkListed(config, true);
            if (problem != null) {
                finish(problem);
                return;
            }
            zoomUsed = resolveZoom(config);
            line("zoom ratio " + zoomUsed + ", preview mode " + config.previewMode + " "
                    + config.previewWidth + "x" + config.previewHeight
                    + ", session params " + config.sessionParams);
            cameraManager.openCamera(config.logicalId, cameraExecutor, deviceCallback);
        } catch (CameraAccessException | RuntimeException e) {
            FileLog.e(e);
            finish("open failed: " + e);
        }
    }

    private void resetState(@NonNull Config config, @NonNull SurfaceTexture texture) {
        this.config = config;
        this.previewTexture = texture;
        finished = false;
        failReason = null;
        loggedMetadataKeys = false;
        report.setLength(0);
        zoomUsed = Float.NaN;
        burstWriter = null;
        burstSummary = null;
        synchronized (stats) {
            rawFrames = 0;
            rawFirstTs = 0;
            rawLastTs = 0;
            rawDropped = 0;
            rawMaxGapNs = 0;
            rawWindowFrames = 0;
            rawWindowStartNs = 0;
            previewFrames = 0;
            previewWindowFrames = 0;
            results = 0;
            failures = 0;
            rawLost = 0;
            previewLost = 0;
            otherLost = 0;
            sequenceAborts = 0;
            lastExposureNs = 0;
            lastIso = 0;
            lastFrameDurationNs = 0;
            lastActivePhysical = "?";
            maxExposureNs = 0;
            maxIso = 0;
            firstFailures = "";
            deviceErrors = 0;
        }
    }

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(@NonNull CameraDevice camera) {
            if (!running || finished || device != null) {
                camera.close();
                return;
            }
            device = camera;
            configureSession();
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice camera) {
            if (camera != device) return;
            synchronized (stats) {
                deviceErrors++;
            }
            finish("camera disconnected (another app took it?)");
        }

        @Override
        public void onError(@NonNull CameraDevice camera, int error) {
            synchronized (stats) {
                deviceErrors++;
            }
            if (camera != device && device != null) return;
            if (device == null) device = camera;
            finish("camera device error " + error);
        }
    };

    /** Returns null if the stream is listed, else why not. Logs durations when asked. */
    @Nullable
    private String checkListed(@NonNull Config c, boolean log) throws CameraAccessException {
        CameraCharacteristics logical = cameraManager.getCameraCharacteristics(c.logicalId);
        CameraCharacteristics streamChars = logical;
        if (c.physicalId != null) {
            Set<String> ids = logical.getPhysicalCameraIds();
            if (log) line("logical " + c.logicalId + " physical ids " + ids);
            if (!ids.contains(c.physicalId)) {
                return "physical camera " + c.physicalId + " is not part of logical " + c.logicalId;
            }
            streamChars = cameraManager.getCameraCharacteristics(c.physicalId);
        }
        StreamConfigurationMap map = streamChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size size = new Size(c.rawWidth, c.rawHeight);
        Size[] sizes = map != null ? map.getOutputSizes(c.format) : null;
        if (sizes == null || !Arrays.asList(sizes).contains(size)) {
            return c.formatName() + " " + size + " not listed for camera "
                    + (c.physicalId != null ? c.physicalId : c.logicalId);
        }
        if (log) {
            line(c.formatName() + " " + size + " minFrameDuration="
                    + map.getOutputMinFrameDuration(c.format, size) / 1000 + " us, stall="
                    + map.getOutputStallDuration(c.format, size) / 1000 + " us");
        }
        return null;
    }

    private float resolveZoom(@NonNull Config c) throws CameraAccessException {
        Range<Float> zoomRange = cameraManager.getCameraCharacteristics(c.logicalId)
                .get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (c.zoom == ZOOM_MIN) return zoomRange != null ? zoomRange.getLower() : 1f;
        return zoomRange != null ? zoomRange.clamp(c.zoom) : c.zoom;
    }

    @Nullable
    private Surface makePreviewSurface(@NonNull Config c, @NonNull SurfaceTexture texture) {
        if (c.previewMode == PREVIEW_NONE) return null;
        texture.setDefaultBufferSize(c.previewWidth, c.previewHeight);
        return new Surface(texture);
    }

    @NonNull
    private static List<OutputConfiguration> buildOutputs(@NonNull Config c, @NonNull Surface stream,
            @Nullable Surface preview) {
        List<OutputConfiguration> outputs = new ArrayList<>();
        if (preview != null) {
            OutputConfiguration previewOut = new OutputConfiguration(preview);
            if (c.previewMode == PREVIEW_PHYSICAL && c.physicalId != null) {
                previewOut.setPhysicalCameraId(c.physicalId);
            }
            outputs.add(previewOut);
        }
        OutputConfiguration streamOut = new OutputConfiguration(stream);
        if (c.physicalId != null) streamOut.setPhysicalCameraId(c.physicalId);
        outputs.add(streamOut);
        return outputs;
    }

    /** true / false, or null when the HAL can't answer. */
    @Nullable
    private Boolean askSupported(@NonNull CameraDevice d, @NonNull SessionConfiguration sc) {
        try {
            return d.isSessionConfigurationSupported(sc);
        } catch (UnsupportedOperationException e) {
            line("isSessionConfigurationSupported: HAL can't answer (" + e.getMessage() + ")");
            return null;
        } catch (IllegalArgumentException e) {
            line("isSessionConfigurationSupported: invalid config (" + e.getMessage() + ")");
            return false;
        } catch (CameraAccessException e) {
            line("isSessionConfigurationSupported: camera access error (" + e.getMessage() + ")");
            return null;
        }
    }

    private void configureSession() {
        try {
            rawReader = ImageReader.newInstance(config.rawWidth, config.rawHeight, config.format,
                    config.burstFrames > 0 ? 16 : 8);
            rawReader.setOnImageAvailableListener(this::onRawImage, new Handler(rawThread.getLooper()));
            rawSurface = rawReader.getSurface();
            previewSurface = makePreviewSurface(config, previewTexture);

            List<OutputConfiguration> outputs = buildOutputs(config, rawSurface, previewSurface);
            CaptureRequest request = buildRequest(device, config, rawSurface, previewSurface, zoomUsed);
            SessionConfiguration sessionConfig = new SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, outputs, cameraExecutor, sessionCallback);
            if (config.sessionParams) sessionConfig.setSessionParameters(request);

            Boolean supported = askSupported(device, sessionConfig);
            line("isSessionConfigurationSupported = " + supported);
            if (Boolean.FALSE.equals(supported)) {
                finish("session configuration not supported");
                return;
            }
            pendingRequest = request;
            device.createCaptureSession(sessionConfig);
        } catch (CameraAccessException | RuntimeException e) {
            FileLog.e(e);
            finish("configure failed: " + e);
        }
    }

    private CaptureRequest pendingRequest;

    @NonNull
    private CaptureRequest buildRequest(@NonNull CameraDevice d, @NonNull Config config,
            @NonNull Surface stream, @Nullable Surface preview, float zoom) throws CameraAccessException {
        CaptureRequest.Builder b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        if (preview != null) b.addTarget(preview);
        b.addTarget(stream);
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(config.fps, config.fps));
        b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        // Phase 2 needs the shading map per frame, so measure with it switched on.
        b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE,
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON);
        if (config.burstFrames > 0) {
            try {
                int[] oisData = cameraManager.getCameraCharacteristics(config.logicalId)
                        .get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES);
                if (oisData != null) {
                    for (int m : oisData) {
                        if (m == CaptureRequest.STATISTICS_OIS_DATA_MODE_ON) {
                            b.set(CaptureRequest.STATISTICS_OIS_DATA_MODE, m);
                        }
                    }
                }
            } catch (CameraAccessException ignore) {
            }
        }
        try {
            CameraCharacteristics c = cameraManager.getCameraCharacteristics(config.logicalId);
            int[] afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
            if (afModes != null) {
                for (int m : afModes) {
                    if (m == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
                        b.set(CaptureRequest.CONTROL_AF_MODE, m);
                        break;
                    }
                }
            }
        } catch (CameraAccessException ignore) {
        }
        return b.build();
    }

    private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
        @Override
        public void onConfigured(@NonNull CameraCaptureSession s) {
            if (!running) {
                s.close();
                return;
            }
            session = s;
            try {
                session.setRepeatingRequest(pendingRequest, captureCallback, cameraHandler);
            } catch (CameraAccessException | RuntimeException e) {
                FileLog.e(e);
                finish("setRepeatingRequest failed: " + e);
                return;
            }
            streamStartMs = SystemClock.elapsedRealtime();
            line("session configured, streaming");
            if (config.burstFrames > 0) prepareBurst();
            cameraHandler.postDelayed(reportTick, REPORT_INTERVAL_MS);
            cameraHandler.postDelayed(endOfRun, config.durationSec * 1000L);
        }

        @Override
        public void onConfigureFailed(@NonNull CameraCaptureSession s) {
            finish("onConfigureFailed");
        }
    };

    private final Runnable endOfRun = () -> finish(null);

    private final Runnable reportTick = new Runnable() {
        @Override
        public void run() {
            if (!running || session == null) return;
            long now = SystemClock.elapsedRealtimeNanos();
            String s;
            synchronized (stats) {
                double windowSec = rawWindowStartNs == 0 ? 0 : (now - rawWindowStartNs) / 1e9;
                double rawFps = windowSec > 0 ? rawWindowFrames / windowSec : 0;
                double prevFps = previewWindowFrames / (REPORT_INTERVAL_MS / 1000.0);
                s = String.format(Locale.US,
                        "t=%2ds raw %.1f fps, preview %.1f fps, drops %d, fail %d, lost raw/prev %d/%d,"
                                + " exp %.2f ms, ISO %d, frameDur %.2f ms, phys %s | %s",
                        (SystemClock.elapsedRealtime() - streamStartMs) / 1000,
                        rawFps, prevFps, rawDropped, failures, rawLost, previewLost,
                        lastExposureNs / 1e6, lastIso, lastFrameDurationNs / 1e6,
                        lastActivePhysical, heatLine());
                rawWindowFrames = 0;
                rawWindowStartNs = now;
                previewWindowFrames = 0;
            }
            line(s);
            cameraHandler.postDelayed(this, REPORT_INTERVAL_MS);
        }
    };

    private final CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(@NonNull CameraCaptureSession s, @NonNull CaptureRequest request,
                @NonNull TotalCaptureResult result) {
            Long exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            Long dur = result.get(CaptureResult.SENSOR_FRAME_DURATION);
            String active = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            synchronized (stats) {
                results++;
                if (exp != null) {
                    lastExposureNs = exp;
                    maxExposureNs = Math.max(maxExposureNs, exp);
                }
                if (iso != null) {
                    lastIso = iso;
                    maxIso = Math.max(maxIso, iso);
                }
                if (dur != null) lastFrameDurationNs = dur;
                if (active != null) lastActivePhysical = active;
            }
            RoundVideoRawBurstWriter writer = burstWriter;
            if (writer != null) writer.onResult(result);
            if (!loggedMetadataKeys && results >= 10) {
                loggedMetadataKeys = true;
                logMetadataAvailability(result);
            }
        }

        @Override
        public void onCaptureFailed(@NonNull CameraCaptureSession s, @NonNull CaptureRequest request,
                @NonNull CaptureFailure failure) {
            synchronized (stats) {
                failures++;
                if (failures <= 5) {
                    firstFailures += " #" + failure.getFrameNumber() + " reason=" + failure.getReason()
                            + " imageCaptured=" + failure.wasImageCaptured()
                            + " phys=" + failure.getPhysicalCameraId() + ";";
                }
            }
        }

        @Override
        public void onCaptureBufferLost(@NonNull CameraCaptureSession s, @NonNull CaptureRequest request,
                @NonNull Surface target, long frameNumber) {
            synchronized (stats) {
                if (target == rawSurface) {
                    rawLost++;
                } else if (target == previewSurface) {
                    previewLost++;
                } else {
                    otherLost++;
                }
            }
        }

        @Override
        public void onCaptureSequenceAborted(@NonNull CameraCaptureSession s, int sequenceId) {
            synchronized (stats) {
                sequenceAborts++;
            }
        }
    };

    /** Phase 2 needs these per frame; check where (logical or physical result) they arrive. */
    private void logMetadataAvailability(@NonNull TotalCaptureResult result) {
        StringBuilder sb = new StringBuilder("metadata (logical result): ")
                .append(keysPresent(result));
        Map<String, TotalCaptureResult> physical = result.getPhysicalCameraTotalResults();
        sb.append(" | physical results for ").append(physical.keySet());
        if (config.physicalId != null) {
            CaptureResult p = physical.get(config.physicalId);
            sb.append(" | phys ").append(config.physicalId).append(": ")
                    .append(p == null ? "none" : keysPresent(p));
        }
        line(sb.toString());
    }

    @NonNull
    private static String keysPresent(@NonNull CaptureResult r) {
        StringBuilder sb = new StringBuilder();
        mark(sb, "noiseProfile", r.get(CaptureResult.SENSOR_NOISE_PROFILE) != null);
        mark(sb, "dynBlack", r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) != null);
        mark(sb, "dynWhite", r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) != null);
        mark(sb, "neutral", r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT) != null);
        mark(sb, "gains", r.get(CaptureResult.COLOR_CORRECTION_GAINS) != null);
        mark(sb, "ccm", r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM) != null);
        mark(sb, "shadingMap", r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) != null);
        mark(sb, "rsSkew", r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) != null);
        mark(sb, "focus", r.get(CaptureResult.LENS_FOCUS_DISTANCE) != null);
        mark(sb, "exposure", r.get(CaptureResult.SENSOR_EXPOSURE_TIME) != null);
        mark(sb, "iso", r.get(CaptureResult.SENSOR_SENSITIVITY) != null);
        mark(sb, "timestamp", r.get(CaptureResult.SENSOR_TIMESTAMP) != null);
        mark(sb, "intrinsics", r.get(CaptureResult.LENS_INTRINSIC_CALIBRATION) != null);
        mark(sb, "distortion", r.get(CaptureResult.LENS_DISTORTION) != null);
        return sb.toString();
    }

    private static void mark(@NonNull StringBuilder sb, @NonNull String name, boolean present) {
        sb.append(present ? "+" : "-").append(name).append(' ');
    }

    // ---------------------------------------------------------------- query mode

    /**
     * Opens the logical camera of configs[0] once, asks isSessionConfigurationSupported for
     * every config (no session is created, nothing streams), closes the camera, then calls
     * onQueryDone. All configs must use the same logical camera.
     */
    public void queryAll(@NonNull Config[] configs, @NonNull SurfaceTexture texture) {
        ensureThreads();
        cameraHandler.post(() -> queryOnCameraThread(configs, texture));
    }

    @SuppressLint("MissingPermission")
    private void queryOnCameraThread(@NonNull Config[] configs, @NonNull SurfaceTexture texture) {
        if (running) {
            line("busy: a run is already going");
            return;
        }
        running = true;
        querying = true;
        finished = false;
        report.setLength(0);
        Boolean[] answers = new Boolean[configs.length];
        line("=== query: " + configs.length + " session setups on camera " + configs[0].logicalId
                + " (ask only, nothing streams) ===");
        line("time " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
        try {
            cameraManager.openCamera(configs[0].logicalId, cameraExecutor, new CameraDevice.StateCallback() {
                private boolean done;

                @Override
                public void onOpened(@NonNull CameraDevice camera) {
                    for (int i = 0; i < configs.length; i++) {
                        answers[i] = queryOne(camera, configs[i], texture);
                    }
                    done = true;
                    camera.close();
                }

                @Override
                public void onClosed(@NonNull CameraDevice camera) {
                    endQuery(configs, answers, null);
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice camera) {
                    camera.close();
                    if (!done) endQuery(configs, answers, "camera disconnected");
                }

                @Override
                public void onError(@NonNull CameraDevice camera, int error) {
                    camera.close();
                    if (!done) endQuery(configs, answers, "camera device error " + error);
                }
            });
        } catch (CameraAccessException | RuntimeException e) {
            FileLog.e(e);
            endQuery(configs, answers, "open failed: " + e);
        }
    }

    @Nullable
    private Boolean queryOne(@NonNull CameraDevice d, @NonNull Config c, @NonNull SurfaceTexture texture) {
        ImageReader reader = null;
        Surface preview = null;
        try {
            String problem = checkListed(c, false);
            if (problem != null) {
                line(String.format(Locale.US, "%-6s %s", "NOLIST", c.label + ": " + problem));
                return false;
            }
            reader = ImageReader.newInstance(c.rawWidth, c.rawHeight, c.format, 4);
            preview = makePreviewSurface(c, texture);
            List<OutputConfiguration> outputs = buildOutputs(c, reader.getSurface(), preview);
            SessionConfiguration sc = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    outputs, cameraExecutor, new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(@NonNull CameraCaptureSession session) {
                            session.close();
                        }

                        @Override
                        public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                        }
                    });
            if (c.sessionParams) {
                sc.setSessionParameters(buildRequest(d, c, reader.getSurface(), preview, resolveZoom(c)));
            }
            Boolean answer = askSupported(d, sc);
            line(String.format(Locale.US, "%-6s %s", answer == null ? "?" : (answer ? "YES" : "no"), c.label));
            return answer;
        } catch (CameraAccessException | RuntimeException e) {
            FileLog.e(e);
            line("ERROR  " + c.label + ": " + e);
            return null;
        } finally {
            if (reader != null) reader.close();
            if (preview != null) preview.release();
        }
    }

    private void endQuery(@NonNull Config[] configs, @NonNull Boolean[] answers, @Nullable String failure) {
        if (!running) return;
        if (failure != null) line("query stopped: " + failure);
        line("=== query done ===");
        writeReportFile();
        running = false;
        querying = false;
        mainHandler.post(() -> listener.onQueryDone(configs, answers));
    }

    // ---------------------------------------------------------------- raw thread

    private void onRawImage(@NonNull ImageReader reader) {
        Image image;
        try {
            image = reader.acquireNextImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (image == null) return;
        try {
            long ts = image.getTimestamp();
            boolean first;
            synchronized (stats) {
                first = rawFrames == 0;
                if (!first && config != null) {
                    long gap = ts - rawLastTs;
                    long period = 1_000_000_000L / config.fps;
                    if (gap > rawMaxGapNs) rawMaxGapNs = gap;
                    if (gap > period * 3 / 2) rawDropped += Math.round((double) gap / period) - 1;
                } else {
                    rawFirstTs = ts;
                    rawWindowStartNs = SystemClock.elapsedRealtimeNanos();
                }
                rawLastTs = ts;
                rawFrames++;
                rawWindowFrames++;
            }
            if (first) {
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                long sum = 0;
                int samples = 0;
                int mid = buf.remaining() / 2;
                for (int i = mid; i < Math.min(buf.remaining(), mid + 4000); i += 5) {
                    sum += buf.get(i) & 0xFF; // first byte of each 5-byte RAW10 group = high bits
                    samples++;
                }
                String s = "first RAW frame: " + image.getWidth() + "x" + image.getHeight()
                        + " rowStride=" + plane.getRowStride() + " pixelStride=" + plane.getPixelStride()
                        + " bytes=" + buf.remaining() + " midMean(high 8 bits)="
                        + (samples > 0 ? sum / samples : -1);
                Handler h = cameraHandler;
                if (h != null) h.post(() -> line(s));
            }
        } catch (RuntimeException e) {
            FileLog.e(e);
        }
        RoundVideoRawBurstWriter writer = burstWriter;
        if (writer == null || !writer.offer(image)) image.close();
    }

    // ---------------------------------------------------------------- burst (phase 2)

    private void prepareBurst() {
        File base = context.getExternalFilesDir(null);
        if (base == null) {
            finish("no external files folder");
            return;
        }
        String name = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date())
                + "-" + config.burstTag;
        File dir = new File(new File(base, "raw-bursts"), name);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            finish("cannot create " + dir);
            return;
        }
        RoundVideoRawBurstWriter writer = new RoundVideoRawBurstWriter(context, dir, config.burstFrames,
                config.fps, config.physicalId, () -> {
                    Handler h = cameraHandler;
                    if (h != null) h.postDelayed(this::completeBurst, 400);
                });
        writer.startGyro();
        burstWriter = writer;
        line("burst: hold still, saving " + config.burstFrames + " frames in "
                + BURST_WARMUP_MS + " ms to " + name);
        cameraHandler.postDelayed(() -> {
            if (running && !finished && burstWriter == writer) {
                writer.startRecording();
                line("burst: recording");
            }
        }, BURST_WARMUP_MS);
    }

    private void completeBurst() {
        RoundVideoRawBurstWriter writer = burstWriter;
        if (!running || finished || writer == null) return;
        burstWriter = null;
        try {
            CameraCharacteristics logical = cameraManager.getCameraCharacteristics(config.logicalId);
            CameraCharacteristics stream = config.physicalId != null
                    ? cameraManager.getCameraCharacteristics(config.physicalId) : logical;
            burstSummary = writer.finish(stream, logical, config.label, config.format);
        } catch (CameraAccessException | RuntimeException e) {
            FileLog.e(e);
            burstSummary = "burst metadata failed: " + e;
        }
        line(burstSummary);
        finish(null);
    }

    // ---------------------------------------------------------------- finish

    private void finish(@Nullable String failure) {
        if (!running || finished || querying) return;
        finished = true;
        RoundVideoRawBurstWriter writer = burstWriter;
        if (writer != null) {
            burstWriter = null;
            writer.abort();
            if (failure == null) failure = "burst incomplete (timed out)";
            line("burst aborted: " + failure);
        }
        if (cameraHandler != null) {
            cameraHandler.removeCallbacks(reportTick);
            cameraHandler.removeCallbacks(endOfRun);
        }
        failReason = failure;
        if (session != null) {
            try {
                session.stopRepeating();
            } catch (CameraAccessException | RuntimeException ignore) {
            }
            session.close();
            session = null;
        }
        String summary = buildSummary();
        boolean passed = failure == null && summaryPassed;
        line(summary);
        writeReportFile();
        Config done = config;
        if (device != null) {
            device.close();
            device = null;
        }
        if (rawReader != null) {
            rawReader.close();
            rawReader = null;
        }
        rawSurface = null;
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
        running = false;
        mainHandler.post(() -> listener.onFinished(done, passed, summary));
    }

    private boolean summaryPassed;

    @NonNull
    private String buildSummary() {
        synchronized (stats) {
            double rawSec = rawFrames > 1 ? (rawLastTs - rawFirstTs) / 1e9 : 0;
            double rawFps = rawSec > 0 ? (rawFrames - 1) / rawSec : 0;
            long streamedMs = streamStartMs > 0 ? SystemClock.elapsedRealtime() - streamStartMs : 0;
            double prevFps = streamedMs > 0 ? previewFrames * 1000.0 / streamedMs : 0;
            long expected = (long) (rawSec * config.fps) + 1;
            double dropPct = expected > 0 ? 100.0 * rawDropped / expected : 0;
            summaryPassed = failReason == null
                    && rawFrames > 0
                    && rawFps >= config.fps * 0.95
                    && dropPct < 1.0
                    && failures == 0
                    && deviceErrors == 0
                    && rawLost <= Math.max(1, rawFrames / 1000);
            return String.format(Locale.US,
                    "RESULT %s: %s%n"
                            + "  raw frames %d in %.1f s = %.2f fps (target %d), dropped %d (%.2f%%), max gap %.1f ms%n"
                            + "  preview %.1f fps drawn, results %d, failed captures %d, lost raw/preview/other %d/%d/%d,"
                            + " aborted sequences %d, device errors %d%n"
                            + "  max exposure %.2f ms, max ISO %d, active physical %s, zoom %.3f%n"
                            + "  heat at end: %s%s",
                    config.label,
                    summaryPassed ? "PASS" : ("FAIL" + (failReason != null ? " (" + failReason + ")" : "")),
                    rawFrames, rawSec, rawFps, config.fps, rawDropped, dropPct, rawMaxGapNs / 1e6,
                    prevFps, results, failures, rawLost, previewLost, otherLost, sequenceAborts, deviceErrors,
                    maxExposureNs / 1e6, maxIso, lastActivePhysical, zoomUsed,
                    heatLine(),
                    firstFailures.isEmpty() ? "" : "\n  first failures:" + firstFailures);
        }
    }

    @NonNull
    private String heatLine() {
        StringBuilder sb = new StringBuilder();
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            sb.append("thermal=").append(pm.getCurrentThermalStatus());
            float headroom = pm.getThermalHeadroom(10);
            if (!Float.isNaN(headroom)) sb.append(String.format(Locale.US, " headroom10s=%.2f", headroom));
        }
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery != null) {
            int t = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (t != Integer.MIN_VALUE) sb.append(String.format(Locale.US, " battery=%.1fC", t / 10f));
        }
        return sb.toString();
    }

    private void line(@NonNull String s) {
        report.append(s).append('\n');
        FileLog.d(TAG + s.replace('\n', ' '));
        mainHandler.post(() -> deliverLine(s));
    }

    private void deliverLine(@NonNull String s) {
        listener.onLine(s);
    }

    private void writeReportFile() {
        File base = context.getExternalFilesDir(null);
        if (base == null) return;
        File dir = new File(base, "raw-probe");
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        String day = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        File file = new File(dir, "probe-" + day + ".txt");
        try (OutputStreamWriter w = new OutputStreamWriter(new FileOutputStream(file, true),
                StandardCharsets.UTF_8)) {
            w.write(report.toString());
            w.write('\n');
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
