/**
 * ZH-COMMENT-BY-AGENT
 * 文件：Mp4IndexExtractorsFactory.java
 * 模块：TMessagesProj/src/main/java/org/telegram/ui/Components
 * 类型：Mp4IndexExtractorsFactory（Mp4索引ExtractorsFactory）、ChunkIndexInjectingExtractor（Chunk索引InjectingExtractor）、RemoteExtendedSeekMap（RemoteExtendedSeekMap）
 * 主要成员：DefaultExtractorsFactory（DefaultExtractorsFactory）、setSeekTarget（设置SeekTarget）、Mp4IndexExtractorsFactory（Mp4索引ExtractorsFactory）、createExtractors（创建Extractors）、hasIndex（是否含有索引）、canSeekTo（能否SeekTo）、coversRemote（coversRemote）、index（索引）、synchronized（synchronized）、lookup（lookup）
 *          w（w）、build（构建）、coveredEndUs（coveredEndUs）、find（查找）
 * 说明：本文件由中文注释引擎自动生成结构化说明；业务语义详见各成员处注释。
 */
package org.telegram.ui.Components;

import android.net.Uri;
import android.util.Log;

import androidx.annotation.Nullable;

import androidx.media3.common.C;
import androidx.media3.extractor.ChunkIndex;
import androidx.media3.extractor.DefaultExtractorsFactory;
import androidx.media3.extractor.Extractor;
import androidx.media3.extractor.ExtractorInput;
import androidx.media3.extractor.ExtractorOutput;
import androidx.media3.extractor.ExtractorsFactory;
import androidx.media3.extractor.PositionHolder;
import androidx.media3.extractor.SeekMap;
import androidx.media3.extractor.SeekPoint;
import androidx.media3.extractor.TrackAwareSeekMap;
import androidx.media3.extractor.TrackOutput;
import androidx.media3.extractor.mp4.FragmentedMp4Extractor;
import androidx.media3.extractor.mp4.Mp4Extractor;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FragmentIndexBuilder;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.seek.NativeSeekMapRules;
import org.telegram.ui.Components.seek.SeekCoverageRules;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 每个播放器实例一个的 extractors 工厂。
 *
 * 为什么包装 ExtractorOutput：media3 没有旧 fork 的 setChunkIndex 钩子，
 * 只能在 extractor 提交 seekMap 时，把库的 fallback（不可 seek）替换成我们准备好的索引。
 * 文件自带真实 sidx 或 mfra/tfra 时优先保留 Media3 的原生 SeekMap，因为它比推导索引更权威。
 *
 * 三个时间概念必须严格分开，混用就会重现“拖到未下载位置跳回开头”：
 * 1) declaredDurationUs：媒体声明的完整时长，只用于显示和时间轴，不代表能 seek 到任意位置；
 * 2) localCoveredEndUs：本地分片索引实际覆盖的时间终点（最后 chunk 起点 + 时长）；
 * 3) remoteProbeInterval：远端探测证明过的 [起点, 终点) 区间，只对目标所在的那个片段有效。
 *
 * 索引在 ExoPlayer 的 loader 线程（createExtractors）里惰性构建，绝不在 UI 线程扫描或联网。
 * PhotoViewer 每次 prepare 新建一个工厂，探测结果只属于这一次 prepare 的目标。
 */
public final class Mp4IndexExtractorsFactory implements ExtractorsFactory {

    private static final String TAG = "FMPIDX";

    /**
     * 只证明了起点、没证明区间长度的锚点，与目标之间允许的最大时间差。
     * 超过这个差距再 seek，用户看到的就是“拖到 16:08，却从 15:24 开始播”，
     * 比停在原地更糟。判据在两处共用：接受探测结果时（acceptProbe）和
     * 算落点字节时（mapUsWithAnchor），保证“说能用”和“算出字节”不会打架。
     */
    private static final long MAX_ANCHOR_GAP_US = 15_000_000L;

    private final DefaultExtractorsFactory delegate = new DefaultExtractorsFactory();

    @Nullable
    private final ChunkIndex prebuiltIndex;
    @Nullable
    private volatile String path;
    private final long docId;
    private final long docSize;
    private final double expectedDurationSec;
    private final boolean notLoading;

    @Nullable
    private volatile ChunkIndex resolvedIndex;
    private volatile boolean attempted;

    /** Native SIDX/MFRA maps emitted by Media3 outrank inferred fallbacks. */
    @Nullable
    private volatile SeekMap nativeSeekMap;

    @Nullable
    private TLRPC.Document seekDocument;
    private int seekAccount;
    private long seekTargetTimeUs;
    private double seekDurationSec;
    /**
     * 最近一次被证明的远端探测结果。三个值必须作为一组同时生效：以前它们是三个
     * 独立的 volatile 字段，读取方（loader 线程的 getSeekPoints、UI 线程的
     * canSeekTo）可能读到“新的 point 配旧的 span”，从而把 seek 交到错误的片段。
     * 现在合成一个不可变对象，用一次引用赋值发布。
     */
    @Nullable
    private volatile RemoteSeekState remoteState;

    /** 一次远端探测的完整结果，发布后不再修改。 */
    private static final class RemoteSeekState {
        final SeekPoint point;
        @Nullable
        final SeekPoint nextPoint;
        final long spanUs;

