package org.telegram.utils.recorder.round;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;

final class RoundVideoCameraController {

    interface Callback {
        void onConfigured(@NonNull CameraInfo info, boolean cameraSwitch);

        void onRecordingStarted();

        void onCameraSwitchStarted(@NonNull RoundVideoSession.CameraFacing facing);

        void onCameraSwitchFirstFrame();

        void onRecordingStopped();

        /** The active segment cannot continue, but the samples written so far stay valid. */
        void onSegmentInterrupted(@NonNull Exception error);

        void onError(@NonNull Exception error);
    }

    static final class CameraInfo {
        final RoundVideoSession.CameraFacing facing;
        final RoundVideoSession.CameraResolution cameraResolution;
        final RoundVideoSession.FrameRate frameRate;
        final Size recordingSize;
        final float maximumZoomRatio;
        final boolean torchAvailable;
        /** pixelfix: lens buttons for this camera, e.g. {0.5, 1, 5}; {1} when there is no choice. */
        final float[] lensRatios;

        CameraInfo(
                RoundVideoSession.CameraFacing facing,
                RoundVideoSession.CameraResolution cameraResolution,
                RoundVideoSession.FrameRate frameRate,
                Size recordingSize,
                float maximumZoomRatio,
                boolean torchAvailable,
                float[] lensRatios
        ) {
            this.facing = facing;
            this.cameraResolution = cameraResolution;
            this.frameRate = frameRate;
            this.recordingSize = recordingSize;
            this.maximumZoomRatio = maximumZoomRatio;
            this.torchAvailable = torchAvailable;
            this.lensRatios = lensRatios;
        }
    }

    /** What the controller does after the devices it is closing are gone. */
    private enum AfterClose {
        NONE,
        /** Open the camera for {@link #requestedFacing} again (sequential switch, recovery). */
        REOPEN,
        /** Create the single-camera session on the still open active device. */
        RETRY_SESSION,
        /** Continue a camera switch sequentially after a dual-active fallback. */
        CONTINUE_SWITCH,
        /** Submit the active repeating request (zoom) once the standby camera is gone. */
        APPLY_REQUEST
    }

    private static final class CameraSelection {
        final String id;
        final RoundVideoSession.CameraFacing facing;
        final CameraCharacteristics characteristics;
        final Size recordingSize;
        final int sourceCropSize;
        final RoundVideoSession.CameraResolution cameraResolution;
        final RoundVideoSession.FrameRate frameRate;
        final Range<Integer> fpsRange;
        final OutputPair regularFallbackPair;
        final float maximumZoomRatio;

        CameraSelection(
                String id,
                RoundVideoSession.CameraFacing facing,
                CameraCharacteristics characteristics,
                Size recordingSize,
                int sourceCropSize,
                RoundVideoSession.CameraResolution cameraResolution,
                RoundVideoSession.FrameRate frameRate,
                Range<Integer> fpsRange,
                OutputPair regularFallbackPair,
                float maximumZoomRatio
        ) {
            this.id = id;
            this.facing = facing;
            this.characteristics = characteristics;
            this.recordingSize = recordingSize;
            this.sourceCropSize = sourceCropSize;
            this.cameraResolution = cameraResolution;
            this.frameRate = frameRate;
            this.fpsRange = fpsRange;
            this.regularFallbackPair = regularFallbackPair;
            this.maximumZoomRatio = maximumZoomRatio;
        }
    }

    private static final int PREVIEW_SHORT_SIDE = 720;
    private static final int MAXIMUM_SOURCE_SHORT_SIDE = 1088;
    private static final int MAXIMUM_SOURCE_LONG_SIDE = 1920;
    private static final int MAXIMUM_CROP_OVERSIZE_PERCENT = 15;
    private static final float MAXIMUM_UI_ZOOM_RATIO = 4f;
    private static final long FRAME_METRICS_PERIOD_NS = 5_000_000_000L;
    private static final long FRAME_GAP_WARNING_NS = 50_000_000L;
    private static final long FRAME_GAP_SEVERE_NS = 100_000_000L;
    private static final int TORCH_VERIFICATION_RETRY_FRAME = 3;
    private static final int TORCH_VERIFICATION_FAILURE_FRAME = 6;
    private static final long COMMON_START_TIMEOUT_MS = 3_000L;
    private static final long FIRST_FRAME_TIMEOUT_MS = 2_000L;

    private final Context context;
    private final CameraManager cameraManager;
    private final TextureView previewView;
    private final RoundVideoSession.OutputResolution outputResolution;
    private final int outputSize;
    private final int videoBitrate;
    private final RoundVideoSession.CameraResolution requestedCameraResolution;
    private final RoundVideoSession.FrameRate requestedFrameRate;
    private final boolean compositionEnabled;
    private final RoundVideoDiagnostics diagnostics;
    private final Callback callback;
    private final Rect zoomCropRect = new Rect();

    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private String cameraId;
    private CameraCharacteristics characteristics;
    private volatile Size recordingSize;
    private volatile int sourceCropSize;
    private Surface previewSurface;
    private Surface recordingSurface;
    private Surface secondaryRecordingSurface;
    private RoundVideoGlProcessor glProcessor;
    private RoundVideoCodecRecorder recorder;
    private RoundVideoCodecRecorder commonStartRecorder;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private CameraCaptureSession warmCaptureSession;
    private CaptureRequest.Builder repeatingBuilder;
    private CaptureRequest.Builder warmRepeatingBuilder;
    private RoundVideoMp4Writer writer;
    private volatile RoundVideoSession.CameraFacing requestedFacing;
    private RoundVideoSession.CameraFacing activeFacing;
    private RoundVideoSession.CameraFacing selectedFacing;
    private RoundVideoSession.CameraResolution activeCameraResolution;
    private RoundVideoSession.FrameRate activeFrameRate;
    private Range<Integer> activeFpsRange;
    private OutputPair regularFallbackPair;
    private long timelineOffsetUs;
    private volatile float zoomProgress;
    /** pixelfix: chosen lens as a zoom ratio (0.5 ultrawide, 1 main, 5 telephoto); pinch adds on top. */
    private volatile float lensRatio = 1f;
    /** pixelfix: lens ratio the picture is at right now, gliding towards lensRatio (camera thread). */
    private float shownLensRatio = 1f;
    /** pixelfix: zoom ratio of the last request sent, pinch included (camera thread). */
    private float appliedZoomRatio = 1f;
    private float lensGlideFrom = 1f;
    private float lensGlideTo = 1f;
    private long lensGlideStartMs;
    private long lensGlideDurationMs;
    /** pixelfix: first glide step rebuilds the whole request (AE mode depends on the lens). */
    private boolean lensGlideRebuild;
    private static final long LENS_GLIDE_STEP_MS = 16L;
    private static final long LENS_GLIDE_MIN_MS = 160L;
    private static final long LENS_GLIDE_MAX_MS = 340L;
    private float maximumZoomRatio = 1f;
    private static final float PINCH_RANGE_FACTOR = 3f;
    /**
     * pixelfix16: every lens button streams straight from its own physical sensor instead of
     * letting the logical camera pick one (it picked the ultrawide on 1x, never the telephoto
     * in dim light). Back: ultrawide / main / telephoto; front: the real sensor 7 (8 is only a
     * crop of it). The session has a single stream on that physical camera; the HAL does not
     * zoom physical streams, so zoom past the lens is done in GL (RoundVideoGlProcessor
     * .setDigitalZoom). Pinching across a lens boundary swaps the session (a short cut).
     * Camera thread only.
     */
    private static final class PhysicalLens {
        final String id;
        /** zoom ratio of its full view against the logical camera's 1x */
        final float ratio;
        final float focalLength;
        final float sensorWidth;

        PhysicalLens(String id, float ratio, float focalLength, float sensorWidth) {
            this.id = id;
            this.ratio = ratio;
            this.focalLength = focalLength;
            this.sensorWidth = sensorWidth;
        }
    }
    /** a lens whose view is up to this much narrower than asked still counts (0.9 -> 0.896) */
    private static final float PHYSICAL_LENS_SLACK = 1.03f;
    private static final long PINCH_LENS_SWAP_MIN_INTERVAL_MS = 400L;
    private String lensMapCameraId; // logical camera physicalLenses was read for
    private final ArrayList<PhysicalLens> physicalLenses = new ArrayList<>();
    /** physical cameras the HAL refused a session for; they use the logical session */
    private final java.util.HashSet<String> refusedPhysicalIds = new java.util.HashSet<>();
    /** lens of the session requested last (null = logical), adopted by onConfigured */
    private PhysicalLens requestedPhysicalLens;
    /** lens the configured session streams from, null = logical session */
    private PhysicalLens activePhysicalLens;
    private long physicalSessionRequestedMs;
    private float appliedDigitalZoom = 1f;
    private int physicalResultFrames;
    private boolean torchEnabled;
    private boolean torchVerificationPending;
    private int torchVerificationFrames;
    private int torchVerificationRetries;
    private int requestGeneration;
    private int torchVerificationGeneration;
    private volatile boolean active;
    private boolean switchingCamera;
    private boolean notifySwitchCompletion;
    private volatile boolean awaitingSwitchPreviewFrame;
    private volatile boolean stopping;
    private volatile boolean previewTransformEnabled;
    private boolean frontConfigurationLogged;
    private boolean backConfigurationLogged;
    private boolean frameRateFallbackAttempted;
    /** The GL processor reported the segment's first active camera frame; set on the GL thread. */
    private volatile boolean firstFrameReceived;
    private boolean firstFrameRecoveryAttempted;
    private boolean frameRatePolicyResolved;
    private boolean force30Fps;
    private int encoderFrameRate;
    private CameraSelection frontSelection;
    private CameraSelection backSelection;
    /** Both cameras of the session form an advertised concurrent pair; kept across segments. */
    private boolean dualPairSupported;
    /** Dual-active was given up for this session after a failure; never retried. */
    private boolean dualDisabled;
    /** The current segment streams both cameras, so a switch only swaps roles. */
    private boolean dualActiveMode;
    private boolean activeDualSessionConfigured;
    private boolean warmDualSessionConfigured;
    private boolean activeInputSecondary;
    private CameraDevice warmCameraDevice;
    private CameraSelection warmCameraSelection;
    private RoundVideoSession.CameraFacing pendingWarmSwitchFacing;
    /**
     * Every device handed to the controller by a current open request, until its onClosed.
     * Closing goes through {@link #closeDevice}, so no role field can leak a device.
     */
    private final ArrayList<CameraDevice> ownedDevices = new ArrayList<>();
    /** Owned devices whose close() was issued; their callbacks are ignored until onClosed. */
    private final ArrayList<CameraDevice> closingDevices = new ArrayList<>();
    /** Continuation run once every closing device has reported onClosed. */
    private AfterClose afterClose = AfterClose.NONE;
    /** Set on the main thread by {@link #release()}; the controller is not reusable after it. */
    private volatile boolean released;
    /** The main and warm open requests whose result may still be adopted; camera thread only. */
    private OpenRequest mainOpenRequest;
    private OpenRequest warmOpenRequest;
    /** Open requests without a first result yet; camera thread only. */
    private int unsettledOpenRequests;
    /** Camera thread to quit once {@link #unsettledOpenRequests} drops to zero after release. */
    private HandlerThread quitWhenOpensSettle;
    private long warmCameraOpenRequestedNs;
    private long cameraCloseRequestedNs;
    private long switchSelectionStartedNs;
    /** Display rotation the GL processor currently compensates; camera thread only. */
    private int appliedDisplayRotation;
    private long segmentStartedNs;
    private long cameraOpenRequestedNs;
    private long captureSessionRequestedNs;
    private long cameraSwitchStartedNs;
    private long previewFpsStartedNs;
    private long previewFrames;
    private long previewLastCallbackNs;
    private long previewLastTimestampNs;
    private long previewIntervalCount;
    private long previewIntervalTotalNs;
    private double previewIntervalSquaredTotalNs;
    private long previewIntervalMinimumNs;
    private long previewIntervalMaximumNs;
    private long previewGapsOver50Ms;
    private long previewGapsOver100Ms;
    private long previewTimestampFrames;
    private long previewTimestampFirstNs;
    private long previewTimestampLastNs;
    private long previewTimestampNonMonotonic;
    private long captureFpsFirstTimestampNs;
    private long captureFpsLastTimestampNs;
    private long captureFrames;
    private long captureLastCallbackNs;
    private long captureSensorIntervalCount;
    private long captureSensorIntervalTotalNs;
    private double captureSensorIntervalSquaredTotalNs;
    private long captureSensorIntervalMinimumNs;
    private long captureSensorIntervalMaximumNs;
    private long captureSensorGapsOver50Ms;
    private long captureSensorGapsOver100Ms;
    private long captureCallbackIntervalCount;
    private long captureCallbackIntervalTotalNs;
    private long captureCallbackIntervalMaximumNs;

    private final View.OnLayoutChangeListener layoutChangeListener = (
            view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom
    ) -> updatePreviewTransform();

    private final Runnable commonStartTimeoutRunnable = () -> {
        RoundVideoCodecRecorder pendingRecorder = commonStartRecorder;
        if (!active || stopping || pendingRecorder == null || recorder != pendingRecorder) return;
        commonStartRecorder = null;
        reportError(new IllegalStateException(
                "Timed out waiting for synchronized audio and video start"
        ));
    };

    private final Runnable firstFrameTimeoutRunnable = this::onFirstFrameTimeout;

    /**
     * Some HALs (OnePlus) occasionally stream only the standby camera of a concurrent pair, so
     * the active one never delivers a frame and the recording cannot start. The camera is then
     * reopened alone once.
     */
    private void onFirstFrameTimeout() {
        if (!active || stopping || firstFrameReceived || captureSession == null) return;
        diagnostics.log("active camera first frame timeout: dualActive=" + dualActiveMode
                + ", captureFrames=" + captureFrames
                + ", retried=" + firstFrameRecoveryAttempted
                + ", segmentElapsedMs=" + elapsedMs(segmentStartedNs));
        if (firstFrameRecoveryAttempted) return;
        firstFrameRecoveryAttempted = true;
        if (dualActiveMode) {
            fallbackFromDualMode("active camera delivered no frames", null, false);
        } else {
            closeAllAndReopen("active camera delivered no frames", null);
        }
    }

    RoundVideoCameraController(
            @NonNull Context context,
            @NonNull TextureView previewView,
            @NonNull RoundVideoSession.OutputResolution outputResolution,
            int videoBitrate,
            @NonNull RoundVideoSession.CameraResolution cameraResolution,
            @NonNull RoundVideoSession.FrameRate frameRate,
            boolean compositionEnabled,
            @NonNull RoundVideoDiagnostics diagnostics,
            @NonNull Callback callback
    ) {
        this.context = context.getApplicationContext();
        this.cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        this.previewView = previewView;
        this.outputResolution = outputResolution;
        this.outputSize = outputResolution.getSize();
        this.videoBitrate = videoBitrate;
        this.requestedCameraResolution = cameraResolution;
        this.requestedFrameRate = frameRate;
        this.compositionEnabled = compositionEnabled;
        this.diagnostics = diagnostics;
        this.callback = callback;
        previewView.addOnLayoutChangeListener(layoutChangeListener);
    }

    void startSegment(
            @NonNull RoundVideoMp4Writer writer,
            long timelineOffsetUs,
            @NonNull RoundVideoSession.CameraFacing facing
    ) {
        if (released) {
            diagnostics.log("camera segment start ignored: controller released");
            return;
        }
        ensureThread();
        this.writer = writer;
        this.timelineOffsetUs = timelineOffsetUs;
        requestedFacing = facing;
        active = true;
        stopping = false;
        frameRateFallbackAttempted = false;
        firstFrameReceived = false;
        firstFrameRecoveryAttempted = false;
        commonStartRecorder = null;
        previewTransformEnabled = true;
        segmentStartedNs = SystemClock.elapsedRealtimeNanos();
        resetPreviewFrameMetrics();
        resetCaptureFpsMeasurement();
        diagnostics.log("camera segment start: facing=" + facing
                + ", timelineOffsetUs=" + timelineOffsetUs
                + ", textureAvailable=" + previewView.isAvailable());
        previewView.setSurfaceTextureListener(previewListener);
        maybeOpenCamera();
    }

    boolean setCameraFacing(@NonNull RoundVideoSession.CameraFacing facing) {
        requestedFacing = facing;
        Handler handler = cameraHandler;
        if (!active || handler == null) return false;
        handler.post(() -> switchCameraIfNeeded(facing));
        return true;
    }

    boolean setZoom(float progress) {
        zoomProgress = clamp(progress, 0f, 1f);
        Handler handler = cameraHandler;
        if (!active || handler == null) return false;
        handler.removeCallbacks(applyZoomRunnable);
        handler.post(applyZoomRunnable);
        return true;
    }

    /** pixelfix: switches lens by zoom ratio (pixelfix16: each lens on its own sensor). */
    boolean setLensRatio(float ratio) {
        float target = ratio > 0f ? ratio : 1f;
        lensRatio = target;
        Handler handler = cameraHandler;
        if (!active || handler == null) return false;
        diagnostics.log("pixelfix lens requested: ratio=" + target);
        handler.post(() -> onLensRequested(target));
        return true;
    }

