/*
 * Copyright (C) 2024 NagramX Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.telegram.ui.Components.preview;

/**
 * Decision rules that do not touch Android.
 *
 * Keeping them here lets the JVM tests exercise the exact code the app runs:
 * the short-video gate, the display distance limit, the hover grid and the
 * "did the blocks really fill the range" check.
 */
public final class PreviewRules {

    /** A video at or below this length may use exact-time local decoding. */
    public static final long SHORT_VIDEO_MAX_MS = 60_000L;
    /** Fewer known keyframes than this cannot paint a short timeline. */
    public static final int SHORT_INDEX_MAX_KEYFRAMES = 12;
    /** Hover steps for timelines with no usable index. */
    public static final long HOVER_GRID_MS = 750L;
    /** Finger hover decodes snap to this grid so travel never queues one decode per pixel. */
    public static final long EXACT_HOVER_STEP_MS = 120L;
    /** Beyond this distance from the finger a picture is labelled approximate. */
    public static final long EXACT_ENOUGH_MS = 300L;
    /** Window used to prefer a nearby frame; never widens to seconds for long videos. */
    public static final long DISPLAY_LIMIT_MS = 1200L;
    /** Time after press during which a bubble with no picture shows loading, not failure. */
    public static final long UNAVAILABLE_GRACE_MS = 2500L;
    /** Upper bound for extending the loading state while a decode stays pending. */
    public static final long UNAVAILABLE_MAX_WAIT_MS = 8000L;

    private PreviewRules() {
    }

    /**
     * Short mode is only allowed when the index was actually read. A failed
     * or absent moov must not look like "zero keyframes": that sent complete
     * files with a tail moov into local decoding where nothing could be
     * decoded yet.
     */
    public static boolean shouldUseShortMode(boolean indexKnown, int keyframeCount,
                                             long durationMs) {
        return indexKnown
                && keyframeCount < SHORT_INDEX_MAX_KEYFRAMES
                && durationMs > 0L
                && durationMs <= SHORT_VIDEO_MAX_MS;
    }

    /**
     * Soft window for a nearby cached frame. Fixed at 1.2s regardless of film
     * length: a 5% or 10% window put a picture several seconds away under the
     * finger's timestamp without an approximate badge.
     */
    public static long displayLimitMs(long durationMs) {
        return DISPLAY_LIMIT_MS;
    }

    /** Never widened by local GOP length; far frames are dimmed and badged. */
    public static long displayLimitMs(long durationMs, long localKeyframeGapMs) {
        return DISPLAY_LIMIT_MS;
    }

    /**
     * Playback buffering pauses the bulk pass, but the finger's own frame must
     * stay responsive and a completely empty store must get one cheap frame.
     */
    public static boolean decodeWhileBuffering(boolean hoverAtHead, boolean storeEmpty) {
        return hoverAtHead || storeEmpty;
    }

    /**
     * A clear while the seek bar is still held must not end the drag state.
     * Both sides must agree: the seek bar's own pressed flag flips one event
     * late, so the preview's drag state is the tie-breaker.
     */
    public static boolean keepDraggingOnClear(boolean dragging, boolean pressed) {
        return dragging && pressed;
    }

    /** A follow-up block reuses the probe slot its own fetch already claimed. */
    public static boolean probeGateAllows(boolean probePending, boolean probeInFlight,
                                          boolean probeHeldByThisFetch) {
        return probeHeldByThisFetch || !probePending || !probeInFlight;
    }

    /** A frame is exact enough inside this fixed sub-second window (300ms). */
    public static long exactEnoughMs(long durationMs, long localKeyframeGapMs) {
        return EXACT_ENOUGH_MS;
    }

    /**
     * Snapped hover target for an exact-time decode. At most half a grid step
     * (60ms) away from the finger, so a moving finger does not queue one decode
     * per pixel and a still finger hits one stable cache key.
     */
    public static long hoverExactTime(long timeMs, long durationMs) {
        if (timeMs <= 0L) {
            return 0L;
        }
        if (timeMs > Long.MAX_VALUE - EXACT_HOVER_STEP_MS) {
            return durationMs > 0L ? Math.max(0L, durationMs - 1L) : timeMs;
        }
        long snapped = ((timeMs + EXACT_HOVER_STEP_MS / 2L)
                / EXACT_HOVER_STEP_MS) * EXACT_HOVER_STEP_MS;
        if (durationMs > 0L) {
            snapped = Math.min(snapped, Math.max(0L, durationMs - 1L));
        }
        return Math.max(0L, snapped);
    }

