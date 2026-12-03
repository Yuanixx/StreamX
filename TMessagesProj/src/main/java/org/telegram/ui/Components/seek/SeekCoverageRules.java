package org.telegram.ui.Components.seek;

/**
 * Pure rules that distinguish the three time ranges involved in a seek: the
 * declared media duration, the range covered by the local partial index, and
 * the range proved by a remote fragment probe. No Android or media3 dependency
 * here, so the exact production logic can be exercised by plain JVM tests.
 */
public final class SeekCoverageRules {

    private SeekCoverageRules() {
    }

    /** Start time of the last indexed chunk; -1 when no valid index exists. */
    public static long lastChunkStartUs(long[] timesUs, int length) {
        if (!validTimes(timesUs, length)) {
            return -1L;
        }
        return timesUs[length - 1];
    }

    /**
     * End of the locally covered time range: last chunk start plus its duration.
     * The chunk start alone is not the covered end. -1 means no valid coverage.
     */
    public static long coveredEndUs(long[] timesUs, long[] durationsUs, int length) {
        if (!validTimes(timesUs, length) || durationsUs == null
                || durationsUs.length < length || length <= 0) {
            return -1L;
        }
        long last = timesUs[length - 1];
        long duration = durationsUs[length - 1];
        if (duration < 0L || last > Long.MAX_VALUE - duration) {
            return -1L;
        }
        return last + duration;
    }

    /**
     * 真实覆盖终点：最后一片起点加上实测到的片段跨度。
     *
     * ChunkIndex 最后一片的 duration 被刻意写成“到全片结尾”，那是为了让播放器显示
     * 完整时长，绝不能拿来判断“本地是否真有这段数据”，否则未下载区域会被误判为可 seek，
     * 播放器就会退到下载边缘再一路读一路丢，表现成永远转圈。
     * 只有字节覆盖真的到达文件末尾时，才采信那个声明终点。
     */
    public static long provenEndUs(long[] timesUs, long[] durationsUs, int[] sizes,
                                   long[] offsets, int length, long fileLength) {
        if (!validTimes(timesUs, length)) {
            return -1L;
        }
        long last = timesUs[length - 1];
        long end = last;
        if (length > 1) {
            long span = last - timesUs[length - 2];
            if (span > 0L) {
                end = last > Long.MAX_VALUE - span ? Long.MAX_VALUE : last + span;
            }
        }
        long bytes = coveredBytes(sizes, offsets, length);
        if (fileLength > 0L && bytes >= fileLength) {
            long declared = coveredEndUs(timesUs, durationsUs, length);
            if (declared > end) {
                end = declared;
            }
        }
        return end;
    }

    /**
     * Whether the declared local coverage contains the time. Only valid for the
     * declared range; see {@link #provenEndUs} for the range actually on disk.
     */
    public static boolean coversLocal(long[] timesUs, long[] durationsUs, int length,
                                      long timeUs) {
        long end = coveredEndUs(timesUs, durationsUs, length);
        return end >= 0L && timeUs >= 0L && timeUs <= end;
    }

    /** End of the covered bytes: last chunk offset plus its size; -1 when no valid index. */
    public static long coveredBytes(int[] sizes, long[] offsets, int length) {
        if (sizes == null || offsets == null || length <= 0
                || length > sizes.length || length > offsets.length) {
            return -1L;
        }
        long previous = -1L;
        for (int i = 0; i < length; i++) {
            if (offsets[i] < 0L || sizes[i] <= 0 || offsets[i] < previous) {
                return -1L;
            }
            if (offsets[i] > Long.MAX_VALUE - sizes[i]) {
                return -1L;
            }
            previous = offsets[i] + sizes[i];
        }
        return previous;
    }

    private static boolean validTimes(long[] timesUs, int length) {
        if (timesUs == null || length <= 0 || length > timesUs.length) {
            return false;
        }
        long previous = -1L;
        for (int i = 0; i < length; i++) {
            if (timesUs[i] < 0L || timesUs[i] < previous) {
                return false;
            }
            previous = timesUs[i];
        }
        return true;
    }

    /** A remote point proves a single fragment, never the whole remaining timeline. */
    public static boolean coversRemote(long startUs, long endUs, long timeUs) {
        return endUs > startUs && startUs >= 0L && timeUs >= startUs && timeUs < endUs;
    }

    /**
     * A probed fragment is usable only if it lies inside the file and ahead of the
     * locally covered BYTE range. Never pass a microsecond value as the last argument.
     */
    public static boolean validProbe(long startUs, long endUs, long position, long size,
                                     long fileLength, long coveredEndBytes) {
        return endUs > startUs
                && startUs >= 0L
                && size > 0L
                && position >= coveredEndBytes
                // 先检查加法溢出，再和文件长度比较，避免超大 size 绕过边界检查。
                && position <= Long.MAX_VALUE - size
                && position + size <= fileLength;
    }
}
