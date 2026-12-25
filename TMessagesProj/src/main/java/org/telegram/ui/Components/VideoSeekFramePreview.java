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

package org.telegram.ui.Components;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.net.Uri;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.View;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.preview.PreviewDiskCache;
import org.telegram.ui.Components.preview.PreviewLog;
import org.telegram.ui.Components.preview.PreviewRules;
import org.telegram.ui.Components.preview.PreviewSession;
import org.telegram.ui.Components.preview.Thumbnail;

import java.io.File;
import java.util.Objects;

/**
 * Seek-bar preview bubble.
 *
 * The drag path is deliberately trivial: it looks up the nearest already
 * decoded thumbnail in an immutable store and paints it. All decoding,
 * scheduling and eviction happen on a worker owned by {@link PreviewSession}.
 * A missing picture never clears the bubble; the timestamp stays and the
 * nearest available frame remains on screen.
 */
public class VideoSeekFramePreview extends View {

    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint bgPaint = new Paint();
    private final TextPaint textPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrimPaint = new Paint();
    private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgeTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint spinnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF dstRect = new RectF();
    private final RectF badgeRect = new RectF();
    private final RectF spinnerRect = new RectF();

    private Bitmap frame;
    /** True only for an external bitmap, which this view owns and may recycle. */
    private boolean frameOwned;
    private String frameTime;
    private int timeWidth;
    private int previewWidth;
    private int previewHeight;
    /** Presentation time of the picture on screen, -1 when it is unknown. */
    private long displayedThumbTimeMs = -1;
    private int displayedOrdinal;
    private boolean displayedApprox;
    private boolean awaitingExact;
    /** ElapsedRealtime anchor for the loading grace period of this gesture. */
    private long unavailableSinceMs;
    private float frameAlpha = 1f;

    private Uri mediaUri;
    private File mediaFile;
    private long mediaDeclaredSize;
    private TLRPC.Document mediaDocument;
    private int mediaAccount = -1;
    private long mediaId;
    private long mediaDialogId;
    private int mediaMessageId;

    private PreviewSession session;
    private volatile PressedProvider pressedProvider;
    private volatile BufferingProvider bufferingProvider;
    /** elapsedRealtime of the last buffering tick, 0 while playback is stable. */
    private long lastBufferingAtMs;
    /** elapsedRealtime of the session start; anchors the stability clock. */
    private long previewStartedAtMs;
    private volatile long lastFrameAt;
    private boolean dragging;
    private long requestedPosition = -1;
    private int requestLogCount;

    /**
     * Last line of defence against a stuck bubble: if it is visible and either
     * the seek bar is no longer pressed or nothing has updated it for 1.5s,
     * remove it. This does not depend on any callback arriving.
     */
    private final Runnable staleRunnable = new Runnable() {
        @Override
        public void run() {
            if (getVisibility() != VISIBLE) {
                return;
            }
            if (isPressedNow()) {
                postDelayed(this, 500);
                return;
            }
            if (SystemClock.elapsedRealtime() - lastFrameAt >= 1500) {
                hide("stale");
            } else {
                postDelayed(this, 500);
            }
        }
    };

    /**
     * Buffering is queried on the UI thread; the scheduler never touches the
     * player. Checked a few times per second while a session is alive.
     */
    private final Runnable bufferingRunnable = new Runnable() {
        @Override
        public void run() {
            final PreviewSession current = session;
            if (current == null || (!isPressedNow() && !dragging)) {
                return;
            }
            final boolean buffering = isBufferingNow();
            final long aheadMs = bufferedAheadNow();
            final long now = SystemClock.elapsedRealtime();
            final long stableMs;
            if (buffering) {
                lastBufferingAtMs = now;
                stableMs = 0;
            } else if (lastBufferingAtMs == 0) {
                stableMs = Math.max(0, now - previewStartedAtMs);
            } else {
                stableMs = Math.max(0, now - lastBufferingAtMs);
            }
            current.setBuffering(buffering);
            current.setPlaybackHint(aheadMs, stableMs);
            postDelayed(this, 250);
        }
    };