        RemoteSeekState(SeekPoint point, @Nullable SeekPoint nextPoint, long spanUs) {
            this.point = point;
            this.nextPoint = nextPoint;
            this.spanUs = spanUs;
        }
    }
    /** 上一次后台重扫的时间，防止重试循环里每秒扫一次大文件。 */
    private volatile long lastRefreshAtMs;
    /** path 为空时的迟探测回调；只查本地文件，不发网络请求。 */
    @Nullable
    private volatile PathResolver pathResolver;

    /** 迟探测本地路径：prepare 时文件还没生成，播放开始后才出现。 */
    @FunctionalInterface
    public interface PathResolver {
        @Nullable
        String resolve();
    }
    /** 同一时刻只跑一轮远端探测；连续拖动时只保留最后一个目标。 */
    private final Object probeLock = new Object();
    private boolean probeInFlight;
    private long queuedProbeTargetUs = -1L;
    @Nullable
    private TLRPC.Document queuedProbeDoc;
    private int queuedProbeAccount;
    private double queuedProbeDurationSec;
    /** 排队目标允许的请求数；MISS 重探只给 1~2 次外推，不能整轮重来。 */
    private int queuedProbeMaxProbes;
    @Nullable
    private Runnable queuedProbeDone;

    /**
     * 为本次 prepare 设置需要探测的远端目标。必须在第一次 createExtractors 之前调用。
     *
     * 为什么由 PhotoViewer 传入而不是工厂自己猜：目标来自用户拖动/续播恢复，
     * 属于 PhotoViewer 的待重放 seek；工厂只在 loader 线程使用它发探测请求。
     * 所有网络工作都留在 索引() 里，UI 线程不会阻塞。
     */
    public void setSeekTarget(@Nullable TLRPC.Document document, int account,
                              long targetTimeUs, double durationSec) {
        this.seekDocument = document;
        this.seekAccount = account;
        this.seekTargetTimeUs = targetTimeUs;
        this.seekDurationSec = durationSec;
    }

    /** 立即模式：调用方已经构建好索引时直接传入，不再扫描或探测。 */
    public Mp4IndexExtractorsFactory(@Nullable ChunkIndex prebuiltIndex) {
        this.prebuiltIndex = prebuiltIndex;
        this.path = null;
        this.docId = 0;
        this.docSize = 0;
        this.expectedDurationSec = 0;
        this.notLoading = false;
        this.resolvedIndex = prebuiltIndex;
        this.attempted = true;
    }

    /** Lazy mode:  scan runs 在  loader 线程 inside createExtractors. */
    public Mp4IndexExtractorsFactory(@Nullable String path, long docId, long docSize,
                                     double expectedDurationSec, boolean notLoading) {
        this.prebuiltIndex = null;
        this.path = path;
        this.docId = docId;
        this.docSize = docSize;
        this.expectedDurationSec = expectedDurationSec;
        this.notLoading = notLoading;
    }

    @Override
    public Extractor[] createExtractors() {
        return stamp(delegate.createExtractors());
    }

    @Override
    public Extractor[] createExtractors(Uri uri, Map<String, List<String>> responseHeaders) {
        return stamp(delegate.createExtractors(uri, responseHeaders));
    }

    /**
     * 无副作用的查询：本次 prepare 是否已经拿到可用的 seek 映射。
     * 不能在这里触发探测，否则 UI 线程会被网络请求阻塞。
     */
    public boolean hasIndex() {
        // Native SIDX and MFRA maps are both real time-to-byte mappings. MFRA is
        // TrackAwareSeekMap; its default getSeekPoints() selects the primary video track.
        SeekMap nativeMap = nativeSeekMap;
        boolean hasNative = nativeMap instanceof TrackAwareSeekMap && nativeMap.isSeekable();
        return NativeSeekMapRules.hasManagedIndex(attempted, resolvedIndex != null,
                remoteState != null, hasNative);
    }

    /**
     * 当前映射能否把目标时间解析成真实字节位置。
     * 优先接受 Media3 原生完整索引；没有原生索引时，本地只认实际覆盖区间，
     * 远端只认探测证明过的左闭右开区间，不使用固定秒数容差。
     */
    public boolean canSeekTo(long timeUs) {
        if (!attempted) {
            return false;
        }
        // A passed-through native map is usable only when it resolves this target
        // to non-negative byte positions. MFRA's timeUs=0 before its first TFRA entry
        // is a timestamp; the actual byte position is firstMediaDataPosition.
        SeekMap nativeMap = nativeSeekMap;
        if (nativeMap instanceof TrackAwareSeekMap && nativeMap.isSeekable()) {
            SeekMap.SeekPoints points = nativeMap.getSeekPoints(timeUs);
            if (NativeSeekMapRules.hasUsableNativeSeekPoints(
                    true, true, true, points.first.position, points.second.position)) {
                return true;
            }
        }
        ChunkIndex local = resolvedIndex;
        if (local != null) {
            // 只认“最后一片起点 + 实测片段跨度”的证明终点。最后一片的 duration 是全片
            // 时长（为了显示用），拿它判断覆盖会让未下载区域被误判为可 seek。
            final long provenEndUs = SeekCoverageRules.provenEndUs(local.timesUs,
                    local.durationsUs, local.sizes, local.offsets, local.length, docSize);
            if (provenEndUs >= 0L && timeUs >= 0L && timeUs <= provenEndUs) {
                return true;
            }
        }
        final RemoteSeekState remote = remoteState;
        if (remote != null && SeekCoverageRules.coversRemote(
                remote.point.timeUs, remote.point.timeUs + remote.spanUs, timeUs)) {
            return true;
        }
        // 有锚点就必须能落地，不能因为目标落在锚点那 10 秒之外就判“不可 seek”。
        // 真机日志 01_21_58（doc=13210362）：PROBE-OK t=1170120000 span=10000000，
        // 可回包时最新目标已经漂到 1180256ms，只越过区间末端 136ms 就 MISS，整轮
        // 7 秒白等；再探一轮又 MISS，最后钳到 coveredEndMs=-1，用户看到的是“拖了
        // 什么都没发生”。目标漂移是探测太慢的必然结果，不能拿它当结果无效的理由。
        return mapUsWithAnchor(timeUs) >= 0L;
    }

