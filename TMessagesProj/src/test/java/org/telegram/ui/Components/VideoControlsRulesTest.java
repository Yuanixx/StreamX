/*
 * Copyright (C) 2026 NagramX Team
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

/** Plain-JVM tests for the "keep video progress bar visible" decision rules. */
public final class VideoControlsRulesTest {

    private static int passed;

    public static void main(String[] args) {
        testPersistOnlyWhenEnabledOnActiveVideo();
        testPersistSkipsGifUnlessPlayedAsVideo();
        testControlFrameProgressKeepsSeekBarWhenPersisting();
        testPlayerMenuItemsForVideoOnly();
        testAbLoopSwitchDecoupledFromPersistentProgress();
        testTimeRightMarginFollowsAbButtonVisibility();
        testProgressBarAlphaConstantsAndClamp();
        testProgressBarAlphaScaleAndMapping();
        testProgressBarAlphaRoundTripAndVisibility();
        testProgressBarAlphaPersistenceGating();
        testVideoFitHeightAndLandscape4kBug();
        System.out.println("VIDEO CONTROLS RULES: " + passed + " checks passed");
    }

    private static void testPersistOnlyWhenEnabledOnActiveVideo() {
        check(VideoControlsRules.persistSeekBar(true, true, false, false),
                "enabled + active video keeps the progress bar");
        check(!VideoControlsRules.persistSeekBar(false, true, false, false),
                "disabled setting leaves auto-hide untouched");
        check(!VideoControlsRules.persistSeekBar(true, false, false, false),
                "no active video must not keep a stray seek bar");
        check(!VideoControlsRules.persistSeekBar(false, false, false, false),
                "disabled + inactive is off");
    }

    private static void testPersistSkipsGifUnlessPlayedAsVideo() {
        check(!VideoControlsRules.persistSeekBar(true, true, true, false),
                "GIF keeps the original auto-hide behaviour even with the setting on");
        check(VideoControlsRules.persistSeekBar(true, true, true, true),
                "GIF played as video counts as video when that option is on");
        check(!VideoControlsRules.persistSeekBar(false, true, true, true),
                "GIF played as video still obeys the persistent progress switch");
    }

    private static void testControlFrameProgressKeepsSeekBarWhenPersisting() {
        check(VideoControlsRules.controlFrameProgress(true, false) == 1f,
                "shown controls animate to progress 1");
        check(VideoControlsRules.controlFrameProgress(false, false) == 0f,
                "hidden controls animate to progress 0 without the setting");
        check(VideoControlsRules.controlFrameProgress(false, true) == 1f,
                "persistent seek bar stays at progress 1 while chrome hides");
        check(VideoControlsRules.controlFrameProgress(true, true) == 1f,
                "shown controls stay at progress 1 with the setting");
    }

    private static void testPlayerMenuItemsForVideoOnly() {
        check(VideoControlsRules.showPersistentProgressItem(true, false, false),
                "persistent progress switch shows for a real video");
        check(!VideoControlsRules.showPersistentProgressItem(false, false, false),
                "persistent progress switch is hidden outside playback");
        check(!VideoControlsRules.showPersistentProgressItem(true, true, false),
                "plain GIF does not get the persistent progress switch");
        check(VideoControlsRules.showPersistentProgressItem(true, true, true),
                "GIF played as video gets the switch");
        check(VideoControlsRules.showAbLoopItem(true, false, false),
                "A-B loop switch shows for a real video");
        check(!VideoControlsRules.showAbLoopItem(false, false, false),
                "A-B loop switch is hidden when there is no playable video");
        check(!VideoControlsRules.showAbLoopItem(true, true, false),
                "plain GIF does not get the A-B loop switch");
        check(VideoControlsRules.showAbLoopItem(true, true, true),
                "GIF played as video gets the A-B loop switch");
    }

