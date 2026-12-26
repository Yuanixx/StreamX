/*
 * Copyright (C) 2024 NagramX Team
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

import android.net.Uri;

import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.TransferListener;

import org.telegram.messenger.FileLog;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * Stream-level normalizer for fragmented MP4 files whose moof chain contains an
 * empty track run.
 *
 * media3's {@code FragmentedMp4Extractor.parseTruns()} sizes the
 * {@code TrackFragment.trunLength} array from the number of truns with
 * {@code sample_count > 0}, but then calls {@code parseTrun()} for every trun
 * box. A trun with {@code sample_count == 0} throws
 * {@code ArrayIndexOutOfBoundsException: length=0; index=0} while the first moof
 * is parsed, and the viewer reports "can't play this video".
 *
 * Power/performance design:
 * - The parser walks real ISO BMFF box headers (top level, moof, traf) and skips
 *   every leaf payload by size. mdat media bytes — 99% of all stream traffic —
 *   are passed straight through with ZERO byte-by-byte scanning and ZERO
 *   per-read allocations.
 * - Trun headers that straddle two upstream reads are buffered whole in a tiny
 *   bounded array (at most a few dozen bytes), never via extra upstream reads
 *   ahead of what the caller already requested beyond completing that one
 *   header. All 4 'trun' bytes are patched atomically inside a single array, so
 *   cross-chunk headers are patched reliably and multiple empty truns in one
 *   moof are all rewritten (not just the first).
 */
public final class TrunFilteringDataSource implements DataSource {

    private static final int MAX_MOOF_BYTES = 4 * 1024 * 1024;
    private static final int PENDING_FILL_BYTES = 64;

    private final DataSource upstream;

    /** Absolute position of the next byte delivered to the extractor. */
    private long position;
    /** Absolute offset of the next unparsed box header byte (>= position at rest). */
    private long parsePos;
    /** Absolute end offset of the whole stream, or -1 when unknown. */
    private long fileEnd = -1;

    /** Container stack: 0 = top level, 1 = inside moof, 2 = inside traf. */
    private final long[] stackEnd = {Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE};
    private int depth;
    private long moofEnd = -1;

    /**
     * Undelivered stream bytes starting at absolute offset {@link #position}.
     * Holds only an incomplete box header tail between two reads; bulk media
     * reads never touch it.
     */
    private final byte[] pending = new byte[256];
    private int pendingLength;
    private boolean eof;
    private boolean loggedPatch;
    /** True once a size==0 box with unknown stream end claims all bytes to EOF. */
    private boolean passthroughOnly;
    /** True while resyncing an unaligned open onto the next moof box header. */
    private boolean resyncing;
    /** Last up-to-16 delivered stream bytes (packed at [0, tailLen)), for cross-read moof headers. */
    private final byte[] tail = new byte[16];
    private int tailLen;

    public TrunFilteringDataSource(DataSource upstream) {
        this.upstream = upstream;
    }

    @Override
    public void addTransferListener(TransferListener transferListener) {
        upstream.addTransferListener(transferListener);
    }