    /**
     * 用最近一次被证明的 (时间, 字节) 锚点，为证明区间之外、但离锚点不远的目标
     * 给出一个可以开播的字节位置。
     *
     * <p>只会返回锚点本身的 moof 起点，从不插值或外推。返回 -1 表示“没有可信
     * 参照”，调用方必须继续探测或钳位，绝不能凭空猜一个位置去 open 数据源。
     */
    private long mapUsWithAnchor(long timeUs) {
        final RemoteSeekState state = remoteState;
        if (state == null || timeUs < 0L || docSize <= 0L) {
            return -1L;
        }
        final SeekPoint anchor = state.point;
        // 只返回被证明过的 moof 起点字节，不做任何插值或外推。
        //
        // 以前有后继同步点时会按 anchor→next 线性插值：mapped = anchor.pos +
        // (t - anchor.t) * dp / dt。插值出来的字节几乎总落在 mdat 中间而不是 moof
        // 边界，FragmentedMp4Extractor 不会在 mdat 里重新同步，结果就是解析错误或
        // 一直转圈。而且那条分支没有距离上限，任意时间都能映射出一个字节，
        // canSeekTo() 因此对任何目标都返回 true。
        //
        // 现在规则只有一条：目标落在锚点之后 MAX_ANCHOR_GAP_US 以内，就从锚点
        // （一个真实的 moof 起点）开始播，由 Media3 丢弃目标之前的样本；否则返回
        // -1，让上层继续探测或钳位。落在 [anchor, next) 证明区间内的目标已经被
        // coversRemote 分支精确处理，走不到这里。
        if (timeUs < anchor.timeUs || timeUs - anchor.timeUs > MAX_ANCHOR_GAP_US) {
            FileLog.d("FMPIDX ABPV: SEEK-ANCHOR-REJECT time=" + timeUs
                    + " anchorT=" + anchor.timeUs + " pos=" + anchor.position
                    + " gapMs=" + ((timeUs - anchor.timeUs) / 1000L) + " why=too-far");
            return -1L;
        }
        final long mapped = anchor.position;
        // 不做 4096 对齐：anchor.position 就是 moof 的起始字节，向下对齐会把它挪到
        // 前一个片段的 mdat 里。打开本地流不要求对齐，只有远端 upload.getFile
        // 才要求，而那条路径在 RemoteSeekProbe 里自己对齐。
        if (mapped < 0L || mapped >= docSize) {
            return -1L;
        }
        return mapped;
    }

    /**
     * 当前本地索引覆盖的时间终点（毫秒），没有任何覆盖时返回 -1。
     * UI 线程只读 volatile 字段，不做扫描。
     */
    public long coveredEndMs() {
        ChunkIndex idx = resolvedIndex;
        if (idx == null) {
            return -1L;
        }
        long endUs = SeekCoverageRules.provenEndUs(idx.timesUs, idx.durationsUs,
                idx.sizes, idx.offsets, idx.length, docSize);
        return endUs > 0L ? endUs / 1000L : -1L;
    }

    /** 是否具备后台重建本地索引的条件：有文件路径，且不是调用方直接传索引的立即模式。 */
    public boolean canRefreshIndex() {
        return prebuiltIndex == null && (path != null || pathResolver != null);
    }

    /** 由 PhotoViewer 注入迟探测；null 表示不做。 */
    public void setPathResolver(@Nullable PathResolver resolver) {
        this.pathResolver = resolver;
    }

