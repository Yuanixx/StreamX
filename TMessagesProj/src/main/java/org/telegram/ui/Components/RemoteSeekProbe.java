/*
 * Copyright (C) 2024 NagramX Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, version 3 of the License.
 */
package org.telegram.ui.Components;

import android.os.SystemClock;

import androidx.media3.extractor.SeekPoint;

import org.telegram.messenger.FileLog;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.seek.RemoteFragmentRules;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;

/**
 * 远端 fMP4 片段定位器。
 *
 * <p>为什么需要它：Telegram 的长视频通常是分片 MP4，但文件里没有 sidx/mfra 索引。
 * media3 遇到没有索引的文件会把所有 seek 解析成 t=0，于是用户拖到未下载位置时
 * 看到“跳回开头”。本地索引只能覆盖已经下载的前缀，所以要到远端去读 moof 头，
 * 找到目标时间所属的片段字节位置，再把这个位置交给 media3 去按范围拉取数据。
 *
 * <p>核心不变量：本类只返回“经过证明的区间”，不返回猜测点。
 * 区间来自同一个视频轨道上相邻两个 moof 的 tfdt：设当前片段起始时间为 tStart，
 * 下一片段起始时间为 tNext，则本片段证明覆盖 [tStart, tNext)。
 * 只有 target 落在这个区间内，才可能返回 (tStart, moof 文件偏移)。
 * media3 拿到偏移后会从该 moof 开始读，并丢弃目标之前的数据；
 * 因此片段起点早于目标不会导致解错帧，但晚于目标一定会导致播放位置错乱。
 *
 * <p>失败语义：限流、超时、moov 解析失败、窗口内没有完整 moof、没有后继片段
 * （无法证明区间终点）、达到探测上限仍未收敛，统统返回 空值。调用方必须保留
 * “不归零”的兜底行为，绝不能把一次低精度探测当成成功。
 */
/**
 * 类：Remote定位到Probe，封装了相关的业务逻辑与数据处理。
 */
public final class RemoteSeekProbe {

    /** 读取 moov 时最多看文件头部这么多字节；moov 通常只有几千字节。 */
    private static final int LOCAL_MOOV_LIMIT = 256 * 1024;
    /** 每次探测抓取的远端窗口大小；1MB 足以覆盖常见片段的 moof + mdat 头部。 */
    private static final int PROBE_BYTES = 1024 * 1024;
    /** Maximum contiguous bytes retained when a probe needs its next keyframe. */
    private static final int MAX_PROBE_WINDOW_BYTES = 4 * PROBE_BYTES;
    /**
     * 命中“略晚于目标”的片段后，下一发允许往回退的最小/最大字节数。
     * 下界 2MB 保证至少跨过一个完整片段（常见 1~1.5MB）；上界 32MB 防止
     * 码率估偏时把搜索窗口拉到整片尺度——真机 06_29_07 就是因为 hi 收到了
     * 命中点、lo 还是 0，二分直接把下一次读位置扔回文件中段。
     */
    private static final long MIN_REFINE_BYTES = 2L * PROBE_BYTES;
    private static final long MAX_REFINE_BYTES = 32L * PROBE_BYTES;
    /**
     * 探测次数上限。它只是资源护栏，不是“成功条件”：
     * 次数用完仍未证明区间就必须失败，不能把最后一次最佳猜测返回出去。
     * 真正的时间闸门是 ROUND_BUDGET_MS：真机上单次请求 150ms~1s，按次数
     * 卡在 6 会让“还差一个片段就收敛”的轮次被硬掐断（06_29_09 就是这样，
     * 锚点落后目标 43.7 秒、正好差 6MB）。所以这里放宽到 12，由耗时决定。
     */
    private static final int MAX_PROBES = 12;
    /**
     * 单轮探测的墙钟预算，也是实际生效的唯一时间上限。用户看到的是“拖完多久有
     * 结果”，所以这一层的上限必须按时间算，而不是按请求个数——网络快时 6 个请求
     * 3 秒就够，慢时 2 个请求就吃掉 10 秒，用次数限制等于让慢网永远差一步
     * （前面几版就是这么来的）。请求个数只作为次要护栏（{@link #MAX_PROBES}）。
     * 8 秒来自真机统计：三次成功分别用 3/6/9 个请求、请求活动耗时 2.4~3.1 秒，
     * 首次估算偏低 3.4~8.0MB；但冷路径单请求 1.0~1.7 秒，6 秒只剩 0.35 秒余量。
     * 8 秒留出一轮修正的空间，超过就由上层停在已覆盖末尾。
     */
    private static final long ROUND_BUDGET_MS = 8000L;
    /**
     * 单次阻塞读取的超时上限。必须明显小于单轮预算，否则第一次读取就能吃掉
     * 整个 8 秒，超时重试（要求剩余 >1000ms）永远不会触发——这正是旧值 10000ms
     * 的问题：min(10000, remaining) 等于“能读多久读多久”，MAX_TIMEOUTS 成了死常量。
     * 取 4 秒：380KB/s 下 1MB 本身约 2.7 秒，再加让路闸门，4 秒够读通一次，
     * 又能在 8 秒里留出至少一次重试。
     */
    private static final long FETCH_TIMEOUT_MS = 4000L;
    /**
     * 允许的超时次数。超时的含义是“数据还没到”，不是“这个位置没有片段”；
     * 同一个窗口重试仍然有效，不能像 420/限流那样一轮就废掉整次探测。
     */
    private static final int MAX_TIMEOUTS = 3;

    /**
     * 允许的文件引用过期重试次数。
     *
     * 真机日志（00:53:22）里 req#2 在 451ms 就返回 400 FILE_REFERENCE_EXPIRED，
     * 这个错误由播放器自己的下载操作在后续请求里换新引用，跟“目标位置没有片段”
     * 无关。一次就放弃等于把已经花掉的 3 秒和算好的外推点全扔了。
     */
    private static final int MAX_REF_RETRIES = 3;
    /** 等下载侧换新引用的时间。实测同一窗口在 1 秒内就能读通。 */
    private static final long REF_RETRY_WAIT_MS = 400L;

    /**
     * 同一个文档跨轮复用的解析结果。
     *
     * moov 在文件里是固定的，可是每轮探测都要读一次头部：本地文件不可读时只能
     * 发一个 256KB 的远端请求，实测 2.4~4 秒，比真正的定位请求还慢。目标只是挪了
     * 几秒就重开一轮时，这几秒白烧在完全相同的字节上。
     *
     * 锚点（最近一次已证实的 时间→字节）同理：有它才能按比例外推，一次就落到目标
     * 分片附近；没有它每轮都从二分中点重新找，6 次请求也不一定收敛。
     */
    private static final Object CACHE_LOCK = new Object();
    private static long cacheDocId = -1L;
    private static long cacheFileLength = -1L;
    private static MoovBox cacheMoov;
    private static long anchorTimeUs = -1L;
    private static long anchorPos = -1L;

