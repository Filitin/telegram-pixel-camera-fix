package org.telegram.ui;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.BuildConfig;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.utils.settings.SharedSettings;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ActionBar.ThemeBind;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.utils.recorder.round.RoundVideoSession;
import org.telegram.utils.recorder.round.RoundVideoWhiteBalance;

/** Configures round-video recording. */
public class RoundVideoSettingsActivity extends BaseFragment {
    private static final int TYPE_HEADER = 0;
    private static final int TYPE_CHECK = 1;
    private static final int TYPE_VALUE = 2;
    private static final int TYPE_INFO = 3;
    private static final int TYPE_SLIDER = 4; // pixelfix

    private static final int ROW_GENERAL_HEADER = 0;
    private static final int ROW_OUTPUT_RESOLUTION = 1;
    private static final int ROW_CAMERA_RESOLUTION = 2;
    private static final int ROW_FRAME_RATE = 3;
    private static final int ROW_BITRATE = 4;
    private static final int ROW_GENERAL_INFO = 5;
    private static final int ROW_COMPOSITION_HEADER = 6;
    private static final int ROW_COMPOSITION = 7;
    private static final int ROW_COMPOSITION_INFO = 8;
    // pixelfix rows; all rows are always shown in this build
    private static final int ROW_PIXELFIX_HEADER = 9;
    private static final int ROW_WB_MODE = 10;
    private static final int ROW_TEMPERATURE = 11;
    private static final int ROW_TINT = 12;
    private static final int ROW_WB_LOCK = 13;
    private static final int ROW_CONTRAST = 14;
    private static final int ROW_SOFTNESS = 15;
    private static final int ROW_DENOISE = 16;
    private static final int ROW_NOISE = 17;
    private static final int ROW_NATURAL_DETAIL = 18;
    private static final int ROW_LOW_LIGHT_BOOST = 19;
    private static final int ROW_PHYSICAL_LENS = 20;
    private static final int ROW_THERMAL = 21;
    private static final int ROW_PIXELFIX_INFO = 22;
    // pixelfix: debug builds on Android 12+ get one more row, the RAW feasibility probe
    private static final int ROW_RAW_PROBE = 23;
    private static final boolean SHOW_RAW_PROBE = org.telegram.messenger.BuildVars.DEBUG_VERSION
            && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S;
    private static final int ROW_COUNT = SHOW_RAW_PROBE ? 24 : 23;

    private static final String[] NOISE_LABELS = {"Off", "Light", "Strong"};

    // pixelfix: peak bitrates; RoundVideoSizeGuard keeps every recording under the 12 MB limit
    private static final int[] BITRATES = {
            1_000_000,
            1_500_000,
            2_000_000,
            2_500_000,
            3_000_000
    };

    private static final RoundVideoSession.OutputResolution[] OUTPUT_RESOLUTIONS = {
            RoundVideoSession.OutputResolution.P640,
            RoundVideoSession.OutputResolution.P480,
            RoundVideoSession.OutputResolution.P360
    };

    private RecyclerListView listView;
    private ListAdapter adapter;

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setBackButtonImage(R.drawable.ic_ab_back);
        simpleActionBar.setTitle(LocaleController.getString(R.string.RoundVideoSettings));
        simpleActionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        FrameLayout frameLayout = new FrameLayout(context);
        fragmentView = frameLayout;