    /**
     * 重新扫描本地文件，把下载增长的片段并进索引。必须在后台线程调用。
     *
     * 这是“不重建播放器”的前提：LiveChunkSeekMap 直接读 resolvedIndex，
     * 所以这里更新完，下一次 getSeekPoints 就能用到更大的覆盖范围。
     *
     * @return true 表示索引确实变大（或从无到有）
     */
    public boolean refreshIndex() {
        if (prebuiltIndex != null) {
            return false;
        }
        final long now = System.currentTimeMillis();
        if (now - lastRefreshAtMs < 1000L) {
            return false;
        }
        lastRefreshAtMs = now;
        if (path == null) {
            // 冷启动时 prepare 拿不到本地文件；下载开始后 temp 才出现。
            // 这里只做存在性检查，拿不到就保持现状（全部 HOLD）。
            final PathResolver resolver = pathResolver;
            final String latePath = resolver != null ? resolver.resolve() : null;
            if (latePath == null) {
                return false;
            }
            path = latePath;
            FileLog.d("FMPIDX ABPV: PATH-LATE doc=" + docId + " path=" + latePath);
        }
        ChunkIndex fresh = FragmentIndexBuilder.build(path, docId, docSize,
                expectedDurationSec, notLoading);
        if (fresh == null) {
            return false;
        }
        ChunkIndex old = resolvedIndex;
        if (old != null && fresh.length <= old.length) {
            return false;
        }
        resolvedIndex = fresh;
        // canSeekTo 的第一道门就是 attempted；刷新成功后必须一起置位，
        // 否则新索引虽然存在，所有目标仍被判“不可 seek”。
        attempted = true;
        FileLog.d("FMPIDX ABPV: INDEX-REFRESH old=" + (old != null ? old.length : -1)
                + " new=" + fresh.length + " coveredEndMs=" + coveredEndMs());
        return true;
    }

    /**
     * 是否具备远端定位条件：有本地索引当起点，有文档信息能发请求。
     * 只做状态判断，不发请求，可以在 UI 线程调用。
     */
    public boolean canProbeRemote() {
        // 早期版本要求本地索引已建立，结果"刚打开、还没扫出索引"的未下载视频
        // 完全无法定位：拖动后既不 seek 也不探测，画面继续在片头播，观感就是跳回开头。
        // 远端探测只依赖文档信息（document + 完整长度），不依赖本地索引。
        return prebuiltIndex == null && docSize > 0L;
    }

    /**
     * 后台探测目标时间对应的远端字节位置。
     *
     * 为什么必须异步且不阻塞播放：探测要发几次 1MB 的范围请求，最长 30 秒。
     * 阻塞 UI 或暂停播放都会让“拖到未下载区域”重新变成卡死。
     * 回调固定在 UI 线程，调用方负责校验请求是否已经过期。
     *
     * @param maxProbes 本轮最多发几个范围请求；<=0 用默认上限。
     *                  已有锚点的重探传小值，把“目标只挪了几秒”压成一两次外推。
     * @return true 表示已接收（可能排在当前探测之后）；false 表示条件不具备，调用方走兜底
     */
    public boolean probeRemoteAsync(@Nullable TLRPC.Document document, int account,
                                    long targetTimeUs, double durationSec, int maxProbes,
                                    @Nullable Runnable whenDone) {
        if (!canProbeRemote() || document == null || targetTimeUs <= 0L
                || Double.isNaN(durationSec) || Double.isInfinite(durationSec)
                || durationSec <= 0) {
            return false;
        }
        synchronized (probeLock) {
            if (probeInFlight) {
                // 只保留最后一个目标：用户连续拖动时，过期目标不必各发一轮请求。
                queuedProbeDoc = document;
                queuedProbeAccount = account;
                queuedProbeTargetUs = targetTimeUs;
                queuedProbeDurationSec = durationSec;
                queuedProbeMaxProbes = maxProbes;
                queuedProbeDone = whenDone;
                return true;
            }
            probeInFlight = true;
        }
        startProbe(document, account, targetTimeUs, durationSec, maxProbes, whenDone);
        return true;
    }

    private void startProbe(@Nullable TLRPC.Document document, int account,
                            long targetTimeUs, double durationSec, int maxProbes,
                            @Nullable Runnable whenDone) {
        final String localPath = path;
        final long fileLength = docSize;
        // 已发出的探测不因“队列里有新目标”而中止：中止等于这一轮一个字节都没落地，
        // 用户连续拖动时永远跑不完，和预览那边的 D1 是同一种错误。
        // 新目标只顶掉“还没发出”的那一轮（见 probeRemoteAsync 的队列）；
        // 在飞这轮跑完后 acceptProbe 会把锚点留下，下一轮拿它当起点，通常一两次请求就够。
        Thread thread = new Thread(() -> {
            try {
                RemoteSeekProbe.ProbeResult probed = RemoteSeekProbe.find(
                        account, document, localPath, fileLength, targetTimeUs, durationSec,
                        maxProbes,
                        () -> false);
                acceptProbe(probed, targetTimeUs);
            } catch (Throwable e) {
                FileLog.e(e);
            } finally {
                final boolean drained = drainProbeQueue();
                if (!drained && whenDone != null) {
                    // 队列没接手（正常跑完，或排队目标已被 clear 掉）：照常回调。
                    // 队列接手了则由那一轮带着最新目标回调，这里静默。
                    AndroidUtilities.runOnUIThread(whenDone);
                }
            }
        }, "RemoteSeekProbe");
        thread.setDaemon(true);
        thread.start();
    }

