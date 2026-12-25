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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Plain-JVM regression tests for the preview rules. No JUnit, no Android:
 * compile with javac and run in a few seconds.
 */
public final class PreviewRulesTest {

    private static int passed;

    public static void main(String[] args) throws Exception {
        testShortModeGate();
        testDisplayLimit();
        testDisplayLimitWidening();
        testBufferingGate();
        testClearDragging();
        testProbeReuse();
        testMissingFrameRetry();
        testHoverGrid();
        testExactHoverTarget();
        testUnavailableGate();
        testRangeAssembly();
        testDecodeGateRace();
        testDecodeGateStress();
        testFloodDoesNotDisableSession();
        testFailureCooldownAndExpiry();
        testCooldownBackoff();
        testTailMoovAtWindowEdge();
        testTailMoovNeedsExpansion();
        testTailMoovNeedsPrefix();
        testTailMoovTooLargeAndInvalid();
        testSparseTailDowngrade();
        testPartialCacheKeyTracksGrowth();
        testRemoteMoofKeyframeRejectsOverflowTime();
        System.out.println("PREVIEW RULES: " + passed + " checks passed");
    }

    // ---------------------------------------------------------------- rules

    private static void testShortModeGate() {
        check(!PreviewRules.shouldUseShortMode(false, 0, 5_000L),
                "unknown index must not enter short mode");
        check(PreviewRules.shouldUseShortMode(true, 3, 5_000L),
                "known sparse index on a short video uses short mode");
        check(!PreviewRules.shouldUseShortMode(true, 12, 5_000L),
                "a dozen keyframes already paint the timeline");
        check(!PreviewRules.shouldUseShortMode(true, 3, 0L),
                "unknown duration cannot be short mode");
        check(!PreviewRules.shouldUseShortMode(true, 3, 60_001L),
                "long videos stay on the index path");
        check(PreviewRules.shouldUseShortMode(true, 3, 60_000L),
                "the one-minute boundary is included");
    }

    private static void testDisplayLimit() {
        check(PreviewRules.displayLimitMs(0L) == 1200L, "unknown duration uses 1.2s");
        check(PreviewRules.displayLimitMs(5_000L) == 1200L, "5s video uses 1.2s");
        check(PreviewRules.displayLimitMs(60_000L) == 1200L, "60s uses 1.2s, not 5%");
        check(PreviewRules.displayLimitMs(3_600_000L) == 1200L, "1h video still uses 1.2s");
    }

    private static void testDisplayLimitWidening() {
        check(PreviewRules.displayLimitMs(733_633L, 8_333L) == 1200L,
                "a dense index stays at 1.2s");
        check(PreviewRules.displayLimitMs(733_633L, 100_000L) == 1200L,
                "a 100s GOP never widens the window to tens of seconds");
        check(PreviewRules.displayLimitMs(600_000L, 0L) == 1200L,
                "an unknown gap leaves 1.2s");
        check(PreviewRules.displayLimitMs(0L, 50_000L) == 1200L,
                "an unknown duration still returns 1.2s");
        check(PreviewRules.displayLimitMs(20_000L, 50_000L) == 1200L,
                "a short video never widens to 10% of duration");
    }

    private static void testBufferingGate() {
        check(PreviewRules.decodeWhileBuffering(true, false),
                "the finger's own frame decodes during buffering");
        check(PreviewRules.decodeWhileBuffering(false, true),
                "an empty store still gets one frame during buffering");
        check(!PreviewRules.decodeWhileBuffering(false, false),
                "bulk layers stay paused while playback buffers");
    }

    private static void testClearDragging() {
        check(PreviewRules.keepDraggingOnClear(true, true),
                "a clear while held keeps the drag alive");
        check(!PreviewRules.keepDraggingOnClear(false, true),
                "a late pressed flag cannot revive an ended drag");
        check(!PreviewRules.keepDraggingOnClear(true, false),
                "a clear after release ends the drag");
        check(!PreviewRules.keepDraggingOnClear(false, false),
                "no drag and no press clears normally");
    }