    /**
     * The scheduler queues the finger task shortly after a position change,
     * so the first query can run before it exists. Re-check while an
     * approximate picture is on screen; the spinner is only painted when a
     * task for the exact keyframe is really queued or decoding.
     */
    private final Runnable pendingRunnable = new Runnable() {
        @Override
        public void run() {
            final PreviewSession current = session;
            if (current == null || getVisibility() != VISIBLE
                    || requestedPosition < 0 || !isPressedNow()) {
                return;
            }
            if (frame != null && !displayedApprox) {
                if (awaitingExact) {
                    awaitingExact = false;
                    invalidate();
                }
                return;
            }
            final boolean pending = current.isExactFramePending(requestedPosition);
            if (pending != awaitingExact) {
                awaitingExact = pending;
                FileLog.d("ABPV: pending exact=" + pending + " pos=" + requestedPosition);
                invalidate();
            }
            postDelayed(this, 200L);
        }
    };

    public VideoSeekFramePreview(Context context) {
        super(context);
        setVisibility(INVISIBLE);
        bgPaint.setColor(0x99000000);
        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(AndroidUtilities.dp(13));
        scrimPaint.setColor(0x66000000);
        badgeBgPaint.setColor(0xCC000000);
        badgeTextPaint.setColor(Color.WHITE);
        badgeTextPaint.setTextSize(AndroidUtilities.dp(10));
        spinnerPaint.setColor(0xCCFFFFFF);
        spinnerPaint.setStyle(Paint.Style.STROKE);
        spinnerPaint.setStrokeWidth(AndroidUtilities.dp(2));
    }

    public void setMediaFile(File file, long totalStreamSize, TLRPC.Document document, int account) {
        setMediaFile(file, totalStreamSize, document, account,
                document != null ? document.id : 0);
    }

    /**
     * @param mediaId stable identity of the media (the message id). For a
     *                multi-quality video the document id changes as different
     *                qualities become cached, so it cannot identify a session.
     */
    public void setMediaFile(File file, long totalStreamSize, TLRPC.Document document,
                             int account, long mediaId) {
        setMediaFile(file, totalStreamSize, document, account, mediaId, 0, 0);
    }

    /**
     * @param dialogId  the chat the message lives in; message ids restart in
     *                  every channel, so the dialog is part of the identity
     * @param messageId the message id inside that chat
     */
    public void setMediaFile(File file, long totalStreamSize, TLRPC.Document document,
                             int account, long mediaId, long dialogId, int messageId) {
        final boolean sameSource = session != null && mediaUri == null
                && mediaFile != null && file != null
                && mediaFile.getAbsolutePath().equals(file.getAbsolutePath())
                && mediaDeclaredSize == totalStreamSize
                && isSameLogicalMedia(document, account, mediaId, dialogId, messageId);
        if (sameSource) {
            // The document can change as a different quality becomes cached;
            // the session itself stays identified by the message.
            mediaDocument = document;
            updateBuffering();
            return;
        }
        final boolean sameLogical = isSameLogicalMedia(document, account,
                mediaId, dialogId, messageId);
        if (session != null && !session.isFailed() && sameLogical) {
            // Same video, only the source path moved (.temp -> final) or flickered
            // (file <-> content://). Keep the working decoder, store and picture.
            mediaDocument = document;
            updateBuffering();
            return;
        }

        closeSession();
        if (!sameLogical) {
            dropFrame();
            requestedPosition = -1;
            unavailableSinceMs = 0L;
        }
        mediaUri = null;
        mediaFile = file;
        mediaDeclaredSize = totalStreamSize;
        mediaDocument = document;
        mediaAccount = account;
        this.mediaId = mediaId;
        this.mediaDialogId = dialogId;
        this.mediaMessageId = messageId;
        if (file != null) {
            openSession();
        } else {
            invalidate();
        }
    }