    /**
     * Remote定位到Probe。
     * @return private 类型的结果
     */
    private RemoteSeekProbe() {
    }

    /**
     * moov 盒子内容以及它在文件中的绝对偏移。
     * 偏移很重要：本地临时文件开头还有 ftyp，moov 不一定从 0 开始。
     */
    /**
     * 类：MoovBox，封装了相关的业务逻辑与数据处理。
     */
    private static final class MoovBox {
        byte[] data;
        long offset;
    }

    /**
     * 从远端窗口里解析出来的一个完整 moof 片段。
     * position 是 moof 盒子的文件偏移（ExoPlayer 要的就是这个位置），
     * 大小 是 moof 盒子长度，timeUs 是 tfdt 换算出的视频时间，
     * spanUs 是到同一轨道下一个片段的时间跨度（证明区间用），
     * end 是 moof 盒子结束位置，仅用于推进二分下界。
     */
    /**
     * 类：片段，封装了相关的业务逻辑与数据处理。
     */
    private static final class Fragment {
        long position;
        long end;
        long timeUs;
        long spanUs;
        long nextPosition = -1L;
        long nextTimeUs = -1L;
        int size;
    }

    /**
     * 探测成功的结果：一个 SeekPoint（片段起点）+ 该片段被证明的时间跨度 + 字节长度。
     * 调用方会再次校验区间是否包含目标、字节位置是否越过已下载区域，
     * 任一条件不满足就拒绝这个结果。
     */
    /**
     * 类：Probe结果，封装了相关的业务逻辑与数据处理。
     */
    public static final class ProbeResult {
        public final SeekPoint point;
        /** The next sync point, needed by Media3 to choose the nearer decode start. */
        public final SeekPoint nextPoint;
        public final long spanUs;
        public final int size;

        ProbeResult(SeekPoint point, SeekPoint nextPoint, long spanUs, int size) {
            this.point = point;
            this.nextPoint = nextPoint;
            this.spanUs = spanUs;
            this.size = size;
        }
    }