        listView = new RecyclerListView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        listView.setLayoutManager(new LinearLayoutManager(context));
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(adapter = new ListAdapter(context));
        listView.setOnItemClickListener((view, position) -> onRowClicked(position));
        frameLayout.addView(listView, LayoutHelper.createFrame(
                LayoutHelper.MATCH_PARENT,
                LayoutHelper.MATCH_PARENT
        ));
        return fragmentView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Nullable
    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    private void onRowClicked(int position) {
        if (position == ROW_OUTPUT_RESOLUTION) {
            CharSequence[] labels = new CharSequence[OUTPUT_RESOLUTIONS.length];
            for (int i = 0; i < OUTPUT_RESOLUTIONS.length; i++) {
                labels[i] = OUTPUT_RESOLUTIONS[i].getSize() + "p";
            }
            showChoice(
                    R.string.RoundVideoOutputResolution,
                    labels,
                    index -> SharedSettings.roundVideoOutputResolution.set(OUTPUT_RESOLUTIONS[index])
            );
        } else if (position == ROW_CAMERA_RESOLUTION) {
            showChoice(
                    R.string.RoundVideoCameraResolution,
                    new CharSequence[]{
                            LocaleController.getString(R.string.RoundVideoCameraResolutionHigh),
                            LocaleController.getString(R.string.RoundVideoCameraResolutionMedium),
                            LocaleController.getString(R.string.RoundVideoCameraResolutionLow)
                    },
                    index -> SharedSettings.roundVideoCameraResolution.set(
                            RoundVideoSession.CameraResolution.values()[index]
                    )
            );
        } else if (position == ROW_FRAME_RATE) {
            showChoice(
                    R.string.RoundVideoFrameRate,
                    new CharSequence[]{"30 FPS", "60 FPS"},
                    index -> SharedSettings.roundVideoFrameRate.set(index == 0
                            ? RoundVideoSession.FrameRate.FPS_30
                            : RoundVideoSession.FrameRate.FPS_60)
            );
        } else if (position == ROW_BITRATE) {
            CharSequence[] labels = new CharSequence[BITRATES.length];
            for (int i = 0; i < BITRATES.length; i++) { // pixelfix: show every bitrate
                labels[i] = formatBitrate(BITRATES[i]);
            }
            showChoice(
                    "Peak bitrate",
                    labels,
                    index -> SharedSettings.roundVideoVideoBitrate.set(BITRATES[index])
            );
        } else if (position == ROW_COMPOSITION) {
            SharedSettings.roundVideoComposition.set(!SharedSettings.roundVideoComposition.get());
            adapter.notifyItemChanged(position);
        } else if (position == ROW_NOISE) {
            showChoice("Noise reduction", NOISE_LABELS, index -> SharedSettings.roundVideoNoiseReduction.set(index));
        } else if (position == ROW_NATURAL_DETAIL) {
            SharedSettings.roundVideoNaturalDetail.set(!SharedSettings.roundVideoNaturalDetail.get());
            adapter.notifyItemChanged(position);
        } else if (position == ROW_LOW_LIGHT_BOOST) {
            SharedSettings.roundVideoLowLightBoost.set(!SharedSettings.roundVideoLowLightBoost.get());
            adapter.notifyItemChanged(position);
        } else if (position == ROW_PHYSICAL_LENS) {
            SharedSettings.roundVideoPhysicalLens.set(!SharedSettings.roundVideoPhysicalLens.get());
            adapter.notifyItemChanged(position);
        } else if (position == ROW_WB_MODE) {
            RoundVideoWhiteBalance.Mode[] modes = RoundVideoWhiteBalance.Mode.values();
            CharSequence[] labels = new CharSequence[modes.length];
            for (int i = 0; i < modes.length; i++) labels[i] = modes[i].label;
            showChoice("White balance", labels,
                    index -> SharedSettings.roundVideoWhiteBalanceMode.set(index));
        } else if (position == ROW_WB_LOCK) {
            SharedSettings.roundVideoLockWhiteBalance.set(!SharedSettings.roundVideoLockWhiteBalance.get());
            adapter.notifyItemChanged(position);
        } else if (position == ROW_THERMAL) {
            SharedSettings.roundVideoThermalProtection.set(!SharedSettings.roundVideoThermalProtection.get());
            adapter.notifyItemChanged(position);
        } else if (position == ROW_RAW_PROBE && SHOW_RAW_PROBE
                && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            presentFragment(new RoundVideoRawProbeActivity());
        }
    }

    private void showChoice(int titleResId, CharSequence[] choices, ChoiceHandler handler) {
        showChoice(LocaleController.getString(titleResId), choices, handler);
    }

    private void showChoice(CharSequence title, CharSequence[] choices, ChoiceHandler handler) {
        AlertDialog.Builder builder = new AlertDialog.Builder(getParentActivity());
        builder.setTitle(title);
        builder.setItems(choices, (dialog, index) -> {
            handler.onChoice(index);
            adapter.notifyDataSetChanged();
        });
        showDialog(builder.create());
    }

    private static String formatBitrate(int bitrate) {
        if (bitrate % 1_000_000 == 0) {
            return (bitrate / 1_000_000) + " Mbps";
        }
        if (bitrate > 1_000_000) {
            return String.format(java.util.Locale.US, "%.1f Mbps", bitrate / 1_000_000f);
        }
        return (bitrate / 1_000) + " kbps";
    }

