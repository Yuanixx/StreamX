/**
 * ZH-COMMENT-BY-AGENT
 * 文件：Mp4IndexExtractorsFactory.java
 * 模块：TMessagesProj/src/main/java/org/telegram/ui/Components
 * 类型：Mp4IndexExtractorsFactory（Mp4索引ExtractorsFactory）、ChunkIndexInjectingExtractor（Chunk索引InjectingExtractor）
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
 * 只能在 extractor 提交 seekMap 时，把库的 fallback 换成我们自己的映射外壳。
 * 原生 sidx / mfra 索引仍然被采信，但统一经过 {@link AdaptiveSeekMap} 暴露给播放器：
 * 外壳恒为 seekable，索引晚到时原地更新，播放器不必重建。
 *
 * 三个时间概念必须严格分开，混用就会重现“拖到未下载位置跳回开头”：
 * 1) declaredDurationUs：媒体声明的完整时长，只用于显示和时间轴，不代表能 seek 到任意位置；
 * 2) localCoveredEndUs：本地分片索引实际覆盖的时间终点（最后 chunk 起点 + 时长）；
 * 3) remoteProbeInterval：远端探测证明过的 [起点, 终点) 区间，只对目标所在的那个片段有效。
 *
 * 索引在 ExoPlayer 的 loader 线程（createExtractors）里惰性构建，绝不在 UI 线程扫描或联网；
 * 播放过程中拖到未覆盖区间时，由 {@link #requestResolution} 在后台补建，不阻塞播放器。
 */
public final class Mp4IndexExtractorsFactory implements ExtractorsFactory {

    private static final String TAG = "FMPIDX";

    private final DefaultExtractorsFactory delegate = new DefaultExtractorsFactory();

    @Nullable
    private final ChunkIndex prebuiltIndex;
    @Nullable
    private final String path;
    private final long docId;
    private final long docSize;
    private final double expectedDurationSec;
    private final boolean notLoading;

    @Nullable
    private volatile ChunkIndex resolvedIndex;
    private volatile boolean attempted;

    /**
     * 交给播放器的唯一 SeekMap 实例。原生索引晚到时只原地更新它，
     * 不重新提交新实例，播放器的时间轴因此不会抖。
     */
    private final AdaptiveSeekMap adaptiveMap = new AdaptiveSeekMap();

    /** 后台索引解析的状态：同一时刻只允许一个在跑，目标变化时用代次丢弃旧结果。 */
    private volatile boolean resolutionRunning;
    private volatile int resolutionGeneration;

