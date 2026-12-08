package io.goatcast.sdk.stanag4609;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * Pure-Java streaming ISO/IEC 13818-1 (188-byte) MPEG-2 Transport Stream demultiplexer for STANAG 4609.
 *
 * <ul>
 *   <li>Sync-locks onto {@code 0x47} across arbitrary UDP, RTP, TCP, Zenoh sample, or file chunk boundaries.</li>
 *   <li>Parses PAT ({@code PID 0x0000}) and PMT tables across single-program (SPTS) and multi-program (MPTS) streams.</li>
 *   <li>Reassembles both Asynchronous ({@code 0x06} + {@code KLVA}) and Synchronous ({@code 0x15}) KLV PES payloads.</li>
 *   <li>Emits self-contained {@code PAT + PMT + SPS/PPS + KLV + IDR} keyframe Access Units for GOAT Zenoh publishing.</li>
 * </ul>
 */
public final class MpegTsDemuxer {

    public static final int TS_PACKET_SIZE = 188;
    public static final byte TS_SYNC_BYTE = 0x47;
    private static final int MAX_GOP_BUFFER_BYTES = 2 * 1024 * 1024;
    private static final int MAX_AU_BUFFER_BYTES = 2 * 1024 * 1024;

    public interface Listener {
        void onAlignedTsPackets(byte[] tsBytes, int offset, int length);
        void onKlvPesPacket(int programNumber, int pid, int streamType, long pts90k, byte[] klvPesPayload);
        default void onVideoAccessUnit(
                int programNumber,
                int videoStreamType,
                long pts90k,
                boolean keyframe,
                byte[] auTsPackets,
                byte[] videoElementaryBytes) {}
        default void onStreamDiscontinuity() {}
    }

    private static final class PesAssembler {
        final int programNumber;
        final int pid;
        final int streamType;
        final ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        final ByteArrayOutputStream rawTsBuf = new ByteArrayOutputStream(564);
        long pts90k = -1L;
        int expectedPesPayloadLen = -1;
        boolean started = false;

        PesAssembler(int programNumber, int pid, int streamType) {
            this.programNumber = programNumber;
            this.pid = pid;
            this.streamType = streamType;
        }

        void reset() {
            buf.reset();
            rawTsBuf.reset();
            pts90k = -1L;
            expectedPesPayloadLen = -1;
            started = false;
        }
    }

    private final Listener listener;
    private final byte[] residual = new byte[TS_PACKET_SIZE * 2];
    private int residualLen = 0;

    private final Map<Integer, Integer> pmtPidToProgram = new HashMap<>();
    private final Map<Integer, Integer> pidToStreamType = new HashMap<>();
    private final Map<Integer, Integer> pidToProgram = new HashMap<>();
    private final Map<Integer, PesAssembler> klvAssemblers = new HashMap<>();

    private byte[] lastPatPacket = null;
    private final Map<Integer, byte[]> lastPmtPackets = new HashMap<>();
    private byte[] lastSpsTsPacket = null;
    private byte[] lastPpsTsPacket = null;
    private byte[] lastSpsEsSlice = null;
    private byte[] lastPpsEsSlice = null;
    private byte[] lastKlvTsBytes = null;
    private boolean gopStartsWithSps = false;
    private final ByteArrayOutputStream gopTsRing = new ByteArrayOutputStream(256 * 1024);
    private boolean gopHasKeyframe = false;

    private final ByteArrayOutputStream currentAuTsBuf = new ByteArrayOutputStream(32 * 1024);
    private final ByteArrayOutputStream currentAuEsBuf = new ByteArrayOutputStream(32 * 1024);
    private boolean currentAuStarted = false;
    private boolean currentAuKeyframe = false;
    private boolean currentAuHasSps = false;
    private boolean currentAuHasPps = false;
    private int currentAuProgram = 1;
    private long currentAuPts90k = -1L;
    private byte[] lastKeyframeAuTs = null;
    private byte[] lastKeyframeAuEs = null;
    private long totalTsPackets = 0L;
    private long totalKlvPackets = 0L;
    private int videoCodecStreamType = 0x1B;
    private int activeVideoPid = -1;
    private long lastFeedWallMs = 0L;
    private long lastVideoPts90k = -1L;
    private long lastKeyframePts90k = -1L;
    private boolean pendingDiscontinuityNotify = false;