    /** @return true 表示已经带着队列里的目标重新起了一轮，旧的这轮不必再回调。 */
    private boolean drainProbeQueue() {
        final TLRPC.Document doc;
        final int account;
        final long targetUs;
        final double durationSec;
        final int maxProbes;
        final Runnable done;
        synchronized (probeLock) {
            if (queuedProbeTargetUs <= 0L || queuedProbeDoc == null) {
                queuedProbeTargetUs = -1L;
                probeInFlight = false;
                return false;
            }
            doc = queuedProbeDoc;
            account = queuedProbeAccount;
            targetUs = queuedProbeTargetUs;
            durationSec = queuedProbeDurationSec;
            maxProbes = queuedProbeMaxProbes;
            done = queuedProbeDone;
            queuedProbeTargetUs = -1L;
            queuedProbeDoc = null;
            queuedProbeDone = null;
        }
        startProbe(doc, account, targetUs, durationSec, maxProbes, done);
        return true;
    }

    /** 只接受能证明“目标落在这一片区间内、片段在文件内、且位于已覆盖字节之后”的结果。 */
    private void acceptProbe(@Nullable RemoteSeekProbe.ProbeResult probed, long targetTimeUs) {
        acceptProbe(probed, targetTimeUs, resolvedIndex);
    }

    /**
     * 接受远端探测结果的唯一实现。{@code index()} 在 resolvedIndex 发布之前调用，
     * 所以本地索引作为参数传入，而不是读字段。
     */
    private void acceptProbe(@Nullable RemoteSeekProbe.ProbeResult probed, long targetTimeUs,
                             @Nullable ChunkIndex idx) {
        if (probed == null || probed.point == null) {
            FileLog.d("FMPIDX ABPV: PROBE-FAIL target=" + targetTimeUs);
            return;
        }
        final long start = probed.point.timeUs;
        final long end = start + probed.spanUs;
        final long coveredEndBytes = idx != null
                ? SeekCoverageRules.coveredBytes(idx.sizes, idx.offsets, idx.length) : -1L;
        // spanUs==0 表示“只证明了这条锚点的起点，没证明区间长度”（后继关键帧在窗口外）。
        // 这种结果依然可用：起点时间和字节位置都是实测的，落地最多提前到片段起点。
        // 要求区间包含目标只是为了让“精确落点”更近，不该成为丢掉锚点的理由。
        final boolean anchorOnly = probed.spanUs <= 0L && start <= targetTimeUs;
        if (anchorOnly && targetTimeUs - start > MAX_ANCHOR_GAP_US) {
            // 锚点是真的，但离目标太远：接受它就等于让 canSeekTo 返回 true，
            // 而 mapUsWithAnchor 又会因为同一个门槛返回 -1，最后 seek 悬在空中。
            // 真机 06_29_09：目标 968.2s，返回的锚点 t=924.5s，差了 43.7 秒。
            // 这里直接判失败，让上层继续探测；预算用完由 8 秒保底收尾。
            FileLog.d("FMPIDX ABPV: PROBE-REJECT-GAP target=" + targetTimeUs
                    + " start=" + start + " gapMs=" + ((targetTimeUs - start) / 1000L)
                    + " pos=" + probed.point.position);
            return;
        }
        if (anchorOnly) {
            // 只用起点证明的退路结果，不能顶掉一个已经能覆盖目标的精确区间：
            // 否则一轮较差的探测会把上一轮“区间已证明”的结果覆盖成 15 秒容差。
            final RemoteSeekState cur = remoteState;
            if (cur != null && SeekCoverageRules.coversRemote(
                    cur.point.timeUs, cur.point.timeUs + cur.spanUs, targetTimeUs)) {
                FileLog.d("FMPIDX ABPV: PROBE-OK-KEEP pos=" + cur.point.position
                        + " t=" + cur.point.timeUs + " span=" + cur.spanUs
                        + " target=" + targetTimeUs);
                return;
            }
        }
        final boolean covers = anchorOnly
                || SeekCoverageRules.coversRemote(start, end, targetTimeUs);
        if (covers
                && SeekCoverageRules.validProbe(start, Math.max(end, start + 1L),
                        probed.point.position, probed.size, docSize,
                        Math.max(0L, coveredEndBytes))) {
            remoteState = new RemoteSeekState(probed.point, probed.nextPoint, probed.spanUs);
            FileLog.d("FMPIDX ABPV: PROBE-OK pos=" + probed.point.position
                    + " t=" + start + " span=" + probed.spanUs
                    + " anchorOnly=" + anchorOnly
                    + " target=" + targetTimeUs
                    + " landedDeltaMs=" + ((targetTimeUs - start) / 1000L)
                    + " provenSpanMs=" + (probed.spanUs / 1000L)
                    + " coveredBytes=" + coveredEndBytes
                    + " beyond=" + (coveredEndBytes < 0L ? "unknown"
                            : String.valueOf(probed.point.position > coveredEndBytes)));
        } else {
            FileLog.d("FMPIDX ABPV: PROBE-REJECT target=" + targetTimeUs
                    + " start=" + start + " span=" + probed.spanUs
                    + " pos=" + probed.point.position
                    + " coveredBytes=" + coveredEndBytes
                    + " beyond=" + (coveredEndBytes < 0L ? "unknown"
                            : String.valueOf(probed.point.position > coveredEndBytes)));
        }
    }