    private static void testProbeReuse() {
        check(!PreviewRules.probeGateAllows(true, true, false),
                "another fetch cannot steal an in-flight probe");
        check(PreviewRules.probeGateAllows(true, true, true),
                "the next block of the same fetch reuses its probe");
        check(PreviewRules.probeGateAllows(false, true, false),
                "without a pending probe there is no gate");
        check(PreviewRules.probeGateAllows(true, false, false),
                "the first block may claim a free probe");
    }

    private static void testMissingFrameRetry() {
        check(PreviewRules.missingFrameRetryDelayMs(1) == 300L,
                "the first retry waits one step");
        check(PreviewRules.missingFrameRetryDelayMs(5) == 1_500L,
                "later retries are capped at 1.5s");
        check(PreviewRules.missingFrameRetryDelayMs(0) == -1L,
                "attempt zero is not a retry");
        check(PreviewRules.missingFrameRetryDelayMs(
                        PreviewRules.MAX_MISSING_FRAME_RETRIES + 1) == -1L,
                "the retry count is bounded");
        long total = 0L;
        for (int attempt = 1; attempt <= PreviewRules.MAX_MISSING_FRAME_RETRIES; attempt++) {
            total += PreviewRules.missingFrameRetryDelayMs(attempt);
        }
        check(total <= 6_000L, "total actual retry wait stays under six seconds");
        check(PreviewRules.dropStaleHover(true, 10_000L, 20_000L),
                "a hover whose finger moved on is dropped");
        check(!PreviewRules.dropStaleHover(true, 10_000L, 10_000L),
                "the current hover is kept");
        check(!PreviewRules.dropStaleHover(false, 10_000L, 20_000L),
                "bulk frames are never dropped as stale hover");
        check(PreviewRules.canClaimProbe(true, false),
                "the first block may claim a probe");
        check(!PreviewRules.canClaimProbe(false, false),
                "a follow-up block without a slot never claims one");
        check(PreviewRules.canClaimProbe(false, true),
                "a follow-up block may reuse its own slot");
        check(PreviewRules.exactEnoughMs(600_000L, 30_000L) == 300L,
                "exact-enough is 300ms even for a 30s GOP");
        check(PreviewRules.exactEnoughMs(733_633L, 100_000L) == 300L,
                "exact-enough never follows a sparse GOP into multi-second error");
        check(PreviewRules.exactEnoughMs(5_000L, 0L) == 300L,
                "short videos share the same 300ms exact-enough window");
    }

    private static void testExactHoverTarget() {
        final long step = PreviewRules.EXACT_HOVER_STEP_MS;
        check(step > 0L && step <= 200L, "hover grid keeps error within ~200ms");
        check(PreviewRules.hoverExactTime(0L, 60_000L) == 0L, "zero stays zero");
        check(PreviewRules.hoverExactTime(-50L, 60_000L) == 0L, "negative clamps to zero");
        check(PreviewRules.hoverExactTime(1000L, 60_000L) == 960L, "1000 snaps to 960");
        check(Math.abs(PreviewRules.hoverExactTime(1000L, 60_000L) - 1000L) <= step / 2L,
                "snapped target is at most half a step from the finger");
        for (long pos = 0L; pos < 60_000L; pos += 37L) {
            final long target = PreviewRules.hoverExactTime(pos, 60_000L);
            check(Math.abs(target - pos) <= step / 2L,
                    "every finger position lands within half a step (" + pos + ")");
        }
        check(PreviewRules.hoverExactTime(59_950L, 60_000L) <= 59_999L,
                "snapped hover never exceeds duration");
        check(PreviewRules.hoverExactTime(59_999L, 0L) == 60_000L,
                "unknown duration only snaps to grid without clamping");
    }