    /**
     * 只能在后台线程调用：内部有阻塞的网络请求。
     *
     * @param 文档      文档，用于 FileRangeFetcher 取得带有效 file_reference 的定位
     * @param localPath     本地 .temp 路径；若存在则优先从它读 moov，省一次网络请求
     * @param fileLength    文档声明的完整长度，用来校验片段字节范围不越界
     * @param targetTimeUs  用户目标时间（微秒）
     * @param durationSec   媒体声明时长，仅用于参数合法性检查，绝不用来推算片段时间
     * @param maxProbes     本轮最多发几个范围请求；<=0 表示用默认上限。
     *                      已有锚点时调用方会传一个很小的值，把“目标又挪了几秒”
     *                      压成一两次外推，而不是整轮重来。
     * @返回 证明成功的区间结果；任何不确定情况都返回 空值
     */
    public static ProbeResult find(int account, TLRPC.Document document,
                                   String localPath, long fileLength,
                                   long targetTimeUs, double durationSec,
                                   int maxProbes,
                                   java.util.function.BooleanSupplier cancelled) {
        final int probeLimit = maxProbes > 0 ? Math.min(maxProbes, MAX_PROBES) : MAX_PROBES;
        // NaN/Infinity 会通过普通的 <=0 检查，然后在 (long) 转换时变成 0 或极值，
        // 造成“看起来合法的 0 时长”。这里必须显式拒绝。
        if (document == null || fileLength <= 0 || targetTimeUs <= 0
                || Double.isNaN(durationSec) || Double.isInfinite(durationSec)
                || durationSec <= 0) {
            return null;
        }
        final long started = System.currentTimeMillis();
        // Probe budget is a duration; keep it on the monotonic clock so a wall-clock
        // step cannot end the round instantly or stretch it far past its budget.
        final long deadline = SystemClock.elapsedRealtime() + ROUND_BUDGET_MS;
        try {
            // 第一步：拿到 moov，解析视频轨道的 timescale 与 trackId。
            // 没有这两个值就无法把 tfdt ticks 换算成时间，也无法区分视频/音频片段。
            MoovBox moov = null;
            long seedTimeUs = -1L;
            long seedPos = -1L;
            synchronized (CACHE_LOCK) {
                if (cacheMoov != null && cacheDocId == document.id
                        && cacheFileLength == fileLength) {
                    moov = cacheMoov;
                    seedTimeUs = anchorTimeUs;
                    seedPos = anchorPos;
                }
            }
            if (moov == null) {
                moov = readMoov(localPath, account, document, deadline);
                if (moov != null) {
                    synchronized (CACHE_LOCK) {
                        cacheDocId = document.id;
                        cacheFileLength = fileLength;
                        cacheMoov = moov;
                        anchorTimeUs = -1L;
                        anchorPos = -1L;
                    }
                }
            }
            if (moov == null || SystemClock.elapsedRealtime() >= deadline) {
                return null;
            }
            MoovKeyframeParser.TrackInfo track = MoovKeyframeParser.parseTrackConfig(moov.data);
            if (track == null || track.timescale <= 0) {
                return null;
            }
            final long moovEnd = moov.offset + moov.data.length;
            final long trackId = track.trackId;
            final long timescale = track.timescale;
            final long trexDefaultSampleFlags = readTrexDefaultSampleFlags(moov.data, trackId);

            // 这一行回答“这次探测有没有起点可用”：seed 命中说明上一轮证实的
            // (时间, 字节) 还在，第一发就是外推点；seed=none 说明要从零开始找，
            // 注定要 5~8 秒。事后对比落点耗时时这两个分支不能混为一谈。
            FileLog.d("FMPIDX: probe start target=" + targetTimeUs
                    + " seed=" + (seedPos > 0L ? (seedTimeUs + "@" + seedPos) : "none")
                    + " limit=" + probeLimit + " durSec=" + durationSec);

            // 第二步：在 [moovEnd, fileLength) 上按字节二分。
            // 注意：字节位置和时间不是线性关系（片段大小差异很大），
            // 所以二分只用来缩小字节搜索范围，是否命中靠每个窗口里的真实 tfdt 判断。
            long lo = Math.min(moovEnd, fileLength - 1);
            long hi = fileLength - 1;
            Fragment converged = null;
            int requests = 0;
            // 超时单独计数：它和“限流/被拒”不是一类失败，见 MAX_TIMEOUTS。
            int timeouts = 0;
            // 文件引用过期单独计数：见 MAX_REF_RETRIES。
            int refRetries = 0;

            // Duration/file-size proportionality is only a first-probe hint. VBR,
            // interleaved tracks and uneven fragment sizes make it unsuitable as
            // a seek mapping; acceptance still requires a real tfdt interval below.
            final double durationUs = durationSec * 1_000_000.0;
            // 远端 tfdt 的时间上界：声明时长加一成余量。声明时长本身可能偏小，
            // 所以留余量；但不能不设上界，否则损坏或伪造的 u64 decode time
            // 能换算出任意时刻并在 nearest 查找里胜出。
            final long maxTimeUs = durationUs > 0.0 ? (long) (durationUs * 1.1) : -1L;
            final double targetFraction = Math.max(0.0,
                    Math.min(1.0, targetTimeUs / durationUs));
            final long byteSpan = hi - lo;
            final long estimatedDelta = Math.min(byteSpan,
                    Math.max(0L, (long) (byteSpan * targetFraction)));
            // 第一发的落点决定这一轮要几个请求：有锚点就按锚点比例外推（同一个文件的
            // 真实 (时间,字节) 点，比全片线性比例少一次系统性偏差），没有才用比例。
            long initialGuess = lo + estimatedDelta;
            if (seedPos > 0L && seedTimeUs > 0L) {
                final double seeded = (double) seedPos
                        * ((double) targetTimeUs / (double) seedTimeUs);
                if (!Double.isNaN(seeded) && !Double.isInfinite(seeded)
                        && seeded > 0.0 && seeded < (double) fileLength) {
                    initialGuess = (long) seeded;
                }
            }
            boolean scanBeforeEmptyWindow = false;
            long emptyWindowOffset = -1L;
            // 最近一次探测命中的片段：用来做按比例外推，比纯二分收敛快得多。
            // 上一轮已经证实的锚点可以直接当起点，目标只挪了几秒时一次外推就命中。
            long lastFoundPos = seedPos;
            long lastFoundTimeUs = seedTimeUs;
            long lastNextPos = -1L;
            long lastNextTimeUs = -1L;
            long lastProbeOffset = -1L;
            // 起点已证明、后继关键帧还没进窗口的片段：先存着当退路，继续往前逼近。
            // 以前一拿到它就 return，结果每一轮都停在第一个窗口，锚点永远只有 t=0，
            // 后面所有外推都拿这个“片头锚点”算，等于纯比例估计。
            Fragment fallback = null;
            // 这一轮已经读过的 1MB 块，避免来回打转。
            final java.util.HashSet<Long> visitedOffsets = new java.util.HashSet<>();
            // 超时/引用过期之后必须原样重读的那个窗口；-1 表示正常推进。
            long retryOffset = -1L;

            for (int probe = 0; requests < probeLimit && lo < hi; probe++) {
                // 本轮窗口的扩展读取是否因网络/预算失败；只在本轮有效。
                boolean extensionFailed = false;
                // 用户又拖了：每一轮窗口都要让位，不再只在“还没发过请求”时检查。
                // 以前只在 requests==0 时查，理由是“1MB 请求要 2.6 秒，中途退出等于白烧”。
                // 真机日志（11:22:35→39）证明这个理由不成立：手指早已停在 95%，
                // 队列里排着 1220894 这个新目标，而旧目标 788015 还在跑第 2、3 个窗口，
                // 白烧 4.1 秒 —— 用户等的恰恰是那个被排队的答案。
                // 现在在窗口边界让位：最多丢一个已发出的请求，换来新目标立刻开始。
                if (cancelled != null && cancelled.getAsBoolean()) {
                    if (requests > 0) {
                        FileLog.d("FMPIDX: probe superseded target=" + targetTimeUs
                                + " after reqs=" + requests
                                + " ms=" + (System.currentTimeMillis() - started));
                    }
                    return null;
                }
                // 每次请求前重新计算剩余预算；rate limit 的等待也可能吃掉时间。
                final long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    break;
                }
                // Start near the requested timeline fraction to avoid spending
                // half the probe budget walking from the file midpoint for early
                // or late seeks. All subsequent decisions use observed tfdt values.
                final long guess;
                final boolean retrying = retryOffset >= 0L;
                if (retrying) {
                    // 上一次是超时或引用过期：数据还在路上，不是“这里没有片段”。
                    // 必须真的重读同一个窗口。以前只做 probe--，guess 会被重算：
                    // probe==0 时 visitedOffsets 已经有这一块，会被推到相邻块；
                    // probe>0 时 predicted != lastProbeOffset 的条件又把它排除，
                    // 于是日志写着 "retrying same window"，实际读的是邻块。
                    guess = retryOffset;
                    retryOffset = -1L;
                } else if (probe == 0) {
                    guess = Math.max(lo, Math.min(hi, initialGuess));
                } else if (scanBeforeEmptyWindow && emptyWindowOffset > lo) {
                    // An empty byte window does not establish a time bound. Search
                    // the preceding aligned part instead of discarding everything
                    // before this window as the old lo=end shortcut did.
                    guess = emptyWindowOffset - 1L;
                    scanBeforeEmptyWindow = false;
                } else {
                    // 码率大体恒定时，用已观测的 (时间, 字节) 点按片头为零点做比例外推，
                    // 一两次就能落到目标分片内；纯二分 6 次只能把 300MB 缩到约 5MB，
                    // 命中不了 1MB 的分片。外推越界或原地打转时退回二分，保证仍然收敛。
                    long predicted = -1L;
                    if (lastFoundPos > 0L && lastNextPos > lastFoundPos
                            && lastNextTimeUs > lastFoundTimeUs) {
                        // 局部码率：两个相邻关键帧之间实测的“字节/时间”，比全片平均准得多。
                        // 目标比锚点晚几百秒时，误差只来自这一段之后码率有没有变。
                        final double rate = (double) (lastNextPos - lastFoundPos)
                                / (double) (lastNextTimeUs - lastFoundTimeUs);
                        final double local = (double) lastFoundPos
                                + (double) (targetTimeUs - lastFoundTimeUs) * rate;
                        if (!Double.isNaN(local) && !Double.isInfinite(local)
                                && local > 0.0 && local < (double) fileLength) {
                            predicted = (long) local;
                        }
                    } else if (lastFoundPos > 0L && lastFoundTimeUs > 900_000L) {
                        double extrapolated = (double) lastFoundPos
                                * ((double) targetTimeUs / (double) lastFoundTimeUs);
                        if (!Double.isNaN(extrapolated) && !Double.isInfinite(extrapolated)
                                && extrapolated > 0.0 && extrapolated < (double) fileLength) {
                            predicted = (long) extrapolated;
                        }
                    }
                    final long bisect = lo + (hi - lo) / 2L;
                    final long nextWindow = lastProbeOffset >= 0L
                            ? lastProbeOffset + PROBE_BYTES : -1L;
                    if (predicted > lo && predicted < hi
                            && alignDown(predicted, PROBE_BYTES) != lastProbeOffset) {
                        // 方向不再强制“必须往前”：命中片段晚于目标时，外推点本来就在
                        // 前一个窗口之前，旧条件（> lastProbeOffset）会把它否掉，
                        // 于是退回二分、一口气跨越几十 MB。重复块由下面的 visited 集合挡。
                        guess = predicted;
                    } else if (lastFoundPos > 0L && lastFoundTimeUs <= targetTimeUs
                            && nextWindow > lo && nextWindow < hi) {
                        // 上一窗口已经证明“这一段时间早于目标”，外推又和它落在同一个
                        // 1MB 块里：直接读紧接着的下一块。走二分会掉头回到文件中部
                        // （lo 只推进了一个 moof，hi 还是文件尾），白白烧掉两个请求。
                        guess = nextWindow;
                    } else {
                        guess = bisect;
                    }
                    scanBeforeEmptyWindow = false;
                }
                // Use the 1 MiB part containing the current byte-space guess.
                // The range fetcher normally uses four 256 KiB parts, each
                // separated by the account-wide playback-yield gate; a single
                // legal 1 MiB part makes the existing probe budget useful.
                long dataOffset = alignDown(guess, PROBE_BYTES);
                // 同一块绝不重复读：外推撞回旧块、二分掉头回到读过的区间，都会白烧一次
                // 往返（380KB/s 下就是 3 秒）。方向由“已证明的片段早于还是晚于目标”决定：
                // 早于目标往字节大的方向走，晚于目标往回收，不能一律往后。
                // 重试是唯一的例外：那一块上次没读到数据，必须原样重读。
                final long step = lastFoundTimeUs > targetTimeUs ? -PROBE_BYTES : PROBE_BYTES;
                for (int guard = 0; !retrying && guard < 4 && !visitedOffsets.add(dataOffset); guard++) {
                    final long aligned = alignDown(dataOffset + step, PROBE_BYTES);
                    if (aligned < 0L || aligned >= fileLength) {
                        break;
                    }
                    dataOffset = aligned;
                }
                lastProbeOffset = dataOffset;
                final long rawProbeLength = Math.min((long) PROBE_BYTES, fileLength - dataOffset);
                // Telegram's precise upload.getFile limit is in 1 KiB units.
                final long probeLength = rawProbeLength - rawProbeLength % 1024L;
                if (probeLength <= 0L) {
                    break;
                }
                final long reqStarted = System.currentTimeMillis();
                final FileRangeFetcher.FetchResult result = FileRangeFetcher.fetchSyncUntil(
                        account, document, dataOffset, probeLength,
                        fetchTimeout(remaining), deadline, PROBE_BYTES, null);
                requests++;
                // 每个请求的窗口与耗时都记下来：判断“慢”是网络硬限制还是算法在乱找，
                // 全靠这三个数（窗口位置、单次耗时、命中与否），事后无法反推。
                FileLog.d("FMPIDX: probe req#" + requests + " off=" + dataOffset
                        + " len=" + probeLength
                        + " ms=" + (System.currentTimeMillis() - reqStarted)
                        + " status=" + (result != null ? result.status : "null")
                        + " seeded=" + (seedPos > 0L)
                        + " target=" + targetTimeUs
                        + " limit=" + probeLimit);
                if (result != null
                        && result.status == FileRangeFetcher.FetchResult.Status.TIMEOUT
                        && timeouts < MAX_TIMEOUTS
                        && deadline - SystemClock.elapsedRealtime() > 1000L) {
                    // 数据还在路上，不是“这里没有片段”：保住已经算好的外推点重试，
                    // 而不是换个二分中点从零开始。
                    timeouts++;
                    FileLog.d("FMPIDX: remote probe timeout, retrying same window off="
                            + dataOffset + " target=" + targetTimeUs
                            + " try=" + timeouts + " probes=" + requests);
                    retryOffset = dataOffset;
                    continue;
                }
                if (result != null
                        && result.status == FileRangeFetcher.FetchResult.Status.RETRY_LIMIT
                        && refRetries < MAX_REF_RETRIES
                        && deadline - SystemClock.elapsedRealtime() > 1500L) {
                    // 引用过期不是“这里没有片段”：播放器的下载操作会在下一次
                    // getFile 时带上新引用，等一拍再读同一窗口即可。
                    refRetries++;
                    FileLog.d("FMPIDX: remote probe ref-expired, retrying same window off="
                            + dataOffset + " target=" + targetTimeUs
                            + " try=" + refRetries + " probes=" + requests);
                    try {
                        Thread.sleep(REF_RETRY_WAIT_MS * refRetries);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    retryOffset = dataOffset;
                    continue;
                }
                if (result == null || !result.ok() || result.data == null) {
                    // 限流开关关闭、420、超时等：不再读新窗口，但不能丢掉本轮已经
                    // 找到的退路锚点。预算耗尽时最常见的就是走到这里（在途请求必然
                    // 以 TIMEOUT 返回，而重试又要求剩余 >1000ms），以前一个 return
                    // null 把已证明的片段起点一起扔掉，用户看到的是“拖了没反应”。
                    // break 之后由下面的收尾逻辑决定交出 fallback 还是报失败。
                    FileLog.d("FMPIDX: remote probe stopped status="
                            + (result != null ? result.status : "null")
                            + (result != null && result.status == FileRangeFetcher.FetchResult.Status.DISABLED
                                    ? " (network fetch off, using local index)" : "")
                            + " fallback=" + (fallback != null));
                    break;
                }
                byte[] probeData = result.data;
                Fragment found = nearestFragment(probeData, dataOffset, fileLength,
                        timescale, trackId, targetTimeUs, trexDefaultSampleFlags, maxTimeUs);
                if (found == null) {
                    // A window containing no complete video moof gives no time
                    // information. Do not move the lower byte bound past it:
                    // the target fragment may have started in the preceding mdat.
                    scanBeforeEmptyWindow = dataOffset > lo;
                    emptyWindowOffset = dataOffset;
                    continue;
                }
                lastFoundPos = found.position;
                lastFoundTimeUs = found.timeUs;
                lastNextPos = found.nextPosition;
                lastNextTimeUs = found.nextTimeUs;
                // 每读一个窗口就记下“这个窗口里最近的片段是什么时间、在哪个字节”。
                // 没有这一行，事后只能看到读了哪些偏移、看不到读到了什么，
                // 无法判断是算法在乱走还是目标真的不在这个窗口（06_29:07 那轮就是这样）。
                FileLog.d("FMPIDX: probe found off=" + dataOffset
                        + " t=" + found.timeUs + " pos=" + found.position
                        + " span=" + found.spanUs + " next=" + found.nextPosition
                        + " target=" + targetTimeUs
                        + " side=" + (found.timeUs <= targetTimeUs ? "before" : "after"));
                if (found.timeUs <= targetTimeUs && found.spanUs <= 0L) {
                    // The target's preceding keyframe was found, but its following
                    // video keyframe lies beyond this part. Extend contiguously,
                    // one legal Telegram 1 MiB part at a time, so spanAfter can
                    // prove the real interval without inventing a duration.
                    while (probeData.length < MAX_PROBE_WINDOW_BYTES
                            && requests < probeLimit
                            && dataOffset + probeData.length < fileLength) {
                        final long extensionOffset = dataOffset + probeData.length;
                        if (extensionOffset % PROBE_BYTES != 0L) {
                            break;
                        }
                        final long rawExtensionLength = Math.min((long) PROBE_BYTES,
                                fileLength - extensionOffset);
                        final long extensionLength = rawExtensionLength - rawExtensionLength % 1024L;
                        final long remainingForExtension = deadline - SystemClock.elapsedRealtime();
                        if (extensionLength <= 0L || remainingForExtension <= 0L) {
                            break;
                        }
                        final FileRangeFetcher.FetchResult extension =
                                FileRangeFetcher.fetchSyncUntil(
                                        account, document, extensionOffset, extensionLength,
                                        fetchTimeout(remainingForExtension),
                                        deadline, PROBE_BYTES, null);
                        requests++;
                        if (extension == null || !extension.ok() || extension.data == null) {
                            // 扩展读取失败只说明“后继关键帧这次没读到”，当前窗口已经
                            // 证明的片段起点仍然有效。跳出扩展循环，让下面把它记成退路；
                            // 以前 return null 会连这个起点一起丢掉。
                            FileLog.d("FMPIDX: remote probe extension stopped status="
                                    + (extension != null ? extension.status : "null"));
                            extensionFailed = true;
                            break;
                        }
                        if (extension.data.length == 0) {
                            break;
                        }
                        final byte[] combined = new byte[probeData.length + extension.data.length];
                        System.arraycopy(probeData, 0, combined, 0, probeData.length);
                        System.arraycopy(extension.data, 0, combined, probeData.length,
                                extension.data.length);
                        probeData = combined;
                        found = nearestFragment(probeData, dataOffset, fileLength,
                                timescale, trackId, targetTimeUs, trexDefaultSampleFlags,
                                maxTimeUs);
                        if (found == null || found.timeUs > targetTimeUs || found.spanUs > 0L) {
                            break;
                        }
                    }
                }
                // 起点已证明(时间<=目标)，但后继关键帧还在窗口外——GOP 很长时 4MiB 都装不下。
                // 这时**不能**直接返回：一旦返回，每一轮都停在第一个窗口，锚点永远只有
                // t=0（真机 01_55_10 的 `PROBE-OK t=0 pos=1251` 就是这样，后面所有外推
                // 都退化成全片平均码率，落点必然错）。先记成退路，继续往前逼近。
                if (found.timeUs <= targetTimeUs && found.spanUs <= 0L && found.size > 0) {
                    // 退路要留“离目标最近”的那一个，而不是第一个命中的。
                    // 第一次命中可能离目标几百秒：真机 06_29_07 的目标 1003.6s，
                    // 第一次命中 t=577.7s，旧代码把它当退路交出去，比目标早了 425 秒，
                    // PROBE-REJECT 之后一整轮白跑。越往后读越接近目标，所以后来者优先。
                    if (fallback == null || found.timeUs > fallback.timeUs) {
                        fallback = found;
                        FileLog.d("FMPIDX: remote anchor without successor t=" + found.timeUs
                                + " pos=" + found.position + " size=" + found.size
                                + " target=" + targetTimeUs + " windowBytes=" + probeData.length);
                    }
                }
                // Only a keyframe interval bounded by the next physical video keyframe is accepted.
                if (RemoteFragmentRules.containsTarget(found.timeUs, found.spanUs, targetTimeUs)) {
                    converged = found;
                    break;
                }
                if (extensionFailed) {
                    // 扩展读取是因为网络或预算失败的，继续读新窗口只会再失败一次。
                    // 上面已经把这个窗口的片段起点记成退路，收尾逻辑会交出它。
                    break;
                }
                // 全片平均码率：只用来估计“下一发该往回/往前挪多少字节”，
                // 不作为落点。真正落地用的是实测片段起点。
                final double avgBytesPerUs = durationSec > 0
                        ? (double) fileLength / (durationSec * 1000000.0) : 0.0;
                if (found.timeUs <= targetTimeUs) {
                    // 当前片段早于目标（或区间不够长）：从片段尾部之后继续找。
                    lo = Math.min(hi, Math.max(found.end, found.position + 1L));
                    // 上界也收在目标附近：目标只晚几秒时，二分不该把 hi 留在文件尾，
                    // 否则下一发会直接跳到全片中部，白烧一次往返。
                    if (avgBytesPerUs > 0.0) {
                        long reach = (long) ((targetTimeUs - found.timeUs) * avgBytesPerUs * 4.0);
                        reach = Math.max(MIN_REFINE_BYTES, Math.min(MAX_REFINE_BYTES, reach));
                        hi = Math.min(hi, Math.min(fileLength, found.position + reach));
                        if (hi <= lo) {
                            hi = Math.min(fileLength, lo + 1L);
                        }
                    }
                } else {
                    // 当前片段已经晚于目标：向左收窄上界，但**不能**把整个前缀都当成
                    // 未探索——二分只在 [0, 找到的位置] 里取中点，会一口气退回几十 MB。
                    // 真机 06_29_07：131MiB 命中一个略晚于目标的片段后，下一发直接读到
                    // 65MiB，两个请求白烧，最后 fallback 落在目标前 425 秒。
                    // 用“超出多少时间 × 平均码率”估出真正需要的回退距离，乘 4 留余量，
                    // 夹在 [2MiB, 32MiB]，把二分限制在目标附近。
                    long backoff = avgBytesPerUs > 0.0
                            ? (long) ((found.timeUs - targetTimeUs) * avgBytesPerUs * 4.0) : 0L;
                    backoff = Math.max(MIN_REFINE_BYTES, Math.min(MAX_REFINE_BYTES, backoff));
                    hi = Math.max(lo + 1L, found.position - 1L);
                    lo = Math.max(lo, Math.max(0L, found.position - backoff));
                }
            }

            if (converged == null) {
                if (fallback != null) {
                    // 目标片段没能在预算内被区间证明，但有一个真实片段起点。
                    // 它是 moof 边界、时间 <= 目标，拿它落地最多提前一个 GOP，
                    // 比“按码率猜一个字节、可能落在 mdat 中间”可靠得多。
                    FileLog.d("FMPIDX: remote probe fallback-anchor t=" + fallback.timeUs
                            + " pos=" + fallback.position + " target=" + targetTimeUs
                            + " probes=" + requests
                            + " ms=" + (System.currentTimeMillis() - started));
                    synchronized (CACHE_LOCK) {
                        if (cacheDocId == document.id && cacheFileLength == fileLength) {
                            anchorTimeUs = fallback.timeUs;
                            anchorPos = fallback.position;
                        }
                    }
                    return new ProbeResult(new SeekPoint(fallback.timeUs, fallback.position),
                            null, 0L, fallback.size);
                }
                // 未收敛且连锚点都没有：明确失败，绝不凭空猜位置。
                FileLog.d("FMPIDX: remote probe not converged target=" + targetTimeUs
                        + " probes=" + requests);
                return null;
            }
            FileLog.d("FMPIDX: remote probe pos=" + converged.position
                    + " t=" + converged.timeUs + " span=" + converged.spanUs
                    + " target=" + targetTimeUs + " probes=" + requests
                    + " ms=" + (System.currentTimeMillis() - started));
            synchronized (CACHE_LOCK) {
                // 存成下一轮的锚点：同一个文档再拖到别处时不必从二分中点重新找。
                if (cacheDocId == document.id && cacheFileLength == fileLength) {
                    anchorTimeUs = converged.timeUs;
                    anchorPos = converged.position;
                }
            }
            final SeekPoint nextPoint = converged.nextPosition >= 0L
                    && converged.nextTimeUs > converged.timeUs
                    ? new SeekPoint(converged.nextTimeUs, converged.nextPosition) : null;
            return new ProbeResult(
                    new SeekPoint(converged.timeUs, converged.position),
                    nextPoint, converged.spanUs, converged.size);
        } catch (Throwable e) {
            // 任何解析异常都按“不可靠”处理，不能让异常路径返回半截结果。
            FileLog.e("FMPIDX: remote probe failed", e);
            return null;
        }
    }

