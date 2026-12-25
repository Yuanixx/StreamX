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

/**
 * 纯规则：视频播放时让底部进度条常驻（不随操作栏一起隐藏）。
 * 单独抽出来是因为 PhotoViewer 依赖 Android，单测没法直接跑它的显隐分支。
 */
public final class VideoControlsRules {

    private VideoControlsRules() {
    }

    /**
     * 开关打开、当前有可播放媒体，且不是普通 GIF 时才保持进度条可见。
     * GIF 仍按原逻辑随控件隐藏；只有开启「GIF 当视频播放」时才按视频处理。
     */
    public static boolean persistSeekBar(boolean enabled, boolean videoActive, boolean isGif, boolean gifPlayedAsVideo) {
        return enabled && videoActive && (!isGif || gifPlayedAsVideo);
    }

    /** 控件帧的进度：显示控件或启用常驻时都为 1，否则随隐藏动画归 0。 */
    public static float controlFrameProgress(boolean controlsShown, boolean persistSeekBar) {
        return controlsShown || persistSeekBar ? 1f : 0f;
    }

    /** 播放器三点菜单里显示「进度条常驻」开关：仅真实视频（或 GIF 当视频播放）。 */
    public static boolean showPersistentProgressItem(boolean videoActive, boolean isGif, boolean gifPlayedAsVideo) {
        return videoActive && (!isGif || gifPlayedAsVideo);
    }

    /** 三点菜单里的「A-B 循环」独立开关：只看是否视频，不与进度条常驻开关关联。 */
    public static boolean showAbLoopItem(boolean videoActive, boolean isGif, boolean gifPlayedAsVideo) {
        return showPersistentProgressItem(videoActive, isGif, gifPlayedAsVideo);
    }

    /** 底部控制栏上的 A-B 按钮显隐只由 A-B 开关决定，不再跟随进度条常驻开关。 */
    public static boolean abLoopButtonVisible(boolean abLoopSwitchOn) {
        return abLoopSwitchOn;
    }

    /**
     * 底部时间文字（videoPlayerTime）的右边距（dp）。
     * A-B 按钮 GONE 时不能继续给它留位，否则时间文字右边会空出一块（竖屏 48dp）。
     * 横屏有退出全屏按钮（48dp）：A-B 显示时 [fullscreen 48][gap 6][AB 40][gap 8] = 102；
     * A-B 隐藏时 [fullscreen 48][gap 6] = 54。竖屏：A-B 显示时 [AB 40][gap 8] 加原有 12 = 60，隐藏时回到 12。
     */
    public static int timeRightMarginDp(boolean landscape, boolean abButtonVisible) {
        if (landscape) {
            return abButtonVisible ? (48 + 6 + 40 + 8) : (48 + 6);
        }
        return abButtonVisible ? (12 + 40 + 8) : 12;
    }
}