    private static void testUnavailableGate() {
        check(!PreviewRules.shouldShowUnavailable(true, true, false, 100_000L),
                "never show unavailable when a picture is on screen");
        check(PreviewRules.shouldShowUnavailable(false, true, false, 10L),
                "a genuinely dead session with no picture may report unavailable");
        check(!PreviewRules.shouldShowUnavailable(false, false, false, 0L),
                "pressing the seek bar never flashes unavailable at t=0");
        check(!PreviewRules.shouldShowUnavailable(false, false, false,
                        PreviewRules.UNAVAILABLE_GRACE_MS - 1L),
                "still inside the loading grace period");
        check(PreviewRules.shouldShowUnavailable(false, false, false,
                        PreviewRules.UNAVAILABLE_GRACE_MS),
                "grace expired with no pending work and no picture shows unavailable");
        check(!PreviewRules.shouldShowUnavailable(false, false, true,
                        PreviewRules.UNAVAILABLE_GRACE_MS),
                "active decode pending keeps the lightweight loading spinner");
        check(!PreviewRules.shouldShowUnavailable(false, false, true,
                        PreviewRules.UNAVAILABLE_MAX_WAIT_MS - 1L),
                "pending work keeps loading right up to the max wait");
        check(PreviewRules.shouldShowUnavailable(false, false, true,
                        PreviewRules.UNAVAILABLE_MAX_WAIT_MS),
                "a permanently stuck pending task cannot spin the bubble forever");
    }

    private static void testHoverGrid() {
        check(PreviewRules.hoverTime(1_120L, false, 750L) == 1120L,
                "an index keeps the exact finger position");
        check(PreviewRules.hoverTime(1_120L, true, 750L) == 750L,
                "no index snaps down to the grid");
        check(PreviewRules.hoverTime(1_500L, true, 750L) == 1500L,
                "the midpoint rounds up");
        check(PreviewRules.hoverTime(-5L, true, 750L) == 0L,
                "negative positions clamp to zero");
    }

    private static void testRangeAssembly() {
        check(!PreviewRules.rangeComplete(10, 20), "half a range is not complete");
        check(!PreviewRules.rangeComplete(0, 1), "no bytes is not complete");
        check(PreviewRules.rangeComplete(20, 20), "exactly full is complete");
        check(PreviewRules.rangeComplete(21, 20), "over-fill still counts");
        check(!PreviewRules.rangeComplete(20, 0), "an empty want is not success");
    }

    // ---------------------------------------------------------------- gate

    private static void testDecodeGateRace() {
        final boolean[] cancelled = {false};
        final DecodeGate gate = new DecodeGate();
        check(gate.begin(() -> cancelled[0] = false), "first begin opens the gate");
        gate.stop(() -> cancelled[0] = true);
        check(cancelled[0], "stop delivers the cancel");
        check(!gate.begin(() -> cancelled[0] = false),
                "begin after stop must fail");
        check(cancelled[0], "a refused begin must not erase the cancel");
        check(gate.isStopped(), "the gate stays closed");
    }

    private static void testDecodeGateStress() throws Exception {
        for (int i = 0; i < 500; i++) {
            final DecodeGate gate = new DecodeGate();
            final AtomicBoolean cancelled = new AtomicBoolean(false);
            final CyclicBarrier barrier = new CyclicBarrier(2);
            final CountDownLatch done = new CountDownLatch(2);
            final Thread decoder = new Thread(() -> {
                try {
                    barrier.await();
                    gate.begin(() -> cancelled.set(false));
                } catch (Throwable ignore) {
                } finally {
                    done.countDown();
                }
            });
            final Thread stopper = new Thread(() -> {
                try {
                    barrier.await();
                    gate.stop(() -> cancelled.set(true));
                } catch (Throwable ignore) {
                } finally {
                    done.countDown();
                }
            });
            decoder.start();
            stopper.start();
            done.await();
            check(cancelled.get(), "stop wins every interleaving (iteration " + i + ")");
        }
    }

    // ---------------------------------------------------------- failure rules

