package org.telegram.ui;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.os.Build;
import android.util.TypedValue;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.utils.recorder.round.RoundVideoRawProbe;

import java.util.ArrayDeque;

/**
 * pixelfix (debug builds only): screen for the RAW feasibility probe. "Run auto test" runs
 * A (front RAW 60 fps, 60 s); if it passes, B (same at zoom 1.0, 15 s); if it fails, the
 * fallbacks C, D, E in order until one passes. Results go to the on-screen log, the app log
 * ("pixelfix rawprobe") and files/raw-probe/probe-yyyyMMdd.txt.
 */
@RequiresApi(api = Build.VERSION_CODES.S)
public class RoundVideoRawProbeActivity extends BaseFragment implements RoundVideoRawProbe.Listener {
    private static final int PERMISSION_REQUEST = 4711;

    private RoundVideoRawProbe probe;
    private TextureView textureView;
    private TextView logView;
    private ScrollView logScroll;
    private Button burstButton;
    private Button autoButton;
    private Button queryButton;
    private Button pickButton;
    private Button stopButton;
    private final ArrayDeque<RoundVideoRawProbe.Config> queue = new ArrayDeque<>();
    private boolean autoMode;
    private boolean running;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("RAW test (debug)");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) finishFragment();
            }
        });

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        root.setOnTouchListener((v, e) -> true);
        fragmentView = root;

        textureView = new TextureView(context);
        textureView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(@NonNull SurfaceTexture s, int w, int h) {
            }

            @Override
            public void onSurfaceTextureSizeChanged(@NonNull SurfaceTexture s, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(@NonNull SurfaceTexture s) {
                if (probe != null && running) probe.stop("preview surface destroyed");
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(@NonNull SurfaceTexture s) {
                if (probe != null) probe.onPreviewFrame();
            }
        });
        root.addView(textureView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 200));

        LinearLayout burstRow = new LinearLayout(context);
        burstRow.setOrientation(LinearLayout.HORIZONTAL);
        burstButton = makeButton(context, "RAW burst (1 s)", v -> pickBurst());
        burstRow.addView(burstButton, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 2f));
        root.addView(burstRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        autoButton = makeButton(context, "Auto test", v -> startAuto());
        queryButton = makeButton(context, "Front query", v -> startFrontQuery());
        pickButton = makeButton(context, "Pick one", v -> pickOne());
        stopButton = makeButton(context, "Stop", v -> stopAll());
        burstRow.addView(stopButton, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        buttons.addView(autoButton, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        buttons.addView(queryButton, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        buttons.addView(pickButton, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        root.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        logScroll = new ScrollView(context);
        logView = new TextView(context);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        logView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        logView.setTextIsSelectable(true);
        int pad = AndroidUtilities.dp(8);
        logView.setPadding(pad, pad, pad, pad);
        logView.setText("RAW burst: pick a camera and frame rate, aim, and hold still for about 3 s"
                + " (1.5 s warm-up, then 1 s is saved, about 200 MB at 60 fps)."
                + " Saved to Android/data/<app>/files/raw-bursts/.\n"
                + "Front query / Auto test / Pick one: phase 1 camera tests (files/raw-probe/).\n");
        logScroll.addView(logView, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(logScroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        probe = new RoundVideoRawProbe(context, this);
        updateButtons();
        return fragmentView;
    }

    @NonNull
    private static Button makeButton(@NonNull Context context, @NonNull String text,
            @NonNull View.OnClickListener click) {
        Button b = new Button(context);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(click);
        return b;
    }

    private void updateButtons() {
        if (autoButton == null) return;
        burstButton.setEnabled(!running);
        autoButton.setEnabled(!running);
        queryButton.setEnabled(!running);
        pickButton.setEnabled(!running);
        stopButton.setEnabled(running);
    }

    private boolean ready() {
        Context c = getParentActivity();
        if (c == null) return false;
        if (c.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            getParentActivity().requestPermissions(new String[]{Manifest.permission.CAMERA}, PERMISSION_REQUEST);
            onLine("Camera permission needed: allow it, then press the button again.");
            return false;
        }
        if (textureView.getSurfaceTexture() == null) {
            onLine("Preview not ready yet, try again in a second.");
            return false;
        }
        return true;
    }

    private void startAuto() {
        if (running || !ready()) return;
        autoMode = true;
        queue.clear();
        runConfig(RoundVideoRawProbe.FRONT_1368_60);
    }

    private void startFrontQuery() {
        if (running || !ready()) return;
        autoMode = false;
        queue.clear();
        running = true;
        updateButtons();
        probe.queryAll(RoundVideoRawProbe.frontQueryMatrix(), textureView.getSurfaceTexture());
    }

    @Override
    public void onQueryDone(@NonNull RoundVideoRawProbe.Config[] configs, @NonNull Boolean[] supported) {
        running = false;
        RoundVideoRawProbe.Config best = null;
        for (int i = 0; i < configs.length; i++) {
            if (configs[i] == RoundVideoRawProbe.Q7) continue; // diagnostic only
            if (Boolean.TRUE.equals(supported[i])) {
                best = configs[i];
                break;
            }
        }
        if (best == null || fragmentView == null) {
            onLine("No front RAW setup was accepted, nothing to stream.");
            updateButtons();
            return;
        }
        onLine("Streaming the best accepted setup in 3 s: " + best.label);
        RoundVideoRawProbe.Config next = best;
        running = true;
        updateButtons();
        AndroidUtilities.runOnUIThread(() -> {
            if (!running || fragmentView == null) return;
            running = false;
            runConfig(next);
        }, 3000);
    }

    private void pickBurst() {
        if (running) return;
        RoundVideoRawProbe.Config[] presets = RoundVideoRawProbe.burstPresets();
        CharSequence[] labels = new CharSequence[presets.length];
        for (int i = 0; i < presets.length; i++) labels[i] = presets[i].label;
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("RAW burst");
        builder.setItems(labels, (dialog, which) -> {
            if (!ready()) return;
            autoMode = false;
            queue.clear();
            runConfig(presets[which]);
        });
        showDialog(builder.create());
    }

    private void pickOne() {
        if (running) return;
        RoundVideoRawProbe.Config[] presets = RoundVideoRawProbe.presets();
        CharSequence[] labels = new CharSequence[presets.length];
        for (int i = 0; i < presets.length; i++) {
            labels[i] = presets[i].label + " (" + presets[i].durationSec + " s)";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle("RAW test");
        builder.setItems(labels, (dialog, which) -> {
            if (!ready()) return;
            autoMode = false;
            queue.clear();
            runConfig(presets[which]);
        });
        showDialog(builder.create());
    }

    private void stopAll() {
        queue.clear();
        autoMode = false;
        if (probe != null && running) probe.stop("stopped by user");
    }

    private void runConfig(@NonNull RoundVideoRawProbe.Config config) {
        SurfaceTexture texture = textureView.getSurfaceTexture();
        if (texture == null) {
            onLine("Preview surface gone, stopping.");
            running = false;
            updateButtons();
            return;
        }
        running = true;
        updateButtons();
        setKeepScreenOn(true);
        probe.start(config, texture);
    }

    @Override
    public void onLine(@NonNull String line) {
        if (logView == null) return;
        logView.append(line + "\n");
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    @Override
    public void onFinished(@NonNull RoundVideoRawProbe.Config config, boolean passed, @NonNull String summary) {
        running = false;
        if (autoMode) {
            if (config == RoundVideoRawProbe.FRONT_1368_60) {
                queue.clear();
                if (passed) {
                    queue.add(RoundVideoRawProbe.FRONT_1368_60_ZOOM1);
                } else {
                    queue.add(RoundVideoRawProbe.FRONT_1080_60);
                    queue.add(RoundVideoRawProbe.FRONT_1368_30);
                    queue.add(RoundVideoRawProbe.BACK_1532_60);
                }
            } else if (passed && config != RoundVideoRawProbe.FRONT_1368_60_ZOOM1) {
                queue.clear(); // a fallback worked: stop here
            }
        }
        RoundVideoRawProbe.Config next = autoMode ? queue.poll() : null;
        if (next != null) {
            onLine("next test in 3 s...");
            running = true; // keep the buttons locked during the pause
            updateButtons();
            AndroidUtilities.runOnUIThread(() -> {
                if (!running || fragmentView == null) return;
                running = false;
                runConfig(next);
            }, 3000);
            return;
        }
        if (autoMode) onLine("=== auto test done ===");
        autoMode = false;
        setKeepScreenOn(false);
        updateButtons();
    }

    private void setKeepScreenOn(boolean on) {
        if (getParentActivity() == null) return;
        if (on) {
            getParentActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getParentActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (running) {
            queue.clear();
            autoMode = false;
            running = false;
            if (probe != null) probe.stop("app paused");
        }
        setKeepScreenOn(false);
        updateButtons();
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        queue.clear();
        autoMode = false;
        running = false;
        if (probe != null) {
            probe.release();
            probe = null;
        }
        setKeepScreenOn(false);
    }
}
