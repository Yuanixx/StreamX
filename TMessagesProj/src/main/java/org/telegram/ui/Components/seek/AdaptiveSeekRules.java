/*
 * Copyright (C) 2024 NagramX Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.telegram.ui.Components.seek;

/**
 * 判断某个 seek 映射的解析结果能不能当作“目标时间的答案”。
 *
 * <p>背景：Media3 的 MfraSeekMap 在目标早于第一个 tfra 条目时返回
 * {@code SeekPoint(0, firstMediaDataPosition)}——时间 0 是“没有答案”的占位，
 * 不是“目标在开头”。谁把它当成答案，谁就会把用户拖到的位置送回开头。
 *
 * <p>本类只做纯计算，不依赖 Android 或 Media3，可以直接跑 JVM 单测。
 */
public final class AdaptiveSeekRules {

    /**
     * 目标离 0 超过这个距离时，解析回 0 一律视为“没有答案”。
     * 3 秒足够容纳片头关键帧的常规偏移，又能挡住“拖到 27% 却回到 0”。
     */
    public static final long ZERO_CLAMP_GUARD_US = 3_000_000L;

    private AdaptiveSeekRules() {
    }

    /**
     * 原生映射给出的点能不能用来回答 {@code targetUs}。
     *
     * @param targetUs        用户目标时间（微秒）
     * @param resolvedTimeUs  映射解析出的时间（微秒）
     * @param resolvedPosition 映射解析出的字节位置；负数表示无效
     */
    public static boolean nativePointAnswersTarget(long targetUs, long resolvedTimeUs,
                                                   long resolvedPosition) {
        if (resolvedPosition < 0L || resolvedTimeUs < 0L) {
            return false;
        }
        // 解析点晚于目标：播放器会跳过目标内容，不能接受。
        if (resolvedTimeUs > targetUs) {
            return false;
        }
        // 目标明明不在开头，却被解析回 0：典型 MFRA 首条目之前的占位行为。
        if (resolvedTimeUs == 0L && targetUs > ZERO_CLAMP_GUARD_US) {
            return false;
        }
        return true;
    }

    /** 这个目标是否只能用“已知可播放锚点”兜底（没有任何区间覆盖它）。 */
    public static boolean needsAnchor(boolean nativeAnswers, boolean localCovers,
                                      boolean remoteCovers) {
        return !nativeAnswers && !localCovers && !remoteCovers;
    }

    /**
     * 没有任何区间覆盖目标时，取“最接近且不晚于目标”的已知点。
     * 目标早于所有已知点时只能退到最早的点；返回 {@code -1} 表示没有任何已知点。
     */
    public static long anchorTimeUs(long targetUs, long firstAvailableUs, long lastAvailableUs) {
        if (lastAvailableUs < 0L || firstAvailableUs < 0L) {
            return -1L;
        }
        if (targetUs <= firstAvailableUs) {
            return firstAvailableUs;
        }
        return Math.min(targetUs, lastAvailableUs);
    }
}