    /**
     * 单次读取的超时：不超过 {@link #FETCH_TIMEOUT_MS}，也不超过剩余预算。
     * 不按剩余预算减半：慢线路上 1MB 实测要 3~6 秒，减半会让第二次读取必然超时。
     */
    private static long fetchTimeout(long remainingMs) {
        return Math.max(1L, Math.min(FETCH_TIMEOUT_MS, remainingMs));
    }

    private static long alignDown(long value, long alignment) {
        return value - (value % alignment);
    }

    /**
     * 读取 moov：本地临时文件存在且可读时优先读本地，省一次网络请求；
     * 否则用 FileRangeFetcher 抓头部块。两条路径都只返回“完整 moov 盒子”，
     * 半截盒子不能用于解析 track 配置。
     */
    /**
     * readMoov。
     * @param localPath 字符串类型的参数 localPath
     * @param account 整数类型的参数 account
     * @param document TLRPC.Document类型的参数 document
     * @return MoovBox 类型的结果
     */
    private static MoovBox readMoov(String localPath, int account, TLRPC.Document document,
                                    long deadlineMs) {
        if (localPath != null) {
            try {
                RandomAccessFile raf = new RandomAccessFile(new File(localPath), "r");
                try {
                    int len = (int) Math.min(LOCAL_MOOV_LIMIT, raf.length());
                    byte[] head = new byte[len];
                    raf.readFully(head);
                    MoovBox box = findMoov(head, 0);
                    if (box != null) {
                        return box;
                    }
                } finally {
                    raf.close();
                }
            } catch (Throwable ignore) {
                // 本地不可读不是错误：继续走远端分支。
            }
        }
        long remaining = deadlineMs - SystemClock.elapsedRealtime();
        if (remaining <= 0L) {
            return null;
        }
        FileRangeFetcher.FetchResult result = FileRangeFetcher.fetchSyncUntil(
                account, document, 0, LOCAL_MOOV_LIMIT,
                fetchTimeout(remaining), deadlineMs, null);
        if (result == null || !result.ok() || result.data == null) {
            return null;
        }
        return findMoov(result.data, 0);
    }