    /**
     * When a bubble with no picture may paint "preview unavailable". Never on
     * a picture that is already on screen, immediately on a genuinely dead
     * session, otherwise only after the grace period (or max wait while work
     * is still pending) so pressing the seek bar never flashes an error.
     */
    public static boolean shouldShowUnavailable(boolean hasPicture, boolean sessionFailed,
                                                boolean workPending, long elapsedMs) {
        if (hasPicture) {
            return false;
        }
        if (sessionFailed) {
            return true;
        }
        if (elapsedMs < UNAVAILABLE_GRACE_MS) {
            return false;
        }
        return !workPending || elapsedMs >= UNAVAILABLE_MAX_WAIT_MS;
    }

    /** Retry limits for a frame whose bytes have not arrived yet. */
    public static final int MAX_MISSING_FRAME_RETRIES = 6;
    public static final long MISSING_FRAME_RETRY_STEP_MS = 300L;
    public static final long MISSING_FRAME_RETRY_MAX_DELAY_MS = 1500L;

    /**
     * Backoff for a frame that is still downloading. Negative means the budget
     * is spent and the task must be dropped. The budget counts actual retries
     * only: time spent paused by a drag or a flood cooldown must not consume
     * it, or a single long cooldown would silently drop the frame forever.
     */
    public static long missingFrameRetryDelayMs(int attempt) {
        if (attempt < 1 || attempt > MAX_MISSING_FRAME_RETRIES) {
            return -1L;
        }
        return Math.min(MISSING_FRAME_RETRY_MAX_DELAY_MS,
                MISSING_FRAME_RETRY_STEP_MS * attempt);
    }

    /** A retry whose finger has moved on must not be painted under a new time. */
    public static boolean dropStaleHover(boolean isHover, long taskTimeMs,
                                         long desiredKeyframeTime) {
        return isHover && taskTimeMs != desiredKeyframeTime;
    }

    /** A follow-up block may reuse a slot, but must never claim one itself. */
    public static boolean canClaimProbe(boolean probeGrantedProvided, boolean heldByThisFetch) {
        return probeGrantedProvided || heldByThisFetch;
    }

    /**
     * Hover time for the next decode. With a real index the finger position
     * is used as is, because the nearest keyframe is already a file-defined
     * step. Without an index, snapping to the short grid avoids decoding a
     * new picture for every pixel of finger travel.
     */
    public static long hoverTime(long timeMs, boolean indexEmpty, long stepMs) {
        if (timeMs <= 0L) {
            return 0L;
        }
        if (!indexEmpty || stepMs <= 0L) {
            return timeMs;
        }
        return ((timeMs + stepMs / 2L) / stepMs) * stepMs;
    }

    /** True when a stitched multi-block range actually holds every byte. */
    public static boolean rangeComplete(int filled, int wanted) {
        return wanted > 0 && filled >= wanted;
    }

    /**
     * A file whose declared full length is present but whose box chain ends far before that
     * length is a pre-allocated sparse streaming temp, not a complete file: only a prefix has
     * real fragments and the rest is a zero tail. It must be indexed with the partial rules so
     * the player gets a seekable map from the fragments that did arrive instead of restarting
     * every seek at byte 0.
     *
     * @param len        number of bytes actually readable (usually the file length)
     * @param docSize    declared document size
     * @param validEnd   byte offset where the last complete top-level box ends
     * @param maxTail    maximum tolerated trailing bytes for a genuinely complete file
     */
    public static boolean shouldTreatAsPartial(long len, long docSize, long validEnd, long maxTail) {
        return org.telegram.messenger.FragmentIndexRules.shouldTreatAsPartial(len, docSize, validEnd, maxTail);
    }
}
