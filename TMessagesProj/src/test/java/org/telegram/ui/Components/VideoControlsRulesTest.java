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
        testControlFrameProgressKeepsSeekBarWhenPersisting();
        System.out.println("VIDEO CONTROLS RULES: " + passed + " checks passed");
    }

    private static void testPersistOnlyWhenEnabledOnActiveVideo() {
        check(VideoControlsRules.persistSeekBar(true, true),
                "enabled + active video keeps the progress bar");
        check(!VideoControlsRules.persistSeekBar(false, true),
                "disabled setting leaves auto-hide untouched");
        check(!VideoControlsRules.persistSeekBar(true, false),
                "no active video must not keep a stray seek bar");
        check(!VideoControlsRules.persistSeekBar(false, false),
                "disabled + inactive is off");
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

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
        passed++;
    }
}