    /**
     * 在头部字节里顺序走顶层 box，找到 moov 并返回其完整字节。
     * 大小==1 表示 64 位长度；大小==0 表示到文件末尾，这里不接受（无法证明完整）。
     */
    /**
     * 查找Moov。
     * @param data 数据（byte[]）
     * @param dataOffset 长整型类型的参数 dataOffset
     * @return MoovBox 类型的结果
     */
    private static MoovBox findMoov(byte[] data, long dataOffset) {
        int position = 0;
        while (position + 8 <= data.length) {
            long size = u32(data, position);
            int headerSize = 8;
            if (size == 1) {
                if (position + 16 > data.length) {
                    return null;
                }
                size = u64(data, position + 8);
                headerSize = 16;
            }
            if (size < headerSize || size > data.length - position) {
                return null;
            }
            if (isType(data, position + 4, "moov")) {
                MoovBox moov = new MoovBox();
                moov.data = new byte[(int) size];
                System.arraycopy(data, position, moov.data, 0, moov.data.length);
                moov.offset = dataOffset + position;
                return moov;
            }
            position += (int) size;
        }
        return null;
    }

    /**
     * 从一个探测窗口里解析所有“完整且属于视频轨道”的 moof。
     * 完整性判据：box 的 大小 字段必须完全落在本窗口内，且绝对位置 + 大小 不超过文件长度。
     * 这样可以避免把跨窗口被截断的 moof 当成有效片段，进而推导出错误跨度。
     */
    private static Fragment nearestFragment(byte[] data, long dataOffset, long fileLength,
                                             long timescale, long trackId, long targetTimeUs,
                                             long trexDefaultSampleFlags, long maxTimeUs) {
        List<Fragment> fragments = new ArrayList<>();
        int position = 0;
        // 命中第一个合法 moof 之后改为沿盒链按 size 跳转（moof → mdat → moof …）。
        // 逐字节扫 "moof" 魔数会在 1~4MiB 的压缩 mdat 里误命中：误命中之后
        // fragmentTimeUs / hasSyncFirstSample 又在伪 moof 里逐字节找 "traf"，
        // 结果要么让 spanAfter 因乱序废掉整个窗口，要么产生一个“被证明”的错时间点。
        boolean chained = false;
        while (position + 8 <= data.length) {
            if (!isType(data, position + 4, "moof")) {
                if (chained) {
                    // 盒链里这个位置不是 moof：按它自己的 size 跳过（通常是 mdat）。
                    final long boxSize = u32(data, position);
                    if (boxSize >= 8L && boxSize <= data.length - position) {
                        position += (int) boxSize;
                        continue;
                    }
                    // size 不可信，盒链断了：退回逐字节扫描重新找同步点。
                    chained = false;
                }
                position++;
                continue;
            }
            long size = u32(data, position);
            if (size < 8 || size > data.length - position) {
                chained = false;
                position++;
                continue;
            }
            long absolute = dataOffset + position;
            if (absolute + size > fileLength) {
                chained = false;
                position++;
                continue;
            }
            byte[] moof = new byte[(int) size];
            System.arraycopy(data, position, moof, 0, moof.length);
            long timeUs = fragmentTimeUs(moof, timescale, trackId);
            // The local FragmentIndexBuilder only exposes random-access samples.
            // Mirror its first-sample sync check for remote fragments; a valid
            // tfdt on a non-sync fragment is not a safe decoder entry point.
            // tfdt 来自远端的 u64，偏移和大小都校验过，时间却没有：伪造或损坏的
            // decode time 能换算出一个荒谬的时刻，再在 nearest 查找里胜出。
            // 声明时长加一成余量作为上界（声明时长本身可能偏小）。
            if (timeUs >= 0L && (maxTimeUs <= 0L || timeUs <= maxTimeUs)
                    && hasSyncFirstSample(moof, trackId, trexDefaultSampleFlags)) {
                Fragment f = new Fragment();
                f.position = absolute;
                f.end = absolute + size;
                f.size = (int) size;
                f.timeUs = timeUs;
                fragments.add(f);
                // 只有解析通过的 moof 才算对上了盒链起点。
                chained = true;
            }
            position += (int) size;
        }
        if (fragments.isEmpty()) {
            return null;
        }
        long[] times = new long[fragments.size()];
        for (int i = 0; i < fragments.size(); i++) {
            times[i] = fragments.get(i).timeUs;
        }
        // 优先取不晚于目标的最后一个片段；窗口里全是更晚片段时，取最早的那个作为二分边界。
        int best = RemoteFragmentRules.bestAtOrBefore(times, times.length, targetTimeUs);
        if (best < 0) {
            best = 0;
            for (int i = 1; i < times.length; i++) {
                if (times[i] < times[best]) {
                    best = i;
                }
            }
        }
        Fragment chosen = fragments.get(best);
        // 跨度必须来自同一轨道的后继片段；没有后继或时间乱序时返回 -1，区间无法证明。
        chosen.spanUs = RemoteFragmentRules.spanAfter(times, times.length, best);
        if (chosen.spanUs > 0L && best + 1 < fragments.size()) {
            final Fragment next = fragments.get(best + 1);
            chosen.nextPosition = next.position;
            chosen.nextTimeUs = next.timeUs;
        }
        return chosen;
    }

