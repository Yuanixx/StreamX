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

    /** 进度条透明度下限（%）：防止拖到 0 后常驻进度条彻底看不见。 */
    public static final int PROGRESS_BAR_ALPHA_MIN = 20;
    /** 进度条透明度上限（%）。 */
    public static final int PROGRESS_BAR_ALPHA_MAX = 100;
    /** 进度条透明度默认值（%）。 */
    public static final int PROGRESS_BAR_ALPHA_DEFAULT = 100;

    /** 三点菜单里的进度条透明度滑条显隐：与「进度条常驻」开关一致，但不强制开关已打开，方便提前调好。 */
    public static boolean showProgressBarAlphaItem(boolean videoActive, boolean isGif, boolean gifPlayedAsVideo) {
        return showPersistentProgressItem(videoActive, isGif, gifPlayedAsVideo);
    }

    /**
     * 把百分比夹在 [20, 100]。
     * 注意：持久化默认值为 100，正常读取不会是 0；若外部传入 0 或负数（越界/脏数据），
     * 统一夹到下限 PROGRESS_BAR_ALPHA_MIN（20），而不是静默恢复 100，保证映射单调可预期。
     */
    public static int clampProgressBarAlphaPercent(int percent) {
        return Math.max(PROGRESS_BAR_ALPHA_MIN, Math.min(PROGRESS_BAR_ALPHA_MAX, percent));
    }

    /** 百分比转 Paint alpha 缩放系数（[0.2f, 1.0f]）。 */
    public static float progressBarAlphaScale(int percent) {
        return clampProgressBarAlphaPercent(percent) / 100f;
    }

    /** 滑条进度 0..1 映射为百分比 [MIN, MAX]（四舍五入；NaN 与越界按端点处理）。 */
    public static int progressBarAlphaPercentFromProgress(float progress) {
        float p = Float.isNaN(progress) ? 0f : Math.max(0f, Math.min(1f, progress));
        return PROGRESS_BAR_ALPHA_MIN + Math.round(p * (PROGRESS_BAR_ALPHA_MAX - PROGRESS_BAR_ALPHA_MIN));
    }

    /** 百分比反映射为滑条进度 0..1，与 progressBarAlphaPercentFromProgress 互逆。 */
    public static float progressBarSliderProgress(int percent) {
        return (clampProgressBarAlphaPercent(percent) - PROGRESS_BAR_ALPHA_MIN)
                / (float) (PROGRESS_BAR_ALPHA_MAX - PROGRESS_BAR_ALPHA_MIN);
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

    /** 透明度滑条：仅用户拖动且非程序同步时更新 UI 与实时预览效果。 */
    public static boolean shouldUpdateProgressAlphaLive(boolean fromUser, boolean updating) {
        return fromUser && !updating;
    }

    /** 透明度滑条：松手时只有最终值相对上次持久化值有变化才写一次配置。 */
    public static boolean shouldPersistProgressAlpha(int pendingPercent, int lastPersistedPercent) {
        return pendingPercent != lastPersistedPercent;
    }

    /**
     * 视频适配高度：不得大于容器实际测量高度（已去掉底部 insets），
     * 否则横屏或手势栏场景下会把画面按偏大的高度放大并裁掉底部字幕。
     */
    public static int videoFitHeight(int containerViewHeight, int containerMeasuredHeight) {
        if (containerMeasuredHeight > 0) {
            return Math.min(containerViewHeight, containerMeasuredHeight);
        }
        return containerViewHeight;
    }
}