    private static void testAbLoopSwitchDecoupledFromPersistentProgress() {
        // 常驻开着或关着，都不影响 A-B 菜单开关是否出现。
        for (boolean persistentOn : new boolean[]{false, true}) {
            VideoControlsRules.persistSeekBar(persistentOn, true, false, false);
            check(VideoControlsRules.showAbLoopItem(true, false, false),
                    "A-B loop switch visibility must not depend on persistent progress");
        }
        // 底部 A-B 图标按钮显隐只看 A-B 开关本身，与常驻开关无关。
        check(!VideoControlsRules.abLoopButtonVisible(false),
                "bottom A-B button stays hidden while A-B switch is off");
        check(VideoControlsRules.abLoopButtonVisible(true),
                "bottom A-B button is shown while A-B switch is on");
    }

    private static void testTimeRightMarginFollowsAbButtonVisibility() {
        check(VideoControlsRules.timeRightMarginDp(true, true) == 102,
                "landscape with A-B button reserves fullscreen + AB + gaps");
        check(VideoControlsRules.timeRightMarginDp(true, false) == 54,
                "landscape without A-B button leaves only fullscreen + gap, no 48dp hole");
        check(VideoControlsRules.timeRightMarginDp(false, true) == 60,
                "portrait with A-B button reserves right margin + AB + gap");
        check(VideoControlsRules.timeRightMarginDp(false, false) == 12,
                "portrait without A-B button restores the stock 12dp right margin");
    }

    private static void testProgressBarAlphaConstantsAndClamp() {
        check(VideoControlsRules.PROGRESS_BAR_ALPHA_MIN == 20, "alpha lower bound is 20%");
        check(VideoControlsRules.PROGRESS_BAR_ALPHA_MAX == 100, "alpha upper bound is 100%");
        check(VideoControlsRules.PROGRESS_BAR_ALPHA_DEFAULT == 100, "alpha default is 100%");
        check(VideoControlsRules.clampProgressBarAlphaPercent(100) == 100, "100 stays 100");
        check(VideoControlsRules.clampProgressBarAlphaPercent(55) == 55, "in-range percent unchanged");
        check(VideoControlsRules.clampProgressBarAlphaPercent(20) == 20, "minimum boundary stays 20");
        check(VideoControlsRules.clampProgressBarAlphaPercent(19) == 20, "below minimum clamps to 20");
        check(VideoControlsRules.clampProgressBarAlphaPercent(0) == 20,
                "zero clamps to MIN 20 (documented rule, not silent reset to default)");
        check(VideoControlsRules.clampProgressBarAlphaPercent(-50) == 20, "negative clamps to 20");
        check(VideoControlsRules.clampProgressBarAlphaPercent(101) == 100, "above maximum clamps to 100");
    }

    private static void testProgressBarAlphaScaleAndMapping() {
        check(VideoControlsRules.progressBarAlphaScale(100) == 1f, "100% maps to scale 1.0");
        check(Math.abs(VideoControlsRules.progressBarAlphaScale(20) - 0.2f) < 1e-6f, "20% maps to scale 0.2");
        check(Math.abs(VideoControlsRules.progressBarAlphaScale(50) - 0.5f) < 1e-6f, "50% maps to scale 0.5");
        check(VideoControlsRules.progressBarAlphaScale(0) == 0.2f, "out-of-range percent scales from clamped value");

        check(VideoControlsRules.progressBarAlphaPercentFromProgress(0f) == 20, "progress 0 -> MIN 20");
        check(VideoControlsRules.progressBarAlphaPercentFromProgress(1f) == 100, "progress 1 -> 100");
        check(VideoControlsRules.progressBarAlphaPercentFromProgress(0.5f) == 60, "progress 0.5 -> 60 (20 + 80/2)");
        check(VideoControlsRules.progressBarAlphaPercentFromProgress(0.25f) == 40, "progress 0.25 -> 40");
        check(VideoControlsRules.progressBarAlphaPercentFromProgress(-0.5f) == 20, "negative progress clamps to MIN");
        check(VideoControlsRules.progressBarAlphaPercentFromProgress(2f) == 100, "progress > 1 clamps to 100");
        check(VideoControlsRules.progressBarAlphaPercentFromProgress(Float.NaN) == 20, "NaN progress safely maps to MIN");

        check(VideoControlsRules.progressBarSliderProgress(20) == 0f, "20% -> slider progress 0");
        check(VideoControlsRules.progressBarSliderProgress(100) == 1f, "100% -> slider progress 1");
        check(Math.abs(VideoControlsRules.progressBarSliderProgress(60) - 0.5f) < 1e-6f, "60% -> slider progress 0.5");
        check(VideoControlsRules.progressBarSliderProgress(0) == 0f, "out-of-range percent clamps before mapping");
    }