    /**
     * 惰性解析索引：只在 loader 线程执行一次（attempted 保证幂等）。
     *
     * 顺序：先按文档 id 查持久化索引（文件删掉后仍可用），再扫描本地临时文件；
     * 都拿不到可用覆盖时才联网探测目标片段。
     *
     * 注意 resolvedIndex 可能为 空值（没有任何索引），此时不能把“没有索引”缓存成
     * “可 seek”——canSeekTo 会如实返回 假，调用方因此延迟 seek 而不是交给 media3 归零。
     */
    @Nullable
    private ChunkIndex index() {
        if (prebuiltIndex != null) {
            return prebuiltIndex;
        }
        if (!attempted) {
            synchronized (this) {
                if (!attempted) {
                    // 1) 先按文档身份查持久化索引。
                    // 只要文档 id 不变，即使本地文件被删掉，这份索引仍然可用；
                    // 此时 seek 只是把时间映射到文件字节偏移，不依赖本地是否还有数据。
                    ChunkIndex idx = FragmentIndexBuilder.lookup(docId, docSize, expectedDurationSec);
                    if (idx != null) {
                        Log.w(TAG, "index source=persisted chunks=" + idx.length + " doc=" + docId);
                    } else if (path != null) {
                        // 2) 没有持久化索引时扫描本地文件。
                        // 对已下载完整的文件会构建完整索引并落盘，
                        // 这样之后同一个文档再播放时可以直接查到，不必重复扫描。
                        idx = FragmentIndexBuilder.build(path, docId, docSize,
                                expectedDurationSec, notLoading);
                        Log.w(TAG, "index source=scan result="
                                + (idx != null ? "chunks=" + idx.length : "null") + " doc=" + docId);
                    } else {
                        Log.w(TAG, "index missing doc=" + docId + " size=" + docSize
                                + " (no persisted copy, no local file)");
                    }
                    // 本地索引的时间覆盖终点与字节覆盖边界必须分别计算，绝不能混用单位。
                    // 目标超出时间覆盖才启动远端探测；探测结果还要通过字节边界校验。
                    final long coveredEndUs = idx != null
                            ? SeekCoverageRules.provenEndUs(idx.timesUs, idx.durationsUs,
                                    idx.sizes, idx.offsets, idx.length, docSize)
                            : -1L;
                    if (seekTargetTimeUs > 0 && seekDocument != null
                            && (idx == null || seekTargetTimeUs > coveredEndUs)) {
                        RemoteSeekProbe.ProbeResult probed = RemoteSeekProbe.find(
                                seekAccount, seekDocument, path, docSize,
                                seekTargetTimeUs, seekDurationSec, 0,
                                () -> {
                                    synchronized (probeLock) {
                                        return queuedProbeTargetUs > 0L;
                                    }
                                });
                        // 接受逻辑和播放中异步探测共用 acceptProbe：以前这里内联了
                        // 一份略有出入的副本（少了“不顶掉已覆盖精确区间”的检查，日志也
                        // 走 Log.w 而不是 FileLog），两份容易改歪。idx 还没发布到
                        // resolvedIndex，所以显式传进去。
                        acceptProbe(probed, seekTargetTimeUs, idx);
                    }
                    resolvedIndex = idx;
                    attempted = true;
                }
            }
        }
        return resolvedIndex;
    }

    /**
     * 给DefaultExtractorsFactory 产出的 MP4 提取器各套一层包装。
     * 分片 MP4 走 FragmentedMp4Extractor（MfraSeekMap），普通 MP4 走 Mp4Extractor
     * （Mp4SeekMap，moov 样本表给出的整片 time→byte 映射）。两者都是真实的
     * TrackAwareSeekMap，只有都捕获到，canSeekTo 才不会误判“无覆盖”。
     * 即使 索引 和远端点都为空也要包装，这样有索引和无索引走完全相同的代码路径，
     * 避免“某条路径忘了注入”导致静默归零。
     */
    private Extractor[] stamp(Extractor[] extractors) {
        ChunkIndex idx = index();
        int n = 0;
        for (int i = 0; i < extractors.length; i++) {
            if (extractors[i] instanceof FragmentedMp4Extractor
                    || extractors[i] instanceof Mp4Extractor) {
                // Always wrap, even with a null index: keeps the path identical for both cases.
                extractors[i] = new ChunkIndexInjectingExtractor(extractors[i], idx,
                        expectedDurationSec);
                n++;
            }
        }
        Log.w(TAG, "stamp wrapped=" + n + " idx="
                + (idx != null ? "chunks=" + idx.length : "null"));
        return extractors;
    }

    private final class ChunkIndexInjectingExtractor implements Extractor {

        private final Extractor delegate;
        @Nullable
        private final ChunkIndex chunkIndex;
        private final double durationSec;

        // 远端探测结果不在这里快照：LiveChunkSeekMap 每次都读工厂上最新的
        // remoteState，这样播放中完成的探测不用重建播放器就能生效。
        ChunkIndexInjectingExtractor(Extractor delegate, @Nullable ChunkIndex chunkIndex,
                                     double durationSec) {
            this.delegate = delegate;
            this.chunkIndex = chunkIndex;
            this.durationSec = durationSec;
        }