    private static void testFloodDoesNotDisableSession() {
        final RemoteFailureTracker tracker = new RemoteFailureTracker();
        for (int i = 0; i < 10; i++) {
            check(!tracker.onOutcome(RemoteFailureTracker.Outcome.FLOOD, 1_000L + i),
                    "a server flood never starts the session cooldown");
        }
        check(!tracker.isCoolingDown(2_000L), "flood leaves the session usable");
        check(tracker.disabledUntilMs() == 0L, "flood does not set remoteDisabled");
        check(tracker.failures() == 0, "flood is not a plain failure");
        check(tracker.floodWaits() == 10, "floods are counted for the summary");

        check(!tracker.onOutcome(RemoteFailureTracker.Outcome.LOCAL_COOLDOWN, 3_000L),
                "a local cooldown is not a failure");
        check(!tracker.onOutcome(RemoteFailureTracker.Outcome.CANCELLED, 4_000L),
                "a cancelled request is not a failure");
        check(tracker.disabledUntilMs() == 0L, "neither disables the session");
        check(!tracker.probePending(), "neither asks for a recovery probe");
    }

    private static void testFailureCooldownAndExpiry() {
        final RemoteFailureTracker tracker = new RemoteFailureTracker();
        check(!tracker.onOutcome(RemoteFailureTracker.Outcome.REAL_FAILURE, 1_000L),
                "one failure is not enough");
        check(!tracker.onOutcome(RemoteFailureTracker.Outcome.REAL_FAILURE, 2_000L),
                "two failures are not enough");
        check(tracker.onOutcome(RemoteFailureTracker.Outcome.REAL_FAILURE, 3_000L),
                "the third failure starts a cooldown");
        check(tracker.disabledUntilMs() == 33_000L, "the first cooldown is 30s");
        check(tracker.isCoolingDown(32_999L), "the cooldown is still running");
        check(!tracker.isCoolingDown(33_000L), "the cooldown expires on time");
        check(tracker.consumeExpired(), "the expiry is reported once");
        check(!tracker.consumeExpired(), "the expiry is not repeated");
        check(tracker.probePending(), "the next request is a recovery probe");

        // A probe failure parks again immediately.
        check(tracker.onOutcome(RemoteFailureTracker.Outcome.REAL_FAILURE, 40_000L),
                "a failed probe starts the next cooldown");
        check(tracker.disabledUntilMs() == 100_000L, "the second cooldown is 60s");

        check(!tracker.onOutcome(RemoteFailureTracker.Outcome.SUCCESS, 110_000L),
                "success never starts a cooldown");
        check(!tracker.probePending(), "success confirms the probe");
        check(tracker.streak() == 0, "success clears the backoff streak");
        check(tracker.failures() == 0, "success clears the failure count");
    }

    private static void testCooldownBackoff() {
        check(RemoteFailureTracker.cooldownMsForStreak(0) == 30_000L, "30s");
        check(RemoteFailureTracker.cooldownMsForStreak(1) == 60_000L, "60s");
        check(RemoteFailureTracker.cooldownMsForStreak(2) == 120_000L, "120s");
        check(RemoteFailureTracker.cooldownMsForStreak(3) == 240_000L, "240s");
        check(RemoteFailureTracker.cooldownMsForStreak(4) == 300_000L, "capped at 300s");
        check(RemoteFailureTracker.cooldownMsForStreak(99) == 300_000L, "always capped");
    }

    // ------------------------------------------------------------- tail moov

    private static final int BLOCK = 1024;
    private static final int FILE_SIZE = 100_000;

    private static void testTailMoovAtWindowEdge() {
        // The atom starts exactly at the first byte of the two-block window.
        final int moovOffset = FILE_SIZE - 2 * BLOCK;
        final int moovSize = 2 * BLOCK;
        final byte[] file = buildFile(FILE_SIZE, moovOffset, moovSize);
        final int dataStart = (int) TailMoovLocator.windowStart(FILE_SIZE, 2, BLOCK);
        final byte[] tail = slice(file, dataStart, FILE_SIZE - dataStart);
        final TailMoovLocator.Analysis result = TailMoovLocator.analyze(
                tail, dataStart, FILE_SIZE, BLOCK);
        check(result.kind == TailMoovLocator.Kind.COMPLETE,
                "an atom exactly at the window edge is complete");
        check(result.moovOffset == moovOffset, "the atom offset is reported");
        check(result.moovSize == moovSize, "the atom size is reported");
        check(result.moov != null && result.moov.length == moovSize,
                "the atom bytes are returned");
    }