    /**
     * Reads trex.default_sample_flags for the selected video track.
     * A missing trex uses ISO BMFF's zero-valued default, matching the local
     * FragmentIndexBuilder's handling of absent defaults.
     */
    private static long readTrexDefaultSampleFlags(byte[] moov, long trackId) {
        if (moov == null || moov.length < 16 || !isType(moov, 4, "moov")) {
            return 0L;
        }
        long moovSize = u32(moov, 0);
        int moovHeaderSize = 8;
        if (moovSize == 1L) {
            if (moov.length < 16) {
                return 0L;
            }
            moovSize = u64(moov, 8);
            moovHeaderSize = 16;
        }
        if (moovSize < moovHeaderSize || moovSize > moov.length) {
            return 0L;
        }
        final int moovEnd = (int) moovSize;
        int position = moovHeaderSize;
        while (position + 8 <= moovEnd) {
            long size = u32(moov, position);
            int headerSize = 8;
            if (size == 1L) {
                if (position + 16 > moovEnd) {
                    return 0L;
                }
                size = u64(moov, position + 8);
                headerSize = 16;
            }
            if (size < headerSize || size > moovEnd - position) {
                return 0L;
            }
            final int boxEnd = position + (int) size;
            if (isType(moov, position + 4, "mvex")) {
                int child = position + headerSize;
                while (child + 8 <= boxEnd) {
                    long childSize = u32(moov, child);
                    int childHeaderSize = 8;
                    if (childSize == 1L) {
                        if (child + 16 > boxEnd) {
                            return 0L;
                        }
                        childSize = u64(moov, child + 8);
                        childHeaderSize = 16;
                    }
                    if (childSize < childHeaderSize || childSize > boxEnd - child) {
                        return 0L;
                    }
                    if (isType(moov, child + 4, "trex")
                            && childSize >= childHeaderSize + 24L) {
                        final long trexTrackId = u32(moov, child + childHeaderSize + 4);
                        if (trexTrackId == trackId) {
                            return u32(moov, child + childHeaderSize + 20);
                        }
                    }
                    child += (int) childSize;
                }
            }
            position = boxEnd;
        }
        return 0L;
    }