    /**
     * Sets a {@code content://} source. This is the fallback for media with no
     * local file at all; it uses MediaMetadataRetriever through the provider.
     */
    public void setMediaUri(Uri uri, TLRPC.Document document, int account,
                            long mediaId, long dialogId, int messageId) {
        if (uri == null && session == null && mediaUri == null) {
            return;
        }
        if (uri != null && session != null && mediaUri != null
                && isSameMediaUri(uri, mediaUri)
                && isSameLogicalMedia(document, account, mediaId, dialogId, messageId)) {
            mediaDocument = document;
            updateBuffering();
            return;
        }
        final boolean sameLogical = isSameLogicalMedia(document, account,
                mediaId, dialogId, messageId);
        if (session != null && !session.isFailed() && sameLogical) {
            // A healthy session for the same video already decodes; a transient
            // uri switch (or null uri) must not tear it down mid-drag.
            mediaDocument = document;
            updateBuffering();
            return;
        }
        closeSession();
        if (!sameLogical) {
            dropFrame();
            requestedPosition = -1;
            unavailableSinceMs = 0L;
        }
        mediaUri = uri;
        mediaFile = null;
        mediaDeclaredSize = document != null ? document.size : 0;
        mediaDocument = document;
        mediaAccount = account;
        this.mediaId = mediaId;
        this.mediaDialogId = dialogId;
        this.mediaMessageId = messageId;
        if (uri != null) {
            openSession();
        } else {
            invalidate();
        }
    }

    /**
     * Identity of the video being previewed: account + chat + message. A temp
     * file, its final file and the streaming URI of the same message all share
     * this identity, so switching between them is a source change, not a new video.
     */
    private boolean isSameLogicalMedia(TLRPC.Document document, int account,
                                       long mediaId, long dialogId, int messageId) {
        if (mediaAccount != account || this.mediaId != mediaId
                || this.mediaDialogId != dialogId || this.mediaMessageId != messageId) {
            return false;
        }
        if (mediaId == 0 && dialogId == 0 && messageId == 0) {
            final long oldDoc = mediaDocument != null ? mediaDocument.id : 0L;
            final long newDoc = document != null ? document.id : 0L;
            return oldDoc == newDoc;
        }
        return true;
    }

    private static boolean isSameMediaUri(Uri first, Uri second) {
        if (first == null || second == null
                || !Objects.equals(first.getScheme(), second.getScheme())
                || !Objects.equals(first.getAuthority(), second.getAuthority())
                || !Objects.equals(first.getPath(), second.getPath())) {
            return false;
        }
        // getStreamingContentUri() allocates a new parent-reference id on every
        // seek tick. That volatile rid must not tear down an active decoder;
        // every document-identifying parameter still has to match.
        final String[] keys = {"account", "id", "hash", "dc", "size", "mime", "name", "reference"};
        for (String key : keys) {
            if (!Objects.equals(first.getQueryParameter(key), second.getQueryParameter(key))) {
                return false;
            }
        }
        return true;
    }

    private void openSession() {
        closeSession();
        try {
            if (mediaFile != null) {
                session = new PreviewSession(getContext(), mediaFile, mediaDeclaredSize,
                        mediaDocument, mediaAccount, this::onSessionThumbnail,
                        PreviewDiskCache.writerFor(mediaDialogId, mediaMessageId,
                                mediaDocument != null ? mediaDocument.id : 0,
                                mediaDeclaredSize));
            } else if (mediaUri != null) {
                session = new PreviewSession(getContext(), mediaUri,
                        this::onSessionThumbnail,
                        PreviewDiskCache.writerFor(mediaDialogId, mediaMessageId,
                                mediaDocument != null ? mediaDocument.id : 0,
                                mediaDocument != null ? mediaDocument.size : 0));
            }
        } catch (Throwable e) {
            PreviewLog.e("SeekPreview: open session failed", e);
            session = null;
        }
        final PreviewSession current = session;
        if (current != null) {
            current.setDragging(dragging || isPressedNow());
            if (requestedPosition >= 0) {
                current.setDesiredPosition(requestedPosition);
            }
            current.setBuffering(isBufferingNow());
            removeCallbacks(bufferingRunnable);
            if (dragging || isPressedNow()) {
                postDelayed(bufferingRunnable, 250);
            }
            if (requestedPosition >= 0) {
                decideFrame(current, requestedPosition, false);
            }
        }
    }