    public MpegTsDemuxer(Listener listener) {
        this.listener = listener;
    }

    public synchronized long getTotalTsPackets() { return totalTsPackets; }
    public synchronized long getTotalKlvPackets() { return totalKlvPackets; }
    public synchronized int getVideoCodecStreamType() { return videoCodecStreamType; }
    public synchronized byte[] getLastKeyframeAuTs() { return lastKeyframeAuTs != null ? lastKeyframeAuTs.clone() : null; }
    public synchronized byte[] getLastKeyframeAuEs() { return lastKeyframeAuEs != null ? lastKeyframeAuEs.clone() : null; }
    public synchronized long getLastKeyframePts90k() { return lastKeyframePts90k; }

    public synchronized byte[] snapshotInstantJoinGopTs() {
        if (gopTsRing.size() == 0 && lastPatPacket == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(gopTsRing.size() + 752);
        if (lastPatPacket != null) {
            out.write(lastPatPacket, 0, TS_PACKET_SIZE);
        }
        for (byte[] pmt : lastPmtPackets.values()) {
            out.write(pmt, 0, TS_PACKET_SIZE);
        }
        if (lastSpsTsPacket != null && !gopStartsWithSps) {
            out.write(lastSpsTsPacket, 0, TS_PACKET_SIZE);
            if (lastPpsTsPacket != null) {
                out.write(lastPpsTsPacket, 0, TS_PACKET_SIZE);
            }
        }
        byte[] gop = gopTsRing.toByteArray();
        out.write(gop, 0, gop.length);
        return out.toByteArray();
    }

    public static int stripOptionalRtpHeader(byte[] data, int offset, int length) {
        if (length >= TS_PACKET_SIZE && data[offset] == TS_SYNC_BYTE) {
            return offset;
        }
        if (length >= 12 + TS_PACKET_SIZE) {
            int v = (data[offset] >>> 6) & 0x03;
            int pt = data[offset + 1] & 0x7F;
            if (v == 2 && pt == 33) {
                int cc = data[offset] & 0x0F;
                boolean ext = (data[offset] & 0x10) != 0;
                int hdrLen = 12 + cc * 4;
                if (ext && length >= hdrLen + 4) {
                    int extWords = ((data[offset + hdrLen + 2] & 0xFF) << 8) | (data[offset + hdrLen + 3] & 0xFF);
                    hdrLen += 4 + extWords * 4;
                }
                if (hdrLen < length && (length - hdrLen) >= TS_PACKET_SIZE && data[offset + hdrLen] == TS_SYNC_BYTE) {
                    return offset + hdrLen;
                }
            }
        }
        return offset;
    }

    public synchronized void feed(byte[] data, int offset, int length) {
        if (data == null || length <= 0) return;

        long nowMs = System.currentTimeMillis();
        if (lastFeedWallMs > 0L && (nowMs - lastFeedWallMs) > 2_500L && totalTsPackets > 0L) {
            if (currentAuStarted && currentAuTsBuf.size() > 0) {
                flushVideoAccessUnit();
            }
            resetForDiscontinuity();
            pendingDiscontinuityNotify = true;
        }
        lastFeedWallMs = nowMs;

        byte[] work;
        int workLen;
        if (residualLen > 0) {
            workLen = residualLen + length;
            work = new byte[workLen];
            System.arraycopy(residual, 0, work, 0, residualLen);
            System.arraycopy(data, offset, work, residualLen, length);
            residualLen = 0;
        } else {
            work = data;
            workLen = offset + length;
        }

        int pos = (work == data) ? offset : 0;
        int alignedRunStart = -1;
        int alignedRunBytes = 0;

        while (pos + TS_PACKET_SIZE <= workLen) {
            if (work[pos] != TS_SYNC_BYTE) {
                if (alignedRunBytes > 0 && listener != null) {
                    listener.onAlignedTsPackets(work, alignedRunStart, alignedRunBytes);
                    alignedRunStart = -1;
                    alignedRunBytes = 0;
                }
                int sync = -1;
                for (int s = pos + 1; s <= workLen - TS_PACKET_SIZE; s++) {
                    if (work[s] == TS_SYNC_BYTE
                            && (s + TS_PACKET_SIZE == workLen || work[s + TS_PACKET_SIZE] == TS_SYNC_BYTE)) {
                        sync = s;
                        break;
                    }
                }
                if (sync < 0) {
                    pos = workLen;
                    break;
                }
                pos = sync;
            }

            if (alignedRunStart < 0) {
                alignedRunStart = pos;
            }
            alignedRunBytes += TS_PACKET_SIZE;
            processSingleTsPacket(work, pos);
            pos += TS_PACKET_SIZE;
        }

        if (alignedRunBytes > 0 && listener != null) {
            listener.onAlignedTsPackets(work, alignedRunStart, alignedRunBytes);
        }

        int rem = workLen - pos;
        if (rem > 0 && rem < residual.length) {
            System.arraycopy(work, pos, residual, 0, rem);
            residualLen = rem;
        }

        if (pendingDiscontinuityNotify) {
            pendingDiscontinuityNotify = false;
            if (listener != null) {
                listener.onStreamDiscontinuity();
            }
        }
    }

    private void resetForDiscontinuity() {
        gopTsRing.reset();
        gopHasKeyframe = false;
        gopStartsWithSps = false;
        lastSpsTsPacket = null;
        lastPpsTsPacket = null;
        lastSpsEsSlice = null;
        lastPpsEsSlice = null;
        lastKlvTsBytes = null;
        currentAuTsBuf.reset();
        currentAuEsBuf.reset();
        currentAuStarted = false;
        currentAuKeyframe = false;
        currentAuHasSps = false;
        currentAuHasPps = false;
        lastKeyframeAuTs = null;
        lastKeyframeAuEs = null;
        lastVideoPts90k = -1L;
        lastKeyframePts90k = -1L;
        for (PesAssembler pa : klvAssemblers.values()) {
            pa.reset();
        }
    }

    private void processSingleTsPacket(byte[] buf, int pktOff) {
        totalTsPackets++;
        int b1 = buf[pktOff + 1] & 0xFF;
        int b2 = buf[pktOff + 2] & 0xFF;
        int b3 = buf[pktOff + 3] & 0xFF;

        boolean tei = (b1 & 0x80) != 0;
        if (tei) return;
        boolean pusi = (b1 & 0x40) != 0;
        int pid = ((b1 & 0x1F) << 8) | b2;
        if (pid == 0x1FFF) return;

        int afc = (b3 >>> 4) & 0x03;
        int payloadOff = pktOff + 4;
        boolean randomAccessIndicator = false;
        if (afc == 2) {
            return;
        } else if (afc == 3) {
            int afLen = buf[payloadOff] & 0xFF;
            if (afLen > 0 && payloadOff + 1 < pktOff + TS_PACKET_SIZE) {
                randomAccessIndicator = (buf[payloadOff + 1] & 0x40) != 0;
            }
            payloadOff += 1 + afLen;
        }
        if (payloadOff >= pktOff + TS_PACKET_SIZE) {
            return;
        }
        int payloadLen = (pktOff + TS_PACKET_SIZE) - payloadOff;

        if (pid == 0x0000) {
            lastPatPacket = Arrays.copyOfRange(buf, pktOff, pktOff + TS_PACKET_SIZE);
            parsePat(buf, payloadOff, payloadLen, pusi);
            return;
        }

        Integer progForPmt = pmtPidToProgram.get(pid);
        if (progForPmt != null) {
            lastPmtPackets.put(pid, Arrays.copyOfRange(buf, pktOff, pktOff + TS_PACKET_SIZE));
            parsePmt(progForPmt, buf, payloadOff, payloadLen, pusi);
            return;
        }

        Integer streamType = pidToStreamType.get(pid);
        if (streamType == null && pusi && looksLikeKlvPesStart(buf, payloadOff, payloadLen)) {
            streamType = 0x06;
            pidToStreamType.put(pid, streamType);
            pidToProgram.putIfAbsent(pid, 1);
        }

        if (streamType != null) {
            if (streamType == 0x1B || streamType == 0x24 || streamType == 0x02) {
                videoCodecStreamType = streamType;
                boolean hasSps = false;
                boolean hasIdr = false;
                boolean hasPps = false;
                int esOff = payloadOff;
                long pesPts90k = -1L;
                if (pusi) {
                    pesPts90k = extractVideoPesPts90k(buf, payloadOff, payloadLen);
                    esOff = skipVideoPesHeader(buf, payloadOff, payloadLen);
                }
                int esLen = (payloadOff + payloadLen) - esOff;
                if ((streamType == 0x1B || streamType == 0x24) && esLen > 4
                        && (pusi || (currentAuStarted && (!currentAuKeyframe || !currentAuHasPps) && currentAuEsBuf.size() < 16384))) {
                    int nalFlags = scanVideoKeyframeNals(streamType, buf, esOff, esLen);
                    hasSps = (nalFlags & 1) != 0;
                    hasIdr = (nalFlags & 2) != 0;
                    hasPps = (nalFlags & 4) != 0;
                }
                boolean isKeyframeStart = pusi && (randomAccessIndicator || hasSps || hasIdr);
                if (pusi && pesPts90k >= 0L) {
                    boolean backwardJump = lastVideoPts90k >= 0L
                            && pesPts90k < lastVideoPts90k
                            && (lastVideoPts90k - pesPts90k) > 45_000L
                            && (lastVideoPts90k - pesPts90k) < 0x1_C000_0000L;
                    boolean keyframeBackward = isKeyframeStart
                            && lastKeyframePts90k >= 0L
                            && pesPts90k < lastKeyframePts90k
                            && (lastKeyframePts90k - pesPts90k) < 0x1_C000_0000L;
                    boolean forwardJump = lastVideoPts90k >= 0L
                            && pesPts90k > lastVideoPts90k
                            && (pesPts90k - lastVideoPts90k) > 900_000L
                            && (pesPts90k - lastVideoPts90k) < 0x1_C000_0000L;
                    if (backwardJump || keyframeBackward || forwardJump) {
                        if (currentAuStarted && currentAuTsBuf.size() > 0) {
                            flushVideoAccessUnit();
                        }
                        resetForDiscontinuity();
                        pendingDiscontinuityNotify = true;
                    }
                    lastVideoPts90k = pesPts90k;
                    if (isKeyframeStart) {
                        lastKeyframePts90k = pesPts90k;
                    }
                }
                if (hasSps && esLen > 0) {
                    lastSpsTsPacket = Arrays.copyOfRange(buf, pktOff, pktOff + TS_PACKET_SIZE);
                    lastSpsEsSlice = Arrays.copyOfRange(buf, esOff, esOff + esLen);
                    if (hasPps) {
                        lastPpsTsPacket = null;
                        lastPpsEsSlice = null;
                    }
                } else if (hasPps && esLen > 0) {
                    lastPpsTsPacket = Arrays.copyOfRange(buf, pktOff, pktOff + TS_PACKET_SIZE);
                    lastPpsEsSlice = Arrays.copyOfRange(buf, esOff, esOff + esLen);
                }
                if (pusi) {
                    if (currentAuStarted && currentAuTsBuf.size() > 0) {
                        flushVideoAccessUnit();
                    }
                    currentAuTsBuf.reset();
                    currentAuEsBuf.reset();
                    currentAuStarted = true;
                    currentAuKeyframe = isKeyframeStart;
                    currentAuHasSps = hasSps;
                    currentAuHasPps = hasPps;
                    currentAuProgram = pidToProgram.getOrDefault(pid, 1);
                    currentAuPts90k = pesPts90k;
                    if (isKeyframeStart) {
                        writeSelfContainedTsPreamble(currentAuTsBuf, hasSps, hasPps);
                        writeSelfContainedEsPreamble(currentAuEsBuf, hasSps, hasPps);
                    }
                } else if (currentAuStarted) {
                    if (hasSps) currentAuHasSps = true;
                    if (hasPps) currentAuHasPps = true;
                    if (!currentAuKeyframe && (randomAccessIndicator || hasSps || hasIdr)) {
                        currentAuKeyframe = true;
                        if (currentAuPts90k >= 0L) {
                            lastKeyframePts90k = currentAuPts90k;
                        }
                        byte[] priorTs = currentAuTsBuf.toByteArray();
                        currentAuTsBuf.reset();
                        writeSelfContainedTsPreamble(currentAuTsBuf, currentAuHasSps, currentAuHasPps);
                        currentAuTsBuf.write(priorTs, 0, priorTs.length);

                        byte[] priorEs = currentAuEsBuf.toByteArray();
                        currentAuEsBuf.reset();
                        writeSelfContainedEsPreamble(currentAuEsBuf, currentAuHasSps, currentAuHasPps);
                        currentAuEsBuf.write(priorEs, 0, priorEs.length);

                        gopTsRing.reset();
                        gopHasKeyframe = true;
                        gopStartsWithSps = currentAuHasSps;
                        if (priorTs.length <= MAX_GOP_BUFFER_BYTES) {
                            gopTsRing.write(priorTs, 0, priorTs.length);
                        }
                    }
                }
                if (currentAuStarted) {
                    if (currentAuTsBuf.size() + TS_PACKET_SIZE <= MAX_AU_BUFFER_BYTES) {
                        currentAuTsBuf.write(buf, pktOff, TS_PACKET_SIZE);
                    }
                    int esSliceLen = (payloadOff + payloadLen) - esOff;
                    if (esSliceLen > 0 && currentAuEsBuf.size() + esSliceLen <= MAX_AU_BUFFER_BYTES) {
                        currentAuEsBuf.write(buf, esOff, esSliceLen);
                    }
                }
                if (isKeyframeStart) {
                    gopTsRing.reset();
                    gopHasKeyframe = true;
                    gopStartsWithSps = hasSps;
                }
                if (gopHasKeyframe || gopTsRing.size() < 256 * 1024) {
                    if (gopTsRing.size() + TS_PACKET_SIZE > MAX_GOP_BUFFER_BYTES) {
                        gopTsRing.reset();
                    }
                    gopTsRing.write(buf, pktOff, TS_PACKET_SIZE);
                }
            } else if (streamType == 0x06 || streamType == 0x15) {
                if (gopTsRing.size() + TS_PACKET_SIZE <= MAX_GOP_BUFFER_BYTES) {
                    gopTsRing.write(buf, pktOff, TS_PACKET_SIZE);
                }
                if (currentAuStarted && currentAuTsBuf.size() + TS_PACKET_SIZE <= MAX_AU_BUFFER_BYTES) {
                    currentAuTsBuf.write(buf, pktOff, TS_PACKET_SIZE);
                }
                assembleKlvPes(pid, streamType, buf, pktOff, payloadOff, payloadLen, pusi);
            }
        }
    }

    private void parsePat(byte[] buf, int off, int len, boolean pusi) {
        int idx = off;
        int end = off + len;
        if (pusi) {
            if (idx >= end) return;
            int pointer = buf[idx] & 0xFF;
            idx += 1 + pointer;
        }
        if (idx + 8 > end) return;
        int tableId = buf[idx] & 0xFF;
        if (tableId != 0x00) return;
        int sectionLen = ((buf[idx + 1] & 0x0F) << 8) | (buf[idx + 2] & 0xFF);
        int secEnd = Math.min(end, idx + 3 + sectionLen - 4);
        int p = idx + 8;
        Map<Integer, Integer> nextMap = new HashMap<>();
        while (p + 4 <= secEnd) {
            int progNum = ((buf[p] & 0xFF) << 8) | (buf[p + 1] & 0xFF);
            int pmtPid = ((buf[p + 2] & 0x1F) << 8) | (buf[p + 3] & 0xFF);
            if (progNum != 0) {
                nextMap.put(pmtPid, progNum);
            }
            p += 4;
        }
        if (!nextMap.isEmpty()) {
            lastPmtPackets.keySet().removeIf(pid -> !nextMap.containsKey(pid));
            pmtPidToProgram.clear();
            pmtPidToProgram.putAll(nextMap);
        }
    }

    private void parsePmt(int programNumber, byte[] buf, int off, int len, boolean pusi) {
        int idx = off;
        int end = off + len;
        if (pusi) {
            if (idx >= end) return;
            int pointer = buf[idx] & 0xFF;
            idx += 1 + pointer;
        }
        if (idx + 12 > end) return;
        int tableId = buf[idx] & 0xFF;
        if (tableId != 0x02) return;
        int sectionLen = ((buf[idx + 1] & 0x0F) << 8) | (buf[idx + 2] & 0xFF);
        int progInfoLen = ((buf[idx + 10] & 0x0F) << 8) | (buf[idx + 11] & 0xFF);
        int secEnd = Math.min(end, idx + 3 + sectionLen - 4);
        int p = idx + 12 + progInfoLen;
        while (p + 5 <= secEnd) {
            int st = buf[p] & 0xFF;
            int elemPid = ((buf[p + 1] & 0x1F) << 8) | (buf[p + 2] & 0xFF);
            int esInfoLen = ((buf[p + 3] & 0x0F) << 8) | (buf[p + 4] & 0xFF);
            int descStart = p + 5;
            int descEnd = Math.min(secEnd, descStart + esInfoLen);

            if (st == 0x1B || st == 0x24 || st == 0x02 || st == 0x15) {
                if (st == 0x1B || st == 0x24 || st == 0x02) {
                    if ((activeVideoPid >= 0 && activeVideoPid != elemPid)
                            || (gopHasKeyframe && videoCodecStreamType != st)) {
                        if (currentAuStarted && currentAuTsBuf.size() > 0) {
                            flushVideoAccessUnit();
                        }
                        resetForDiscontinuity();
                        pendingDiscontinuityNotify = true;
                    }
                    activeVideoPid = elemPid;
                }
                pidToStreamType.put(elemPid, st);
                pidToProgram.put(elemPid, programNumber);
            } else if (st == 0x06) {
                if (hasKlvaDescriptor(buf, descStart, descEnd) || !pidToStreamType.containsKey(elemPid)) {
                    pidToStreamType.put(elemPid, 0x06);
                    pidToProgram.put(elemPid, programNumber);
                }
            }
            p += 5 + esInfoLen;
        }
    }

    private static boolean hasKlvaDescriptor(byte[] buf, int start, int end) {
        int p = start;
        while (p + 2 <= end) {
            int tag = buf[p] & 0xFF;
            int dLen = buf[p + 1] & 0xFF;
            if (tag == 0x05 && dLen >= 4 && p + 6 <= end) {
                if (buf[p + 2] == 0x4B && buf[p + 3] == 0x4C && buf[p + 4] == 0x56 && buf[p + 5] == 0x41) {
                    return true;
                }
            }
            p += 2 + dLen;
        }
        return false;
    }

    private static int skipVideoPesHeader(byte[] buf, int off, int len) {
        if (len >= 9 && buf[off] == 0x00 && buf[off + 1] == 0x00 && buf[off + 2] == 0x01) {
            int hdrLen = buf[off + 8] & 0xFF;
            int esOff = off + 9 + hdrLen;
            if (esOff <= off + len) {
                return esOff;
            }
        }
        return off;
    }

    private static long extractVideoPesPts90k(byte[] buf, int off, int len) {
        if (len >= 14 && buf[off] == 0x00 && buf[off + 1] == 0x00 && buf[off + 2] == 0x01) {
            int flags2 = buf[off + 7] & 0xFF;
            int hdrLen = buf[off + 8] & 0xFF;
            if ((flags2 & 0x80) != 0 && hdrLen >= 5) {
                return decodePts33(buf, off + 9);
            }
        }
        return -1L;
    }

    private void writeSelfContainedTsPreamble(ByteArrayOutputStream out, boolean auAlreadyHasSps, boolean auAlreadyHasPps) {
        if (lastPatPacket != null) {
            out.write(lastPatPacket, 0, TS_PACKET_SIZE);
        }
        for (byte[] pmt : lastPmtPackets.values()) {
            out.write(pmt, 0, TS_PACKET_SIZE);
        }
        if (!auAlreadyHasSps && lastSpsTsPacket != null) {
            out.write(lastSpsTsPacket, 0, TS_PACKET_SIZE);
        }
        if (!auAlreadyHasPps && lastPpsTsPacket != null) {
            out.write(lastPpsTsPacket, 0, TS_PACKET_SIZE);
        }
        if (lastKlvTsBytes != null && lastKlvTsBytes.length >= TS_PACKET_SIZE) {
            out.write(lastKlvTsBytes, 0, lastKlvTsBytes.length);
        }
    }

    private void writeSelfContainedEsPreamble(ByteArrayOutputStream out, boolean auAlreadyHasSps, boolean auAlreadyHasPps) {
        if (!auAlreadyHasSps && lastSpsEsSlice != null) {
            out.write(lastSpsEsSlice, 0, lastSpsEsSlice.length);
        }
        if (!auAlreadyHasPps && lastPpsEsSlice != null) {
            out.write(lastPpsEsSlice, 0, lastPpsEsSlice.length);
        }
    }

    private void flushVideoAccessUnit() {
        if (currentAuTsBuf.size() > 0) {
            byte[] auTs = currentAuTsBuf.toByteArray();
            byte[] auEs = currentAuEsBuf.size() > 0 ? currentAuEsBuf.toByteArray() : new byte[0];
            if (currentAuKeyframe) {
                lastKeyframeAuTs = auTs;
                lastKeyframeAuEs = auEs;
            }
            if (listener != null) {
                listener.onVideoAccessUnit(
                        currentAuProgram, videoCodecStreamType, currentAuPts90k, currentAuKeyframe, auTs, auEs);
            }
        }
    }

    public synchronized void flushPendingAccessUnit() {
        if (currentAuStarted && currentAuTsBuf.size() > 0) {
            flushVideoAccessUnit();
            currentAuTsBuf.reset();
            currentAuEsBuf.reset();
            currentAuStarted = false;
        }
        for (PesAssembler asm : klvAssemblers.values()) {
            if (asm.started && asm.buf.size() >= 18) {
                flushKlvAssembler(asm);
                asm.reset();
            }
        }
    }

    private static int scanVideoKeyframeNals(int streamType, byte[] buf, int off, int len) {
        int flags = 0;
        int end = off + len - 4;
        for (int i = off; i <= end; i++) {
            if (buf[i] == 0x00 && buf[i + 1] == 0x00) {
                int nalIdx = -1;
                if (buf[i + 2] == 0x01) {
                    nalIdx = i + 3;
                } else if (i + 4 < off + len && buf[i + 2] == 0x00 && buf[i + 3] == 0x01) {
                    nalIdx = i + 4;
                }
                if (nalIdx > 0 && nalIdx < off + len) {
                    int hdr = buf[nalIdx] & 0xFF;
                    if ((hdr & 0x80) == 0) {
                        if (streamType == 0x24) {
                            int hevcType = (hdr >>> 1) & 0x3F;
                            if (hevcType == 32 || hevcType == 33) flags |= 1;
                            if (hevcType >= 16 && hevcType <= 21) flags |= 2;
                            if (hevcType == 34) flags |= 4;
                        } else {
                            int nalType = hdr & 0x1F;
                            if (nalType == 7) flags |= 1;
                            if (nalType == 5) flags |= 2;
                            if (nalType == 8) flags |= 4;
                        }
                    }
                }
            }
        }
        return flags;
    }

    private static boolean looksLikeKlvPesStart(byte[] buf, int off, int len) {
        if (len < 22) return false;
        if (buf[off] != 0x00 || buf[off + 1] != 0x00 || buf[off + 2] != 0x01) return false;
        int streamId = buf[off + 3] & 0xFF;
        if (streamId != 0xBD && streamId != 0xBF && streamId != 0xFC) return false;
        int payStart;
        if (streamId == 0xBF || (buf[off + 6] & 0xC0) != 0x80) {
            payStart = off + 6;
        } else {
            int hdrDataLen = buf[off + 8] & 0xFF;
            payStart = off + 9 + hdrDataLen;
        }
        if (payStart + 16 > off + len) return false;
        return MisbKlvExtractor.findSmpteUlOffset(
                Arrays.copyOfRange(buf, payStart, Math.min(off + len, payStart + 24)), 0) >= 0;
    }

    private void assembleKlvPes(int pid, int streamType, byte[] buf, int pktOff, int off, int len, boolean pusi) {
        int prog = pidToProgram.getOrDefault(pid, 1);
        PesAssembler asm = klvAssemblers.computeIfAbsent(pid, k -> new PesAssembler(prog, pid, streamType));

        if (pusi) {
            if (asm.started && asm.buf.size() >= 18) {
                flushKlvAssembler(asm);
            }
            asm.reset();
            if (len < 6 || buf[off] != 0x00 || buf[off + 1] != 0x00 || buf[off + 2] != 0x01) {
                return;
            }
            int pesStreamId = buf[off + 3] & 0xFF;
            int pesPacketLen = ((buf[off + 4] & 0xFF) << 8) | (buf[off + 5] & 0xFF);
            int payOff;
            if (pesStreamId == 0xBF || len < 9 || (buf[off + 6] & 0xC0) != 0x80) {
                payOff = off + 6;
                if (pesPacketLen > 0) {
                    asm.expectedPesPayloadLen = pesPacketLen;
                }
            } else {
                int flags2 = buf[off + 7] & 0xFF;
                int pesHdrDataLen = buf[off + 8] & 0xFF;
                payOff = off + 9 + pesHdrDataLen;
                if (payOff > off + len) return;
                if ((flags2 & 0x80) != 0 && pesHdrDataLen >= 5 && off + 14 <= off + len) {
                    asm.pts90k = decodePts33(buf, off + 9);
                }
                if (pesPacketLen > 0) {
                    int hdrTotal = 3 + pesHdrDataLen;
                    asm.expectedPesPayloadLen = Math.max(0, pesPacketLen - hdrTotal);
                }
            }
            asm.started = true;
            asm.buf.write(buf, payOff, (off + len) - payOff);
            if (asm.rawTsBuf.size() + TS_PACKET_SIZE <= 16 * TS_PACKET_SIZE) {
                asm.rawTsBuf.write(buf, pktOff, TS_PACKET_SIZE);
            }
        } else if (asm.started) {
            asm.buf.write(buf, off, len);
            if (asm.rawTsBuf.size() + TS_PACKET_SIZE <= 16 * TS_PACKET_SIZE) {
                asm.rawTsBuf.write(buf, pktOff, TS_PACKET_SIZE);
            }
        }

        if (asm.started && asm.expectedPesPayloadLen > 0 && asm.buf.size() >= asm.expectedPesPayloadLen) {
            flushKlvAssembler(asm);
            asm.reset();
        }
    }

    private void flushKlvAssembler(PesAssembler asm) {
        byte[] payload = asm.buf.toByteArray();
        if (asm.expectedPesPayloadLen > 0 && payload.length > asm.expectedPesPayloadLen) {
            payload = Arrays.copyOf(payload, asm.expectedPesPayloadLen);
        }
        if (MisbKlvExtractor.findSmpteUlOffset(payload, 0) >= 0) {
            totalKlvPackets++;
            if (asm.rawTsBuf.size() >= TS_PACKET_SIZE) {
                lastKlvTsBytes = asm.rawTsBuf.toByteArray();
            }
            if (listener != null) {
                listener.onKlvPesPacket(asm.programNumber, asm.pid, asm.streamType, asm.pts90k, payload);
            }
        }
    }

    private static long decodePts33(byte[] b, int p) {
        long p32_30 = (b[p] >>> 1) & 0x07L;
        long p29_15 = ((b[p + 1] & 0xFFL) << 7) | ((b[p + 2] >>> 1) & 0x7FL);
        long p14_0 = ((b[p + 3] & 0xFFL) << 7) | ((b[p + 4] >>> 1) & 0x7FL);
        return (p32_30 << 30) | (p29_15 << 15) | p14_0;
    }
}