    /**
     * Returns true only when the first sample in the selected video traf is
     * marked sync by trun, tfhd, or trex. A malformed/incomplete sample table
     * cannot be used as a remote decoder entry point.
     */
    private static boolean hasSyncFirstSample(byte[] moof, long trackId,
                                              long trexDefaultSampleFlags) {
        int i = 0;
        while (i + 8 <= moof.length) {
            if (!isType(moof, i + 4, "traf")) {
                i++;
                continue;
            }
            long trafSize = u32(moof, i);
            if (trafSize < 8 || trafSize > moof.length - i) {
                i++;
                continue;
            }
            final int end = (int) (i + trafSize);
            int p = i + 8;
            long foundTrackId = -1L;
            long defaultFlags = trexDefaultSampleFlags;
            long firstSampleFlags = defaultFlags;
            boolean firstSampleFound = false;
            boolean malformed = false;
            while (p + 8 <= end) {
                long childSize = u32(moof, p);
                if (childSize < 8 || childSize > end - p) {
                    malformed = true;
                    break;
                }
                final int childEnd = p + (int) childSize;
                if (isType(moof, p + 4, "tfhd")) {
                    if (childSize < 16L) {
                        malformed = true;
                        break;
                    }
                    final long flags = u32(moof, p + 8) & 0xFFFFFFL;
                    foundTrackId = u32(moof, p + 12);
                    int q = p + 16;
                    if ((flags & 0x000001L) != 0L) {
                        q += 8;
                    }
                    if ((flags & 0x000002L) != 0L) {
                        q += 4;
                    }
                    if ((flags & 0x000008L) != 0L) {
                        q += 4;
                    }
                    if ((flags & 0x000010L) != 0L) {
                        q += 4;
                    }
                    if (q > childEnd) {
                        malformed = true;
                        break;
                    }
                    if ((flags & 0x000020L) != 0L) {
                        if (q + 4 > childEnd) {
                            malformed = true;
                            break;
                        }
                        defaultFlags = u32(moof, q);
                    }
                } else if (isType(moof, p + 4, "trun")
                        && foundTrackId == trackId && !firstSampleFound) {
                    if (childSize < 16L) {
                        malformed = true;
                        break;
                    }
                    final long flags = u32(moof, p + 8) & 0xFFFFFFL;
                    final long sampleCount = u32(moof, p + 12);
                    if (sampleCount > 100000L) {
                        malformed = true;
                        break;
                    }
                    if (sampleCount > 0L) {
                        int q = p + 16;
                        if ((flags & 0x000001L) != 0L) {
                            q += 4;
                        }
                        if (q > childEnd) {
                            malformed = true;
                            break;
                        }
                        long flagsForFirstSample = defaultFlags;
                        final boolean hasFirstSampleFlags = (flags & 0x000004L) != 0L;
                        if (hasFirstSampleFlags) {
                            if (q + 4 > childEnd) {
                                malformed = true;
                                break;
                            }
                            flagsForFirstSample = u32(moof, q);
                            q += 4;
                        }
                        if ((flags & 0x000400L) != 0L) {
                            if ((flags & 0x000100L) != 0L) {
                                q += 4;
                            }
                            if ((flags & 0x000200L) != 0L) {
                                q += 4;
                            }
                            if (q + 4 > childEnd) {
                                malformed = true;
                                break;
                            }
                            // first_sample_flags is the dedicated override for the
                            // first sample; a per-sample flags table must not replace it.
                            if (!hasFirstSampleFlags) {
                                flagsForFirstSample = u32(moof, q);
                            }
                        }
                        firstSampleFlags = flagsForFirstSample;
                        firstSampleFound = true;
                    }
                }
                p = childEnd;
            }
            if (foundTrackId == trackId) {
                return !malformed && firstSampleFound
                        && (firstSampleFlags & 0x00010000L) == 0L;
            }
            i = end;
        }
        return false;
    }