    @Override
    public long open(DataSpec dataSpec) throws IOException {
        final long length = upstream.open(dataSpec);
        position = dataSpec.position;
        parsePos = position;
        long end = -1;
        if (length >= 0 && length <= Long.MAX_VALUE - dataSpec.position) {
            end = dataSpec.position + length;
        } else if (dataSpec.length >= 0 && dataSpec.length <= Long.MAX_VALUE - dataSpec.position) {
            end = dataSpec.position + dataSpec.length;
        }
        fileEnd = end;
        stackEnd[0] = end >= 0 ? end : Long.MAX_VALUE;
        stackEnd[1] = Long.MAX_VALUE;
        stackEnd[2] = Long.MAX_VALUE;
        depth = 0;
        moofEnd = -1;
        pendingLength = 0;
        eof = false;
        passthroughOnly = false;
        // Non-zero open (e.g. estimated seek into mdat) may land on arbitrary media
        // bytes — never trust a top-level size (0 extends to EOF) until locked onto
        // a verified moof header. open(0) walks exact top-level box sizes directly.
        resyncing = dataSpec.position != 0L;
        tailLen = 0;
        return length;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (length == 0) {
            return 0;
        }
        if (pendingLength == 0) {
            final int read = upstream.read(buffer, offset, length);
            if (read <= 0) {
                if (read < 0) {
                    eof = true;
                }
                return read;
            }
            final int consumed = parse(buffer, offset, position, read);
            if (consumed == read) {
                pushTail(buffer, offset, read);
                position += read;
                return read;
            }
            // Incomplete box header at the chunk tail: park those few bytes in
            // pending and complete them on the next read. At most 23 bytes.
            pendingLength = read - consumed;
            System.arraycopy(buffer, offset + consumed, pending, 0, pendingLength);
            position += consumed;
            parsePos = position;
            if (consumed > 0) {
                // buffer[0..consumed) is already complete and deliverable; the
                // parked tail will be completed and patched on the next read.
                pushTail(buffer, offset, consumed);
                return consumed;
            }
            // Caller read fewer bytes than the smallest header: fall through and
            // serve this read from pending so we never return 0.
        }

        // Invariant here: pending[0..pendingLength) holds the exact stream bytes
        // starting at absolute offset position (already read from upstream but
        // not yet delivered to the caller). Fill enough for a full trun header
        // (<= 24 bytes); capped by pending.length so read-ahead never exceeds 256B.
        int spins = 0;
        while (!eof && pendingLength < PENDING_FILL_BYTES
                && pendingLength < pending.length && spins++ < 32) {
            final int room = Math.min(pending.length, PENDING_FILL_BYTES) - pendingLength;
            final int r = upstream.read(pending, pendingLength, room);
            if (r > 0) {
                pendingLength += r;
            } else if (r < 0) {
                eof = true;
            } else {
                break;
            }
        }

        // Parse (and patch) inside pending itself so straddling headers are
        // rewritten atomically before any of their bytes reach the caller.
        int available = parse(pending, 0, position, pendingLength);
        if (available <= 0) {
            // Only reachable for a truncated header at EOF: deliver raw bytes
            // so read() always makes forward progress and never returns 0.
            available = pendingLength;
        }
        final int n = Math.min(length, available);
        System.arraycopy(pending, 0, buffer, offset, n);
        pushTail(buffer, offset, n);
        pendingLength -= n;
        if (pendingLength > 0) {
            System.arraycopy(pending, n, pending, 0, pendingLength);
        }
        position += n;
        if (parsePos < position) {
            parsePos = position;
        }
        return n;
    }

    @Override
    public Uri getUri() {
        return upstream.getUri();
    }

    @Override
    public Map<String, List<String>> getResponseHeaders() {
        return upstream.getResponseHeaders();
    }

    @Override
    public void close() throws IOException {
        pendingLength = 0;
        depth = 0;
        moofEnd = -1;
        passthroughOnly = false;
        resyncing = false;
        tailLen = 0;
        upstream.close();
    }