    private void closeSession() {
        removeCallbacks(bufferingRunnable);
        final PreviewSession current = session;
        session = null;
        if (current != null) {
            current.stop();
        }
    }

    /** Main thread: a worker added a picture, so the bubble may need to update. */
    private void onSessionThumbnail() {
        final PreviewSession current = session;
        if (current == null || !isPressedNow() || requestedPosition < 0) {
            return;
        }
        // Always re-evaluate for the CURRENT finger position: dropping a worker
        // callback because the gesture counter changed left a finger held still
        // staring at an old or empty frame forever.
        decideFrame(current, requestedPosition, false);
    }

    public void setPreviewSize(int width, int height) {
        if (previewWidth == width && previewHeight == height) {
            return;
        }
        previewWidth = width;
        previewHeight = height;
        requestLayout();
    }

    /** Target width of the preview bubble in pixels. */
    public int getPreviewWidth() {
        return previewWidth > 0 ? previewWidth : AndroidUtilities.dp(140);
    }

    /**
     * Requests the frame for a position (milliseconds). This only reads the
     * immutable store; it never decodes, downloads or waits for a lock.
     */
    public void requestFrame(long positionMs) {
        if (positionMs < 0) {
            return;
        }
        final boolean logRequest = (++requestLogCount & 31) == 1;
        if (logRequest) {
            FileLog.d("ABPV: requestFrame pos=" + positionMs
                    + " pressed=" + isPressedNow()
                    + " vis=" + (getVisibility() == VISIBLE)
                    + " session=" + (session != null));
        }
        if (!isPressedNow()) {
            // The finger is up. A late frame must not bring a bubble back on
            // screen, but a bubble that is already showing still has to keep
            // painting: the store may have received a picture after the finger
            // left, and leaving the old (or null) frame in place would show an
            // empty box. The staleRunnable below is what actually hides it,
            // 1.5s after the last update, so there is no stuck bubble here.
            if (getVisibility() != VISIBLE) {
                return;
            }
        }
        lastFrameAt = SystemClock.elapsedRealtime();
        final PreviewSession current = session;
        if (current != null) {
            current.setBuffering(isBufferingNow());
            current.setDesiredPosition(positionMs);
        }
        final long previousRequested = requestedPosition;
        requestedPosition = positionMs;
        if (unavailableSinceMs == 0L || (frame == null && previousRequested != positionMs)) {
            // Restart grace clock for a new empty position so a long (>2.5s) drag
            // never flashes "unavailable" at a fresh spot before worker enqueues.
            unavailableSinceMs = SystemClock.elapsedRealtime();
        }
        updateTimeLabel(positionMs);
        if (current == null) {
            if (frame == null) {
                invalidate();
            }
            FileLog.d("ABPV: requestFrame no session pos=" + positionMs);
            return;
        }
        decideFrame(current, positionMs, logRequest);
    }