    private static void testTailMoovNeedsExpansion() {
        // The atom starts one byte before the two-block window: the first read
        // cannot see the "moov" tag, so the probe must move one window back.
        final int moovOffset = FILE_SIZE - 2 * BLOCK - 1;
        final int moovSize = 2 * BLOCK + 1;
        final byte[] file = buildFile(FILE_SIZE, moovOffset, moovSize);
        final int firstStart = (int) TailMoovLocator.windowStart(FILE_SIZE, 2, BLOCK);
        final byte[] first = slice(file, firstStart, FILE_SIZE - firstStart);
        final TailMoovLocator.Analysis missing = TailMoovLocator.analyze(
                first, firstStart, FILE_SIZE, BLOCK);
        check(missing.kind == TailMoovLocator.Kind.NOT_FOUND,
                "the first window misses an atom that starts before it");

        final int secondStart = (int) TailMoovLocator.windowStart(FILE_SIZE, 4, BLOCK);
        final byte[] second = slice(file, secondStart, firstStart - secondStart);
        final byte[] combined = TailMoovLocator.combine(second, first);
        final TailMoovLocator.Analysis result = TailMoovLocator.analyze(
                combined, secondStart, FILE_SIZE, BLOCK);
        check(result.kind == TailMoovLocator.Kind.COMPLETE,
                "expanding one window back finds the atom");
        check(result.moovOffset == moovOffset, "the expanded window keeps the offset");

        check(TailMoovLocator.windowStart(FILE_SIZE, 2, BLOCK)
                        + 2L * BLOCK == FILE_SIZE,
                "a window always ends at the declared size");
    }

    private static void testTailMoovNeedsPrefix() {
        // A truncated read: the header is here but the atom continues past the
        // bytes. The caller must fetch exactly the missing prefix.
        final int declared = 4_000;
        final int moovSize = 2_000;
        final byte[] file = buildFile(declared, 0, moovSize);
        final byte[] head = slice(file, 0, 1_000);
        final TailMoovLocator.Analysis result = TailMoovLocator.analyze(
                head, 0L, declared, BLOCK);
        check(result.kind == TailMoovLocator.Kind.NEED_PREFIX,
                "a cut atom asks for its missing prefix");
        check(result.missingOffset == 1_000L, "the prefix starts after the read");
        check(result.missingLength == 1_000, "the prefix is exactly the rest");
        check(result.moovOffset == 0L, "the atom offset is still known");
        check(result.moovSize == moovSize, "the atom size is still known");

        final byte[] prefix = slice(file, 1_000, 1_000);
        final byte[] combined = TailMoovLocator.combine(head, prefix);
        final TailMoovLocator.Analysis done = TailMoovLocator.analyze(
                combined, 0L, declared, BLOCK);
        check(done.kind == TailMoovLocator.Kind.COMPLETE,
                "the stitched atom is complete");
        check(done.moov.length == moovSize, "the stitched atom has the right length");
    }

    private static void testTailMoovTooLargeAndInvalid() {
        // Nine blocks worth of atom: one more than the probe budget.
        final int tooLarge = 9 * BLOCK;
        final byte[] big = new byte[16];
        writeU32(big, 0, tooLarge);
        writeTag(big, 4);
        final TailMoovLocator.Analysis large = TailMoovLocator.analyze(
                big, 0L, tooLarge, BLOCK);
        check(large.kind == TailMoovLocator.Kind.TOO_LARGE,
                "an atom over eight blocks is refused");

        final byte[] noise = new byte[64];
        for (int i = 0; i < noise.length; i++) {
            noise[i] = (byte) (i * 7);
        }
        check(TailMoovLocator.analyze(noise, 0L, 64L, BLOCK).kind
                        == TailMoovLocator.Kind.NOT_FOUND,
                "an atom that is not there is not an error");
        check(TailMoovLocator.analyze(new byte[8], 0L, 8L, BLOCK).kind
                        == TailMoovLocator.Kind.NOT_FOUND,
                "a too-short read is not an error");

        final byte[] broken = new byte[16];
        writeU32(broken, 0, 8); // below the minimum atom size
        writeTag(broken, 4);
        check(TailMoovLocator.analyze(broken, 0L, 16L, BLOCK).kind
                        == TailMoovLocator.Kind.INVALID,
                "a non-credible atom size is rejected");

        check(TailMoovLocator.blocksForRange(1L, 10L, 8) == 2,
                "the block calculation counts the alignment");
        check(TailMoovLocator.blocksForRange(8L, 8L, 8) == 1,
                "an aligned exact block is one block");
        check(TailMoovLocator.blocksForRange(0L, 9L, 8) == 2,
                "a range past the block edge touches two blocks");
    }

