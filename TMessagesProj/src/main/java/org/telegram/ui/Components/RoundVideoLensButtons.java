package org.telegram.ui.Components;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;

import java.util.Arrays;
import java.util.Locale;

/**
 * pixelfix: lens switch for the round video recorder, e.g. "0.5  1×  5". Each chip is a zoom
 * ratio; the selected one gets a circle and a "×". Hidden when the camera offers only one lens
 * (usually the front camera).
 */
@SuppressLint("ViewConstructor")
public class RoundVideoLensButtons extends LinearLayout {

    /** Called with the tapped lens ratio. */
    public interface Listener {
        void onLensSelected(float ratio);
    }

    private static final float SAME_RATIO = 0.01f;
    private static final int CIRCLE_ALPHA = 0x38;
    private static final long SELECT_ANIMATION_MS = 220L;

    private final int textColor;
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint circlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] ratios = new float[0];
    private float selectedRatio = 1f;
    private Listener listener;

    /** @param darkContent dark text, for the light theme of the new recorder design */
    public RoundVideoLensButtons(@NonNull Context context, boolean darkContent) {
        super(context);
        setOrientation(HORIZONTAL);
        textColor = darkContent ? 0xFF555555 : 0xFFFFFFFF;
        textPaint.setColor(textColor);
        textPaint.setTextAlign(Paint.Align.CENTER);
        circlePaint.setColor((textColor & 0x00FFFFFF) | (CIRCLE_ALPHA << 24));
        setVisibility(GONE);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Sets the lenses on offer; rebuilds the chips only when they change. */
    public void setRatios(@NonNull float[] newRatios) {
        if (Arrays.equals(ratios, newRatios)) return;
        ratios = newRatios.clone();
        removeAllViews();
        for (float ratio : ratios) {
            addView(new Chip(getContext(), ratio), LayoutHelper.createLinear(40, 44));
        }
        setVisibility(ratios.length > 1 ? VISIBLE : GONE);
    }

    public void setSelectedRatio(float ratio) {
        if (Math.abs(selectedRatio - ratio) < SAME_RATIO) return;
        selectedRatio = ratio;
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            if (child instanceof Chip) ((Chip) child).syncSelection(true);
        }
    }

    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        for (int i = 0; i < getChildCount(); i++) getChildAt(i).setEnabled(enabled);
        setAlpha(enabled ? 1f : 0.5f);
    }

    @NonNull
    static String label(float ratio, boolean selected) {
        String number = Math.abs(ratio - Math.round(ratio)) < SAME_RATIO
                ? String.valueOf(Math.round(ratio))
                : String.format(Locale.US, "%.1f", ratio);
        return selected ? number + "×" : number;
    }

    private final class Chip extends View {
        private final float ratio;
        /** 0 = plain number, 1 = selected (circle, bold, "×"); animated in between. */
        private float shown;
        private ValueAnimator animator;

        Chip(Context context, float ratio) {
            super(context);
            this.ratio = ratio;
            shown = isSelectedLens() ? 1f : 0f;
            setContentDescription("Lens " + label(ratio, true));
            setOnClickListener(view -> {
                if (listener == null || !isEnabled()) return;
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                listener.onLensSelected(this.ratio);
            });
        }

        private boolean isSelectedLens() {
            return Math.abs(ratio - selectedRatio) < SAME_RATIO;
        }

        /** pixelfix: the circle fades and grows onto the new lens instead of jumping. */
        void syncSelection(boolean animate) {
            float target = isSelectedLens() ? 1f : 0f;
            if (animator != null) animator.cancel();
            if (!animate || !isLaidOut() || shown == target) {
                shown = target;
                invalidate();
                return;
            }
            animator = ValueAnimator.ofFloat(shown, target);
            animator.setDuration(SELECT_ANIMATION_MS);
            animator.setInterpolator(CubicBezierInterpolator.DEFAULT);
            animator.addUpdateListener(animation -> {
                shown = (float) animation.getAnimatedValue();
                invalidate();
            });
            animator.start();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (animator != null) animator.cancel();
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            boolean selected = shown > 0.5f;
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            if (shown > 0f) {
                circlePaint.setAlpha(Math.round(CIRCLE_ALPHA * shown));
                canvas.drawCircle(cx, cy, dp(16) * (0.7f + 0.3f * shown), circlePaint);
            }
            textPaint.setTextSize(dp(12) + (dp(13) - dp(12)) * shown);
            textPaint.setTypeface(selected ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            float baseline = cy - (textPaint.descent() + textPaint.ascent()) / 2f;
            canvas.drawText(label(ratio, selected), cx, baseline, textPaint);
        }
    }
}