    private static String percentLabel(int value) {
        return value == 0 ? "Off" : value + "%";
    }

    private interface ValueLabeler {
        String label(int value);
    }

    /** pixelfix: a title, a live value and a slider from min to max, in steps of 5. */
    private static final class SliderCell extends FrameLayout {
        private final android.widget.TextView titleView;
        private final android.widget.TextView valueView;
        private final org.telegram.ui.Components.SeekBarView seekBar;
        private ChoiceHandler onChange;
        private ValueLabeler labeler = RoundVideoSettingsActivity::percentLabel;
        private int value;
        private int min;
        private int max = 100;

        SliderCell(Context context) {
            super(context);
            titleView = new android.widget.TextView(context);
            ThemeBind.textColor(titleView, Theme.key_windowBackgroundWhiteBlackText);
            titleView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16);
            titleView.setSingleLine(true);
            addView(titleView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    android.view.Gravity.LEFT | android.view.Gravity.TOP, 21, 13, 21, 0));

            valueView = new android.widget.TextView(context);
            ThemeBind.textColor(valueView, Theme.key_windowBackgroundWhiteValueText);
            valueView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16);
            valueView.setSingleLine(true);
            addView(valueView, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT,
                    android.view.Gravity.RIGHT | android.view.Gravity.TOP, 21, 13, 21, 0));

            seekBar = new org.telegram.ui.Components.SeekBarView(context) {
                @Override
                public boolean onTouchEvent(android.view.MotionEvent event) {
                    if (event.getAction() == android.view.MotionEvent.ACTION_DOWN) {
                        getParent().requestDisallowInterceptTouchEvent(true);
                    }
                    return super.onTouchEvent(event);
                }
            };
            seekBar.setReportChanges(true);
            seekBar.setDelegate(new org.telegram.ui.Components.SeekBarView.SeekBarViewDelegate() {
                @Override
                public void onSeekBarDrag(boolean stop, float progress) {
                    value = min + Math.round(progress * (max - min) / 5f) * 5;
                    valueView.setText(labeler.label(value));
                    if (stop && onChange != null) onChange.onChoice(value);
                }

                @Override
                public CharSequence getContentDescription() {
                    return titleView.getText() + " " + valueView.getText();
                }
            });
            addView(seekBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 38,
                    android.view.Gravity.LEFT | android.view.Gravity.TOP, 6, 40, 6, 0));
        }

        void bind(String title, int current, ChoiceHandler onChange) {
            bind(title, current, 0, 100, RoundVideoSettingsActivity::percentLabel, onChange);
        }

        void bind(String title, int current, int min, int max, ValueLabeler labeler,
                ChoiceHandler onChange) {
            this.onChange = onChange;
            this.min = min;
            this.max = max;
            this.labeler = labeler;
            value = Math.max(min, Math.min(max, current));
            titleView.setText(title);
            valueView.setText(labeler.label(value));
            seekBar.setProgress((value - min) / (float) (max - min));
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(
                    org.telegram.messenger.AndroidUtilities.dp(84), MeasureSpec.EXACTLY));
        }
    }

    private interface ChoiceHandler {
        void onChoice(int index);
    }

    private static String cameraResolutionLabel(RoundVideoSession.CameraResolution resolution) {
        if (resolution == RoundVideoSession.CameraResolution.HIGH) {
            return LocaleController.getString(R.string.RoundVideoCameraResolutionHigh);
        } else if (resolution == RoundVideoSession.CameraResolution.MEDIUM) {
            return LocaleController.getString(R.string.RoundVideoCameraResolutionMedium);
        }
        return LocaleController.getString(R.string.RoundVideoCameraResolutionLow);
    }

    private class ListAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        private ListAdapter(Context context) {
            this.context = context;
        }

        @Override
        public int getItemCount() {
            return ROW_COUNT;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            int position = holder.getAdapterPosition();
            return position == ROW_OUTPUT_RESOLUTION
                    || position == ROW_CAMERA_RESOLUTION
                    || position == ROW_FRAME_RATE
                    || position == ROW_BITRATE
                    || position == ROW_COMPOSITION
                    || position == ROW_NOISE
                    || position == ROW_NATURAL_DETAIL
                    || position == ROW_LOW_LIGHT_BOOST
                    || position == ROW_PHYSICAL_LENS
                    || position == ROW_WB_MODE
                    || position == ROW_WB_LOCK
                    || position == ROW_THERMAL
                    || position == ROW_RAW_PROBE;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View view;
            if (viewType == TYPE_HEADER) {
                view = new HeaderCell(context);
            } else if (viewType == TYPE_CHECK) {
                view = new TextCheckCell(context);
            } else if (viewType == TYPE_SLIDER) {
                view = new SliderCell(context);
            } else if (viewType == TYPE_VALUE) {
                TextSettingsCell cell = new TextSettingsCell(context);
                cell.setCanDisable(true);
                view = cell;
            } else {
                view = new TextInfoPrivacyCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(
                    RecyclerView.LayoutParams.MATCH_PARENT,
                    RecyclerView.LayoutParams.WRAP_CONTENT
            ));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (holder.getItemViewType() == TYPE_HEADER) {
                HeaderCell cell = (HeaderCell) holder.itemView;
                if (position == ROW_PIXELFIX_HEADER) {
                    cell.setText("Warmgram");
                } else {
                    cell.setText(position == ROW_GENERAL_HEADER
                            ? LocaleController.getString(R.string.RoundVideoGeneral)
                            : LocaleController.getString(R.string.RoundVideoComposition));
                }
            } else if (holder.getItemViewType() == TYPE_CHECK) {
                TextCheckCell cell = (TextCheckCell) holder.itemView;
                if (position == ROW_NATURAL_DETAIL) {
                    cell.setTextAndCheck(
                            "Turn off camera sharpening",
                            SharedSettings.roundVideoNaturalDetail.get(),
                            true
                    );
                } else if (position == ROW_LOW_LIGHT_BOOST) {
                    cell.setTextAndCheck(
                            "Low light boost (may stutter in the dark)",
                            SharedSettings.roundVideoLowLightBoost.get(),
                            true
                    );
                } else if (position == ROW_PHYSICAL_LENS) {
                    cell.setTextAndCheck(
                            "Lens buttons use the real sensor",
                            SharedSettings.roundVideoPhysicalLens.get(),
                            true
                    );
                } else if (position == ROW_WB_LOCK) {
                    cell.setTextAndCheck(
                            "Lock white balance while recording",
                            SharedSettings.roundVideoLockWhiteBalance.get(),
                            true
                    );
                } else if (position == ROW_THERMAL) {
                    cell.setTextAndCheck(
                            "Thermal protection",
                            SharedSettings.roundVideoThermalProtection.get(),
                            false
                    );
                } else {
                    cell.setTextAndCheck(
                            LocaleController.getString(R.string.RoundVideoCompositionEnabled),
                            SharedSettings.roundVideoComposition.get(),
                            false
                    );
                }
            } else if (holder.getItemViewType() == TYPE_SLIDER) {
                SliderCell cell = (SliderCell) holder.itemView;
                if (position == ROW_TEMPERATURE) {
                    cell.bind("Temperature", SharedSettings.getRoundVideoTemperature(),
                            -RoundVideoWhiteBalance.SLIDER_LIMIT, RoundVideoWhiteBalance.SLIDER_LIMIT,
                            RoundVideoWhiteBalance::temperatureLabel,
                            SharedSettings.roundVideoTemperature::set);
                } else if (position == ROW_TINT) {
                    cell.bind("Tint", SharedSettings.roundVideoTint.get(),
                            -RoundVideoWhiteBalance.SLIDER_LIMIT, RoundVideoWhiteBalance.SLIDER_LIMIT,
                            RoundVideoWhiteBalance::tintLabel,
                            SharedSettings.roundVideoTint::set);
                } else if (position == ROW_CONTRAST) {
                    cell.bind("Contrast", SharedSettings.roundVideoContrast.get(),
                            SharedSettings.roundVideoContrast::set);
                } else if (position == ROW_DENOISE) {
                    cell.bind("Video denoise", SharedSettings.roundVideoDenoise.get(),
                            SharedSettings.roundVideoDenoise::set);
                } else {
                    cell.bind("Softness", SharedSettings.roundVideoSoftness.get(),
                            SharedSettings.roundVideoSoftness::set);
                }
            } else if (holder.getItemViewType() == TYPE_VALUE) {
                TextSettingsCell cell = (TextSettingsCell) holder.itemView;
                if (position == ROW_OUTPUT_RESOLUTION) {
                    cell.setTextAndValue(
                            LocaleController.getString(R.string.RoundVideoOutputResolution),
                            SharedSettings.roundVideoOutputResolution.get().getSize() + "p",
                            true
                    );
                } else if (position == ROW_CAMERA_RESOLUTION) {
                    cell.setTextAndValue(
                            LocaleController.getString(R.string.RoundVideoCameraResolution),
                            cameraResolutionLabel(SharedSettings.roundVideoCameraResolution.get()),
                            true
                    );
                } else if (position == ROW_FRAME_RATE) {
                    cell.setTextAndValue(
                            LocaleController.getString(R.string.RoundVideoFrameRate),
                            SharedSettings.roundVideoFrameRate.get().getValue() + " FPS",
                            true
                    );
                } else if (position == ROW_NOISE) {
                    int nr = Math.max(0, Math.min(2, SharedSettings.roundVideoNoiseReduction.get()));
                    cell.setTextAndValue("Noise reduction", NOISE_LABELS[nr], true);
                } else if (position == ROW_RAW_PROBE) {
                    cell.setTextAndValue("RAW test (debug)", "Open", false);
                } else if (position == ROW_WB_MODE) {
                    cell.setTextAndValue("White balance", RoundVideoWhiteBalance.Mode.fromIndex(
                            SharedSettings.roundVideoWhiteBalanceMode.get()).label, true);
                } else {
                    cell.setTextAndValue(
                            "Peak bitrate",
                            formatBitrate(SharedSettings.roundVideoVideoBitrate.get()),
                            false
                    );
                }
            } else {
                TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                if (position == ROW_PIXELFIX_INFO) {
                    cell.setText("White balance picks the camera's own mode: Auto follows the light,"
                            + " a preset (Cloudy, Shade...) stays fixed and keeps warm light warm."
                            + " Temperature then moves the colour along the real light-temperature scale:"
                            + " + is warmer (the K value is the light a white wall would look lit by),"
                            + " - is cooler. Tint fixes green or magenta casts. Lock white balance keeps"
                            + " colours from shifting during a recording."
                            + " Contrast deepens shadows and"
                            + " brightens highlights without clipping them. Softness takes the hard edge"
                            + " off the picture. Video denoise averages recent frames where nothing moves"
                            + " and smooths flat areas while keeping edges; it adapts to how dark it is"
                            + " (0 turns it off). Noise reduction is the camera's own filter: Light keeps"
                            + " skin detail, Strong is smoother but waxy. Low light boost brightens dark rooms on the 1x lens"
                            + " (0.5 and 5 switch it off to use the real lens) but can drop to 10 FPS there. Peak bitrate is used for short videos; long ones ease the"
                            + " bitrate down so the file stays under 12 MB and arrives round. Thermal"
                            + " protection records at 30 FPS when the phone is warm, and at 480p and"
                            + " lower bitrate when it is hot. Changes apply from the next round video.");
                } else {
                    cell.setText(position == ROW_GENERAL_INFO
                            ? LocaleController.getString(R.string.RoundVideoGeneralInfo)
                            : LocaleController.getString(R.string.RoundVideoCompositionInfo));
                }
            }
        }

        @Override
        public int getItemViewType(int position) {
            if (position == ROW_GENERAL_HEADER || position == ROW_COMPOSITION_HEADER
                    || position == ROW_PIXELFIX_HEADER) {
                return TYPE_HEADER;
            }
            if (position == ROW_COMPOSITION || position == ROW_NATURAL_DETAIL
                    || position == ROW_LOW_LIGHT_BOOST || position == ROW_WB_LOCK
                    || position == ROW_PHYSICAL_LENS || position == ROW_THERMAL) {
                return TYPE_CHECK;
            }
            if (position == ROW_TEMPERATURE || position == ROW_TINT || position == ROW_CONTRAST
                    || position == ROW_SOFTNESS || position == ROW_DENOISE) {
                return TYPE_SLIDER;
            }
            if (position == ROW_GENERAL_INFO || position == ROW_COMPOSITION_INFO
                    || position == ROW_PIXELFIX_INFO) {
                return TYPE_INFO;
            }
            return TYPE_VALUE;
        }
    }
}