    private static void testSparseTailDowngrade() {
        final long maxTail = org.telegram.messenger.FragmentIndexRules.MAX_TAIL_BYTES;
        // A genuinely complete file: box chain ends at the declared size, no downgrade.
        check(!PreviewRules.shouldTreatAsPartial(1000L, 1000L, 1000L, maxTail),
                "a file whose boxes reach EOF is complete");
        // A complete file with the usual small trailing padding is still complete.
        check(!PreviewRules.shouldTreatAsPartial(1000L, 1000L, 980L, maxTail),
                "small trailing bytes are tolerated");
        // The 44:22 case: file length == docSize (pre-allocated) but box chain ends at 24%,
        // leaving a huge zero tail. Must be downgraded to partial, not rejected as complete.
        check(PreviewRules.shouldTreatAsPartial(326398043L, 326398043L, 79168189L, maxTail),
                "a pre-allocated sparse temp with a huge zero tail is partial");
        // A growing prefix whose boxes reach its own length is genuinely partial already
        // (complete=false is decided by len<docSize before this rule runs); no re-flag needed.
        check(!PreviewRules.shouldTreatAsPartial(79168189L, 326398043L, 79168189L, maxTail),
                "a prefix with a clean tail needs no downgrade");
        // Invalid / inconsistent inputs degrade to partial conservatively.
        check(PreviewRules.shouldTreatAsPartial(1000L, 1000L, 1200L, maxTail),
                "validEnd beyond length is inconsistent -> partial");
        check(PreviewRules.shouldTreatAsPartial(1000L, 1000L, -1L, maxTail),
                "unknown validEnd -> partial");
        // No assertion for the len<docSize case: docSize is not used by this rule (see
        // FragmentIndexRules javadoc). The growing-prefix decision is made by `complete` in
        // FragmentIndexBuilder.build(), which this pure function does not see.
    }

    private static void testPartialCacheKeyTracksGrowth() {
        // Reproduces C1: a pre-allocated temp keeps len == docSize while its real content grows
        // (allocated blocks increase). The PARTIAL cache key must change with the allocated count
        // so a grown file cannot reuse the stale prefix index built at an earlier stage.
        String k1 = org.telegram.messenger.FragmentIndexRules.partialCacheKey(123L, 326398043L, 326398043L, 40_000_000L);
        String k2 = org.telegram.messenger.FragmentIndexRules.partialCacheKey(123L, 326398043L, 326398043L, 80_000_000L);
        check(!k1.equals(k2), "allocated-byte growth must invalidate the partial cache key");
        // Same content -> same key (stability): a re-open of the identical prefix reuses the index.
        String k1again = org.telegram.messenger.FragmentIndexRules.partialCacheKey(123L, 326398043L, 326398043L, 40_000_000L);
        check(k1.equals(k1again), "an unchanged prefix keeps the same partial cache key");
        // Different documents must never collide.
        String otherDoc = org.telegram.messenger.FragmentIndexRules.partialCacheKey(124L, 326398043L, 326398043L, 40_000_000L);
        check(!k1.equals(otherDoc), "different docIds produce different keys");
    }

    // ------------------------------------------------------------- fixtures

    private static byte[] buildFile(int size, int moovOffset, int moovSize) {
        final byte[] file = new byte[size];
        writeU32(file, moovOffset, moovSize);
        writeTag(file, moovOffset + 4);
        // A few filler bytes so a misread size is visible.
        for (int i = moovOffset + 8; i < Math.min(size, moovOffset + 64); i++) {
            file[i] = (byte) 0x5a;
        }
        return file;
    }