    /**
     * 解析 moof 中 traf 的 tfdt，换算成视频时间（微秒）。
     * 只接受 track_ID 与视频轨道匹配的 traf，避免把音频片段时间当成视频时间；
     * u64 解析出的 ticks 若为负（超过 Long.MAX_VALUE）则拒绝。
     */
    /**
     * 片段时间Us。
     * @param moof byte[]类型的参数 moof
     * @param timescale 长整型类型的参数 timescale
     * @param trackId 长整型类型的参数 trackId
     * @return 整型结果值
     */
    private static long fragmentTimeUs(byte[] moof, long timescale, long trackId) {
        int i = 0;
        while (i + 8 <= moof.length) {
            if (!isType(moof, i + 4, "traf")) {
                i++;
                continue;
            }
            long trafSize = u32(moof, i);
            if (trafSize < 8 || i + trafSize > moof.length) {
                i++;
                continue;
            }
            int end = (int) (i + trafSize);
            int p = i + 8;
            long foundTrackId = 0;
            long ticks = -1L;
            while (p + 8 <= end) {
                long childSize = u32(moof, p);
                if (childSize < 8 || p + childSize > end) {
                    break;
                }
                if (isType(moof, p + 4, "tfhd") && childSize >= 16) {
                    foundTrackId = u32(moof, p + 12);
                } else if (isType(moof, p + 4, "tfdt") && childSize >= 16) {
                    int version = moof[p + 8] & 0xff;
                    if (version == 1 && childSize >= 20) {
                        ticks = u64(moof, p + 12);
                    } else {
                        ticks = u32(moof, p + 12);
                    }
                }
                p += (int) childSize;
            }
            if (trackId <= 0 || foundTrackId == trackId) {
                final long timeUs = RemoteFragmentRules.timeUsFromTicks(ticks, timescale);
                if (timeUs >= 0L) {
                    return timeUs;
                }
            }
            i = end;
        }
        return -1L;
    }

    /** 比较 box 类型字段（大小字段在前 4 字节，类型在随后 4 字节）。 */
    private static boolean isType(byte[] data, int offset, String type) {
        if (offset < 0 || offset + 4 > data.length) {
            return false;
        }
        return (data[offset] & 0xff) == type.charAt(0)
                && (data[offset + 1] & 0xff) == type.charAt(1)
                && (data[offset + 2] & 0xff) == type.charAt(2)
                && (data[offset + 3] & 0xff) == type.charAt(3);
    }

    /** 读取 32 位无符号整数，返回 long 以避免 Java 有符号 int 导致负值。 */
    private static long u32(byte[] data, int offset) {
        return ((long) (data[offset] & 0xff) << 24)
                | ((long) (data[offset + 1] & 0xff) << 16)
                | ((long) (data[offset + 2] & 0xff) << 8)
                | (long) (data[offset + 3] & 0xff);
    }

    /**
     * 读取 64 位无符号整数。若最高位为 1，返回的 long 会是负数；
     * 调用方必须用 RemoteFragmentRules.validDecodeTime 拒绝它。
     */
    /**
     * u64。
     * @param data 数据（byte[]）
     * @param offset 偏移（整数）
     * @return 整型结果值
     */
    private static long u64(byte[] data, int offset) {
        long value = 0;
        for (int i = 0; i < 8; i++) {
            value = (value << 8) | (long) (data[offset + i] & 0xff);
        }
        return value;
    }
}