    /**
     * Walks box headers across [start, start+length). Returns the number of bytes
     * from the start of the range that were fully parsed (bytes after that are an
     * incomplete box header tail at the end of the range and are held back).
     * Sets {@link #parsePos} to the next header byte to inspect.
     */
    private int parse(byte[] b, int off, long start, int length) {
        if (passthroughOnly) {
            parsePos = start + length;
            return length;
        }
        final long end = start + length;
        final int limit = off + length;
        long pos = parsePos > start ? parsePos : start;

        while (pos < end) {
            while (depth > 0 && pos >= stackEnd[depth]) {
                depth--;
            }
            final long containerEnd = depth == 0
                    ? (fileEnd >= 0 ? fileEnd : Long.MAX_VALUE)
                    : stackEnd[depth];
            if (depth == 0 && containerEnd != Long.MAX_VALUE && pos >= containerEnd) {
                pos = end;
                break;
            }
            final int idx = off + (int) (pos - start);
            final int avail = limit - idx;
            if (avail < 8) {
                break;
            }
            if (depth == 0 && resyncing) {
                // Unaligned open (e.g. proportional seek into mdat): jump only to
                // real moof headers (in-buffer or straddling the read boundary),
                // never by random plausible box sizes inside media payload.
                long found = findMoof(b, idx, limit, off, start);
                if (found < 0) {
                    found = findStraddlingMoof(b, off, start, pos, end);
                }
                if (found < 0) {
                    // Stream through unchanged; complete 8B moof headers are all found
                    // above, and any header straddling end starts within end-7..end-1,
                    // which tail + findStraddlingMoof catches on the next buffer.
                    pos = end;
                    break;
                }
                resyncing = false;
                if (found < start) {
                    final long msz = u32Across(b, off, start, found);
                    depth = 1;
                    moofEnd = found + msz;
                    stackEnd[1] = moofEnd;
                    pos = found + 8;
                    continue;
                }
                pos = found;
                continue;
            }
            final long size32 = u32(b, idx);
            final int headerSize = size32 == 1 ? 16 : 8;
            if (avail < headerSize) {
                break;
            }
            final boolean isTrun = b[idx + 4] == 't' && b[idx + 5] == 'r'
                    && b[idx + 6] == 'u' && b[idx + 7] == 'n';
            final boolean inMoof = depth >= 1 && depth <= 2;
            final int needed = inMoof && isTrun ? headerSize + 8 : headerSize;
            if (avail < needed) {
                break;
            }

            long size = size32 == 1 ? u64(b, idx + 8) : size32;
            if (size == 0) {
                if (containerEnd == Long.MAX_VALUE) {
                    // size==0 extends to EOF: nothing follows this box. Switch to
                    // pure pass-through so mdat payload can never be parsed as boxes.
                    passthroughOnly = true;
                    pos = end;
                    break;
                }
                size = containerEnd - pos;
            }
            final long boxEnd = size >= 0 && pos <= Long.MAX_VALUE - size ? pos + size : -1L;
            if (size < headerSize || boxEnd <= pos || boxEnd > containerEnd) {
                if (depth == 0) {
                    // Unaligned open or malformed top-level box: enter moof resync
                    // on the next loop pass (handles in-buffer + straddling headers).
                    resyncing = true;
                    continue;
                }
                // Malformed child inside moof/traf: skip to the container end.
                pos = containerEnd;
                continue;
            }

            final boolean isMoof = b[idx + 4] == 'm' && b[idx + 5] == 'o'
                    && b[idx + 6] == 'o' && b[idx + 7] == 'f';
            if (depth == 0 && isMoof) {
                depth = 1;
                resyncing = false;
                stackEnd[1] = boxEnd;
                moofEnd = boxEnd;
                pos += headerSize;
                continue;
            }
            if (depth == 1 && b[idx + 4] == 't' && b[idx + 5] == 'r'
                    && b[idx + 6] == 'a' && b[idx + 7] == 'f') {
                depth = 2;
                stackEnd[2] = boxEnd;
                pos += headerSize;
                continue;
            }
            // Media3 sizes trunLength[] by sample_count > 0 but writes every trun's
            // sample_count before checking flags: ANY 0-sample trun inside moof/traf
            // (regardless of flags/version, including largesize) triggers AIOOBE.
            // Renaming to 'free' with an unchanged box size removes it safely.
            if (inMoof && isTrun && size >= headerSize + 8) {
                final long sampleCount = u32(b, idx + headerSize + 4);
                if (sampleCount == 0L) {
                    b[idx + 4] = 'f';
                    b[idx + 5] = 'r';
                    b[idx + 6] = 'e';
                    b[idx + 7] = 'e';
                    if (!loggedPatch) {
                        loggedPatch = true;
                        FileLog.d("TrunFilteringDataSource: patched empty trun @"
                                + pos + " moofEnd=" + moofEnd);
                    }
                }
            }
            // Leaf box (including mdat): skip the whole payload without reading it.
            pos = boxEnd;
        }
        parsePos = pos;
        long consumed = pos - start;
        if (consumed < 0) {
            consumed = 0;
        } else if (consumed > length) {
            consumed = length;
        }
        return (int) consumed;
    }