    /**
     * Single decision point for both the synchronous finger path and the async worker callback.
     * Three honest tiers, all reusing the existing displayLimitMs/exactEnoughMs rules (no second
     * threshold source):
     *   1) a frame inside the window  -> show/update it normally (approx badge if not exact);
     *   2) a frame exists but is too far -> keep it on screen, dimmed with the approx badge;
     *   3) the store is genuinely empty -> neutral time-only placeholder, never a clear far frame.
     * Crucially, "too far" never clears the picture: that produced a self-destructive oscillation
     * (show one tick, clear the next) and silent dark boxes.
     */
    private void decideFrame(PreviewSession current, long positionMs, boolean log) {
        final Thumbnail best = current.nearest(positionMs);
        if (best != null && best.bitmap != null && !best.bitmap.isRecycled()) {
            if (best.bitmap == frame) {
                updateApproxState(current, positionMs);
            } else {
                final long bestDist = Math.abs(best.timeMs - positionMs);
                final long shownDist = displayedThumbTimeMs >= 0
                        ? Math.abs(displayedThumbTimeMs - positionMs) : Long.MAX_VALUE;
                final boolean shownMissing = frame == null || frame.isRecycled();
                final boolean closer = bestDist < shownDist
                        || (bestDist == shownDist && best.timeMs != displayedThumbTimeMs);
                // Also swap when the time is the same (a higher quality bitmap
                // replaced the old entry) or it turns an approximate picture exact.
                final boolean improvesApprox = displayedApprox
                        && bestDist <= current.exactEnoughMs();
                if (shownMissing || closer || improvesApprox
                        || best.timeMs == displayedThumbTimeMs) {
                    showThumbnail(current, best, positionMs);
                } else {
                    updateApproxState(current, positionMs);
                }
            }
            if (log) {
                FileLog.d("ABPV: nearest t=" + best.timeMs + " pos=" + positionMs
                        + " gap=" + (best.timeMs - positionMs)
                        + " approx=" + displayedApprox);
            }
            return;
        }
        // Store empty: keep any already valid picture rather than clearing it;
        // only a recycled/null picture shows the loading or unavailable state.
        if (frame != null && frame.isRecycled()) {
            setFrame(null, positionMs, false);
        } else {
            if (displayedApprox || awaitingExact) {
                updateApproxState(current, positionMs);
            } else {
                removeCallbacks(pendingRunnable);
                postDelayed(pendingRunnable, 120L);
            }
            invalidate();
        }
        if (log) {
            FileLog.d("ABPV: nearest=null storeSize=" + current.thumbnailCount()
                    + " pos=" + positionMs);
        }
    }

    /**
     * Paints a picture and records which moment it really shows. A newer
     * picture is faded in only when it is closer to the finger than the one
     * already on screen, so a slow old decode cannot replace a good frame.
     */
    private void showThumbnail(PreviewSession current, Thumbnail thumbnail, long positionMs) {
        displayedThumbTimeMs = thumbnail.timeMs;
        displayedOrdinal = current.thumbnailOrdinal(thumbnail.timeMs);
        displayedApprox = isApproximate(current, thumbnail.timeMs, positionMs);
        awaitingExact = displayedApprox && current.isExactFramePending(positionMs);
        setFrame(thumbnail.bitmap, positionMs, false);
        // Swap directly at full opacity: re-fading from 0 on every hover tick
        // made fast drags flicker or stay half-transparent.
        frameAlpha = 1f;
        FileLog.d("ABPV: show #" + displayedOrdinal + "/" + current.thumbnailCount()
                + " t=" + thumbnail.timeMs
                + " pos=" + positionMs
                + " diff=" + (thumbnail.timeMs - positionMs)
                + " approx=" + displayedApprox
                + " pending=" + awaitingExact
                + " tier=" + thumbnail.tier);
        removeCallbacks(pendingRunnable);
        if (displayedApprox) {
            postDelayed(pendingRunnable, 120L);
        }
    }

