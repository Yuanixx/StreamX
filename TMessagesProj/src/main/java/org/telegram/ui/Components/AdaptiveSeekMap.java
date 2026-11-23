/*
 * Copyright (C) 2024 NagramX Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package org.telegram.ui.Components;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.extractor.ChunkIndex;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackAwareSeekMap;

import org.telegram.ui.Components.seek.AdaptiveSeekRules;
import org.telegram.ui.Components.seek.SeekCoverageRules;

/**
 * 一个“永远可 seek”的映射外壳，给播放器一个稳定的 SeekMap 实例。
 *
 * <p>为什么需要它：分片 MP4 在索引还没读到时，Media3 会先交一个 Unseekable 映射。
 * 播放器一旦认定不可 seek，上层只能重建播放器去等索引——而重建会关掉正在读
 * mfra 的 DataSource，索引永远读不完，于是每次拖动都回到开头。
 *
 * <p>这类把三种来源（原生索引 / 本地分片索引 / 远端探测片段）合成一份映射，
 * 解析结果异步就位后原地更新 volatile 字段，不重新提交 SeekMap，避免时间轴抖动。
 *
 * <p>getSeekPoints 的兜底顺序永远把“最接近且不晚于目标”的点排在
 * {@link SeekPoint#START} 前面：宁可停在附近，也不把用户送回开头。
 */
public final class AdaptiveSeekMap implements SeekMap {

    private static final String TAG = "FMPIDX";

    /** 原生 SIDX / MFRA 映射，未经校验不参与“能否解析”的判断。 */
    @Nullable
    private volatile SeekMap nativeMap;
    /** 本地已经落盘/扫描出的分片索引。 */
    @Nullable
    private volatile ChunkIndex localIndex;
    /** 远端探测证明过的一个片段。 */
    @Nullable
    private volatile SeekPoint remotePoint;
    @Nullable
    private volatile SeekPoint remoteNextPoint;
    private volatile long remoteSpanUs;
    private volatile long durationUs = C.TIME_UNSET;

    /** 是否至少有一种映射来源（不代表能解析任意目标）。 */
    public boolean hasAnySource() {
        return nativeMap != null || localIndex != null || remotePoint != null;
    }

    public void setDurationUs(long durationUs) {
        if (durationUs > 0L) {
            this.durationUs = durationUs;
        }
    }

    /**
     * 记录原生映射。只有 Media3 真正交出来的 ChunkIndex / TrackAwareSeekMap 才会走到这里，
     * 分类由调用方用 NativeSeekMapRules 判定。
     */
    public void setNative(@Nullable SeekMap map) {
        this.nativeMap = map;
        if (map != null && map.getDurationUs() > 0L) {
            this.durationUs = map.getDurationUs();
        }
    }

    public void setLocal(@Nullable ChunkIndex index) {
        this.localIndex = index;
        if (index != null && index.length > 0) {
            final long end = SeekCoverageRules.coveredEndUs(
                    index.timesUs, index.durationsUs, index.length);
            if (end > durationUs) {
                durationUs = end;
            }
        }
    }

    public void setRemote(@Nullable SeekPoint point, @Nullable SeekPoint nextPoint, long spanUs) {
        this.remotePoint = point;
        this.remoteNextPoint = nextPoint;
        this.remoteSpanUs = spanUs;
    }

    /** 目标能否被某个来源解析成真实字节位置。 */
    public boolean canResolve(long timeUs) {
        final SeekMap nativeSeekMap = nativeMap;
        // 只信任 MFRA 这类逐轨索引的“逐目标解析”；SIDX 的 ChunkIndex 覆盖有限，
        // 仍由下面的本地覆盖区间把关，避免把目标静默钳到最后一个 chunk。
        if (nativeSeekMap instanceof TrackAwareSeekMap && nativeSeekMap.isSeekable()) {
            final SeekPoints points = safeSeekPoints(nativeSeekMap, timeUs);
            if (points != null && AdaptiveSeekRules.nativePointAnswersTarget(
                    timeUs, points.first.timeUs, points.first.position)) {
                return true;
            }
        }
        final ChunkIndex local = localIndex;
        if (local != null && SeekCoverageRules.coversLocal(
                local.timesUs, local.durationsUs, local.length, timeUs)) {
            return true;
        }
        final SeekPoint remote = remotePoint;
        return remote != null && SeekCoverageRules.coversRemote(
                remote.timeUs, remote.timeUs + remoteSpanUs, timeUs);
    }

    @Override
    public boolean isSeekable() {
        return true;
    }

    @Override
    public long getDurationUs() {
        return durationUs;
    }

    @Override
    public SeekPoints getSeekPoints(long timeUs) {
        final SeekMap nativeSeekMap = nativeMap;
        SeekPoints nativePoints = null;
        if (nativeSeekMap != null && nativeSeekMap.isSeekable()) {
            nativePoints = safeSeekPoints(nativeSeekMap, timeUs);
            if (nativeSeekMap instanceof TrackAwareSeekMap && nativePoints != null
                    && AdaptiveSeekRules.nativePointAnswersTarget(
                            timeUs, nativePoints.first.timeUs, nativePoints.first.position)) {
                return nativePoints;
            }
        }
        final ChunkIndex local = localIndex;
        if (local != null && SeekCoverageRules.coversLocal(
                local.timesUs, local.durationsUs, local.length, timeUs)) {
            return local.getSeekPoints(timeUs);
        }
        final SeekPoint remote = remotePoint;
        if (remote != null && SeekCoverageRules.coversRemote(
                remote.timeUs, remote.timeUs + remoteSpanUs, timeUs)) {
            if (remoteNextPoint != null && remoteNextPoint.timeUs > remote.timeUs
                    && remoteNextPoint.position > remote.position) {
                return new SeekPoints(remote, remoteNextPoint);
            }
            return new SeekPoints(remote);
        }
        // 没有来源覆盖目标：退到“最接近且不晚于目标”的已知点，绝不直接给 START。
        if (local != null && local.length > 0) {
            final long anchor = AdaptiveSeekRules.anchorTimeUs(
                    timeUs, local.timesUs[0], local.timesUs[local.length - 1]);
            if (anchor >= 0L) {
                return local.getSeekPoints(anchor);
            }
        }
        if (nativePoints != null && nativePoints.first.position >= 0L) {
            return nativePoints;
        }
        if (remote != null) {
            return new SeekPoints(remote);
        }
        return new SeekPoints(SeekPoint.START);
    }

    @Nullable
    private static SeekPoints safeSeekPoints(SeekMap map, long timeUs) {
        try {
            return map.getSeekPoints(timeUs);
        } catch (Throwable e) {
            android.util.Log.w(TAG, "native seek map failed for t=" + timeUs, e);
            return null;
        }
    }
}