    /** Resync scan for a plausible moof box header; returns absolute offset or -1. */
    private long findMoof(byte[] b, int fromIdx, int limit, int off, long start) {
        for (int j = fromIdx; j + 8 <= limit; j++) {
            if (b[j + 4] != 'm' || b[j + 5] != 'o'
                    || b[j + 6] != 'o' || b[j + 7] != 'f') {
                continue;
            }
            final long size = u32(b, j);
            if (size < 16 || size > MAX_MOOF_BYTES) {
                continue;
            }
            final long boxStart = start + (j - off);
            if (fileEnd >= 0 && (boxStart > fileEnd || size > fileEnd - boxStart)) {
                continue;
            }
            // Require a plausible first child (mfhd or traf) so random mdat payload
            // can never masquerade as a moof (false-positive odds ~2^-70 per byte).
            if (j + 16 <= limit) {
                if (!isPlausibleMoofChild(u32(b, j + 8), b[j + 12], b[j + 13], b[j + 14], b[j + 15], size)) {
                    continue;
                }
            }
            return boxStart;
        }
        return -1;
    }

    private void pushTail(byte[] src, int off, int len) {
        if (len <= 0) {
            return;
        }
        if (len >= tail.length) {
            System.arraycopy(src, off + len - tail.length, tail, 0, tail.length);
            tailLen = tail.length;
            return;
        }
        final int keep = Math.min(tailLen, tail.length - len);
        if (keep > 0) {
            System.arraycopy(tail, tailLen - keep, tail, 0, keep);
        }
        System.arraycopy(src, off, tail, keep, len);
        tailLen = keep + len;
    }

    /** Reads stream byte at absolute offset p from tail (p < start) or b (p >= start). */
    private int resyncByte(byte[] b, int off, long start, long p) {
        if (p >= start) {
            return b[off + (int) (p - start)] & 0xff;
        }
        return tail[(int) (p - start + tailLen)] & 0xff;
    }

    private long u32Across(byte[] b, int off, long start, long p) {
        return ((long) resyncByte(b, off, start, p) << 24)
                | ((long) resyncByte(b, off, start, p + 1) << 16)
                | ((long) resyncByte(b, off, start, p + 2) << 8)
                | (long) resyncByte(b, off, start, p + 3);
    }

    /**
     * Finds a moof box whose 8-byte header straddles [pos, ...) — its size bytes
     * may sit in tail (< start) or already-buffered b (start <= p < pos). Returns
     * its absolute start or -1. Callers ensure end - pos >= 8 so m+8 <= end.
     */
    private long findStraddlingMoof(byte[] b, int off, long start, long pos, long end) {
        final long minM = Math.max(pos - 7L, start - tailLen);
        for (long m = minM; m < pos && m + 8 <= end; m++) {
            final long size = u32Across(b, off, start, m);
            if (size < 16 || size > MAX_MOOF_BYTES) {
                continue;
            }
            if (resyncByte(b, off, start, m + 4) != 'm'
                    || resyncByte(b, off, start, m + 5) != 'o'
                    || resyncByte(b, off, start, m + 6) != 'o'
                    || resyncByte(b, off, start, m + 7) != 'f') {
                continue;
            }
            if (fileEnd >= 0 && (m > fileEnd || size > fileEnd - m)) {
                continue;
            }
            if (m + 16 <= end) {
                final long childSize = u32Across(b, off, start, m + 8L);
                if (!isPlausibleMoofChild(childSize,
                        resyncByte(b, off, start, m + 12L),
                        resyncByte(b, off, start, m + 13L),
                        resyncByte(b, off, start, m + 14L),
                        resyncByte(b, off, start, m + 15L), size)) {
                    continue;
                }
            }
            return m;
        }
        return -1L;
    }

    private static boolean isPlausibleMoofChild(long childSize, int c0, int c1, int c2, int c3, long moofSize) {
        if (childSize == 0 || childSize > moofSize - 8) {
            return false;
        }
        final boolean mfhd = c0 == 'm' && c1 == 'f' && c2 == 'h' && c3 == 'd';
        final boolean traf = c0 == 't' && c1 == 'r' && c2 == 'a' && c3 == 'f';
        if (mfhd) {
            return childSize >= 12;
        }
        return traf && childSize >= 24;
    }

    private static long u32(byte[] b, int offset) {
        return ((long) (b[offset] & 0xff) << 24)
                | ((long) (b[offset + 1] & 0xff) << 16)
                | ((long) (b[offset + 2] & 0xff) << 8)
                | (b[offset + 3] & 0xff);
    }

    private static long u64(byte[] b, int offset) {
        return (u32(b, offset) << 32) | u32(b, offset + 4);
    }
}