    private static void testProgressBarAlphaRoundTripAndVisibility() {
        for (int percent = VideoControlsRules.PROGRESS_BAR_ALPHA_MIN; percent <= VideoControlsRules.PROGRESS_BAR_ALPHA_MAX; percent++) {
            float slider = VideoControlsRules.progressBarSliderProgress(percent);
            check(slider >= 0f && slider <= 1f, "slider progress stays within 0..1 for " + percent);
            check(VideoControlsRules.progressBarAlphaPercentFromProgress(slider) == percent,
                    "slider round trip is lossless for " + percent);
            check(VideoControlsRules.progressBarAlphaScale(percent) >= 0.2f && VideoControlsRules.progressBarAlphaScale(percent) <= 1f,
                    "paint alpha scale stays in 0.2..1.0 for " + percent);
        }
        check(VideoControlsRules.showProgressBarAlphaItem(true, false, false), "alpha row shows for real video");
        check(!VideoControlsRules.showProgressBarAlphaItem(false, false, false), "alpha row hidden without active video");
        check(!VideoControlsRules.showProgressBarAlphaItem(true, true, false), "alpha row hidden for plain GIF");
        check(VideoControlsRules.showProgressBarAlphaItem(true, true, true), "alpha row shows for GIF played as video");
    }

    private static void testProgressBarAlphaPersistenceGating() {
        check(VideoControlsRules.shouldUpdateProgressAlphaLive(true, false),
                "user drag updates alpha live");
        check(!VideoControlsRules.shouldUpdateProgressAlphaLive(false, false),
                "programmatic sync does not trigger live updates");
        check(!VideoControlsRules.shouldUpdateProgressAlphaLive(true, true),
                "updating guard suppresses echo updates");
        check(!VideoControlsRules.shouldPersistProgressAlpha(60, 60),
                "unchanged final percent does not rewrite config");
        check(VideoControlsRules.shouldPersistProgressAlpha(61, 60),
                "changed final percent persists once on release");
    }

    private static void testVideoFitHeightAndLandscape4kBug() {
        check(VideoControlsRules.videoFitHeight(2480, 2274) == 2274,
                "portrait visible container height wins over inflated height");
        check(VideoControlsRules.videoFitHeight(1238, 1032) == 1032,
                "landscape visible container height wins over inflated height");
        check(VideoControlsRules.videoFitHeight(1238, 0) == 1238,
                "zero measured height falls back to container height");
        check(VideoControlsRules.videoFitHeight(1238, -5) == 1238,
                "negative measured height falls back to container height");
        check(VideoControlsRules.videoFitHeight(1000, 1200) == 1000,
                "measured height larger than container height keeps the smaller bound");

        // 4K 16:9 (3840x2160) in landscape 2400x1080 phone, bottom inset leaves 1032 visible px.
        int visibleH = 1032;
        int measuredW = 2400;
        float aspect = 3840f / 2160f;
        int frameH = visibleH; // AspectRatioFrameLayout FIT with heightSpec=getMeasuredHeight()
        int frameW = (int) (frameH * aspect);
        int fitH = VideoControlsRules.videoFitHeight(1238, visibleH);
        float fitScale = Math.min(measuredW / (float) frameW, fitH / (float) frameH);
        int drawnH = (int) (frameH * fitScale);
        check(drawnH <= visibleH, "4K landscape video fits inside visible container height");
        check(Math.abs(drawnH - visibleH) <= 1, "4K landscape video fills visible height without zoom");
        // Old inflated container height (includes nav/status bars) overshoots the screen.
        float oldScale = Math.min(measuredW / (float) frameW, 1238 / (float) frameH);
        int oldDrawnH = (int) (frameH * oldScale);
        check(oldDrawnH > visibleH && oldDrawnH == 1238,
                "regression guard: inflated height overshoots bottom captions by 206px");
        // Verifies UI height equals visible height with fit height rule.
        check(VideoControlsRules.videoFitHeight(1238, visibleH) == visibleH,
                "fit height matches visible container");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        passed++;
    }
}
