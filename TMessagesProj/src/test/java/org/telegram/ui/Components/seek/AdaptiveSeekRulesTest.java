package org.telegram.ui.Components.seek;

/** Plain-JVM regression tests for the adaptive seek map decisions. */
public final class AdaptiveSeekRulesTest {

    private static int passed;

    public static void main(String[] args) {
        testZeroClampIsRejectedForDistantTarget();
        testZeroIsAcceptedNearStart();
        testPointAfterTargetIsRejected();
        testNegativePositionIsRejected();
        testKeyframeBeforeTargetIsAccepted();
        testNeedsAnchorOnlyWhenNothingCovers();
        testAnchorNeverOvershoots();
        testAnchorFallsBackToEarliestKnownPoint();
        System.out.println("ADAPTIVE SEEK RULES: " + passed + " checks passed");
    }

    /**
     * 这是“拖到 27% 却跳回开头”的那个签名：目标离 0 很远，MFRA 却解析成 0。
     */
    private static void testZeroClampIsRejectedForDistantTarget() {
        check(!AdaptiveSeekRules.nativePointAnswersTarget(
                        120_000_000L, 0L, 48L),
                "a 120s target resolved to time 0 is treated as no answer");
    }

    private static void testZeroIsAcceptedNearStart() {
        check(AdaptiveSeekRules.nativePointAnswersTarget(1_000_000L, 0L, 48L),
                "a target inside the guard window may legitimately resolve to 0");
    }

    private static void testPointAfterTargetIsRejected() {
        check(!AdaptiveSeekRules.nativePointAnswersTarget(
                        30_000_000L, 42_000_000L, 900_000L),
                "a seek point after the target would skip content");
    }

    private static void testNegativePositionIsRejected() {
        check(!AdaptiveSeekRules.nativePointAnswersTarget(
                        30_000_000L, 29_000_000L, -1L),
                "a negative byte position is not a usable answer");
    }

    private static void testKeyframeBeforeTargetIsAccepted() {
        check(AdaptiveSeekRules.nativePointAnswersTarget(
                        30_000_000L, 28_500_000L, 780_000L),
                "the preceding keyframe answers the target without overshooting");
    }

    private static void testNeedsAnchorOnlyWhenNothingCovers() {
        check(AdaptiveSeekRules.needsAnchor(false, false, false),
                "no source at all needs the anchor fallback");
        check(!AdaptiveSeekRules.needsAnchor(true, false, false),
                "a usable native answer does not need the anchor");
        check(!AdaptiveSeekRules.needsAnchor(false, true, false),
                "a local coverage does not need the anchor");
        check(!AdaptiveSeekRules.needsAnchor(false, false, true),
                "a remote coverage does not need the anchor");
    }

    private static void testAnchorNeverOvershoots() {
        check(AdaptiveSeekRules.anchorTimeUs(50_000_000L, 0L, 90_000_000L) == 50_000_000L,
                "anchor stays at the target when the target is inside the known range");
        check(AdaptiveSeekRules.anchorTimeUs(120_000_000L, 0L, 90_000_000L) == 90_000_000L,
                "anchor clamps to the last known point instead of overshooting");
    }

    private static void testAnchorFallsBackToEarliestKnownPoint() {
        check(AdaptiveSeekRules.anchorTimeUs(1_000_000L, 5_000_000L, 90_000_000L)
                        == 5_000_000L,
                "a target before every known point falls back to the earliest point");
        check(AdaptiveSeekRules.anchorTimeUs(1_000_000L, -1L, -1L) == -1L,
                "no known point yields no anchor");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        passed++;
    }
}