        @Override
        public void init(ExtractorOutput output) {
            // TrackAwareSeekMap can expose separate indexes per track. ProgressiveMediaPeriod
            // currently calls the track-agnostic getSeekPoints(), so accept MFRA only when its
            // default primary stream (video when present, otherwise audio) has an index.
            final List<Integer> videoTrackIds = new ArrayList<>();
            final List<Integer> audioTrackIds = new ArrayList<>();
            delegate.init(new ExtractorOutput() {
                @Override
                public TrackOutput track(int id, int type) {
                    if (type == C.TRACK_TYPE_VIDEO) {
                        videoTrackIds.add(id);
                    } else if (type == C.TRACK_TYPE_AUDIO) {
                        audioTrackIds.add(id);
                    }
                    return output.track(id, type);
                }

                @Override
                public void endTracks() {
                    output.endTracks();
                }

                /**
                 * extractor 提交 seekMap 时做分流：
                 * - 真实 sidx 的 ChunkIndex 原样放行；
                 * - MFRA 的 MfraSeekMap 也原样放行：它实现 TrackAwareSeekMap，
                 *   getSeekPoints() 返回所选主轨道的实际随机访问 moof 偏移；
                 * - 其他未知的 seekable map 仍然拦截，避免未经验证的偏移进入 DataSource。
                 */
                @Override
                public void seekMap(SeekMap seekMap) {
                    FileLog.d("FMPIDX ABPV: SEEKMAP t=" + android.os.SystemClock.elapsedRealtime()
                            + " type=" + seekMap.getClass().getSimpleName()
                            + " seekable=" + seekMap.isSeekable()
                            + " trackAware=" + (seekMap instanceof TrackAwareSeekMap)
                            + " chunks=" + (seekMap instanceof ChunkIndex ? ((ChunkIndex) seekMap).length : -1)
                            + " localIdx=" + (chunkIndex != null)
                            + " remotePoint=" + (remoteState != null));
                    boolean hasTrackAwarePrimaryIndex = false;
                    if (seekMap instanceof TrackAwareSeekMap && seekMap.isSeekable()) {
                        TrackAwareSeekMap trackAwareSeekMap = (TrackAwareSeekMap) seekMap;
                        List<Integer> primaryTrackCandidates =
                                videoTrackIds.isEmpty() ? audioTrackIds : videoTrackIds;
                        for (int trackId : primaryTrackCandidates) {
                            if (trackAwareSeekMap.isSeekable(trackId)) {
                                hasTrackAwarePrimaryIndex = true;
                                break;
                            }
                        }
                    }
                    final boolean passThrough = NativeSeekMapRules.shouldPassThrough(
                            seekMap instanceof ChunkIndex,
                            hasTrackAwarePrimaryIndex,
                            seekMap.isSeekable());
                    FileLog.d("FMPIDX ABPV: SEEKMAP-EMIT t=" + android.os.SystemClock.elapsedRealtime()
                            + " passThrough=" + passThrough
                            + " trackAwarePrimary=" + hasTrackAwarePrimaryIndex
                            + " nativeType=" + seekMap.getClass().getSimpleName());
                    if (passThrough) {
                        // 真实 sidx ChunkIndex：原样放行。
                        nativeSeekMap = seekMap;
                        // 状态一致性：canSeekTo/hasIndex 只看 resolvedIndex/remotePoint，
                        // 若不同步，真实索引已交给播放器却仍被判"不可 seek"，会无谓重建。
                        // 放行的可信 ChunkIndex 同步为自管状态源（与本地扫描索引同字段）。
                        if (NativeSeekMapRules.syncResolvedFromNative(
                                passThrough, seekMap instanceof ChunkIndex)
                                && seekMap instanceof ChunkIndex) {
                            resolvedIndex = (ChunkIndex) seekMap;
                        }
                        output.seekMap(seekMap);
                        return;
                    }
                    // This callback replaces the previous map. Never let a stale native
                    // mapping authorize a seek after a different map was emitted.
                    nativeSeekMap = null;
                    final long declaredDurationUs = (long) (durationSec * 1000000.0);
                    // 一律注入动态 map。
                    //
                    // 早期实现只在"已经有索引或已有探测点"时注入，否则原样输出原生
                    // Unseekable。问题在于 seekMap 是 prepare 阶段定的，media3 之后
                    // 不会再查询：用户打开一个还没建索引的视频，media3 当场认定不可
                    // seek，后面就算远端探测成功、resolvedIndex 建好，画面也永远停在
                    // 片头——正是"拖了跳开头"的由来。
                    //
                    // 注入后没人会误 seek 到 0：PhotoViewer 发 seek 前必查 canSeekTo，
                    // 没数据时它为 false，调用方只保留目标、不发 seek。
                    output.seekMap(new LiveChunkSeekMap(declaredDurationUs));
                }
            });
        }

        @Override
        public int read(ExtractorInput input, PositionHolder seekPosition) throws IOException {
            return delegate.read(input, seekPosition);
        }

        @Override
        public void seek(long position, long timeUs) {
            delegate.seek(position, timeUs);
        }

        @Override
        public void release() {
            delegate.release();
        }

        @Override
        public boolean sniff(ExtractorInput input) throws IOException {
            return delegate.sniff(input);
        }
    }

    /**
     * 动态本地索引 map：每次 getSeekPoints 都读最新的 resolvedIndex。
     *
     * 为什么不用 ChunkIndex 实例直接提交：ChunkIndex 不可变，下载增长后必须重建，
     * 而重建播放器正是“拖到后面又回开头”的来源。这里只换索引引用，不换播放器。
     * 超出覆盖范围时 ChunkIndex 自己会钳到最后一个已索引片段，
     * 所以即使目标没下载完也不会回到 0。
     */
    private final class LiveChunkSeekMap implements SeekMap {