    private static void writeU32(byte[] data, int offset, long value) {
        data[offset] = (byte) (value >>> 24);
        data[offset + 1] = (byte) (value >>> 16);
        data[offset + 2] = (byte) (value >>> 8);
        data[offset + 3] = (byte) value;
    }

    private static void writeTag(byte[] data, int offset) {
        data[offset] = 'm';
        data[offset + 1] = 'o';
        data[offset + 2] = 'o';
        data[offset + 3] = 'v';
    }

    private static byte[] slice(byte[] source, int offset, int length) {
        final byte[] out = new byte[length];
        System.arraycopy(source, offset, out, 0, length);
        return out;
    }

    private static void testRemoteMoofKeyframeRejectsOverflowTime() {
        final RemoteMoofScanner.Traf base = new RemoteMoofScanner.Traf();
        base.decodeTime = 45_000L;
        base.firstSampleSize = 1024;
        base.hasDataOffset = true;
        base.baseDataOffset = 100_000L;
        base.dataOffset = 0L;

        org.telegram.ui.Components.MoovKeyframeParser.Keyframe normal =
                RemoteMoofScanner.buildKeyframe(base, 90_000L, 1_000L, 10_000_000L, 90_000L);
        check(normal != null && normal.timeMs == 500L && normal.timeUs == 500_000L
                        && normal.offset == 100_000L,
                "normal tfdt builds a keyframe with exact ms/us time");

        final RemoteMoofScanner.Traf negative = copyTraf(base);
        negative.decodeTime = -1L;
        check(RemoteMoofScanner.buildKeyframe(negative, 90_000L, 1_000L, 10_000_000L, 90_000L) == null,
                "negative tfdt is rejected");

        // Long.MAX_VALUE 非负，但乘 1000 / 乘 1_000_000 后溢出成 -1000 / -1000000（负时间！），
        // 若不查乘法溢出，它会以负时间进入索引最前面。
        final RemoteMoofScanner.Traf wrapsNegative = copyTraf(base);
        wrapsNegative.decodeTime = Long.MAX_VALUE;
        check(RemoteMoofScanner.buildKeyframe(wrapsNegative, 90_000L, 1_000L, 10_000_000L, 90_000L) == null,
                "huge non-negative tfdt that overflows to negative time must be rejected");

        // 乘 1_000_000 溢出后 mod 2^64 绕回小正数（约 0.26 秒），不能当成片头合法关键帧。
        final RemoteMoofScanner.Traf wrapsPositive = copyTraf(base);
        wrapsPositive.decodeTime = 18_446_744_073_720L;
        check(RemoteMoofScanner.buildKeyframe(wrapsPositive, 90_000L, 1_000L, 10_000_000L, 90_000L) == null,
                "tfdt whose product wraps to a small positive time must also be rejected");

        final RemoteMoofScanner.Traf baseOffsetOverflow = copyTraf(base);
        baseOffsetOverflow.baseDataOffset = Long.MAX_VALUE - 5L;
        baseOffsetOverflow.dataOffset = 10L;
        check(RemoteMoofScanner.buildKeyframe(baseOffsetOverflow, 90_000L, 1_000L, 10_000_000L, 90_000L) == null,
                "base_data_offset + data_offset overflow is rejected");
    }

    private static RemoteMoofScanner.Traf copyTraf(RemoteMoofScanner.Traf src) {
        final RemoteMoofScanner.Traf out = new RemoteMoofScanner.Traf();
        out.trackId = src.trackId;
        out.hasTfhd = src.hasTfhd;
        out.hasTfdt = src.hasTfdt;
        out.hasTrun = src.hasTrun;
        out.baseDataOffset = src.baseDataOffset;
        out.decodeTime = src.decodeTime;
        out.defaultSampleSize = src.defaultSampleSize;
        out.dataOffset = src.dataOffset;
        out.hasDataOffset = src.hasDataOffset;
        out.firstSampleSize = src.firstSampleSize;
        out.firstSampleFlags = src.firstSampleFlags;
        out.hasFirstSampleFlags = src.hasFirstSampleFlags;
        return out;
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError("FAILED: " + message);
        }
        passed++;
    }
}
