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

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        passed++;
    }
}