    @Nullable
    private TLRPC.Document seekDocument;
    private int seekAccount;
    private long seekTargetTimeUs;
    private double seekDurationSec;
    @Nullable
    private volatile SeekPoint remotePoint;
    @Nullable
    private volatile SeekPoint remoteNextPoint;
    private volatile long remoteSpanUs;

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
        // 预先构建好的索引也要同步进外壳，否则 hasIndex/canSeekTo 看不到它。
        adaptiveMap.setLocal(prebuiltIndex);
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
        return attempted && adaptiveMap.hasAnySource();
    }

    /**
     * 当前映射能否把目标时间解析成真实字节位置。
     * 原生映射必须自己解析出“不晚于目标”的点；本地只认实际覆盖区间，
     * 远端只认探测证明过的左闭右开区间，不使用固定秒数容差。
     */
    public boolean canSeekTo(long timeUs) {
        return attempted && adaptiveMap.canResolve(timeUs);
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
                    final long coveredEndUs = SeekCoverageRules.coveredEndUs(
                            idx != null ? idx.timesUs : null,
                            idx != null ? idx.durationsUs : null,
                            idx != null ? idx.length : 0);
                    if (seekTargetTimeUs > 0 && seekDocument != null
                            && (idx == null || seekTargetTimeUs > coveredEndUs)) {
                        RemoteSeekProbe.ProbeResult probed = RemoteSeekProbe.find(
                                seekAccount, seekDocument, path, docSize,
                                seekTargetTimeUs, seekDurationSec);
                        // 只有“目标落在证明区间内 + 片段在文件内且位于本地已覆盖字节之后”
                        // 才接受远端结果；否则明确拒绝，绝不把低精度猜测伪装成成功。
                        if (probed != null && probed.point != null) {
                            long start = probed.point.timeUs;
                            long end = start + probed.spanUs;
                            final long coveredEndBytes = SeekCoverageRules.coveredBytes(
                                    idx != null ? idx.sizes : null,
                                    idx != null ? idx.offsets : null,
                                    idx != null ? idx.length : 0);
                            if (SeekCoverageRules.coversRemote(start, end, seekTargetTimeUs)
                                    && SeekCoverageRules.validProbe(start, end,
                                            probed.point.position, probed.size,
                                            docSize, Math.max(0L, coveredEndBytes))) {
                                remotePoint = probed.point;
                                remoteNextPoint = probed.nextPoint;
                                remoteSpanUs = probed.spanUs;
                                Log.w(TAG, "remote probe accepted start=" + start
                                        + " span=" + probed.spanUs + " pos=" + probed.point.position);
                            } else {
                                Log.w(TAG, "remote probe rejected (no reliable coverage) target="
                                        + seekTargetTimeUs + " start=" + start + " span=" + probed.spanUs);
                            }
                        }
                    }
                    resolvedIndex = idx;
                    attempted = true;
                }
            }
        }
        return resolvedIndex;
    }

    /**
     * 给DefaultExtractorsFactory 产出的每个 FragmentedMp4Extractor 套一层包装。
     * 即使 索引 和远端点都为空也要包装，这样有索引和无索引走完全相同的代码路径，
     * 避免“某条路径忘了注入”导致静默归零。
     */
    private Extractor[] stamp(Extractor[] extractors) {
        ChunkIndex idx = index();
        // 把这一刻能拿到的三种来源同步进外壳；后续解析成功只更新同一个实例。
        adaptiveMap.setDurationUs((long) (expectedDurationSec * 1_000_000.0));
        adaptiveMap.setLocal(idx);
        adaptiveMap.setRemote(remotePoint, remoteNextPoint, remoteSpanUs);
        int n = 0;
        for (int i = 0; i < extractors.length; i++) {
            if (extractors[i] instanceof FragmentedMp4Extractor) {
                // Always wrap, even 使用  空值 索引: keeps  path identical 用于 both cases.
                extractors[i] = new ChunkIndexInjectingExtractor(extractors[i]);
                n++;
            }
        }
        Log.w(TAG, "stamp fmp4=" + n + " idx="
                + (idx != null ? "chunks=" + idx.length : "null"));
        return extractors;
    }

    private final class ChunkIndexInjectingExtractor implements Extractor {

        private final Extractor delegate;

        ChunkIndexInjectingExtractor(Extractor delegate) {
            this.delegate = delegate;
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
                 * extractor 每次提交 seekMap 时更新外壳，并始终把同一个外壳交给播放器。
                 *
                 * <p>为什么不再原样放行原生映射：MfraSeekMap 在索引读完前会被
                 * Unseekable 取代，播放器于是认定整段不可 seek，上层只能重建播放器；
                 * 重建又会关掉正在读 mfra 的 DataSource，形成死循环。
                 *
                 * <p>外壳对外恒为 seekable：解析得出就给真实点，解析不出就退到
                 * 最近已知点，绝不把用户送回 0。
                 */
                @Override
                public void seekMap(SeekMap seekMap) {
                    // 真实时长优先：moov 里的 duration 比消息里声明的时长准，
                    // 用声明值做最终时长会把尾段的 seek 判成“超过结尾”而直接结束播放。
                    if (seekMap.getDurationUs() > 0L) {
                        adaptiveMap.setDurationUs(seekMap.getDurationUs());
                    }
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
                    if (passThrough) {
                        adaptiveMap.setNative(seekMap);
                        // 状态一致性：真实索引已交给播放器，就必须同步成自管状态源，
                        // 否则 canSeekTo 仍判"不可 seek"，上层会无谓等待。
                        if (NativeSeekMapRules.syncResolvedFromNative(
                                passThrough, seekMap instanceof ChunkIndex)
                                && seekMap instanceof ChunkIndex) {
                            resolvedIndex = (ChunkIndex) seekMap;
                            adaptiveMap.setLocal((ChunkIndex) seekMap);
                        }
                    }
                    output.seekMap(adaptiveMap);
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
     * 播放中用户拖到未覆盖区间时调用：在后台重新建索引、必要时探测远端，
     * 成功后只更新 {@link #adaptiveMap}，播放器实例与 prepare 代次都不变。
     *
     * <p>没有这一步，工厂只在第一次 createExtractors 时解析一次索引，
     * 之后用户再拖到别的位置就永远等不到覆盖。
     */
    public void requestResolution(@Nullable TLRPC.Document document, int account,
                                  long targetTimeUs, double durationSec) {
        if (prebuiltIndex != null || targetTimeUs <= 0L) {
            return;
        }
        synchronized (this) {
            seekDocument = document;
            seekAccount = account;
            seekTargetTimeUs = targetTimeUs;
            seekDurationSec = durationSec;
            resolutionGeneration++;
        }
        if (resolutionRunning) {
            // 已有线程在跑：它会在收尾时看到代次变化，自动再跑一轮。
            return;
        }
        resolutionRunning = true;
        Thread worker = new Thread(this::resolveInBackground, "FMPIDX-resolve");
        worker.setDaemon(true);
        worker.start();
    }

    /** 取消尚未完成的解析：代次一变，迟到的探测结果就会被丢弃。 */
    public void cancelResolution() {
        synchronized (this) {
            resolutionGeneration++;
            seekTargetTimeUs = 0L;
        }
    }

    private void resolveInBackground() {
        int handledGeneration = -1;
        try {
            while (handledGeneration != resolutionGeneration) {
                handledGeneration = resolutionGeneration;
                resolveOnce(handledGeneration);
            }
        } catch (Throwable e) {
            Log.w(TAG, "resolve failed", e);
        } finally {
            resolutionRunning = false;
        }
    }

    private void resolveOnce(int generation) {
        final long targetTimeUs;
        final TLRPC.Document document;
        final int account;
        final double durationSec;
        synchronized (this) {
            targetTimeUs = seekTargetTimeUs;
            document = seekDocument;
            account = seekAccount;
            durationSec = seekDurationSec;
        }
        if (targetTimeUs <= 0L || document == null) {
            return;
        }
        ChunkIndex idx = resolvedIndex;
        if (idx == null) {
            idx = FragmentIndexBuilder.lookup(docId, docSize, expectedDurationSec);
            if (idx == null && path != null) {
                idx = FragmentIndexBuilder.build(path, docId, docSize,
                        expectedDurationSec, notLoading);
            }
            if (idx != null && generation == resolutionGeneration) {
                resolvedIndex = idx;
                adaptiveMap.setLocal(idx);
                Log.w(TAG, "resolve local chunks=" + idx.length + " doc=" + docId);
            }
        }
        if (generation != resolutionGeneration) {
            return;
        }
        final long coveredEndUs = SeekCoverageRules.coveredEndUs(
                idx != null ? idx.timesUs : null,
                idx != null ? idx.durationsUs : null,
                idx != null ? idx.length : 0);
        if (idx != null && targetTimeUs <= coveredEndUs) {
            return;
        }
        RemoteSeekProbe.ProbeResult probed = RemoteSeekProbe.find(
                account, document, path, docSize, targetTimeUs, durationSec);
        if (generation != resolutionGeneration || probed == null || probed.point == null) {
            return;
        }
        final long start = probed.point.timeUs;
        final long end = start + probed.spanUs;
        final long coveredEndBytes = SeekCoverageRules.coveredBytes(
                idx != null ? idx.sizes : null,
                idx != null ? idx.offsets : null,
                idx != null ? idx.length : 0);
        if (SeekCoverageRules.coversRemote(start, end, targetTimeUs)
                && SeekCoverageRules.validProbe(start, end, probed.point.position,
                        probed.size, docSize, Math.max(0L, coveredEndBytes))) {
            remotePoint = probed.point;
            remoteNextPoint = probed.nextPoint;
            remoteSpanUs = probed.spanUs;
            adaptiveMap.setRemote(probed.point, probed.nextPoint, probed.spanUs);
            Log.w(TAG, "resolve remote accepted start=" + start
                    + " span=" + probed.spanUs + " pos=" + probed.point.position);
        } else {
            Log.w(TAG, "resolve remote rejected target=" + targetTimeUs
                    + " start=" + start + " span=" + probed.spanUs);
        }
    }
}