        private final long declaredDurationUs;

        LiveChunkSeekMap(long declaredDurationUs) {
            this.declaredDurationUs = declaredDurationUs;
        }

        @Override
        public boolean isSeekable() {
            return true;
        }

        @Override
        public long getDurationUs() {
            if (declaredDurationUs > 0L) {
                return declaredDurationUs;
            }
            ChunkIndex idx = resolvedIndex;
            long endUs = idx != null
                    ? SeekCoverageRules.coveredEndUs(idx.timesUs, idx.durationsUs, idx.length)
                    : -1L;
            return endUs > 0L ? endUs : C.TIME_UNSET;
        }

        @Override
        public SeekPoints getSeekPoints(long timeUs) {
            // 远端探测点优先：它证明过目标落在这一片里，比“钳到已覆盖末尾”精确得多。
            // 读 volatile 字段而不是构造参数，探测能在播放过程中完成，不必重建播放器。
            // 一次性读进局部变量：point/next/span 必须来自同一轮探测。
            final RemoteSeekState state = remoteState;
            if (state != null && SeekCoverageRules.coversRemote(
                    state.point.timeUs, state.point.timeUs + state.spanUs, timeUs)) {
                final SeekPoint remote = state.point;
                final SeekPoint next = state.nextPoint;
                if (next != null && next.timeUs > remote.timeUs
                        && next.timeUs == remote.timeUs + state.spanUs
                        && next.position > remote.position) {
                    return new SeekPoints(remote, next);
                }
                return new SeekPoints(remote);
            }
            ChunkIndex idx = resolvedIndex;
            // 本地索引没覆盖这个目标时，先用锚点外推，再考虑“钳到已覆盖末尾”。
            // 顺序不能反：ChunkIndex 对越界目标返回最后一片的起点，那正是用户抱怨的
            // “拖了却停在已下载的地方”。只有连锚点都没有时才允许回退到钳位。
            final long provenEndUs = idx != null
                    ? SeekCoverageRules.provenEndUs(idx.timesUs, idx.durationsUs,
                            idx.sizes, idx.offsets, idx.length, docSize)
                    : -1L;
            if (provenEndUs < 0L || timeUs > provenEndUs) {
                final long anchored = mapUsWithAnchor(timeUs);
                if (anchored >= 0L) {
                    final RemoteSeekState s = remoteState;
                    FileLog.d("FMPIDX ABPV: SEEK-ANCHOR time=" + timeUs + " pos=" + anchored
                            + " anchorT=" + (s != null ? s.point.timeUs : -1L)
                            + " anchorPos=" + (s != null ? s.point.position : -1L)
                            + " provenEndUs=" + provenEndUs + " size=" + docSize);
                    // SeekPoint 的时间必须是锚点自己的时间，而不是目标时间：这个字节
                    // 位置是锚点片段的起点。把目标时间标在锚点字节上，等于告诉 Media3
                    // “这里就是目标”，它会把锚点处的样本当成目标时刻的样本，时间轴
                    // 和画面对不上，最多错开 MAX_ANCHOR_GAP_US。用锚点时间，Media3
                    // 会从锚点开始解码，再丢弃目标之前的样本，落点是准确的。
                    final long anchorTimeUs = s != null ? s.point.timeUs : timeUs;
                    return new SeekPoints(new SeekPoint(anchorTimeUs, anchored));
                }
            }
            if (idx == null) {
                // 索引还没建好（新建播放器的 prepare 阶段）时，绝不能返回 START：
                // media3 会把任何“映射到 byte 0”的 seek 当成回到片头。
                // 说明：01_22_25 那次 JUMP-DETECTED 1200902→0 已核实是新播放器实例
                // 尚未 seek 的初始 0，不是本分支造成的（那次走的是 SEEK-UNCOVERED →
                // 探测，压根没发 seek）。这个分支是防御：只要有人在这时发 seek，
                // 也给他一个比例估计，而不是 0。
                // 按字节/时长比例给一个估计位置：这个映射 SEEK-EXACT 路径一直在用
                // （目标 814518ms → off=102880945），落地后由 extractor 向前找 moof。
                final long durationUs = declaredDurationUs > 0L
                        ? declaredDurationUs
                        : (long) (expectedDurationSec * 1_000_000.0);
                if (durationUs > 0L && docSize > 0L && timeUs > 0L) {
                    long estimated = (long) ((double) timeUs / (double) durationUs
                            * (double) docSize);
                    estimated = Math.max(0L, Math.min(estimated, docSize - 1L));
                    estimated -= estimated % 4096L;
                    FileLog.d("FMPIDX ABPV: SEEK-EST-NOIDX time=" + timeUs
                            + " pos=" + estimated + " size=" + docSize
                            + " dur=" + durationUs);
                    return new SeekPoints(new SeekPoint(timeUs, estimated));
                }
                return new SeekPoints(SeekPoint.START);
            }
            // ChunkIndex 对超出覆盖的 timeUs 返回最后一个 chunk 的起点，即“夹到覆盖末尾”。
            return idx.getSeekPoints(timeUs);
        }
    }
}