    /**
     * pixelfix16: a lens tap opens a session on that lens's physical sensor (a hard cut), or
     * glides when the sensor stays the same (front 0.9 <-> 1, or the logical fallback).
     */
    private void onLensRequested(float target) {
        if (!active || switchingCamera || target != lensRatio) return; // superseded by a newer tap
        PhysicalLens lens = physicalLensFor(target);
        if (!sameLens(lens, requestedPhysicalLens)) {
            switchPhysicalSession(lens, target);
        } else {
            startLensGlide(target);
        }
    }

    private static boolean sameLens(@Nullable PhysicalLens a, @Nullable PhysicalLens b) {
        return a == null ? b == null : b != null && a.id.equals(b.id);
    }

    private boolean physicalLensesAllowed() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !dualActiveMode
                && org.telegram.utils.settings.SharedSettings.roundVideoPhysicalLens.get();
    }

    /**
     * The physical sensor for a zoom ratio: the narrowest lens whose whole view still covers
     * it, so the rest is a crop of that lens. Null = use the logical camera.
     */
    @Nullable
    private PhysicalLens physicalLensFor(float zoom) {
        if (!physicalLensesAllowed()) return null;
        resolvePhysicalLenses();
        PhysicalLens best = null;
        PhysicalLens widest = null;
        for (PhysicalLens lens : physicalLenses) {
            if (refusedPhysicalIds.contains(lens.id)) continue;
            if (widest == null || lens.ratio < widest.ratio) widest = lens;
            if (lens.ratio <= zoom * PHYSICAL_LENS_SLACK && (best == null || lens.ratio > best.ratio)) {
                best = lens;
            }
        }
        return best != null ? best : widest;
    }

    /**
     * Reads the physical cameras of the open logical camera and each one's zoom ratio against
     * the logical 1x: (focal length / sensor width) relative to the logical camera's own.
     * Pixel 11 Pro back: 3 = 0.51x, 2 = 1x, 4 = 4.29x; front: 7 = 0.90x, 8 = 1x. Two cameras
     * with the same lens are a real sensor and a crop of it: keep the larger sensor.
     */
    private void resolvePhysicalLenses() {
        String logicalId = cameraId;
        CameraCharacteristics logical = characteristics;
        if (logicalId == null || logical == null || logicalId.equals(lensMapCameraId)) return;
        lensMapCameraId = logicalId;
        physicalLenses.clear();
        refusedPhysicalIds.clear();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return;
        float logicalFov = viewNarrowness(logical);
        if (logicalFov <= 0f) return;
        StringBuilder sb = new StringBuilder("pixelfix physical lenses: camera=").append(logicalId);
        for (String id : logical.getPhysicalCameraIds()) {
            try {
                CameraCharacteristics physical = cameraManager.getCameraCharacteristics(id);
                float[] focal = physical.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                android.util.SizeF size = physical.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                float narrowness = viewNarrowness(physical);
                if (focal == null || focal.length == 0 || size == null || narrowness <= 0f) continue;
                PhysicalLens lens = new PhysicalLens(id, narrowness / logicalFov, focal[0], size.getWidth());
                sb.append(", ").append(id).append('=')
                        .append(String.format(Locale.US, "%.3fx (%.2f mm, %.2f mm wide)",
                                lens.ratio, lens.focalLength, lens.sensorWidth));
                PhysicalLens twin = null;
                for (PhysicalLens other : physicalLenses) {
                    if (Math.abs(other.focalLength - lens.focalLength) < 0.01f) twin = other;
                }
                if (twin == null) {
                    physicalLenses.add(lens);
                } else if (lens.sensorWidth > twin.sensorWidth) {
                    physicalLenses.set(physicalLenses.indexOf(twin), lens);
                    sb.append(" [replaces crop ").append(twin.id).append(']');
                } else {
                    sb.append(" [crop of ").append(twin.id).append(", skipped]");
                }
            } catch (CameraAccessException | RuntimeException e) {
                sb.append(", ").append(id).append("=error ").append(e);
            }
        }
        diagnostics.log(sb.toString());
    }

    private static float viewNarrowness(@NonNull CameraCharacteristics c) {
        float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (focal == null || focal.length == 0 || size == null || size.getWidth() <= 0f) return 0f;
        return focal[0] / size.getWidth();
    }

    private void switchPhysicalSession(@Nullable PhysicalLens lens, float target) {
        cancelLensGlide();
        zoomProgress = 0f;
        shownLensRatio = target;
        appliedZoomRatio = target;
        diagnostics.log("pixelfix lens session: "
                + (lens == null ? "logical" : "physicalId=" + lens.id) + ", lens=" + target);
        createCaptureSession();
    }

    /** A new camera device starts with no session of its own yet. */
    private void resetPhysicalSession() {
        requestedPhysicalLens = null;
        activePhysicalLens = null;
        refusedPhysicalIds.clear();
    }

    /** Zoom ratio the picture should be at: the lens (or glide) plus pinch. */
    private float currentZoomRatio() {
        float base = shownLensRatio;
        float pinchTop = base > 1f
                ? Math.max(maximumZoomRatio, base * PINCH_RANGE_FACTOR)
                : Math.max(maximumZoomRatio, base);
        return dualActiveMode ? 1f : base + zoomProgress * (pinchTop - base);
    }

    private void setDigitalZoom(float zoom) {
        // 0.9 on a 0.896 lens is not worth a resample
        float z = zoom < 1.02f ? 1f : zoom;
        appliedDigitalZoom = z;
        // the GL processor skips repeats itself (and a new one must still get the value)
        if (glProcessor != null) glProcessor.setDigitalZoom(z);
    }

    boolean setTorchEnabled(boolean enabled) {
        Handler handler = cameraHandler;
        if (!active || handler == null) return false;
        handler.post(() -> {
            torchEnabled = enabled;
            torchVerificationPending = isTorchAvailable();
            torchVerificationFrames = 0;
            torchVerificationRetries = 0;
            diagnostics.log("torch requested: enabled=" + enabled
                    + ", available=" + isTorchAvailable()
                    + ", cameraId=" + cameraId
                    + ", facing=" + activeFacing);
            applyRepeatingRequest();
        });
        return true;
    }

    boolean stopSegment() {
        Handler handler = cameraHandler;
        if (!active || stopping || handler == null) return false;
        stopping = true;
        previewTransformEnabled = false;
        diagnostics.log("camera segment stop requested");
        handler.post(() -> {
            active = false;
            cancelCommonStartWait();
            if (recorder != null) {
                long stopPresentationTimeUs = recorder.requestStop();
                if (glProcessor != null && stopPresentationTimeUs != Long.MAX_VALUE) {
                    glProcessor.stopRecordingAt(stopPresentationTimeUs);
                }
            }
            closeCameraAndSurfaces();
            if (recorder != null) {
                recorder.stop();
                recorder = null;
            }
            stopping = false;
            callback.onRecordingStopped();
        });
        return true;
    }

    void release() {
        released = true;
        active = false;
        previewView.setSurfaceTextureListener(null);
        previewView.removeOnLayoutChangeListener(layoutChangeListener);
        Handler handler = cameraHandler;
        HandlerThread thread = cameraThread;
        cameraHandler = null;
        cameraThread = null;
        if (handler == null || thread == null) return;
        handler.post(() -> {
            cancelCommonStartWait();
            if (recorder != null) {
                long stopPresentationTimeUs = recorder.requestStop();
                if (glProcessor != null && stopPresentationTimeUs != Long.MAX_VALUE) {
                    glProcessor.stopRecordingAt(stopPresentationTimeUs);
                }
            }
            closeCameraAndSurfaces();
            if (recorder != null) {
                recorder.stop();
                recorder = null;
            }
            if (unsettledOpenRequests > 0) {
                // A result posted to a quit looper is dropped and its device never closed, so
                // the thread lives until every open request has answered.
                diagnostics.log("release waits for camera open results: pending="
                        + unsettledOpenRequests);
                quitWhenOpensSettle = thread;
            } else {
                thread.quitSafely();
            }
        });
    }

    /**
     * Issues one camera open with its own callback. Only the request still current for its role
     * when the device opens may hand it to the controller; a released, stopped or superseded
     * request closes the device it receives.
     */
    @SuppressLint("MissingPermission")
    private void openCameraTracked(@NonNull String id, boolean warm) throws CameraAccessException {
        OpenRequest request = new OpenRequest(warm ? warmDeviceCallback : deviceCallback, warm);
        if (warm) {
            warmOpenRequest = request;
        } else {
            mainOpenRequest = request;
        }
        try {
            cameraManager.openCamera(id, request, cameraHandler);
        } catch (CameraAccessException | RuntimeException e) {
            request.settle();
            if (warm ? warmOpenRequest == request : mainOpenRequest == request) {
                if (warm) warmOpenRequest = null; else mainOpenRequest = null;
            }
            throw e;
        }
    }

    private final class OpenRequest extends CameraDevice.StateCallback {
        private final CameraDevice.StateCallback delegate;
        private final boolean warm;
        private boolean settled;
        /** The delegate received the opened device and owns it from then on. */
        private boolean adopted;
        /** Any callback reached the delegate, so it also expects the device's onClosed. */
        private boolean delivered;

        OpenRequest(@NonNull CameraDevice.StateCallback delegate, boolean warm) {
            this.delegate = delegate;
            this.warm = warm;
            unsettledOpenRequests++;
        }

        void settle() {
            if (settled) return;
            settled = true;
            unsettledOpenRequests--;
            HandlerThread thread = quitWhenOpensSettle;
            if (unsettledOpenRequests <= 0 && thread != null) {
                quitWhenOpensSettle = null;
                diagnostics.log("camera open results settled after release; quitting thread");
                thread.quitSafely();
            }
        }

        private boolean isCurrent() {
            return !released && (warm ? warmOpenRequest : mainOpenRequest) == this;
        }

        private void detach() {
            if (warm ? warmOpenRequest == this : mainOpenRequest == this) {
                if (warm) warmOpenRequest = null; else mainOpenRequest = null;
            }
        }

        @Override
        public void onOpened(@NonNull CameraDevice device) {
            boolean current = isCurrent();
            detach();
            settle();
            if (!current) {
                diagnostics.log("stale camera open closed: id=" + device.getId()
                        + ", warm=" + warm + ", released=" + released);
                device.close();
                return;
            }
            adopted = true;
            delivered = true;
            ownedDevices.add(device);
            delegate.onOpened(device);
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice device) {
            boolean current = isCurrent();
            settle();
            if (released || !adopted && !current) {
                device.close();
                return;
            }
            detach();
            delivered = true;
            delegate.onDisconnected(device);
        }

        @Override
        public void onError(@NonNull CameraDevice device, int error) {
            boolean current = isCurrent();
            settle();
            if (released || !adopted && !current) {
                diagnostics.log("stale camera error ignored: id=" + device.getId()
                        + ", error=" + cameraErrorName(error) + ", warm=" + warm);
                device.close();
                return;
            }
            detach();
            delivered = true;
            delegate.onError(device, error);
        }

        @Override
        public void onClosed(@NonNull CameraDevice device) {
            // A device that failed before opening is still closed by the delegate and tracked in
            // closingDevices until this callback, so it is forwarded after any delivery.
            if (delivered && !released) delegate.onClosed(device);
        }
    }

    private void ensureThread() {
        if (cameraThread != null) return;
        cameraThread = new HandlerThread("RoundVideoCamera2");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
    }

    private final Runnable applyZoomRunnable = this::onPinchZoom;

    /**
     * pixelfix16: on a physical lens session pinch only moves the GL crop; crossing into another
     * lens's range swaps the session to that sensor.
     */
    private void onPinchZoom() {
        if (!active || switchingCamera) return;
        if (physicalLensesAllowed() && captureSession != null) {
            PhysicalLens want = physicalLensFor(currentZoomRatio());
            if (!sameLens(want, requestedPhysicalLens)
                    && SystemClock.uptimeMillis() - physicalSessionRequestedMs
                    >= PINCH_LENS_SWAP_MIN_INTERVAL_MS) {
                cancelLensGlide();
                diagnostics.log("pixelfix pinch lens session: "
                        + (want == null ? "logical" : "physicalId=" + want.id)
                        + ", zoom=" + currentZoomRatio());
                createCaptureSession();
                return;
            }
            CaptureRequest.Builder builder = repeatingBuilder;
            if (activePhysicalLens != null && builder != null) {
                applyZoom(builder); // the request stays the same, only the GL crop moves
                return;
            }
        }
        applyZoomRequest();
    }

    /**
     * Some HALs (Oppo) reject or crash on a zoom change while the other camera streams
     * concurrently, so the first zoom ends dual-active and is applied once the standby closed.
     */
    private void applyZoomRequest() {
        if (dualActiveMode && (zoomProgress > 0f || lensRatio != 1f)) {
            if (!active || switchingCamera || captureSession == null
                    || !activeDualSessionConfigured) {
                return;
            }
            disableDualActive("zoom requested", null, AfterClose.APPLY_REQUEST);
            return;
        }
        applyRepeatingRequest();
    }

    private final Runnable lensGlideRunnable = this::stepLensGlide;

    /**
     * pixelfix: a lens button glides the zoom instead of jumping, like the stock camera. The
     * glide starts where the picture is now (pinch included, which it takes over), runs in log
     * space so every step looks like the same amount of zoom, and eases in and out. Passing
     * through the ratios lets the logical camera hand over between lenses on its own.
     */
    private void startLensGlide(float target) {
        if (!active || switchingCamera || target != lensRatio) return; // superseded by a newer tap
        Handler handler = cameraHandler;
        if (handler == null) return;
        handler.removeCallbacks(lensGlideRunnable);
        float from = appliedZoomRatio > 0f ? appliedZoomRatio : shownLensRatio;
        zoomProgress = 0f;
        shownLensRatio = from;
        lensGlideFrom = from;
        lensGlideTo = target;
        double distance = Math.abs(Math.log(target / from));
        lensGlideDurationMs = distance < 0.01
                ? 0L
                : Math.max(LENS_GLIDE_MIN_MS, Math.min(LENS_GLIDE_MAX_MS,
                        Math.round(120.0 + 135.0 * distance)));
        lensGlideStartMs = SystemClock.uptimeMillis();
        lensGlideRebuild = true;
        diagnostics.log("pixelfix lens glide: " + from + " -> " + target
                + " in " + lensGlideDurationMs + " ms");
        stepLensGlide();
    }

    private void stepLensGlide() {
        if (!active || switchingCamera) return;
        float t = lensGlideDurationMs <= 0L
                ? 1f
                : Math.min(1f, (SystemClock.uptimeMillis() - lensGlideStartMs)
                        / (float) lensGlideDurationMs);
        float eased = t * t * t * (t * (t * 6f - 15f) + 10f);
        shownLensRatio = t >= 1f
                ? lensGlideTo
                : (float) Math.exp(Math.log(lensGlideFrom)
                        + (Math.log(lensGlideTo) - Math.log(lensGlideFrom)) * eased);
        CaptureRequest.Builder builder = repeatingBuilder;
        if (lensGlideRebuild || dualActiveMode || builder == null || captureSession == null) {
            lensGlideRebuild = false;
            applyZoomRequest();
        } else {
            // only the zoom changes, so reuse the request instead of rebuilding it every frame
            try {
                applyZoom(builder);
                // pixelfix16: on a physical lens session the glide is all in GL
                if (activePhysicalLens == null) submitRepeatingRequest();
            } catch (CameraAccessException | RuntimeException e) {
                diagnostics.log("pixelfix lens glide step failed, rebuilding request: " + e);
                applyRepeatingRequest();
            }
        }
        Handler handler = cameraHandler;
        if (t < 1f && handler != null) {
            handler.postDelayed(lensGlideRunnable, LENS_GLIDE_STEP_MS);
        }
    }

    private void cancelLensGlide() {
        Handler handler = cameraHandler;
        if (handler != null) handler.removeCallbacks(lensGlideRunnable);
    }

    private final TextureView.SurfaceTextureListener previewListener =
            new TextureView.SurfaceTextureListener() {
                @Override
                public void onSurfaceTextureAvailable(
                        @NonNull SurfaceTexture surfaceTexture,
                        int width,
                        int height
                ) {
                    diagnostics.log("preview surface available: view=" + width + "x" + height);
                    maybeOpenCamera();
                }

                @Override
                public void onSurfaceTextureSizeChanged(
                        @NonNull SurfaceTexture surfaceTexture,
                        int width,
                        int height
                ) {
                    diagnostics.log("preview surface size changed: view=" + width + "x" + height);
                    updatePreviewTransform();
                }

                @Override
                public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture surfaceTexture) {
                    diagnostics.log("preview surface destroyed: active=" + active);
                    if (active) {
                        reportError(new IllegalStateException("Preview SurfaceTexture was destroyed"));
                    }
                    return true;
                }

                @Override
                public void onSurfaceTextureUpdated(@NonNull SurfaceTexture surfaceTexture) {
                    if (awaitingSwitchPreviewFrame) {
                        awaitingSwitchPreviewFrame = false;
                        diagnostics.log("camera switch first preview frame: path="
                                + (dualActiveMode ? "DUAL_ACTIVE" : "SEQUENTIAL")
                                + ", totalElapsedMs=" + elapsedMs(cameraSwitchStartedNs));
                        callback.onCameraSwitchFirstFrame();
                    }
                    long now = SystemClock.elapsedRealtimeNanos();
                    long timestampNs = surfaceTexture.getTimestamp();
                    if (previewFpsStartedNs == 0L) {
                        previewFpsStartedNs = now;
                        diagnostics.log("preview frame delivery started: thread="
                                + Thread.currentThread().getName()
                                + ", view=" + previewView.getWidth() + "x" + previewView.getHeight()
                                + ", buffer=" + glPreviewBufferSize()
                                + ", attached=" + previewView.isAttachedToWindow()
                                + ", shown=" + previewView.isShown()
                                + ", alpha=" + previewView.getAlpha()
                                + ", hardwareAccelerated=" + previewView.isHardwareAccelerated()
                                + ", displayRefreshRate=" + (previewView.getDisplay() == null
                                ? "unknown" : previewView.getDisplay().getRefreshRate()));
                    }
                    if (previewLastCallbackNs != 0L) {
                        recordPreviewInterval(now - previewLastCallbackNs);
                    }
                    previewLastCallbackNs = now;
                    if (timestampNs > previewLastTimestampNs) {
                        if (previewTimestampFirstNs == 0L) previewTimestampFirstNs = timestampNs;
                        previewTimestampLastNs = timestampNs;
                        previewTimestampFrames++;
                    } else if (previewLastTimestampNs != 0L) {
                        previewTimestampNonMonotonic++;
                    }
                    previewLastTimestampNs = timestampNs;
                    previewFrames++;
                    long elapsedNs = now - previewFpsStartedNs;
                    if (elapsedNs >= FRAME_METRICS_PERIOD_NS) {
                        logPreviewFrameMetrics(now, elapsedNs);
                    }
                }
            };

    private void maybeOpenCamera() {
        Handler handler = cameraHandler;
        if (!active || handler == null || !previewView.isAvailable()) return;
        handler.post(this::openCameraIfReady);
    }

    @SuppressLint("MissingPermission")
    private void openCameraIfReady() {
        if (!active || isOpening() || cameraDevice != null) return;
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            reportError(new SecurityException("Camera permission is not granted"));
            return;
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            reportError(new SecurityException("Audio recording permission is not granted"));
            return;
        }
        try {
            switchSelectionStartedNs = SystemClock.elapsedRealtimeNanos();
            selectCameraAndSizes(requestedFacing);
            long selectionElapsedMs = elapsedMs(switchSelectionStartedNs);
            if (cameraDevice == null && recorder == null) {
                prepareDualActiveSupport();
            }
            SurfaceTexture previewTexture = previewView.getSurfaceTexture();
            if (previewTexture == null) return;
            configurePreviewBuffer(previewTexture);
            if (previewSurface == null) previewSurface = new Surface(previewTexture);
            if (recorder == null) {
                createRecordingPipelineWithFallback();
            } else if (glProcessor != null) {
                glProcessor.updateInputConfiguration(
                        recordingSize,
                        sourceCropSize,
                        isCameraTimestampRealtime()
                );
                if (!dualActiveMode && activeInputSecondary) {
                    activeInputSecondary = false;
                    glProcessor.setSecondaryInputActive(false);
                }
                recordingSurface = glProcessor.getCameraSurface();
                secondaryRecordingSurface = dualActiveMode
                        ? glProcessor.getSecondaryCameraSurface()
                        : null;
            }
            openStandbyCameraIfNeeded();
            cameraOpenRequestedNs = SystemClock.elapsedRealtimeNanos();
            diagnostics.log("camera open requested: id=" + cameraId
                    + ", recording=" + recordingSize
                    + ", crop=" + sourceCropSize
                    + ", selectionElapsedMs=" + selectionElapsedMs
                    + ", dualActive=" + dualActiveMode);
            openCameraTracked(cameraId, false);
        } catch (Exception e) {
            reportError(e);
        }
    }

    private boolean isOpening() {
        return mainOpenRequest != null;
    }

    private boolean isStandbyOpening() {
        return warmOpenRequest != null;
    }

    /**
     * The preview is always rendered by the GL processor from the single camera stream, so the
     * camera has one output in every mode and the preview shows exactly the recorded crop.
     */
    private void configurePreviewBuffer(@NonNull SurfaceTexture previewTexture) {
        int glPreviewSize = glPreviewBufferSize();
        previewTexture.setDefaultBufferSize(glPreviewSize, glPreviewSize);
    }

    /** Side of the square buffer the GL processor renders the preview into. */
    private int glPreviewBufferSize() {
        return Math.max(
                1,
                Math.min(
                        PREVIEW_SHORT_SIDE,
                        Math.min(previewView.getWidth(), previewView.getHeight())
                )
        );
    }

    private void createRecordingPipeline() throws IOException {
        // Later segments keep the first segment's encoder configuration: a different frame rate
        // can change the SPS, which cannot be appended to the same MP4 track.
        recorder = new RoundVideoCodecRecorder(
                writer,
                timelineOffsetUs,
                outputSize,
                videoBitrate,
                encoderFrameRate > 0 ? encoderFrameRate : activeFrameRate.getValue(),
                diagnostics,
                callback::onError,
                callback::onSegmentInterrupted
        );
        Surface encoderSurface = recorder.prepare();
        glProcessor = new RoundVideoGlProcessor(
                recordingSize,
                encoderSurface,
                previewSurface,
                dualActiveMode,
                outputSize,
                sourceCropSize,
                isCameraTimestampRealtime(),
                compositionEnabled,
                diagnostics,
                0,
                recorder,
                callback::onError
        );
        glProcessor.setFirstFrameListener(() -> {
            firstFrameReceived = true;
            Handler handler = cameraHandler;
            if (handler != null) handler.post(this::startRecordingAfterFirstFrame);
        });
        appliedDisplayRotation = displayRotationDegrees();
        glProcessor.setDisplayRotation(appliedDisplayRotation);
        recordingSurface = glProcessor.start();
        if (dualActiveMode) {
            CameraSelection secondarySelection = selectionForFacing(
                    selectedFacing == RoundVideoSession.CameraFacing.FRONT
                            ? RoundVideoSession.CameraFacing.BACK
                            : RoundVideoSession.CameraFacing.FRONT
            );
            if (secondarySelection == null) {
                throw new IllegalStateException("Secondary camera selection is unavailable");
            }
            glProcessor.configureSecondaryInput(
                    secondarySelection.recordingSize,
                    secondarySelection.sourceCropSize,
                    isCameraTimestampRealtime(secondarySelection.characteristics)
            );
            secondaryRecordingSurface = glProcessor.getSecondaryCameraSurface();
        } else {
            secondaryRecordingSurface = null;
        }
    }

    private void createRecordingPipelineWithFallback() throws IOException {
        try {
            createRecordingPipeline();
        } catch (IOException | RuntimeException e) {
            if (!dualActiveMode) throw e;
            diagnostics.log("camera dual-active fallback: reason=GL pipeline initialization failed"
                    + ", error=" + e);
            if (glProcessor != null) {
                glProcessor.stop();
                glProcessor = null;
            }
            if (recorder != null) {
                recorder.stop();
                recorder = null;
            }
            recordingSurface = null;
            secondaryRecordingSurface = null;
            dualActiveMode = false;
            dualPairSupported = false;
            dualDisabled = true;
            createRecordingPipeline();
        }
    }

    private void switchCameraIfNeeded(@NonNull RoundVideoSession.CameraFacing facing) {
        if (!active || switchingCamera || facing == activeFacing) return;
        switchingCamera = true;
        notifySwitchCompletion = true;
        torchEnabled = false;
        torchVerificationPending = false;
        zoomProgress = 0f;
        lensRatio = 1f; // pixelfix: the other camera starts on its main lens
        cancelLensGlide();
        resetPhysicalSession();
        shownLensRatio = 1f;
        appliedZoomRatio = 1f;
        pixelfixActivePhysicalId = null;
        callback.onCameraSwitchStarted(facing);
        cameraSwitchStartedNs = SystemClock.elapsedRealtimeNanos();
        diagnostics.log("camera device switch started: from=" + activeFacing + ", to=" + facing);
        if (switchDualActiveCamera(facing)) {
            return;
        }
        if (dualActiveMode) {
            pendingWarmSwitchFacing = facing;
            diagnostics.log("camera switch path: waiting for DUAL_ACTIVE standby session");
            return;
        }
        if (glProcessor != null) glProcessor.beginCameraSwitch(activeFacing, facing);
        continueSequentialSwitch();
    }

    private boolean switchDualActiveCamera(
            @NonNull RoundVideoSession.CameraFacing facing
    ) {
        if (!dualActiveMode
                || !activeDualSessionConfigured
                || !warmDualSessionConfigured
                || cameraDevice == null
                || warmCameraDevice == null
                || captureSession == null
                || warmCaptureSession == null
                || warmCameraSelection == null
                || warmCameraSelection.facing != facing
                || glProcessor == null) {
            return false;
        }

        CameraDevice previousDevice = cameraDevice;
        cameraDevice = warmCameraDevice;
        warmCameraDevice = previousDevice;

        CameraCaptureSession previousSession = captureSession;
        captureSession = warmCaptureSession;
        warmCaptureSession = previousSession;

        CaptureRequest.Builder previousBuilder = repeatingBuilder;
        repeatingBuilder = warmRepeatingBuilder;
        warmRepeatingBuilder = previousBuilder;

        Surface previousSurface = recordingSurface;
        recordingSurface = secondaryRecordingSurface;
        secondaryRecordingSurface = previousSurface;

        CameraSelection previousSelection = selectionForFacing(activeFacing);
        CameraSelection targetSelection = warmCameraSelection;
        warmCameraSelection = previousSelection;
        applySelection(targetSelection);
        activeFacing = facing;
        try {
            repeatingBuilder = createRepeatingRequestBuilder(
                    cameraDevice,
                    recordingSurface,
                    targetSelection,
                    true,
                    false
            );
            captureSession.setRepeatingRequest(
                    repeatingBuilder.build(),
                    captureCallback,
                    cameraHandler
            );
            if (warmCameraSelection != null) {
                warmRepeatingBuilder = createRepeatingRequestBuilder(
                        warmCameraDevice,
                        secondaryRecordingSurface,
                        warmCameraSelection,
                        false,
                        false
                );
                warmCaptureSession.setRepeatingRequest(
                        warmRepeatingBuilder.build(),
                        captureCallback,
                        cameraHandler
                );
            }
        } catch (CameraAccessException | IllegalArgumentException | IllegalStateException e) {
            fallbackFromDualMode("role switch request failed", e, false);
            return true;
        }
        activeInputSecondary = !activeInputSecondary;
        long switchStartedNs = cameraSwitchStartedNs;
        RoundVideoSession.CameraFacing switchedFacing = facing;
        glProcessor.setSecondaryInputActive(activeInputSecondary, () -> previewView.post(() -> {
            if (!active || activeFacing != switchedFacing) return;
            diagnostics.log("camera switch first preview frame: path=DUAL_ACTIVE"
                    + ", totalElapsedMs=" + elapsedMs(switchStartedNs));
            callback.onCameraSwitchFirstFrame();
        }));

        activeDualSessionConfigured = true;
        warmDualSessionConfigured = true;
        notifySwitchCompletion = false;
        switchingCamera = false;
        awaitingSwitchPreviewFrame = false;
        resetCaptureFpsMeasurement();

        diagnostics.log("camera switch path: DUAL_ACTIVE, activeId=" + cameraDevice.getId()
                + ", standbyId=" + warmCameraDevice.getId()
                + ", input=" + (activeInputSecondary ? 1 : 0)
                + ", elapsedMs=" + elapsedMs(cameraSwitchStartedNs));
        previewView.post(RoundVideoCameraController.this::updatePreviewTransform);
        callback.onConfigured(
                new CameraInfo(
                        activeFacing,
                        activeCameraResolution,
                        activeFrameRate,
                        recordingSize,
                        maximumZoomRatio,
                        isTorchAvailable(),
                        readLensRatios(characteristics, activeFacing)
                ),
                true
        );
        return true;
    }

    private void completePendingDualSwitchIfReady() {
        RoundVideoSession.CameraFacing pending = pendingWarmSwitchFacing;
        if (pending == null
                || !dualActiveMode
                || !activeDualSessionConfigured
                || !warmDualSessionConfigured) {
            return;
        }
        pendingWarmSwitchFacing = null;
        if (!switchDualActiveCamera(pending)) {
            switchingCamera = false;
            switchCameraIfNeeded(pending);
        }
    }

    private void continueSequentialSwitch() {
        pendingWarmSwitchFacing = null;
        diagnostics.log("camera switch path: sequential"
                + (dualPairSupported
                ? ", reason=standby session not ready"
                : ", reason=concurrent pair unavailable"));
        closeCaptureSession();
        if (cameraDevice != null) {
            CameraDevice device = cameraDevice;
            cameraDevice = null;
            cameraCloseRequestedNs = SystemClock.elapsedRealtimeNanos();
            closeDevice(device, AfterClose.REOPEN);
        } else if (!isOpening()) {
            switchingCamera = false;
            openCameraIfReady();
        }
        // Otherwise an open for the previous facing is in flight: its result arrives while
        // switchingCamera is set, is closed, and the target is opened after that.
    }

    /**
     * Issues the only close() the controller ever calls on a device it owns. The device stays
     * in {@link #closingDevices} until onClosed, so its late callbacks are ignored, and the
     * continuation runs once nothing is closing any more.
     */
    private void closeDevice(@NonNull CameraDevice device, @NonNull AfterClose action) {
        if (!closingDevices.contains(device)) closingDevices.add(device);
        if (action != AfterClose.NONE) afterClose = action;
        device.close();
    }

    private boolean isClosing(@NonNull CameraDevice device) {
        return closingDevices.contains(device);
    }

    private void onOwnedDeviceClosed(@NonNull CameraDevice device) {
        ownedDevices.remove(device);
        closingDevices.remove(device);
        if (device == cameraDevice) cameraDevice = null;
        if (device == warmCameraDevice) warmCameraDevice = null;
        diagnostics.log("camera device closed: id=" + device.getId()
                + ", owned=" + ownedDevices.size()
                + ", closing=" + closingDevices.size()
                + ", afterClose=" + afterClose
                + ", closeElapsedMs=" + elapsedMs(cameraCloseRequestedNs));
        if (!closingDevices.isEmpty()) return;
        AfterClose action = afterClose;
        afterClose = AfterClose.NONE;
        if (!active || stopping || action == AfterClose.NONE) return;
        switch (action) {
            case REOPEN:
                switchingCamera = false;
                openCameraIfReady();
                break;
            case RETRY_SESSION:
                if (cameraDevice != null && captureSession == null) {
                    diagnostics.log("retrying capture session after standby camera closed");
                    createCaptureSession();
                }
                break;
            case CONTINUE_SWITCH:
                diagnostics.log("continuing pending switch after DUAL_ACTIVE fallback");
                continueSequentialSwitch();
                break;
            case APPLY_REQUEST:
                applyRepeatingRequest();
                break;
            default:
                break;
        }
    }

    /** Closes every owned device and opens the requested camera again once all are gone. */
    private void closeAllAndReopen(@NonNull String reason, @Nullable Exception error) {
        dualDisabled = true;
        dualPairSupported = false;
        dualActiveMode = false;
        pendingWarmSwitchFacing = null;
        closeCaptureSession();
        closeWarmCaptureSession();
        cameraDevice = null;
        warmCameraDevice = null;
        warmCameraSelection = null;
        // Opens still in flight are superseded: their devices are closed when they arrive.
        mainOpenRequest = null;
        warmOpenRequest = null;
        diagnostics.log("camera recovery: reason=" + reason
                + ", target=" + requestedFacing
                + ", devices=" + ownedDevices.size()
                + ", switchElapsedMs=" + elapsedMs(cameraSwitchStartedNs)
                + (error == null ? "" : ", error=" + error));
        if (ownedDevices.isEmpty()) {
            switchingCamera = false;
            if (active && !stopping) openCameraIfReady();
            return;
        }
        cameraCloseRequestedNs = SystemClock.elapsedRealtimeNanos();
        for (CameraDevice device : new ArrayList<>(ownedDevices)) {
            closeDevice(device, AfterClose.REOPEN);
        }
    }

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(@NonNull CameraDevice device) {
            diagnostics.log("camera opened: id=" + device.getId()
                    + ", elapsedMs=" + elapsedMs(cameraOpenRequestedNs)
                    + (notifySwitchCompletion ? ", switchElapsedMs="
                    + elapsedMs(cameraSwitchStartedNs) : ""));
            if (!active || switchingCamera) {
                closeDevice(device, switchingCamera ? AfterClose.REOPEN : AfterClose.NONE);
                return;
            }
            cameraDevice = device;
            if (dualActiveMode) {
                if (isStandbyOpening() || warmCameraDevice == null) {
                    diagnostics.log("active camera opened; waiting for dual peer before sessions");
                } else {
                    createDualCaptureSessions();
                }
            } else {
                createCaptureSession();
            }
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice device) {
            diagnostics.log("camera disconnected: id=" + device.getId()
                    + ", closing=" + isClosing(device));
            if (isClosing(device)) {
                device.close();
                return;
            }
            if (device == warmCameraDevice) {
                handleStandbyDeviceFailure(device, "disconnected", null);
                return;
            }
            boolean unexpected = active && !stopping && !switchingCamera;
            if (cameraDevice == device) {
                closeCaptureSession();
                cameraDevice = null;
            }
            closeDevice(device, AfterClose.NONE);
            if (unexpected) {
                reportCameraLoss(new IllegalStateException("Camera device disconnected"));
            }
        }

        @Override
        public void onError(@NonNull CameraDevice device, int error) {
            diagnostics.log("camera error: id=" + device.getId()
                    + ", error=" + cameraErrorName(error) + " (" + error + ")"
                    + ", closing=" + isClosing(device));
            if (isClosing(device)) {
                device.close();
                return;
            }
            if (device == warmCameraDevice) {
                handleStandbyDeviceFailure(
                        device,
                        "error=" + cameraErrorName(error) + " (" + error + ")",
                        null
                );
                return;
            }
            if (cameraDevice == device) {
                closeCaptureSession();
                cameraDevice = null;
            }
            closeDevice(device, AfterClose.NONE);
            reportCameraLoss(new IllegalStateException("Camera device error: "
                    + cameraErrorName(error) + " (" + error + ")"));
        }

        @Override
        public void onClosed(@NonNull CameraDevice device) {
            onOwnedDeviceClosed(device);
        }
    };

    /** Callback of the standby camera opened for dual-active; roles may swap after a switch. */
    private final CameraDevice.StateCallback warmDeviceCallback =
            new CameraDevice.StateCallback() {
                @Override
                public void onOpened(@NonNull CameraDevice device) {
                    if (!active || stopping || !dualActiveMode
                            || warmCameraSelection == null
                            || !device.getId().equals(warmCameraSelection.id)) {
                        diagnostics.log("stale warm camera open ignored: id=" + device.getId());
                        closeDevice(device, AfterClose.NONE);
                        return;
                    }
                    warmCameraDevice = device;
                    diagnostics.log("warm camera opened: id=" + device.getId()
                            + ", facing=" + warmCameraSelection.facing
                            + ", elapsedMs=" + elapsedMs(warmCameraOpenRequestedNs));
                    if (cameraDevice != null && captureSession == null && !switchingCamera) {
                        diagnostics.log("both camera devices opened; configuring dual sessions");
                        createDualCaptureSessions();
                    }
                }

                @Override
                public void onDisconnected(@NonNull CameraDevice device) {
                    diagnostics.log("warm camera disconnected: id=" + device.getId()
                            + ", closing=" + isClosing(device));
                    if (isClosing(device)) {
                        device.close();
                        return;
                    }
                    handleStandbyDeviceFailure(device, "disconnected", null);
                }

                @Override
                public void onError(@NonNull CameraDevice device, int error) {
                    diagnostics.log("warm camera error: id=" + device.getId()
                            + ", error=" + cameraErrorName(error) + " (" + error + ")"
                            + ", closing=" + isClosing(device));
                    if (isClosing(device)) {
                        device.close();
                        return;
                    }
                    handleStandbyDeviceFailure(
                            device,
                            "error=" + cameraErrorName(error) + " (" + error + ")",
                            new IllegalStateException("Warm camera device error: "
                                    + cameraErrorName(error) + " (" + error + ")")
                    );
                }

                @Override
                public void onClosed(@NonNull CameraDevice device) {
                    onOwnedDeviceClosed(device);
                }
            };

    private void openStandbyCameraIfNeeded() {
        if (!dualActiveMode || dualDisabled
                || isStandbyOpening() || warmCameraDevice != null) {
            return;
        }
        CameraSelection selection = selectionForFacing(
                selectedFacing == RoundVideoSession.CameraFacing.FRONT
                        ? RoundVideoSession.CameraFacing.BACK
                        : RoundVideoSession.CameraFacing.FRONT
        );
        if (selection == null) return;
        try {
            warmCameraSelection = selection;
            warmCameraOpenRequestedNs = SystemClock.elapsedRealtimeNanos();
            diagnostics.log("warm camera open requested: id=" + selection.id
                    + ", facing=" + selection.facing);
            openCameraTracked(selection.id, true);
        } catch (Exception e) {
            disableDualActive("standby open request failed", e);
        }
    }

    /**
     * A device opened as the standby failed. If it has become the active device through a
     * dual role switch the active segment is lost; otherwise dual-active ends and the session
     * continues on the active device alone.
     */
    private void handleStandbyDeviceFailure(
            @NonNull CameraDevice device,
            @NonNull String reason,
            @Nullable Exception error
    ) {
        if (device == cameraDevice) {
            closeCaptureSession();
            cameraDevice = null;
            closeDevice(device, AfterClose.NONE);
            reportCameraLoss(error != null
                    ? error
                    : new IllegalStateException("Active camera " + reason));
            return;
        }
        if (device == warmCameraDevice) warmCameraDevice = null;
        if (!dualActiveMode) {
            closeDevice(device, AfterClose.NONE);
            return;
        }
        diagnostics.log("camera dual-active fallback: reason=standby device " + reason
                + (error == null ? "" : ", error=" + error));
        dualActiveMode = false;
        dualPairSupported = false;
        dualDisabled = true;
        warmCameraSelection = null;
        closeWarmCaptureSession();
        boolean retrySession = active
                && cameraDevice != null
                && captureSession == null
                && !switchingCamera;
        boolean continueSwitch = switchingCamera && pendingWarmSwitchFacing != null;
        closeDevice(
                device,
                retrySession
                        ? AfterClose.RETRY_SESSION
                        : continueSwitch ? AfterClose.CONTINUE_SWITCH : AfterClose.NONE
        );
    }

    private void disableDualActive(@NonNull String reason, @Nullable Exception error) {
        disableDualActive(reason, error, AfterClose.NONE);
    }

    private void disableDualActive(
            @NonNull String reason,
            @Nullable Exception error,
            @NonNull AfterClose afterStandbyClose
    ) {
        dualDisabled = true;
        dualPairSupported = false;
        dualActiveMode = false;
        diagnostics.log("camera dual-active disabled: reason=" + reason
                + (error == null ? "" : ", error=" + error));
        closeWarmCaptureSession();
        CameraDevice warm = warmCameraDevice;
        warmCameraDevice = null;
        warmCameraSelection = null;
        // A standby open still in flight is superseded and closed on arrival.
        warmOpenRequest = null;
        if (warm != null && warm != cameraDevice) {
            closeDevice(warm, afterStandbyClose);
        } else if (afterStandbyClose == AfterClose.APPLY_REQUEST) {
            applyRepeatingRequest();
        }
    }

    private void createDualCaptureSessions() {
        CameraDevice activeDevice = cameraDevice;
        CameraDevice standbyDevice = warmCameraDevice;
        if (!dualActiveMode
                || activeDevice == null
                || standbyDevice == null
                || recordingSurface == null
                || secondaryRecordingSurface == null
                || captureSession != null
                || warmCaptureSession != null) {
            return;
        }
        activeDualSessionConfigured = false;
        warmDualSessionConfigured = false;
        try {
            captureSessionRequestedNs = SystemClock.elapsedRealtimeNanos();
            diagnostics.log("dual capture sessions requested: activeId="
                    + activeDevice.getId() + ", standbyId=" + standbyDevice.getId()
                    + ", input=" + recordingSize + ", fpsRange=" + activeFpsRange);
            activeDevice.createCaptureSession(
                    Arrays.asList(recordingSurface),
                    sessionCallback,
                    cameraHandler
            );
            standbyDevice.createCaptureSession(
                    Arrays.asList(secondaryRecordingSurface),
                    warmSessionCallback,
                    cameraHandler
            );
        } catch (CameraAccessException | IllegalArgumentException e) {
            fallbackFromDualMode("session request failed", e, false);
        }
    }

    private final CameraCaptureSession.StateCallback warmSessionCallback =
            new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if (!active || !dualActiveMode || warmCameraDevice == null
                            || session.getDevice() != warmCameraDevice
                            || secondaryRecordingSurface == null
                            || warmCameraSelection == null) {
                        diagnostics.log("stale standby capture session ignored: id="
                                + session.getDevice().getId());
                        session.close();
                        return;
                    }
                    try {
                        warmCaptureSession = session;
                        warmRepeatingBuilder = createRepeatingRequestBuilder(
                                warmCameraDevice,
                                secondaryRecordingSurface,
                                warmCameraSelection,
                                false,
                                true
                        );
                        session.setRepeatingRequest(
                                warmRepeatingBuilder.build(),
                                captureCallback,
                                cameraHandler
                        );
                        warmDualSessionConfigured = true;
                        diagnostics.log("standby capture session configured: id="
                                + session.getDevice().getId()
                                + ", elapsedMs=" + elapsedMs(captureSessionRequestedNs));
                        completePendingDualSwitchIfReady();
                    } catch (Exception e) {
                        fallbackFromDualMode("standby request submission failed", e, true);
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    session.close();
                    if (!dualActiveMode || warmCameraDevice == null
                            || session.getDevice() != warmCameraDevice) {
                        return;
                    }
                    fallbackFromDualMode("standby session configuration failed", null, true);
                }

                @Override
                public void onClosed(@NonNull CameraCaptureSession session) {
                    if (warmCaptureSession == session) {
                        warmCaptureSession = null;
                        warmRepeatingBuilder = null;
                        warmDualSessionConfigured = false;
                    }
                }
            };

    private void fallbackFromDualMode(
            @NonNull String reason,
            @Nullable Exception error,
            boolean keepActiveSession
    ) {
        if (!dualActiveMode) return;
        diagnostics.log("camera dual-active fallback: reason=" + reason
                + ", keepActive=" + keepActiveSession
                + (error == null ? "" : ", error=" + error));
        dualActiveMode = false;
        dualPairSupported = false;
        dualDisabled = true;
        activeDualSessionConfigured = false;
        warmDualSessionConfigured = false;
        if (!keepActiveSession || captureSession == null) {
            closeAllAndReopen("DUAL_ACTIVE " + reason, error);
            return;
        }
        closeWarmCaptureSession();
        CameraDevice standby = warmCameraDevice;
        warmCameraDevice = null;
        warmCameraSelection = null;
        boolean continueSwitch = switchingCamera && pendingWarmSwitchFacing != null;
        if (standby != null) {
            closeDevice(
                    standby,
                    continueSwitch ? AfterClose.CONTINUE_SWITCH : AfterClose.NONE
            );
        } else if (continueSwitch) {
            continueSequentialSwitch();
        }
    }

    private void createCaptureSession() {
        CameraDevice device = cameraDevice;
        if (device == null || previewSurface == null || recordingSurface == null) return;
        try {
            captureSessionRequestedNs = SystemClock.elapsedRealtimeNanos();
            physicalSessionRequestedMs = SystemClock.uptimeMillis();
            PhysicalLens lens = physicalLensFor(currentZoomRatio());
            diagnostics.log("capture session requested: recording=" + recordingSize
                    + ", fpsRange=" + activeFpsRange
                    + (lens != null ? ", physicalId=" + lens.id : ", logical"));
            while (lens != null) {
                if (createPhysicalCaptureSession(device, lens)) return;
                lens = physicalLensFor(currentZoomRatio()); // the refused one is skipped now
            }
            requestedPhysicalLens = null;
            device.createCaptureSession(
                    Arrays.asList(recordingSurface),
                    sessionCallback,
                    cameraHandler
            );
        } catch (CameraAccessException | IllegalArgumentException e) {
            if (activeFrameRate == RoundVideoSession.FrameRate.FPS_60) {
                fallbackTo30Fps("60 fps session creation rejected", e);
            } else {
                reportError(e);
            }
        }
    }

    /**
     * pixelfix16: one stream, from one physical sensor. Returns false (and marks the sensor
     * refused) when the HAL says no.
     */
    private boolean createPhysicalCaptureSession(@NonNull CameraDevice device,
            @NonNull PhysicalLens lens) throws CameraAccessException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false;
        OutputConfiguration output = new OutputConfiguration(recordingSurface);
        output.setPhysicalCameraId(lens.id);
        Handler handler = cameraHandler;
        SessionConfiguration config = new SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                Collections.singletonList(output),
                command -> {
                    if (handler != null) handler.post(command);
                },
                sessionCallback
        );
        Boolean supported = null;
        try {
            supported = device.isSessionConfigurationSupported(config);
        } catch (UnsupportedOperationException | IllegalArgumentException e) {
            diagnostics.log("pixelfix lens session support unknown: " + e);
        }
        diagnostics.log("pixelfix lens session physicalId=" + lens.id + " supported=" + supported);
        if (Boolean.FALSE.equals(supported)) {
            refusedPhysicalIds.add(lens.id);
            return false;
        }
        requestedPhysicalLens = lens;
        device.createCaptureSession(config);
        return true;
    }

    private final CameraCaptureSession.StateCallback sessionCallback =
            new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    if (!active || cameraDevice == null
                            || session.getDevice() != cameraDevice) {
                        diagnostics.log("stale capture session ignored: deviceId="
                                + session.getDevice().getId());
                        session.close();
                        return;
                    }
                    captureSession = session;
                    activePhysicalLens = requestedPhysicalLens;
                    physicalResultFrames = 0;
                    try {
                        activeFacing = selectedFacing;
                        repeatingBuilder = createRepeatingRequestBuilder(true);
                        if (glProcessor != null) glProcessor.onCameraSessionConfigured();
                        boolean pendingDualSwitch = dualActiveMode
                                && pendingWarmSwitchFacing != null;
                        boolean wasSwitch = notifySwitchCompletion && !pendingDualSwitch;
                        submitRepeatingRequest();
                        if (!firstFrameReceived) {
                            cameraHandler.removeCallbacks(firstFrameTimeoutRunnable);
                            cameraHandler.postDelayed(
                                    firstFrameTimeoutRunnable,
                                    FIRST_FRAME_TIMEOUT_MS
                            );
                        } else {
                            // A first frame that raced a recovery was dropped with its session.
                            startRecordingAfterFirstFrame();
                        }
                        if (dualActiveMode) activeDualSessionConfigured = true;
                        if (!pendingDualSwitch) notifySwitchCompletion = false;
                        if (wasSwitch) switchingCamera = false;
                        awaitingSwitchPreviewFrame = wasSwitch;
                        diagnostics.log("capture session configured: facing=" + activeFacing
                                + ", fpsRange=" + activeFpsRange
                                + ", elapsedMs=" + elapsedMs(captureSessionRequestedNs)
                                + ", segmentElapsedMs=" + elapsedMs(segmentStartedNs)
                                + (wasSwitch ? ", switchPath=SEQUENTIAL"
                                + ", switchElapsedMs=" + elapsedMs(cameraSwitchStartedNs) : ""));
                        previewView.post(RoundVideoCameraController.this::updatePreviewTransform);
                        callback.onConfigured(
                                new CameraInfo(
                                        activeFacing,
                                        activeCameraResolution,
                                        activeFrameRate,
                                        recordingSize,
                                        maximumZoomRatio,
                                        isTorchAvailable(),
                                        readLensRatios(characteristics, activeFacing)
                                ),
                                wasSwitch
                        );
                        if (pendingDualSwitch) {
                            completePendingDualSwitchIfReady();
                        } else if (requestedFacing != activeFacing) {
                            switchCameraIfNeeded(requestedFacing);
                        }
                    } catch (Exception e) {
                        if (dualActiveMode) {
                            fallbackFromDualMode("active request submission failed", e, false);
                        } else if (activeFrameRate == RoundVideoSession.FrameRate.FPS_60) {
                            fallbackTo30Fps("60 fps request submission rejected", e);
                        } else {
                            reportError(e);
                        }
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    session.close();
                    if (cameraDevice == null || session.getDevice() != cameraDevice) {
                        diagnostics.log("stale capture session configuration failure ignored: id="
                                + session.getDevice().getId());
                        return;
                    }
                    if (captureSession == session) {
                        captureSession = null;
                        repeatingBuilder = null;
                    }
                    if (!active || cameraDevice == null || stopping) {
                        diagnostics.log("stale capture session configuration failure ignored");
                        return;
                    }
                    if (dualActiveMode) {
                        fallbackFromDualMode(
                                "active session configuration failed",
                                null,
                                false
                        );
                        return;
                    }
                    PhysicalLens failedLens = requestedPhysicalLens;
                    if (failedLens != null) {
                        // pixelfix16: that sensor on its own failed; try the next / logical
                        diagnostics.log("pixelfix lens session failed: physicalId=" + failedLens.id);
                        refusedPhysicalIds.add(failedLens.id);
                        requestedPhysicalLens = null;
                        createCaptureSession();
                        return;
                    }
                    if (activeFrameRate == RoundVideoSession.FrameRate.FPS_60) {
                        fallbackTo30Fps("60 fps session configuration failed", null);
                    } else {
                        reportError(new IllegalStateException(
                                "Camera capture session configuration failed"
                        ));
                    }
                }

                @Override
                public void onClosed(@NonNull CameraCaptureSession session) {
                    if (captureSession != session) return;
                    captureSession = null;
                    repeatingBuilder = null;
                    torchVerificationPending = false;
                    diagnostics.log("capture session closed");
                }
            };

    private void startRecordingAfterFirstFrame() {
        if (!active || captureSession == null || recorder == null || recorder.isStarted()) return;
        try {
            RoundVideoCodecRecorder currentRecorder = recorder;
            commonStartRecorder = currentRecorder;
            Handler handler = cameraHandler;
            if (handler != null) {
                handler.removeCallbacks(commonStartTimeoutRunnable);
                handler.postDelayed(commonStartTimeoutRunnable, COMMON_START_TIMEOUT_MS);
            }
            currentRecorder.startRecording(
                    () -> postToCameraThread(
                            () -> startVideoAfterAudioReady(currentRecorder)
                    ),
                    () -> postToCameraThread(
                            () -> announceRecordingStarted(currentRecorder)
                    )
            );
            diagnostics.log("first camera frame received; audio startup requested: segmentElapsedMs="
                    + elapsedMs(segmentStartedNs));
        } catch (RuntimeException e) {
            cancelCommonStartWait();
            reportError(e);
        }
    }

    private void startVideoAfterAudioReady(
            @NonNull RoundVideoCodecRecorder expectedRecorder
    ) {
        if (!active || stopping || recorder != expectedRecorder
                || captureSession == null || glProcessor == null) {
            return;
        }
        try {
            glProcessor.startRecording(expectedRecorder.getTimeOriginNs());
            diagnostics.log("common A/V start armed; waiting for next camera frame: segmentElapsedMs="
                    + elapsedMs(segmentStartedNs));
        } catch (RuntimeException e) {
            cancelCommonStartWait();
            reportError(e);
        }
    }

    private void announceRecordingStarted(
            @NonNull RoundVideoCodecRecorder expectedRecorder
    ) {
        if (!active || stopping || recorder != expectedRecorder) return;
        cancelCommonStartWait();
        if (encoderFrameRate == 0) encoderFrameRate = expectedRecorder.getVideoFrameRate();
        diagnostics.log("common A/V start completed: segmentElapsedMs="
                + elapsedMs(segmentStartedNs));
        lockWhiteBalanceIfWanted();
        callback.onRecordingStarted();
    }

    private void postToCameraThread(@NonNull Runnable runnable) {
        Handler handler = cameraHandler;
        if (handler != null) handler.post(runnable);
    }

    private void cancelCommonStartWait() {
        Handler handler = cameraHandler;
        if (handler != null) handler.removeCallbacks(commonStartTimeoutRunnable);
        commonStartRecorder = null;
    }

    private void applyRepeatingRequest() {
        CameraCaptureSession session = captureSession;
        if (!active || session == null || cameraDevice == null) return;
        try {
            repeatingBuilder = createRepeatingRequestBuilder(false);
            submitRepeatingRequest();
        } catch (IllegalStateException e) {
            if (dualActiveMode) {
                fallbackFromDualMode("active repeating request rejected", e, false);
            } else {
                recoverFromClosedCamera(session, e);
            }
        } catch (CameraAccessException | IllegalArgumentException e) {
            if (dualActiveMode) {
                fallbackFromDualMode("active repeating request failed", e, false);
            } else if (activeFrameRate == RoundVideoSession.FrameRate.FPS_60) {
                fallbackTo30Fps("60 fps updated request rejected", e);
            } else {
                reportError(e);
            }
        }
    }

    private void recoverFromClosedCamera(
            @NonNull CameraCaptureSession session,
            @NonNull IllegalStateException error
    ) {
        if (!active || stopping || session != captureSession) {
            diagnostics.log("stale repeating request rejection ignored: " + error.getMessage());
            return;
        }

        diagnostics.log("repeating request rejected by closed camera; reopening device: "
                + error.getMessage());
        closeCaptureSession();
        CameraDevice device = cameraDevice;
        cameraDevice = null;
        if (device != null) {
            cameraCloseRequestedNs = SystemClock.elapsedRealtimeNanos();
            closeDevice(device, AfterClose.REOPEN);
        } else {
            openCameraIfReady();
        }
    }

    @NonNull
    private CaptureRequest.Builder createRepeatingRequestBuilder(boolean logConfiguration)
            throws CameraAccessException {
        CameraDevice device = cameraDevice;
        if (device == null || recordingSurface == null) {
            throw new IllegalStateException("Camera request surfaces are unavailable");
        }
        CameraSelection selection = captureSelection();
        return createRepeatingRequestBuilder(
                device,
                recordingSurface,
                selection,
                true,
                logConfiguration
        );
    }

    @NonNull
    private CaptureRequest.Builder createRepeatingRequestBuilder(
            @NonNull CameraDevice device,
            @NonNull Surface cameraInputSurface,
            @NonNull CameraSelection selection,
            boolean activeControls,
            boolean logConfiguration
    ) throws CameraAccessException {
        PhysicalLens physicalLens = activeControls && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ? activePhysicalLens : null;
        CaptureRequest.Builder builder = physicalLens != null
                ? device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD,
                        Collections.singleton(physicalLens.id))
                : device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        builder.addTarget(cameraInputSurface);
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        builder.set(
                CaptureRequest.CONTROL_CAPTURE_INTENT,
                CaptureRequest.CONTROL_CAPTURE_INTENT_VIDEO_RECORD
        );
        setContinuousVideoAf(builder, selection.characteristics);
        applyNaturalDetail(builder, selection.characteristics, logConfiguration);
        applyWhiteBalance(builder, selection.characteristics, logConfiguration);
        if (selection.fpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, selection.fpsRange);
            if (logConfiguration) {
                diagnostics.log("capture FPS range selected: " + selection.fpsRange
                        + ", cameraId=" + selection.id
                        + ", active=" + activeControls);
            }
        }
        if (activeControls) {
            Range<Integer> hot = pixelfixThermalFpsRange;
            if (hot != null && selection.fpsRange != null && selection.fpsRange.getUpper() > 30
                    && selection.id.equals(pixelfixThermalFpsCameraId)
                    && RoundVideoThermalGuard.lastKnownLevel() == RoundVideoThermalGuard.Level.HOT) {
                builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, hot);
            }
            applyZoom(builder);
            applyTorch(builder);
        } else {
            int[] aeModes = selection.characteristics.get(
                    CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES
            );
            if (contains(aeModes, CaptureRequest.CONTROL_AE_MODE_ON)) {
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            }
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF);
        }
        requestGeneration++;
        builder.setTag(requestGeneration);
        if (torchVerificationPending) torchVerificationGeneration = requestGeneration;
        return builder;
    }

    /**
     * pixelfix: TEMPLATE_RECORD lets the HAL pick its default edge enhancement, which on the
     * Pixel 11 Pro front camera makes round videos look over-sharpened. Turn sharpening off and
     * use the noise reduction strength chosen in settings (light by default: HIGH_QUALITY smears
     * faces); both fall back to whatever the camera advertises.
     */
    private void applyNaturalDetail(
            @NonNull CaptureRequest.Builder builder,
            @NonNull CameraCharacteristics characteristics,
            boolean logConfiguration
    ) {
        int[] edgeModes = characteristics.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES);
        if (org.telegram.utils.settings.SharedSettings.roundVideoNaturalDetail.get()) {
            if (contains(edgeModes, CaptureRequest.EDGE_MODE_OFF)) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
            } else if (contains(edgeModes, CaptureRequest.EDGE_MODE_FAST)) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST);
            }
        }
        int[] noiseModes = characteristics.get(
                CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES
        );
        int noiseChoice = org.telegram.utils.settings.SharedSettings.roundVideoNoiseReduction.get();
        int wantedNoise = noiseChoice <= 0
                ? CaptureRequest.NOISE_REDUCTION_MODE_OFF
                : noiseChoice == 1
                ? CaptureRequest.NOISE_REDUCTION_MODE_FAST
                : CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY;
        if (contains(noiseModes, wantedNoise)) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, wantedNoise);
        } else if (contains(noiseModes, CaptureRequest.NOISE_REDUCTION_MODE_FAST)) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST);
        }
        if (logConfiguration) {
            diagnostics.log("pixelfix natural detail: edgeModes=" + Arrays.toString(edgeModes)
                    + ", noiseModes=" + Arrays.toString(noiseModes)
                    + ", edge=" + builder.get(CaptureRequest.EDGE_MODE)
                    + ", noise=" + builder.get(CaptureRequest.NOISE_REDUCTION_MODE));
        }
    }

    /**
     * pixelfix: camera white balance mode from settings (RoundVideoWhiteBalance.Mode); falls back
     * to auto when the camera lacks the preset. AWB starts unlocked; see lockWhiteBalanceIfWanted.
     */
    private void applyWhiteBalance(
            @NonNull CaptureRequest.Builder builder,
            @NonNull CameraCharacteristics characteristics,
            boolean logConfiguration
    ) {
        int[] awbModes = characteristics.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES);
        RoundVideoWhiteBalance.Mode mode = RoundVideoWhiteBalance.Mode.fromIndex(
                org.telegram.utils.settings.SharedSettings.roundVideoWhiteBalanceMode.get());
        int awbMode = contains(awbModes, mode.awbMode)
                ? mode.awbMode
                : CaptureRequest.CONTROL_AWB_MODE_AUTO;
        if (awbModes == null || contains(awbModes, awbMode)) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, awbMode);
        }
        builder.set(CaptureRequest.CONTROL_AWB_LOCK, false);
        if (logConfiguration) {
            diagnostics.log("pixelfix white balance: wanted=" + mode
                    + ", awbMode=" + builder.get(CaptureRequest.CONTROL_AWB_MODE)
                    + ", available=" + Arrays.toString(awbModes)
                    + ", temperature=" + org.telegram.utils.settings.SharedSettings.getRoundVideoTemperature()
                    + ", tint=" + org.telegram.utils.settings.SharedSettings.roundVideoTint.get()
                    + ", lockWhileRecording=" + org.telegram.utils.settings.SharedSettings.roundVideoLockWhiteBalance.get());
        }
    }

    /**
     * pixelfix: once recording has started, AWB has settled on the preview, so freeze it there:
     * colours then stay the same for the whole round video instead of shifting as the face or
     * the background changes. Only for Auto mode (presets do not drift anyway).
     */
    private void lockWhiteBalanceIfWanted() {
        CaptureRequest.Builder builder = repeatingBuilder;
        CameraCharacteristics current = characteristics;
        if (builder == null || current == null
                || !org.telegram.utils.settings.SharedSettings.roundVideoLockWhiteBalance.get()
                || !Boolean.TRUE.equals(current.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) {
            return;
        }
        Integer awbMode = builder.get(CaptureRequest.CONTROL_AWB_MODE);
        if (awbMode != null && awbMode != CaptureRequest.CONTROL_AWB_MODE_AUTO) return;
        try {
            builder.set(CaptureRequest.CONTROL_AWB_LOCK, true);
            submitRepeatingRequest();
            diagnostics.log("pixelfix white balance: locked for this recording");
        } catch (CameraAccessException | RuntimeException e) {
            diagnostics.error("pixelfix white balance: lock failed", e);
        }
    }

    private CaptureRequest.Builder pixelfixThermalBuilder;
    private Range<Integer> pixelfixThermalFpsRange;
    private String pixelfixThermalFpsCameraId;

    /**
     * pixelfix: when the phone gets hot (RoundVideoThermalGuard.Level.HOT) while the camera runs
     * above 30 fps, drop the capture rate to 30 fps for the rest of this camera session. Halving
     * the frame rate halves the work of sensor, ISP, GPU denoise and encoder. A new request
     * builder (camera switch, new segment) gets the check again.
     */
    private void checkThermalFrameRate() {
        if (RoundVideoThermalGuard.pollLevel(context) != RoundVideoThermalGuard.Level.HOT) return;
        CaptureRequest.Builder builder = repeatingBuilder;
        CameraCharacteristics current = characteristics;
        if (builder == null || current == null || builder == pixelfixThermalBuilder) return;
        Range<Integer> range = builder.get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE);
        if (range == null || range.getUpper() <= 30) {
            pixelfixThermalBuilder = builder;
            return;
        }
        Range<Integer> slower = findBestFpsRange(
                current.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES),
                30
        );
        pixelfixThermalBuilder = builder;
        if (slower == null) return;
        pixelfixThermalFpsRange = slower;
        pixelfixThermalFpsCameraId = cameraId;
        try {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, slower);
            submitRepeatingRequest();
            diagnostics.log("pixelfix thermal: phone is hot, camera fps range " + range
                    + " -> " + slower);
        } catch (CameraAccessException | RuntimeException e) {
            diagnostics.error("pixelfix thermal: fps change failed", e);
        }
    }

    private void submitRepeatingRequest() throws CameraAccessException {
        CameraCaptureSession session = captureSession;
        CaptureRequest.Builder builder = repeatingBuilder;
        if (session == null || builder == null) return;
        CaptureRequest request = builder.build();
        session.setRepeatingRequest(request, captureCallback, cameraHandler);
    }

    private final CameraCaptureSession.CaptureCallback captureCallback =
            new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(
                        @NonNull CameraCaptureSession session,
                        @NonNull CaptureRequest request,
                        @NonNull TotalCaptureResult result
                ) {
                    if (session != captureSession) return;
                    verifyTorchResult(request, result);
                    logActivePhysicalLens(result);
                    logPhysicalResult(result);
                    logPixelfixResult(result);
                    checkThermalFrameRate();
                    Long timestampNs = result.get(CaptureResult.SENSOR_TIMESTAMP);
                    if (timestampNs == null || timestampNs <= captureFpsLastTimestampNs) return;
                    long callbackNs = SystemClock.elapsedRealtimeNanos();
                    if (captureFpsFirstTimestampNs == 0L) {
                        captureFpsFirstTimestampNs = timestampNs;
                        captureFrames = 1L;
                    } else {
                        recordCaptureSensorInterval(timestampNs - captureFpsLastTimestampNs);
                        captureFrames++;
                    }
                    if (captureLastCallbackNs != 0L) {
                        long callbackIntervalNs = callbackNs - captureLastCallbackNs;
                        captureCallbackIntervalCount++;
                        captureCallbackIntervalTotalNs += callbackIntervalNs;
                        captureCallbackIntervalMaximumNs = Math.max(
                                captureCallbackIntervalMaximumNs,
                                callbackIntervalNs
                        );
                    }
                    captureLastCallbackNs = callbackNs;
                    captureFpsLastTimestampNs = timestampNs;
                    long durationNs = timestampNs - captureFpsFirstTimestampNs;
                    if (durationNs < 3_000_000_000L) return;
                    float measuredFps = (captureFrames - 1L) * 1_000_000_000f / durationNs;
                    int expectedFps = activeFrameRate == null
                            ? 0
                            : activeFrameRate.getValue();
                    diagnostics.log("camera capture rate: measuredFps=" + measuredFps
                            + ", requestedFps=" + requestedFrameRate.getValue()
                            + ", activeFps=" + (expectedFps == 0 ? "unknown" : expectedFps)
                            + ", targetMet=" + (expectedFps == 0
                            || measuredFps >= expectedFps * 0.85f)
                            + ", fpsRange=" + activeFpsRange
                            + ", sensorIntervalMs={avg="
                            + averageMs(captureSensorIntervalTotalNs, captureSensorIntervalCount)
                            + ", min=" + nanosToMs(captureSensorIntervalMinimumNs)
                            + ", max=" + nanosToMs(captureSensorIntervalMaximumNs)
                            + ", jitter=" + standardDeviationMs(
                            captureSensorIntervalTotalNs,
                            captureSensorIntervalSquaredTotalNs,
                            captureSensorIntervalCount)
                            + "}, sensorGaps={over50ms=" + captureSensorGapsOver50Ms
                            + ", over100ms=" + captureSensorGapsOver100Ms
                            + "}, callbackIntervalMs={avg="
                            + averageMs(captureCallbackIntervalTotalNs, captureCallbackIntervalCount)
                            + ", max=" + nanosToMs(captureCallbackIntervalMaximumNs) + "}");
                    resetCaptureFpsMeasurement();
                    captureFpsFirstTimestampNs = timestampNs;
                    captureFpsLastTimestampNs = timestampNs;
                    captureFrames = 1L;
                    captureLastCallbackNs = callbackNs;
                }
            };

    private void verifyTorchResult(
            @NonNull CaptureRequest request,
            @NonNull TotalCaptureResult result
    ) {
        if (!torchVerificationPending) return;
        Object tag = request.getTag();
        if (!(tag instanceof Integer) || (Integer) tag != torchVerificationGeneration) return;
        torchVerificationFrames++;
        Integer resultMode = result.get(CaptureResult.FLASH_MODE);
        Integer flashState = result.get(CaptureResult.FLASH_STATE);
        boolean modeMatches = torchEnabled
                ? resultMode != null && resultMode == CaptureResult.FLASH_MODE_TORCH
                : resultMode == null || resultMode == CaptureResult.FLASH_MODE_OFF;
        boolean stateMatches = !torchEnabled
                || flashState == null
                || flashState == CaptureResult.FLASH_STATE_FIRED
                || flashState == CaptureResult.FLASH_STATE_PARTIAL;
        if (modeMatches && stateMatches) {
            diagnostics.log("torch result confirmed: enabled=" + torchEnabled
                    + ", resultMode=" + resultMode
                    + ", flashState=" + flashState
                    + ", frames=" + torchVerificationFrames
                    + ", retries=" + torchVerificationRetries);
            torchVerificationPending = false;
            return;
        }
        if (torchVerificationFrames == TORCH_VERIFICATION_RETRY_FRAME
                && torchVerificationRetries == 0) {
            torchVerificationRetries++;
            torchVerificationFrames = 0;
            diagnostics.log("torch result not applied; rebuilding request: enabled="
                    + torchEnabled
                    + ", resultMode=" + resultMode
                    + ", flashState=" + flashState);
            applyRepeatingRequest();
        } else if (torchVerificationFrames >= TORCH_VERIFICATION_FAILURE_FRAME) {
            diagnostics.log("torch result failed: enabled=" + torchEnabled
                    + ", resultMode=" + resultMode
                    + ", flashState=" + flashState
                    + ", retries=" + torchVerificationRetries);
            torchVerificationPending = false;
        }
    }

    private void recordPreviewInterval(long intervalNs) {
        previewIntervalCount++;
        previewIntervalTotalNs += intervalNs;
        previewIntervalSquaredTotalNs += (double) intervalNs * intervalNs;
        if (previewIntervalMinimumNs == 0L || intervalNs < previewIntervalMinimumNs) {
            previewIntervalMinimumNs = intervalNs;
        }
        previewIntervalMaximumNs = Math.max(previewIntervalMaximumNs, intervalNs);
        if (intervalNs > FRAME_GAP_WARNING_NS) previewGapsOver50Ms++;
        if (intervalNs > FRAME_GAP_SEVERE_NS) previewGapsOver100Ms++;
    }

    private void logPreviewFrameMetrics(long nowNs, long elapsedNs) {
        long timestampDurationNs = previewTimestampLastNs - previewTimestampFirstNs;
        float timestampFps = timestampDurationNs > 0L && previewTimestampFrames > 1L
                ? (previewTimestampFrames - 1L) * 1_000_000_000f / timestampDurationNs
                : 0f;
        diagnostics.log("preview frame delivery: callbackFps="
                + previewFrames * 1_000_000_000f / elapsedNs
                + ", timestampFps=" + timestampFps
                + ", callbackIntervalMs={avg="
                + averageMs(previewIntervalTotalNs, previewIntervalCount)
                + ", min=" + nanosToMs(previewIntervalMinimumNs)
                + ", max=" + nanosToMs(previewIntervalMaximumNs)
                + ", jitter=" + standardDeviationMs(
                previewIntervalTotalNs,
                previewIntervalSquaredTotalNs,
                previewIntervalCount)
                + "}, gaps={over50ms=" + previewGapsOver50Ms
                + ", over100ms=" + previewGapsOver100Ms
                + "}, nonMonotonicTimestamps=" + previewTimestampNonMonotonic
                + ", viewState={shown=" + previewView.isShown()
                + ", alpha=" + previewView.getAlpha()
                + ", windowVisibility=" + previewView.getWindowVisibility() + "}");
        resetPreviewFrameMetrics();
        previewFpsStartedNs = nowNs;
    }

    private void recordCaptureSensorInterval(long intervalNs) {
        captureSensorIntervalCount++;
        captureSensorIntervalTotalNs += intervalNs;
        captureSensorIntervalSquaredTotalNs += (double) intervalNs * intervalNs;
        if (captureSensorIntervalMinimumNs == 0L
                || intervalNs < captureSensorIntervalMinimumNs) {
            captureSensorIntervalMinimumNs = intervalNs;
        }
        captureSensorIntervalMaximumNs = Math.max(captureSensorIntervalMaximumNs, intervalNs);
        if (intervalNs > FRAME_GAP_WARNING_NS) captureSensorGapsOver50Ms++;
        if (intervalNs > FRAME_GAP_SEVERE_NS) captureSensorGapsOver100Ms++;
    }

    private void resetPreviewFrameMetrics() {
        previewFpsStartedNs = 0L;
        previewFrames = 0L;
        previewLastCallbackNs = 0L;
        previewLastTimestampNs = 0L;
        previewIntervalCount = 0L;
        previewIntervalTotalNs = 0L;
        previewIntervalSquaredTotalNs = 0d;
        previewIntervalMinimumNs = 0L;
        previewIntervalMaximumNs = 0L;
        previewGapsOver50Ms = 0L;
        previewGapsOver100Ms = 0L;
        previewTimestampFrames = 0L;
        previewTimestampFirstNs = 0L;
        previewTimestampLastNs = 0L;
        previewTimestampNonMonotonic = 0L;
    }

    private void applyZoom(@NonNull CaptureRequest.Builder builder) {
        // Zoom is applied only after dual-active ended, see applyZoomRequest().
        // pixelfix: pinch zoom starts from the chosen lens instead of from 1x
        // pixelfix14: the pinch range always reaches past the chosen lens (it used to stop at 4x,
        // so after the 5x button pinching did nothing): above 1x, up to 3x the chosen lens.
        float ratio = currentZoomRatio();
        Range<Float> range = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || characteristics == null
                ? null
                : characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        PhysicalLens physicalLens = activePhysicalLens;
        if (physicalLens != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // pixelfix16: the sensor streams its whole view (the HAL ignores zoom on physical
            // streams); the logical zoom only tells 3A which lens this is, GL crops the rest
            if (range != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO,
                        clamp(physicalLens.ratio, range.getLower(), range.getUpper()));
            }
            try {
                builder.setPhysicalCameraKey(CaptureRequest.CONTROL_ZOOM_RATIO, 1f, physicalLens.id);
            } catch (IllegalArgumentException e) {
                // request not made for this physical camera
            }
            appliedZoomRatio = ratio;
            setDigitalZoom(ratio / physicalLens.ratio);
            return;
        }
        setDigitalZoom(1f);
        if (range != null) {
            ratio = clamp(ratio, range.getLower(), range.getUpper());
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio);
            appliedZoomRatio = ratio;
            return;
        }
        Rect activeArray = characteristics == null
                ? null
                : characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (activeArray == null) return;
        ratio = Math.max(1f, ratio); // a crop region cannot widen past the sensor
        appliedZoomRatio = ratio;
        int cropWidth = Math.max(1, Math.round(activeArray.width() / ratio));
        int cropHeight = Math.max(1, Math.round(activeArray.height() / ratio));
        int left = activeArray.centerX() - cropWidth / 2;
        int top = activeArray.centerY() - cropHeight / 2;
        zoomCropRect.set(left, top, left + cropWidth, top + cropHeight);
        builder.set(CaptureRequest.SCALER_CROP_REGION, zoomCropRect);
    }

    private void applyTorch(@NonNull CaptureRequest.Builder builder) {
        boolean enabled = torchEnabled && isTorchAvailable();
        int[] aeModes = characteristics == null
                ? null
                : characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES);
        if (contains(aeModes, CaptureRequest.CONTROL_AE_MODE_ON)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
        }
        // pixelfix: Low Light Boost brightens dark scenes (needs AE without torch, Android 15+).
        // It keeps the logical camera on its main lens, so a 5x lens tap would only crop the main
        // lens; it is used on the 1x lens only, and 0.5 / 5 get the real ultrawide / telephoto.
        if (!enabled && lensRatio == 1f && wantsLowLightBoost(aeModes)) {
            builder.set(
                    CaptureRequest.CONTROL_AE_MODE,
                    CaptureRequest.CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY
            );
        }
        builder.set(
                CaptureRequest.FLASH_MODE,
                enabled
                        ? CaptureRequest.FLASH_MODE_TORCH
                        : CaptureRequest.FLASH_MODE_OFF
        );
        if (torchVerificationPending) {
            diagnostics.log("torch request configured: requested=" + torchEnabled
                    + ", applied=" + enabled
                    + ", aeMode=" + builder.get(CaptureRequest.CONTROL_AE_MODE)
                    + ", flashMode=" + builder.get(CaptureRequest.FLASH_MODE)
                    + ", cameraId=" + cameraId);
        }
    }

    private static boolean wantsLowLightBoost(@Nullable int[] aeModes) {
        return Build.VERSION.SDK_INT >= 35
                && org.telegram.utils.settings.SharedSettings.roundVideoLowLightBoost.get()
                && contains(aeModes, 6 /* CONTROL_AE_MODE_ON_LOW_LIGHT_BOOST_BRIGHTNESS_PRIORITY */);
    }

    private String pixelfixActivePhysicalId;

    /**
     * pixelfix: the logical back camera decides by itself which physical lens streams (main,
     * ultrawide or telephoto). Log every change, and what the lens buttons asked for, so a 5x
     * that only crops the main lens shows up with the reason (too close or too dark).
     */

    /** pixelfix16: what the physical sensor reports, 15 frames into a physical lens session. */
    private void logPhysicalResult(@NonNull TotalCaptureResult result) {
        PhysicalLens lens = activePhysicalLens;
        if (lens == null || ++physicalResultFrames != 15
                || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return;
        }
        java.util.Map<String, TotalCaptureResult> physical = result.getPhysicalCameraTotalResults();
        StringBuilder sb = new StringBuilder("pixelfix lens result: physicalId=").append(lens.id)
                .append(", physicalResults=").append(physical.keySet())
                .append(", logicalActive=")
                .append(result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))
                .append(", logicalZoom=").append(result.get(CaptureResult.CONTROL_ZOOM_RATIO))
                .append(", digitalZoom=").append(String.format(Locale.US, "%.3f", appliedDigitalZoom))
                .append(", aeMode=").append(result.get(CaptureResult.CONTROL_AE_MODE));
        CaptureResult own = physical.get(lens.id);
        if (own != null) {
            Long exposureNs = own.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Long frameNs = own.get(CaptureResult.SENSOR_FRAME_DURATION);
            sb.append(", physZoom=").append(own.get(CaptureResult.CONTROL_ZOOM_RATIO))
                    .append(", physIso=").append(own.get(CaptureResult.SENSOR_SENSITIVITY))
                    .append(", physExpMs=").append(exposureNs == null ? "?"
                            : String.format(Locale.US, "%.1f", exposureNs / 1e6))
                    .append(", physFrameMs=").append(frameNs == null ? "?"
                            : String.format(Locale.US, "%.1f", frameNs / 1e6))
                    .append(", physFocusDiopters=").append(own.get(CaptureResult.LENS_FOCUS_DISTANCE));
        }
        diagnostics.log(sb.toString());
    }

    private void logActivePhysicalLens(@NonNull TotalCaptureResult result) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return;
        String id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
        if (id == null || id.equals(pixelfixActivePhysicalId)) return;
        pixelfixActivePhysicalId = id;
        StringBuilder sb = new StringBuilder("pixelfix active lens: physicalId=").append(id);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sb.append(", zoom=").append(result.get(CaptureResult.CONTROL_ZOOM_RATIO));
        }
        sb.append(", lensButton=").append(lensRatio);
        PhysicalLens lensSession = activePhysicalLens;
        if (lensSession != null) {
            sb.append(", lensSession=").append(lensSession.id)
                    .append(", digitalZoom=").append(String.format(Locale.US, "%.3f", appliedDigitalZoom));
        }
        Float focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        sb.append(", focusDiopters=").append(focus == null ? "?"
                : String.format(java.util.Locale.US, "%.2f", focus));
        if (focus != null && focus > 0f) {
            sb.append(" (~").append(Math.round(100f / focus)).append(" cm)");
        }
        sb.append(", iso=").append(result.get(CaptureResult.SENSOR_SENSITIVITY));
        Long exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        sb.append(", expMs=").append(exposureNs == null ? "?"
                : String.format(java.util.Locale.US, "%.1f", exposureNs / 1e6));
        sb.append(", aeMode=").append(result.get(CaptureResult.CONTROL_AE_MODE));
        diagnostics.log(sb.toString());
    }

    private int pixelfixResultCount;
    private int pixelfixAfChanges;
    private Integer pixelfixLastAfState;

    /** pixelfix: every ~2 s, log what exposure the camera actually used, to tune low light. */
    private void logPixelfixResult(@NonNull TotalCaptureResult result) {
        Integer sensorIso = result.get(CaptureResult.SENSOR_SENSITIVITY);
        if (sensorIso != null) {
            Integer boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST);
            // post-RAW digital boost is in units of 100 = x1; it amplifies noise like ISO does
            int effective = boost == null || boost <= 0
                    ? sensorIso
                    : Math.round(sensorIso * boost / 100f);
            RoundVideoOverlayRenderer.sensorIso = effective;
        }
        if (!diagnostics.isEnabled()) return;
        Integer afState = result.get(CaptureResult.CONTROL_AF_STATE);
        if (afState != null && !afState.equals(pixelfixLastAfState)) {
            if (pixelfixLastAfState != null) pixelfixAfChanges++;
            pixelfixLastAfState = afState;
        }
        if (pixelfixResultCount++ % 60 != 0) return;
        StringBuilder sb = new StringBuilder("pixelfix exposure: aeMode=")
                .append(result.get(CaptureResult.CONTROL_AE_MODE))
                .append(", expMs=");
        Long exposureNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        sb.append(exposureNs == null ? "?" : String.format(java.util.Locale.US, "%.1f", exposureNs / 1e6));
        sb.append(", iso=").append(result.get(CaptureResult.SENSOR_SENSITIVITY));
        sb.append(", frameMs=");
        Long frameNs = result.get(CaptureResult.SENSOR_FRAME_DURATION);
        sb.append(frameNs == null ? "?" : String.format(java.util.Locale.US, "%.1f", frameNs / 1e6));
        sb.append(", af=").append(result.get(CaptureResult.CONTROL_AF_STATE));
        sb.append(", afChanges=").append(pixelfixAfChanges);
        pixelfixAfChanges = 0;
        Float focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE);
        sb.append(", focusDiopters=").append(focus == null ? "?" : String.format(java.util.Locale.US, "%.2f", focus));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sb.append(", zoom=").append(result.get(CaptureResult.CONTROL_ZOOM_RATIO));
        }
        sb.append(", lens=").append(pixelfixActivePhysicalId);
        sb.append(", edge=").append(result.get(CaptureResult.EDGE_MODE));
        sb.append(", noise=").append(result.get(CaptureResult.NOISE_REDUCTION_MODE));
        if (Build.VERSION.SDK_INT >= 35) {
            sb.append(", lowLightBoost=").append(result.get(CaptureResult.CONTROL_LOW_LIGHT_BOOST_STATE));
        }
        diagnostics.log(sb.toString());
    }

    private void selectCameraAndSizes(@NonNull RoundVideoSession.CameraFacing facing)
            throws CameraAccessException {
        CameraSelection cached = selectionForFacing(facing);
        if (cached != null) {
            applySelection(cached);
            diagnostics.log("camera outputs restored from cache: id=" + cached.id
                    + ", facing=" + facing
                    + ", recording=" + cached.recordingSize
                    + ", fps=" + cached.frameRate.getValue());
            return;
        }
        resolveSessionFrameRatePolicy();
        int requiredFacing = facing == RoundVideoSession.CameraFacing.FRONT
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        CameraCandidate fallbackCandidate = null;
        CameraCandidate selectedCandidate = null;
        for (String id : cameraManager.getCameraIdList()) {
            CameraCharacteristics candidate = cameraManager.getCameraCharacteristics(id);
            Integer candidateFacing = candidate.get(CameraCharacteristics.LENS_FACING);
            if (candidateFacing == null || candidateFacing != requiredFacing) continue;
            StreamConfigurationMap candidateMap = candidate.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            );
            if (candidateMap == null) {
                diagnostics.log("camera candidate rejected: id=" + id + ", reason=no stream map");
                continue;
            }
            Size[] candidateSizes = candidateMap.getOutputSizes(SurfaceTexture.class);
            if (candidateSizes == null || candidateSizes.length == 0) {
                diagnostics.log("camera candidate rejected: id=" + id
                        + ", reason=no SurfaceTexture outputs");
                continue;
            }
            try {
                OutputPair regularPair = chooseOutputPair(
                        candidateSizes,
                        sensorAspectRatio(candidate),
                        outputResolution,
                        requestedCameraResolution
                );
                FrameRatePlan frameRatePlan = resolveFrameRate(
                        id,
                        candidate,
                        candidateMap,
                        candidateSizes,
                        regularPair
                );
                CameraCandidate cameraCandidate = new CameraCandidate(
                        id,
                        candidate,
                        candidateSizes,
                        regularPair,
                        frameRatePlan
                );
                diagnostics.log("camera candidate accepted: id=" + id
                        + ", facing=" + facing
                        + ", flashAvailable=" + hasFlashUnit(candidate)
                        + ", fps=" + frameRatePlan.frameRate.getValue()
                        + ", recording=" + frameRatePlan.outputPair.recording
                        + ", crop=" + frameRatePlan.outputPair.cropSize);
                if (fallbackCandidate == null
                        || isPreferredCameraCandidate(
                                cameraCandidate,
                                fallbackCandidate,
                                facing
                        )) {
                    fallbackCandidate = cameraCandidate;
                }
                if (requestedFrameRate == RoundVideoSession.FrameRate.FPS_30
                        || frameRatePlan.frameRate == requestedFrameRate) {
                    if (selectedCandidate == null
                            || isPreferredCameraCandidate(
                                    cameraCandidate,
                                    selectedCandidate,
                                    facing
                            )) {
                        selectedCandidate = cameraCandidate;
                    }
                }
            } catch (RuntimeException e) {
                diagnostics.log("camera candidate rejected: id=" + id
                        + ", reason=" + e);
            }
        }
        if (selectedCandidate == null) selectedCandidate = fallbackCandidate;
        if (selectedCandidate == null) {
            throw new IllegalStateException("Requested camera is not available");
        }
        String selectedId = selectedCandidate.id;
        CameraCharacteristics selectedCharacteristics = selectedCandidate.characteristics;
        Size[] sizes = selectedCandidate.sizes;
        OutputPair regularPair = selectedCandidate.regularPair;
        FrameRatePlan frameRatePlan = selectedCandidate.frameRatePlan;
        OutputPair pair = frameRatePlan.outputPair;
        cameraId = selectedId;
        selectedFacing = facing;
        characteristics = selectedCharacteristics;
        activeFrameRate = frameRatePlan.frameRate;
        activeFpsRange = frameRatePlan.fpsRange;
        frameRateFallbackAttempted = false;
        regularFallbackPair = regularPair;
        resetCaptureFpsMeasurement();
        recordingSize = pair.recording;
        sourceCropSize = pair.cropSize;
        activeCameraResolution = pair.cameraResolution;
        maximumZoomRatio = readMaximumZoomRatio(selectedCharacteristics);
        long recordingMinFrameDurationNs = getMinimumFrameDurationNs(
                selectedCharacteristics,
                recordingSize
        );
        diagnostics.log("camera outputs selected: output=" + outputSize + "x" + outputSize
                + ", displayRotation=" + displayRotationDegrees()
                + ", cameraMode=" + activeCameraResolution
                + (activeCameraResolution != requestedCameraResolution
                ? " (fallback from " + requestedCameraResolution + ")" : "")
                + ", crop=" + sourceCropSize
                + ", recording=" + recordingSize
                + ", sensorAspect=" + sensorAspectRatio(selectedCharacteristics)
                + ", recordingMinFrameDurationNs=" + recordingMinFrameDurationNs
                + ", fps=" + activeFrameRate.getValue()
                + ", fpsRange=" + activeFpsRange
                + ", timestampSource="
                + (isCameraTimestampRealtime() ? "REALTIME" : "UNKNOWN")
                + (activeFrameRate != requestedFrameRate
                ? " (fallback from " + requestedFrameRate.getValue() + ")" : ""));
        logCameraConfigurationOnce(facing, selectedId, selectedCharacteristics, sizes);
        cacheSelection(captureSelection());
    }

    @Nullable
    private CameraSelection selectionForFacing(@NonNull RoundVideoSession.CameraFacing facing) {
        return facing == RoundVideoSession.CameraFacing.FRONT
                ? frontSelection
                : backSelection;
    }

    private void cacheSelection(@NonNull CameraSelection selection) {
        if (selection.facing == RoundVideoSession.CameraFacing.FRONT) {
            frontSelection = selection;
        } else {
            backSelection = selection;
        }
    }

    @NonNull
    private CameraSelection captureSelection() {
        return new CameraSelection(
                cameraId,
                selectedFacing,
                characteristics,
                recordingSize,
                sourceCropSize,
                activeCameraResolution,
                activeFrameRate,
                activeFpsRange,
                regularFallbackPair,
                maximumZoomRatio
        );
    }

    private void applySelection(@NonNull CameraSelection selection) {
        cameraId = selection.id;
        selectedFacing = selection.facing;
        characteristics = selection.characteristics;
        recordingSize = selection.recordingSize;
        sourceCropSize = selection.sourceCropSize;
        activeCameraResolution = selection.cameraResolution;
        activeFrameRate = selection.frameRate;
        activeFpsRange = selection.fpsRange;
        regularFallbackPair = selection.regularFallbackPair;
        maximumZoomRatio = selection.maximumZoomRatio;
        frameRateFallbackAttempted = false;
        resetCaptureFpsMeasurement();
    }

    private void prepareDualActiveSupport() {
        if (dualDisabled) {
            return;
        }
        if (dualPairSupported) {
            dualActiveMode = true;
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            dualDisabled = true;
            diagnostics.log("camera dual-active capability: supported=false, reason=API<30");
            return;
        }
        if (isSamsungExynos()) {
            dualDisabled = true;
            diagnostics.log("camera dual-active capability: supported=false, reason=Samsung Exynos");
            return;
        }
        // pixelfix: on the Pixel 11 Pro (Android 17) the Google camera HAL aborts when two cameras
        // stream at once: both run the ML white-balance detector on the TPU and it fails with
        // "Concurrent call detected in Tachyon client library", killing the recording.
        if ("Google".equalsIgnoreCase(Build.MANUFACTURER)) {
            dualDisabled = true;
            diagnostics.log("camera dual-active capability: supported=false, reason=pixelfix Google HAL");
            return;
        }
        CameraSelection initial = captureSelection();
        RoundVideoSession.CameraFacing otherFacing = initial.facing
                == RoundVideoSession.CameraFacing.FRONT
                ? RoundVideoSession.CameraFacing.BACK
                : RoundVideoSession.CameraFacing.FRONT;
        try {
            selectCameraAndSizes(otherFacing);
            CameraSelection other = captureSelection();
            dualPairSupported = isConcurrentPair(initial.id, other.id);
            if (dualPairSupported && !isDualConfigurationCompatible(initial, other)) {
                dualPairSupported = false;
                diagnostics.log("camera dual-active capability rejected: incompatible frame rate, "
                        + "first=" + initial.recordingSize + "/" + initial.sourceCropSize
                        + ", second=" + other.recordingSize + "/" + other.sourceCropSize
                        + ", firstFps=" + initial.frameRate.getValue()
                        + ", secondFps=" + other.frameRate.getValue());
            }
            if (!dualPairSupported) dualDisabled = true;
            dualActiveMode = dualPairSupported;
            diagnostics.log("camera dual-active capability: supported="
                    + dualPairSupported
                    + ", pair=" + initial.id + "+" + other.id
                    + (dualPairSupported ? "" : ", reason=pair not advertised"));
        } catch (Exception e) {
            dualDisabled = true;
            diagnostics.log("camera dual-active capability unavailable: " + e);
        } finally {
            applySelection(initial);
        }
    }

    /**
     * The Exynos ISP driver (fimc_is) panics the kernel when a logical rear camera switches
     * physical sensors after the concurrent front camera was closed (bug 68614).
     */
    private static boolean isSamsungExynos() {
        if (!"samsung".equalsIgnoreCase(Build.MANUFACTURER)) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return "Samsung".equalsIgnoreCase(Build.SOC_MANUFACTURER);
        }
        String hardware = Build.HARDWARE == null ? "" : Build.HARDWARE.toLowerCase(Locale.US);
        return hardware.contains("exynos") || hardware.startsWith("s5e")
                || hardware.startsWith("universal");
    }

    /**
     * Concurrent streaming is only guaranteed at regular frame rates: the Pixel 11 HAL fails
     * both devices with CAMERA_DEVICE or hangs the camera service when the pair streams at
     * 60 fps (bug 68725).
     */
    private static boolean isDualConfigurationCompatible(
            @NonNull CameraSelection first,
            @NonNull CameraSelection second
    ) {
        return first.frameRate == second.frameRate
                && first.frameRate != RoundVideoSession.FrameRate.FPS_60;
    }

    private boolean isConcurrentPair(@NonNull String first, @NonNull String second)
            throws CameraAccessException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        Set<Set<String>> concurrentSets = cameraManager.getConcurrentCameraIds();
        for (Set<String> ids : concurrentSets) {
            if (ids.contains(first) && ids.contains(second)) return true;
        }
        return false;
    }

    private void resolveSessionFrameRatePolicy() throws CameraAccessException {
        if (frameRatePolicyResolved) return;
        frameRatePolicyResolved = true;
        if (requestedFrameRate != RoundVideoSession.FrameRate.FPS_60) return;
        boolean front = supports60FpsForFacing(RoundVideoSession.CameraFacing.FRONT);
        boolean back = supports60FpsForFacing(RoundVideoSession.CameraFacing.BACK);
        force30Fps = !front || !back;
        diagnostics.log("60 fps session capability: front=" + front
                + ", back=" + back
                + ", selected=" + (force30Fps ? 30 : 60));
    }

    private boolean supports60FpsForFacing(@NonNull RoundVideoSession.CameraFacing facing)
            throws CameraAccessException {
        int requiredFacing = facing == RoundVideoSession.CameraFacing.FRONT
                ? CameraCharacteristics.LENS_FACING_FRONT
                : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : cameraManager.getCameraIdList()) {
            CameraCharacteristics candidate = cameraManager.getCameraCharacteristics(id);
            Integer candidateFacing = candidate.get(CameraCharacteristics.LENS_FACING);
            if (candidateFacing == null || candidateFacing != requiredFacing) continue;
            StreamConfigurationMap map = candidate.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
            );
            if (map == null) continue;
            Size[] sizes = map.getOutputSizes(SurfaceTexture.class);
            if (sizes == null || sizes.length == 0) continue;
            try {
                OutputPair regularPair = chooseOutputPair(
                        sizes,
                        sensorAspectRatio(candidate),
                        outputResolution,
                        requestedCameraResolution
                );
                if (resolveFrameRate(id, candidate, map, sizes, regularPair).frameRate
                        == RoundVideoSession.FrameRate.FPS_60) {
                    return true;
                }
            } catch (RuntimeException ignore) {
            }
        }
        return false;
    }

    /**
     * pixelfix: lens buttons offered for a camera. A zoom ratio below 1 means the logical camera
     * can switch to its ultrawide (shown rounded, e.g. 0.5); 5 is offered on the back camera when
     * it zooms that far (the Pixel Pro telephoto is 5x optical). Front camera: usually just 1.
     */
    @NonNull
    private static float[] readLensRatios(
            @Nullable CameraCharacteristics cameraCharacteristics,
            @Nullable RoundVideoSession.CameraFacing facing
    ) {
        if (cameraCharacteristics == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return new float[]{1f};
        }
        Range<Float> range = cameraCharacteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range == null) return new float[]{1f};
        ArrayList<Float> ratios = new ArrayList<>(3);
        if (range.getLower() < 0.95f) {
            ratios.add(Math.max(range.getLower(), Math.round(range.getLower() * 10f) / 10f));
        }
        ratios.add(1f);
        if (facing == RoundVideoSession.CameraFacing.BACK && range.getUpper() >= 5f) {
            ratios.add(5f);
        }
        float[] result = new float[ratios.size()];
        for (int i = 0; i < result.length; i++) result[i] = ratios.get(i);
        return result;
    }

    private float readMaximumZoomRatio(@NonNull CameraCharacteristics cameraCharacteristics) {
        float maximum = 1f;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Range<Float> range = cameraCharacteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (range != null) maximum = range.getUpper();
        } else {
            Float value = cameraCharacteristics.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
            if (value != null) maximum = value;
        }
        return clamp(maximum, 1f, MAXIMUM_UI_ZOOM_RATIO);
    }

    private boolean isTorchAvailable() {
        return activeFacing == RoundVideoSession.CameraFacing.BACK
                && characteristics != null
                && hasFlashUnit(characteristics);
    }

    private boolean isCameraTimestampRealtime() {
        return isCameraTimestampRealtime(characteristics);
    }

    private static boolean isCameraTimestampRealtime(
            @Nullable CameraCharacteristics cameraCharacteristics
    ) {
        if (cameraCharacteristics == null) return false;
        Integer source = cameraCharacteristics.get(
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE
        );
        return source != null
                && source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME;
    }

    private static boolean isPreferredCameraCandidate(
            @NonNull CameraCandidate candidate,
            @NonNull CameraCandidate current,
            @NonNull RoundVideoSession.CameraFacing facing
    ) {
        if (facing != RoundVideoSession.CameraFacing.BACK) return false;
        boolean candidateFlash = hasFlashUnit(candidate.characteristics);
        boolean currentFlash = hasFlashUnit(current.characteristics);
        if (candidateFlash != currentFlash) return candidateFlash;
        // pixelfix: between equals, the logical camera that reaches the ultrawide (zoom below
        // 1x) wins, so the 0.5 lens button is available
        return minimumZoomRatio(candidate.characteristics)
                < minimumZoomRatio(current.characteristics) - 0.01f;
    }

    private static float minimumZoomRatio(@NonNull CameraCharacteristics characteristics) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 1f;
        Range<Float> range = characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        return range == null ? 1f : range.getLower();
    }

    private static boolean hasFlashUnit(@NonNull CameraCharacteristics characteristics) {
        return Boolean.TRUE.equals(
                characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
        );
    }

    private void setContinuousVideoAf(@NonNull CaptureRequest.Builder builder) {
        setContinuousVideoAf(builder, characteristics);
    }

    private static void setContinuousVideoAf(
            @NonNull CaptureRequest.Builder builder,
            @Nullable CameraCharacteristics cameraCharacteristics
    ) {
        int[] modes = cameraCharacteristics == null
                ? null
                : cameraCharacteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (contains(modes, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
    }

    @NonNull
    private FrameRatePlan resolveFrameRate(
            @NonNull String id,
            @NonNull CameraCharacteristics cameraCharacteristics,
            @NonNull StreamConfigurationMap map,
            @NonNull Size[] sizes,
            @NonNull OutputPair regularPair
    ) {
        Range<Integer>[] ranges = cameraCharacteristics.get(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
        );
        if (requestedFrameRate == RoundVideoSession.FrameRate.FPS_30 || force30Fps) {
            Range<Integer> range = findBestFpsRange(ranges, 30);
            diagnostics.log("fps selection: id=" + id
                    + ", requested=" + requestedFrameRate.getValue()
                    + ", mode=REGULAR, range=" + range
                    + (force30Fps ? ", reason=session-wide fallback" : ""));
            return new FrameRatePlan(
                    RoundVideoSession.FrameRate.FPS_30,
                    range,
                    regularPair
            );
        }
        final int targetFps = requestedFrameRate.getValue();
        Range<Integer> normalRange = findBestFpsRange(ranges, targetFps);
        if (normalRange != null) {
            Size[] fastSizes = filterSizesForFrameRate(map, sizes, targetFps);
            try {
                OutputPair pair = chooseOutputPair(
                        fastSizes,
                        sensorAspectRatio(cameraCharacteristics),
                        outputResolution,
                        requestedCameraResolution
                );
                diagnostics.log("fps selection: id=" + id
                        + ", requested=" + targetFps
                        + ", mode=REGULAR, range=" + normalRange
                        + ", compatibleSizes=" + Arrays.toString(fastSizes));
                return new FrameRatePlan(
                        RoundVideoSession.FrameRate.FPS_60,
                        normalRange,
                        pair
                );
            } catch (RuntimeException e) {
                diagnostics.log("fps selection: id=" + id
                        + ", regular " + targetFps + " fps rejected: no compatible output pair"
                        + ", compatibleSizes=" + Arrays.toString(fastSizes));
            }
        } else {
            diagnostics.log("fps selection: id=" + id
                    + ", regular " + targetFps + " fps rejected: advertisedRanges="
                    + Arrays.toString(ranges));
        }

        Range<Integer> fallbackRange = findBestFpsRange(ranges, 30);
        diagnostics.log("fps selection: id=" + id
                + ", requested=" + targetFps
                + ", fallback=30, range=" + fallbackRange);
        return new FrameRatePlan(
                RoundVideoSession.FrameRate.FPS_30,
                fallbackRange,
                regularPair
        );
    }

    private static boolean supportsFrameDuration(
            @NonNull StreamConfigurationMap map,
            @NonNull Size size,
            int targetFps
    ) {
        long minimumDurationNs = map.getOutputMinFrameDuration(SurfaceTexture.class, size);
        return minimumDurationNs <= 0L || minimumDurationNs <= 1_000_000_000L / targetFps;
    }

    private static long getMinimumFrameDurationNs(
            @NonNull CameraCharacteristics cameraCharacteristics,
            @NonNull Size size
    ) {
        StreamConfigurationMap map = cameraCharacteristics.get(
                CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP
        );
        if (map == null) return -1L;
        try {
            return map.getOutputMinFrameDuration(SurfaceTexture.class, size);
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    private void fallbackTo30Fps(
            @NonNull String reason,
            @Nullable Exception error
    ) {
        if (recorder != null && recorder.isStarted()) {
            reportError(new IllegalStateException(
                    "Unable to apply 30 fps fallback after recording started: " + reason,
                    error
            ));
            return;
        }
        if (frameRateFallbackAttempted) {
            reportError(error != null
                    ? error
                    : new IllegalStateException("30 fps fallback session failed"));
            return;
        }
        frameRateFallbackAttempted = true;
        force30Fps = true;
        closeCaptureSession();
        OutputPair pair = regularFallbackPair;
        if (pair == null) {
            reportError(new IllegalStateException("Regular camera fallback is unavailable", error));
            return;
        }
        activeFrameRate = RoundVideoSession.FrameRate.FPS_30;
        Range<Integer>[] ranges = characteristics == null
                ? null
                : characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        activeFpsRange = findBestFpsRange(ranges, 30);
        recordingSize = pair.recording;
        sourceCropSize = pair.cropSize;
        activeCameraResolution = pair.cameraResolution;
        frontSelection = null;
        backSelection = null;
        disableDualActive("frame-rate fallback changed stream configuration", error);
        if (glProcessor != null) {
            glProcessor.stop();
            glProcessor = null;
        }
        if (recorder != null) {
            recorder.stop();
            recorder = null;
        }
        recordingSurface = null;
        try {
            createRecordingPipeline();
        } catch (Exception pipelineError) {
            reportError(pipelineError);
            return;
        }
        resetCaptureFpsMeasurement();
        diagnostics.log("60 fps fallback: reason=" + reason
                + (error == null ? "" : ", error=" + error)
                + ", recording=" + recordingSize
                + ", crop=" + sourceCropSize
                + ", fpsRange=" + activeFpsRange);
        Handler handler = cameraHandler;
        if (active && handler != null) handler.post(this::createCaptureSession);
    }

    /**
     * Picks the AE target range for the requested frame rate. A range topping out at the target
     * that may drop to half of it is preferred, so auto exposure lengthens the exposure in low
     * light instead of underexposing at a locked rate, without dropping to a choppy rate like
     * 8 fps of [8,30]. Weak front sensors often advertise only [10,30]-like ranges besides a
     * locked [30,30], so at 30 fps a range dropping lower is accepted next, the one with the
     * highest lower bound. The narrowest range containing the target is only the fallback.
     */
    @Nullable
    private static Range<Integer> findBestFpsRange(
            @Nullable Range<Integer>[] ranges,
            int targetFps
    ) {
        if (ranges == null) return null;
        int minimumFps = targetFps / 2;
        Range<Integer> variable = null;
        Range<Integer> lowVariable = null;
        Range<Integer> narrowest = null;
        for (Range<Integer> range : ranges) {
            if (!range.contains(targetFps)) continue;
            if (range.getUpper() == targetFps
                    && range.getLower() >= minimumFps
                    && (variable == null || range.getLower() < variable.getLower())) {
                variable = range;
            }
            if (targetFps <= 30
                    && range.getUpper() == targetFps
                    && range.getLower() < minimumFps
                    && (lowVariable == null || range.getLower() > lowVariable.getLower())) {
                lowVariable = range;
            }
            if (narrowest == null
                    || range.getLower() > narrowest.getLower()
                    || range.getLower().equals(narrowest.getLower())
                    && range.getUpper() < narrowest.getUpper()) {
                narrowest = range;
            }
        }
        if (variable != null) return variable;
        return lowVariable != null ? lowVariable : narrowest;
    }

    @NonNull
    private static Size[] filterSizesForFrameRate(
            @NonNull StreamConfigurationMap map,
            @NonNull Size[] sizes,
            int targetFps
    ) {
        ArrayList<Size> result = new ArrayList<>(sizes.length);
        for (Size size : sizes) {
            if (supportsFrameDuration(map, size, targetFps)) result.add(size);
        }
        return result.toArray(new Size[0]);
    }

    private void resetCaptureFpsMeasurement() {
        captureFpsFirstTimestampNs = 0L;
        captureFpsLastTimestampNs = 0L;
        captureFrames = 0L;
        captureLastCallbackNs = 0L;
        captureSensorIntervalCount = 0L;
        captureSensorIntervalTotalNs = 0L;
        captureSensorIntervalSquaredTotalNs = 0d;
        captureSensorIntervalMinimumNs = 0L;
        captureSensorIntervalMaximumNs = 0L;
        captureSensorGapsOver50Ms = 0L;
        captureSensorGapsOver100Ms = 0L;
        captureCallbackIntervalCount = 0L;
        captureCallbackIntervalTotalNs = 0L;
        captureCallbackIntervalMaximumNs = 0L;
    }

    private static float averageMs(long totalNs, long count) {
        return count == 0L ? 0f : totalNs / (float) count / 1_000_000f;
    }

    private static float nanosToMs(long valueNs) {
        return valueNs / 1_000_000f;
    }

    private static float standardDeviationMs(long totalNs, double squaredTotalNs, long count) {
        if (count == 0L) return 0f;
        double averageNs = totalNs / (double) count;
        double varianceNs = Math.max(0d, squaredTotalNs / count - averageNs * averageNs);
        return (float) (Math.sqrt(varianceNs) / 1_000_000d);
    }

    private void updatePreviewTransform() {
        if (!previewTransformEnabled) return;
        // The GL processor renders the preview already cropped and oriented.
        previewView.setTransform(new Matrix());
        int rotation = displayRotationDegrees();
        if (rotation != appliedDisplayRotation) postToCameraThread(this::applyDisplayRotation);
    }

    /** Rotation of the display from the device's natural orientation, in degrees. */
    private int displayRotationDegrees() {
        Display display = previewView.getDisplay();
        if (display == null) return 0;
        switch (display.getRotation()) {
            case Surface.ROTATION_90:
                return 90;
            case Surface.ROTATION_180:
                return 180;
            case Surface.ROTATION_270:
                return 270;
            default:
                return 0;
        }
    }

    private void applyDisplayRotation() {
        int rotation = displayRotationDegrees();
        if (rotation == appliedDisplayRotation || glProcessor == null) return;
        appliedDisplayRotation = rotation;
        glProcessor.setDisplayRotation(rotation);
        diagnostics.log("display rotation applied: degrees=" + rotation);
    }

    private void closeCameraAndSurfaces() {
        cancelCommonStartWait();
        Handler handler = cameraHandler;
        if (handler != null) handler.removeCallbacks(firstFrameTimeoutRunnable);
        switchingCamera = false;
        afterClose = AfterClose.NONE;
        // Opens still in flight are superseded: their devices are closed when they arrive.
        mainOpenRequest = null;
        warmOpenRequest = null;
        previewTransformEnabled = false;
        notifySwitchCompletion = false;
        awaitingSwitchPreviewFrame = false;
        repeatingBuilder = null;
        torchVerificationPending = false;
        pendingWarmSwitchFacing = null;
        closeCaptureSession();
        closeWarmCaptureSession();
        cameraDevice = null;
        warmCameraDevice = null;
        warmCameraSelection = null;
        if (!ownedDevices.isEmpty()) {
            cameraCloseRequestedNs = SystemClock.elapsedRealtimeNanos();
            diagnostics.log("closing camera devices: count=" + ownedDevices.size());
            for (CameraDevice device : new ArrayList<>(ownedDevices)) {
                closeDevice(device, AfterClose.NONE);
            }
        }
        if (glProcessor != null) {
            glProcessor.stop();
            glProcessor = null;
        }
        if (previewSurface != null) {
            previewSurface.release();
            previewSurface = null;
        }
        recordingSurface = null;
        secondaryRecordingSurface = null;
        dualActiveMode = false;
        activeDualSessionConfigured = false;
        warmDualSessionConfigured = false;
        activeInputSecondary = false;
    }

    private void closeCaptureSession() {
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        repeatingBuilder = null;
    }

    private void closeWarmCaptureSession() {
        if (warmCaptureSession != null) {
            warmCaptureSession.close();
            warmCaptureSession = null;
        }
        warmRepeatingBuilder = null;
        warmDualSessionConfigured = false;
    }

    private void reportError(@NonNull Exception error) {
        diagnostics.error("camera error", error);
        callback.onError(error);
    }

    /**
     * Losing the camera after recording started, for example on eviction when the host goes to
     * the background, ends only the active segment so the recorded part can still be previewed.
     */
    private void reportCameraLoss(@NonNull Exception error) {
        if (recorder == null || !recorder.isStarted()) {
            reportError(error);
            return;
        }
        diagnostics.error("camera lost while recording", error);
        callback.onSegmentInterrupted(error);
    }

    private void logCameraConfigurationOnce(
            @NonNull RoundVideoSession.CameraFacing facing,
            @NonNull String id,
            @NonNull CameraCharacteristics cameraCharacteristics,
            @NonNull Size[] sizes
    ) {
        if (facing == RoundVideoSession.CameraFacing.FRONT) {
            if (frontConfigurationLogged) return;
            frontConfigurationLogged = true;
        } else {
            if (backConfigurationLogged) return;
            backConfigurationLogged = true;
        }
        Integer hardwareLevel = cameraCharacteristics.get(
                CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL
        );
        Integer sensorOrientation = cameraCharacteristics.get(
                CameraCharacteristics.SENSOR_ORIENTATION
        );
        Range<Integer>[] fpsRanges = cameraCharacteristics.get(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES
        );
        int[] aeModes = cameraCharacteristics.get(
                CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES
        );
        Boolean flashAvailable = cameraCharacteristics.get(
                CameraCharacteristics.FLASH_INFO_AVAILABLE
        );
        Rect activeArray = cameraCharacteristics.get(
                CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE
        );
        diagnostics.log("camera capabilities: id=" + id
                + ", facing=" + facing
                + ", hardwareLevel=" + hardwareLevelName(hardwareLevel)
                + ", sensorOrientation=" + sensorOrientation
                + ", activeArray=" + activeArray
                + ", flashAvailable=" + flashAvailable
                + ", aeModes=" + Arrays.toString(aeModes)
                + ", fpsRanges=" + Arrays.toString(fpsRanges)
                + ", outputSizes=" + Arrays.toString(sizes));
    }

    @NonNull
    private static String hardwareLevelName(@Nullable Integer level) {
        if (level == null) return "unknown";
        if (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY) return "LEGACY";
        if (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED) return "LIMITED";
        if (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL) return "FULL";
        if (level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3) return "LEVEL_3";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && level == CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL) {
            return "EXTERNAL";
        }
        return String.valueOf(level);
    }

    @NonNull
    private static String cameraErrorName(int error) {
        switch (error) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE:
                return "CAMERA_IN_USE";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE:
                return "MAX_CAMERAS_IN_USE";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED:
                return "CAMERA_DISABLED";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE:
                return "CAMERA_DEVICE";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE:
                return "CAMERA_SERVICE";
            default:
                return "UNKNOWN";
        }
    }

    private static long elapsedMs(long startedNs) {
        return startedNs == 0
                ? -1
                : (SystemClock.elapsedRealtimeNanos() - startedNs) / 1_000_000L;
    }

    /**
     * Picks the single camera stream the GL processor crops the square from. Within a tier every
     * size whose short side fits the crop is a candidate; the one whose centre square keeps the
     * widest field of view wins. A stream wider than the sensor (16:9 off a 4:3 sensor) loses
     * rows top and bottom, and a short side above the crop loses the oversize, so a 4:3 or square
     * stream whose short side equals the crop keeps the whole sensor height, like the old
     * recorder did. Ties go to the smaller stream.
     */
    @NonNull
    private static OutputPair chooseOutputPair(
            @NonNull Size[] sizes,
            float sensorAspectRatio,
            @NonNull RoundVideoSession.OutputResolution outputResolution,
            @NonNull RoundVideoSession.CameraResolution requestedResolution
    ) {
        int preferredCrop = getSourceCropSize(outputResolution, requestedResolution);
        OutputPair preferred = chooseTierPair(
                sizes,
                sensorAspectRatio,
                preferredCrop,
                requestedResolution
        );
        if (preferred != null) return preferred;

        // pixelfix: 640 output steps down through 960 and 720 crops before the 1:1 LOW tier
        if (outputResolution == RoundVideoSession.OutputResolution.P640
                && requestedResolution != RoundVideoSession.CameraResolution.LOW) {
            int[] fallbackCrops = {960, 720};
            for (int crop : fallbackCrops) {
                if (crop >= preferredCrop) continue;
                OutputPair fallback = chooseTierPair(
                        sizes,
                        sensorAspectRatio,
                        crop,
                        RoundVideoSession.CameraResolution.MEDIUM
                );
                if (fallback != null) return fallback;
            }
        }

        if (outputResolution == RoundVideoSession.OutputResolution.P360
                && requestedResolution == RoundVideoSession.CameraResolution.MEDIUM) {
            OutputPair mediumFallback = chooseTierPair(
                    sizes,
                    sensorAspectRatio,
                    480,
                    RoundVideoSession.CameraResolution.MEDIUM
            );
            if (mediumFallback != null) return mediumFallback;
        }

        int lowCrop = outputResolution.getSize();
        if (requestedResolution != RoundVideoSession.CameraResolution.LOW) {
            OutputPair low = chooseTierPair(
                    sizes,
                    sensorAspectRatio,
                    lowCrop,
                    RoundVideoSession.CameraResolution.LOW
            );
            if (low != null) return low;
        }

        Size recording = chooseFallbackRecordingSize(sizes, outputResolution.getSize());
        int cropSize = Math.min(shortSide(recording), MAXIMUM_SOURCE_SHORT_SIDE);
        return new OutputPair(
                recording,
                RoundVideoSession.CameraResolution.LOW,
                cropSize
        );
    }

    @Nullable
    private static OutputPair chooseTierPair(
            @NonNull Size[] sizes,
            float sensorAspectRatio,
            int cropSize,
            @NonNull RoundVideoSession.CameraResolution resolution
    ) {
        OutputPair best = null;
        float bestCoverage = 0f;
        for (Size recording : sizes) {
            if (!isValidTierSize(recording, cropSize)) continue;
            float coverage = squareFieldCoverage(recording, cropSize, sensorAspectRatio);
            if (best == null
                    || coverage > bestCoverage
                    || coverage == bestCoverage && area(recording) < area(best.recording)) {
                best = new OutputPair(recording, resolution, cropSize);
                bestCoverage = coverage;
            }
        }
        return best;
    }

    /**
     * Fraction of the sensor's short side that the centre {@code cropSize} square of
     * {@code stream} covers. Camera2 crops a stream to its own aspect ratio inside the crop
     * region, so a stream wider than the sensor keeps only {@code sensorAspect / streamAspect}
     * of the sensor height; a narrower or square stream keeps all of it.
     */
    private static float squareFieldCoverage(
            @NonNull Size stream,
            int cropSize,
            float sensorAspectRatio
    ) {
        float streamAspect = Math.max(stream.getWidth(), stream.getHeight())
                / (float) shortSide(stream);
        float heightFraction = Math.min(1f, sensorAspectRatio / streamAspect);
        return heightFraction * cropSize / shortSide(stream);
    }

    /** Long side over short side of the active sensor area; 4:3 when unknown. */
    private static float sensorAspectRatio(@Nullable CameraCharacteristics cameraCharacteristics) {
        Rect activeArray = cameraCharacteristics == null
                ? null
                : cameraCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (activeArray == null || activeArray.width() <= 0 || activeArray.height() <= 0) {
            return 4f / 3f;
        }
        return Math.max(activeArray.width(), activeArray.height())
                / (float) Math.min(activeArray.width(), activeArray.height());
    }

    @NonNull
    private static Size chooseFallbackRecordingSize(@NonNull Size[] sizes, int outputSize) {
        Size best = null;
        for (Size size : sizes) {
            if (!isWithinAbsoluteLimit(size) || shortSide(size) < outputSize) continue;
            if (best == null || area(size) < area(best)) best = size;
        }
        if (best != null) return best;
        for (Size size : sizes) {
            if (!isWithinAbsoluteLimit(size)) continue;
            if (best == null
                    || shortSide(size) > shortSide(best)
                    || shortSide(size) == shortSide(best) && area(size) < area(best)) {
                best = size;
            }
        }
        if (best != null) return best;
        throw new IllegalStateException("Camera has no output at or below the bandwidth cap");
    }

    private static int getSourceCropSize(
            @NonNull RoundVideoSession.OutputResolution outputResolution,
            @NonNull RoundVideoSession.CameraResolution cameraResolution
    ) {
        if (cameraResolution == RoundVideoSession.CameraResolution.LOW) {
            return outputResolution.getSize();
        }
        if (outputResolution == RoundVideoSession.OutputResolution.P640) {
            // pixelfix: 1080 (a 1440x1080 or 1920x1080 stream) stays inside the 1088 short-side
            // bandwidth cap that 60 fps relies on; the softening and denoise taps, spaced in
            // output pixels, smooth the 1.69x downscale.
            return cameraResolution == RoundVideoSession.CameraResolution.HIGH ? 1080 : 960;
        }
        if (outputResolution == RoundVideoSession.OutputResolution.P480) {
            return cameraResolution == RoundVideoSession.CameraResolution.HIGH ? 960 : 720;
        }
        return cameraResolution == RoundVideoSession.CameraResolution.HIGH ? 720 : 540;
    }

    private static boolean isValidTierSize(@NonNull Size size, int cropSize) {
        int maximumShortSide = cropSize
                + cropSize * MAXIMUM_CROP_OVERSIZE_PERCENT / 100;
        int maximumLongSide = Math.min(MAXIMUM_SOURCE_LONG_SIDE, cropSize * 2);
        int shortSide = shortSide(size);
        int longSide = Math.max(size.getWidth(), size.getHeight());
        return shortSide >= cropSize
                && shortSide <= maximumShortSide
                && longSide <= maximumLongSide;
    }

    private static boolean isWithinAbsoluteLimit(@NonNull Size size) {
        return shortSide(size) <= MAXIMUM_SOURCE_SHORT_SIDE
                && Math.max(size.getWidth(), size.getHeight()) <= MAXIMUM_SOURCE_LONG_SIDE;
    }

    private static int shortSide(Size size) {
        return Math.min(size.getWidth(), size.getHeight());
    }

    private static long area(Size size) {
        return (long) size.getWidth() * size.getHeight();
    }

    private static boolean contains(@Nullable int[] values, int target) {
        if (values == null) return false;
        for (int value : values) if (value == target) return true;
        return false;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final class FrameRatePlan {
        final RoundVideoSession.FrameRate frameRate;
        final Range<Integer> fpsRange;
        final OutputPair outputPair;

        FrameRatePlan(
                @NonNull RoundVideoSession.FrameRate frameRate,
                @Nullable Range<Integer> fpsRange,
                @NonNull OutputPair outputPair
        ) {
            this.frameRate = frameRate;
            this.fpsRange = fpsRange;
            this.outputPair = outputPair;
        }
    }

    private static final class CameraCandidate {
        final String id;
        final CameraCharacteristics characteristics;
        final Size[] sizes;
        final OutputPair regularPair;
        final FrameRatePlan frameRatePlan;

        CameraCandidate(
                @NonNull String id,
                @NonNull CameraCharacteristics characteristics,
                @NonNull Size[] sizes,
                @NonNull OutputPair regularPair,
                @NonNull FrameRatePlan frameRatePlan
        ) {
            this.id = id;
            this.characteristics = characteristics;
            this.sizes = sizes;
            this.regularPair = regularPair;
            this.frameRatePlan = frameRatePlan;
        }
    }

    private static final class OutputPair {
        final Size recording;
        final RoundVideoSession.CameraResolution cameraResolution;
        final int cropSize;

        OutputPair(
                Size recording,
                RoundVideoSession.CameraResolution cameraResolution,
                int cropSize
        ) {
            this.recording = recording;
            this.cameraResolution = cameraResolution;
            this.cropSize = cropSize;
        }
    }
}