    /** Updates the badge/spinner against the bitmap actually on screen. */
    private void updateApproxState(PreviewSession current, long positionMs) {
        final long shownTime = displayedThumbTimeMs >= 0 ? displayedThumbTimeMs : positionMs;
        final boolean approx = isApproximate(current, shownTime, positionMs);
        final boolean pending = approx && current.isExactFramePending(positionMs);
        final boolean changed = approx != displayedApprox || pending != awaitingExact;
        displayedApprox = approx;
        awaitingExact = pending;
        if (changed) {
            FileLog.d("ABPV: update approx=" + approx + " pending=" + pending
                    + " shownT=" + shownTime + " pos=" + positionMs
                    + " diff=" + (shownTime - positionMs));
            invalidate();
        }
        removeCallbacks(pendingRunnable);
        if (approx || frame == null) {
            postDelayed(pendingRunnable, 120L);
        }
    }

    private boolean isApproximate(PreviewSession current, long thumbTimeMs, long positionMs) {
        return Math.abs(thumbTimeMs - positionMs) > current.exactEnoughMs();
    }

    /**
     * Displays a frame rendered externally (e.g. grabbed from an off-screen
     * player). Takes ownership of the bitmap.
     */
    public void setExternalFrame(Bitmap externalBitmap, long positionMs) {
        if (externalBitmap == null || externalBitmap.isRecycled() || positionMs < 0) {
            return;
        }
        if (!isPressedNow()) {
            if (getVisibility() == VISIBLE) {
                hide("setExternalFrame not pressed");
            }
            return;
        }
        lastFrameAt = SystemClock.elapsedRealtime();
        requestedPosition = positionMs;
        if (unavailableSinceMs == 0L) {
            unavailableSinceMs = SystemClock.elapsedRealtime();
        }
        updateTimeLabel(positionMs);
        displayedThumbTimeMs = positionMs;
        displayedOrdinal = 0;
        displayedApprox = false;
        awaitingExact = false;
        FileLog.d("ABPV: show external t=" + positionMs + " pos=" + positionMs
                + " approx=false pending=false");
        setFrame(externalBitmap, positionMs, true);
        if (getVisibility() != VISIBLE) {
            setAlpha(1f);
            setVisibility(VISIBLE);
        }
    }

    /**
     * Releases the whole session, not just the picture on screen. The viewer
     * calls this when it closes or hands the player back.
     */
    public void releaseSession() {
        closeSession();
        requestedPosition = -1;
        unavailableSinceMs = 0L;
        dropFrame();
        hide("releaseSession");
    }

    public void clear() {
        // The viewer hides the bubble on several paths while the seek bar is
        // still held. Ending the drag there used to push the worker into the
        // buffering wait with a queue full of tasks and an empty store: the
        // first picture arrived seconds later and was already invisible.
        final boolean keepDragging = PreviewRules.keepDraggingOnClear(dragging, isPressedNow());
        if (!keepDragging) {
            dragging = false;
        }
        requestedPosition = -1;
        unavailableSinceMs = 0L;
        removeCallbacks(staleRunnable);
        removeCallbacks(pendingRunnable);
        final PreviewSession current = session;
        if (current != null && !keepDragging) {
            current.setDragging(false);
        }
        dropFrame();
        hide("clear");
    }

    /** Asked before showing or keeping a frame on screen. */
    public interface PressedProvider {
        boolean isPressed();
    }

    public void setPressedProvider(PressedProvider provider) {
        pressedProvider = provider;
    }

    private boolean isPressedNow() {
        final PressedProvider provider = pressedProvider;
        if (provider == null) {
            return dragging;
        }
        try {
            return provider.isPressed();
        } catch (Throwable e) {
            return dragging;
        }
    }

    /** Public so the viewer can report gesture state. */
    public void setDragging(boolean value) {
        if (value && !dragging) {
            // Anchor the stability clock for the new gesture and clear any stale buffering mark,
            // otherwise previewStartedAtMs stays 0 and lastBufferingAtMs pins stableMs to 0.
            previewStartedAtMs = SystemClock.elapsedRealtime();
            lastBufferingAtMs = 0L;
            unavailableSinceMs = previewStartedAtMs;
        }
        dragging = value;
        if (value) {
            lastFrameAt = SystemClock.elapsedRealtime();
        } else {
            removeCallbacks(pendingRunnable);
        }
        removeCallbacks(bufferingRunnable);
        if (value) {
            postDelayed(bufferingRunnable, 250);
        }
        final PreviewSession current = session;
        if (current != null) {
            current.setDragging(value);
        }
    }

