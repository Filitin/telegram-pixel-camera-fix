package org.telegram.utils.recorder.round;

/**
 * pixelfix: keeps a round video under Telegram's size limit while recording at a high bitrate.
 *
 * <p>Telegram's server turns a round video into a plain square video when the file is over app
 * config round_video_encoding.max_size (12 MiB). A 640x640 video at 2.5 Mbps reaches that after
 * about 38 s, so a fixed bitrate has to choose between quality for short clips and staying round
 * for long ones. This controller does both: it starts at the peak bitrate and, as the file
 * grows, lowers the encoder bitrate so that even a recording that runs to the time limit ends
 * below the budget.</p>
 *
 * <p>Rule, re-evaluated about twice a second: reserve enough of the remaining budget to finish
 * the longest possible recording at {@link #FLOOR_BITRATE} plus audio, and spend whatever is
 * left above that over the next {@link #HORIZON_S} seconds. Short clips (up to ~15 s) stay at the
 * peak; longer ones ease off smoothly. Because it works from the bytes actually written, encoder
 * overshoot is corrected on the next update. If the encoder ignores bitrate changes altogether,
 * {@link #isOverHardLimit(long)} tells the recorder to end the segment before the file would
 * turn square.</p>
 *
 * <p>Not thread-safe; the video drain thread owns it.</p>
 */
final class RoundVideoSizeGuard {

    /** Telegram's round video limit (app config round_video_encoding.max_size). */
    static final long SERVER_LIMIT_BYTES = 12_582_912L;
    /** What the controller aims for: leaves room for the MP4 index and a re-encoded trim head. */
    private static final long BUDGET_BYTES = 11_800_000L;
    /** Above this the segment is ended: the encoder is not following the bitrate updates. */
    private static final long HARD_LIMIT_BYTES = 12_300_000L;

    /** Lowest bitrate the plan reserves for the rest of a recording. */
    static final int FLOOR_BITRATE = 800_000;
    /** Absolute minimum handed to the encoder when the budget is nearly spent. */
    private static final int MINIMUM_BITRATE = 300_000;
    /** Audio plus MP4 overhead per second, reserved for the time that is left. */
    private static final int AUDIO_RESERVE_BPS = 68_000;
    /** Seconds over which the surplus above the floor is spent. */
    private static final double HORIZON_S = 10.0;
    /** Video time between two bitrate decisions. */
    private static final long UPDATE_INTERVAL_US = 500_000L;
    /** Bitrate changes smaller than this fraction are not sent to the encoder. */
    private static final double CHANGE_THRESHOLD = 0.05;

    private final long maximumDurationUs;
    private final int peakBitrate;
    private int peakLimit;
    private int currentBitrate;
    private long lastUpdateUs = Long.MIN_VALUE;

    RoundVideoSizeGuard(int peakBitrate, long maximumDurationUs) {
        this.peakBitrate = Math.max(MINIMUM_BITRATE, peakBitrate);
        this.peakLimit = this.peakBitrate;
        this.maximumDurationUs = Math.max(1_000_000L, maximumDurationUs);
        this.currentBitrate = this.peakBitrate;
    }

    /**
     * Bitrate for the start of a segment. The encoder is still configured with the peak, so the
     * SPS stays identical across segments and trims; this is applied right after it starts.
     */
    int initialBitrate(long writtenBytes, long timelineUs) {
        currentBitrate = targetBitrate(writtenBytes, timelineUs);
        lastUpdateUs = timelineUs;
        return currentBitrate;
    }

    int getPeakBitrate() {
        return peakBitrate;
    }

    /** True when enough video time has passed for the next decision. */
    boolean isDue(long timelineUs) {
        return lastUpdateUs == Long.MIN_VALUE || timelineUs - lastUpdateUs >= UPDATE_INTERVAL_US;
    }

    /** Lowers (or restores) the peak, e.g. while the phone is hot. */
    void setPeakLimit(int limit) {
        peakLimit = Math.max(MINIMUM_BITRATE, Math.min(peakBitrate, limit));
    }

    int getCurrentBitrate() {
        return currentBitrate;
    }

    /**
     * Returns the new encoder bitrate when it should change, or 0 to leave it alone.
     *
     * @param writtenBytes bytes already in the output file, earlier segments and audio included
     * @param timelineUs   position of the latest video sample on the whole recording's timeline
     */
    int update(long writtenBytes, long timelineUs) {
        lastUpdateUs = timelineUs;
        int target = targetBitrate(writtenBytes, timelineUs);
        if (Math.abs(target - currentBitrate) < currentBitrate * CHANGE_THRESHOLD) return 0;
        currentBitrate = target;
        return target;
    }

    boolean isOverHardLimit(long writtenBytes) {
        return writtenBytes >= HARD_LIMIT_BYTES;
    }

    private int targetBitrate(long writtenBytes, long timelineUs) {
        double remainingS = Math.max(0.5, (maximumDurationUs - timelineUs) / 1_000_000.0);
        double remainingBits = (BUDGET_BYTES - writtenBytes) * 8.0 - AUDIO_RESERVE_BPS * remainingS;
        double surplus = remainingBits - FLOOR_BITRATE * remainingS;
        double rate = surplus >= 0
                ? FLOOR_BITRATE + surplus / HORIZON_S
                : remainingBits / remainingS;
        return (int) Math.max(MINIMUM_BITRATE, Math.min(peakLimit, rate));
    }
}
