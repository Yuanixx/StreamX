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

import android.content.Context;

import org.telegram.tgnet.TLRPC;

import java.io.File;

/**
 * Combines fast keyframe decoding ({@code primary}, used for the coarse/mid/fine
 * bulk layers) with exact-time hover decoding via MediaMetadataRetriever's
 * OPTION_CLOSEST ({@code exact}).
 *
 * All decode/close methods run on the single scheduler thread; only {@link #cancel()}
 * is called from other threads, and it merely sets volatile flags and forwards to
 * both delegates' thread-safe cancel flags. A hover fallback to a keyframe keeps
 * that keyframe's real timestamp, so the UI labels it approximate rather than
 * presenting an unrelated frame as exact.
 */
public final class HoverExactFrameDecoder implements FrameDecoder {

    private final FrameDecoder primary;
    private final RetrieverFrameDecoder exact;
    private volatile boolean cancelRequested;
    private volatile boolean cancelled;
    private volatile boolean closed;
    private volatile boolean lastDataMissing;

    public HoverExactFrameDecoder(FrameDecoder primary, Context context, File file,
                                  long declaredSize, TLRPC.Document document, int account) {
        this.primary = primary;
        this.exact = new RetrieverFrameDecoder(context, file, declaredSize, document, account);
    }

    /** Unwraps the underlying bulk decoder (e.g. MediaCodecFrameDecoder) for codec-only APIs. */
    public static FrameDecoder unwrap(FrameDecoder decoder) {
        FrameDecoder current = decoder;
        while (current instanceof HoverExactFrameDecoder) {
            current = ((HoverExactFrameDecoder) current).primary;
        }
        return current;
    }

    @Override
    public DecodedFrame decodeAt(long timeMs, int maxWidth, int maxHeight) throws Exception {
        lastDataMissing = false;
        if (closed || cancelRequested) {
            cancelled = true;
            return null;
        }
        try {
            final DecodedFrame frame = primary.decodeAt(timeMs, maxWidth, maxHeight);
            if (frame != null || primary.wasCancelled()) {
                lastDataMissing = frame == null && primary.wasDataMissing();
                return frame;
            }
        } catch (Throwable e) {
            if (cancelRequested || primary.wasCancelled()) {
                cancelled = true;
                return null;
            }
            PreviewLog.w("SeekPreview: bulk decoder failed, falling back to retriever", e);
        }
        if (cancelRequested) {
            cancelled = true;
            return null;
        }
        return decodeExact(timeMs, maxWidth, maxHeight);
    }

    @Override
    public DecodedFrame decodeHoverAt(long timeMs, int maxWidth, int maxHeight) throws Exception {
        lastDataMissing = false;
        if (closed || cancelRequested) {
            cancelled = true;
            return null;
        }
        final DecodedFrame exactFrame = decodeExact(timeMs, maxWidth, maxHeight);
        if (exactFrame != null && exactFrame.bitmap != null) {
            lastDataMissing = false;
            return exactFrame;
        }
        if (closed || cancelRequested || exact.wasCancelled()) {
            cancelled = true;
            return null;
        }
        final boolean exactMissing = exact.wasDataMissing();
        // Fallback to the nearest keyframe. It carries its own keyframe PTS, so the
        // bubble can show it dimmed with the approximate badge if it is far away.
        try {
            final DecodedFrame fallback = primary.decodeAt(timeMs, maxWidth, maxHeight);
            if (fallback != null && fallback.bitmap != null) {
                lastDataMissing = false;
                return fallback;
            }
            if (cancelRequested || primary.wasCancelled()) {
                cancelled = true;
                return null;
            }
            lastDataMissing = exactMissing || primary.wasDataMissing();
            return null;
        } catch (Throwable e) {
            if (cancelRequested || primary.wasCancelled()) {
                cancelled = true;
                return null;
            }
            lastDataMissing = exactMissing || primary.wasDataMissing();
            PreviewLog.w("SeekPreview: hover keyframe fallback failed", e);
            return null;
        }
    }

    private DecodedFrame decodeExact(long timeMs, int maxWidth, int maxHeight) {
        try {
            return exact.decodeAt(timeMs, maxWidth, maxHeight);
        } catch (Throwable e) {
            if (!cancelRequested) {
                PreviewLog.w("SeekPreview: exact hover decode failed", e);
            }
            return null;
        }
    }

    @Override
    public long getDurationMs() {
        final long duration = primary.getDurationMs();
        return duration > 0L ? duration : exact.getDurationMs();
    }

    @Override
    public String name() {
        return primary.name() + "+exact";
    }

    @Override
    public void cancel() {
        cancelRequested = true;
        primary.cancel();
        exact.cancel();
    }

    @Override
    public void resetCancel() {
        cancelRequested = false;
        cancelled = false;
        lastDataMissing = false;
        primary.resetCancel();
        exact.resetCancel();
    }

    @Override
    public boolean wasCancelled() {
        return cancelled;
    }

    @Override
    public boolean wasDataMissing() {
        return lastDataMissing;
    }

    @Override
    public boolean isBroken() {
        // Even if the bulk codec is permanently broken, the retriever path
        // above can still decode keyframes and hover frames.
        return false;
    }

    @Override
    public void close() {
        closed = true;
        cancelRequested = true;
        try {
            exact.close();
        } catch (Throwable ignore) {
        }
        try {
            primary.close();
        } catch (Throwable ignore) {
        }
    }
}