    /** Public so the viewer can report playback stalls. */
    public void setBufferingProvider(BufferingProvider provider) {
        bufferingProvider = provider;
        updateBuffering();
    }

    public interface BufferingProvider {
        boolean isBuffering();

        /** Milliseconds of playback buffer ahead of the current position. */
        long bufferedAheadMs();
    }

    private void updateBuffering() {
        final PreviewSession current = session;
        if (current != null) {
            current.setBuffering(isBufferingNow());
        }
    }

    private boolean isBufferingNow() {
        final BufferingProvider provider = bufferingProvider;
        if (provider == null) {
            return false;
        }
        try {
            return provider.isBuffering();
        } catch (Throwable e) {
            return false;
        }
    }

    private long bufferedAheadNow() {
        final BufferingProvider provider = bufferingProvider;
        if (provider == null) {
            return 0;
        }
        try {
            return Math.max(0, provider.bufferedAheadMs());
        } catch (Throwable e) {
            return 0;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        closeSession();
        removeCallbacks(staleRunnable);
        removeCallbacks(pendingRunnable);
        dropFrame();
        if (getVisibility() != INVISIBLE) {
            hide("detachedFromWindow");
        }
        super.onDetachedFromWindow();
    }

    private void updateTimeLabel(long positionMs) {
        final String time = AndroidUtilities.formatShortDuration((int) (positionMs / 1000));
        if (!time.equals(frameTime)) {
            frameTime = time;
            timeWidth = (int) Math.ceil(textPaint.measureText(time));
        }
        invalidate();
    }

    private void hide(String reason) {
        PreviewLog.d("SeekPreview: hide reason=" + reason
                + " dragging=" + dragging
                + " visible=" + (getVisibility() == VISIBLE));
        removeCallbacks(pendingRunnable);
        animate().cancel();
        setVisibility(INVISIBLE);
    }

    private void setFrame(Bitmap bitmap, long positionMs, boolean owned) {
        final boolean changed = frame != bitmap;
        FileLog.d("ABPV: setFrame bmp=" + (bitmap != null)
                + " changed=" + changed
                + " pos=" + positionMs
                + " owned=" + owned);
        if (changed) {
            releaseFrame();
            frame = bitmap;
            frameOwned = owned;
        }
        if (bitmap == null) {
            resetDisplayState();
            invalidate();
            return;
        }
        lastFrameAt = SystemClock.elapsedRealtime();
        invalidate();
        removeCallbacks(staleRunnable);
        postDelayed(staleRunnable, 1500);
    }

    private void releaseFrame() {
        if (frameOwned && frame != null && !frame.isRecycled()) {
            frame.recycle();
        }
        frame = null;
        frameOwned = false;
    }

    private void dropFrame() {
        releaseFrame();
        resetDisplayState();
        invalidate();
    }

    private void resetDisplayState() {
        displayedThumbTimeMs = -1;
        displayedOrdinal = 0;
        displayedApprox = false;
        awaitingExact = false;
        frameAlpha = 1f;
        removeCallbacks(pendingRunnable);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        final int width = previewWidth > 0 ? previewWidth : AndroidUtilities.dp(140);
        final int height = previewHeight > 0 ? previewHeight : AndroidUtilities.dp(96);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        final int width = getWidth();
        final int height = getHeight();
        final int videoHeight = frameTime != null ? height - AndroidUtilities.dp(22) : height;
        final int radius = AndroidUtilities.dp(6);

        dstRect.set(0, 0, width, height);
        canvas.drawRoundRect(dstRect, radius, radius, bgPaint);

        final Bitmap picture = frame != null && !frame.isRecycled() ? frame : null;
        final long nowMs = SystemClock.elapsedRealtime();
        final boolean pendingWork = awaitingExact || (picture == null
                && session != null && requestedPosition >= 0
                && session.isExactFramePending(requestedPosition));
        final boolean sessionFailed = session == null || session.isFailed();
        final long elapsedMs = unavailableSinceMs > 0L
                ? Math.max(0L, nowMs - unavailableSinceMs) : 0L;
        final boolean showUnavailable = PreviewRules.shouldShowUnavailable(
                picture != null, sessionFailed, pendingWork, elapsedMs);

        if (picture != null) {
            final int frameWidth = picture.getWidth();
            final int frameHeight = picture.getHeight();
            if (frameWidth > 0 && frameHeight > 0) {
                final float scale = Math.min((float) width / frameWidth,
                        (float) videoHeight / frameHeight);
                final int drawWidth = (int) (frameWidth * scale);
                final int drawHeight = (int) (frameHeight * scale);
                dstRect.set(
                        (width - drawWidth) / 2f,
                        (videoHeight - drawHeight) / 2f,
                        (width + drawWidth) / 2f,
                        (videoHeight + drawHeight) / 2f);
                bitmapPaint.setAlpha((int) (255f * frameAlpha));
                canvas.drawBitmap(picture, null, dstRect, bitmapPaint);
                bitmapPaint.setAlpha(255);
                if (displayedApprox) {
                    canvas.drawRoundRect(dstRect, radius, radius, scrimPaint);
                }
            }
        }

        if (displayedApprox && picture != null) {
            final String label = LocaleController.getString(R.string.NaxPreviewApproximate);
            final int badgeWidth = (int) Math.ceil(badgeTextPaint.measureText(label))
                    + AndroidUtilities.dp(10);
            final int badgeHeight = AndroidUtilities.dp(18);
            final float right = width - AndroidUtilities.dp(6);
            badgeRect.set(right - badgeWidth, AndroidUtilities.dp(6),
                    right, AndroidUtilities.dp(6) + badgeHeight);
            canvas.drawRoundRect(badgeRect, AndroidUtilities.dp(4), AndroidUtilities.dp(4),
                    badgeBgPaint);
            canvas.drawText(label,
                    badgeRect.left + AndroidUtilities.dp(5),
                    badgeRect.top + AndroidUtilities.dp(13),
                    badgeTextPaint);
        }

        if (picture == null) {
            if (!showUnavailable) {
                // Lightweight waiting state during the initial grace period or
                // while a decode is actively pending; never flashes red/grey failure.
                drawSpinner(canvas, width / 2f, videoHeight / 2f);
            } else {
                final String hint = LocaleController.getString(R.string.NaxPreviewUnavailable);
                final float cx = (width - badgeTextPaint.measureText(hint)) / 2f;
                final float cy = videoHeight / 2f - (badgeTextPaint.ascent() + badgeTextPaint.descent()) / 2f;
                canvas.drawText(hint, Math.max(AndroidUtilities.dp(4), cx), cy, badgeTextPaint);
            }
        } else if (awaitingExact) {
            drawSpinner(canvas, width - AndroidUtilities.dp(16), videoHeight - AndroidUtilities.dp(16));
        }

        if (frameTime != null) {
            canvas.drawText(frameTime, (width - timeWidth) / 2f,
                    height - AndroidUtilities.dp(6), textPaint);
        }
    }

    private void drawSpinner(Canvas canvas, float centerX, float centerY) {
        final float spinnerRadius = AndroidUtilities.dp(8);
        spinnerRect.set(centerX - spinnerRadius, centerY - spinnerRadius,
                centerX + spinnerRadius, centerY + spinnerRadius);
        final int start = (int) ((SystemClock.uptimeMillis() / 4L) % 360L);
        canvas.drawArc(spinnerRect, start, 280, false, spinnerPaint);
        postInvalidateOnAnimation();
    }
}
