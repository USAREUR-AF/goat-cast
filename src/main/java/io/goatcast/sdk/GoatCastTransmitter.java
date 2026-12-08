package io.goatcast.sdk;

import io.goatcast.sdk.config.GoatTransmitterConfig;
import io.goatcast.sdk.stanag4609.FmvTelemetry;
import io.goatcast.sdk.stanag4609.MisbKlvExtractor;
import io.goatcast.sdk.stanag4609.MpegTsDemuxer;
import io.goatcast.sdk.stanag4609.TerrainElevationProvider;
import io.mdudel.zenoh.purejava.session.SessionException;
import io.mdudel.zenoh.purejava.session.SessionState;
import io.mdudel.zenoh.purejava.session.ZenohSession;
import io.mdudel.zenoh.purejava.transport.Transport;
import io.mdudel.zenoh.purejava.wire.CongestionControl;
import io.mdudel.zenoh.purejava.wire.Encoding;
import io.mdudel.zenoh.purejava.wire.Qos;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Pure-Java GOAT Zenoh 1.x STANAG 4609 Full Motion Video Transmitter.
 *
 * <p>Publishes STANAG 4609 video and MISB ST 0601 / ST 0102 / ST 0903 telemetry
 * over a pure-Java Zenoh session (supporting mTLS {@code tls/}, {@code wss/},
 * {@code tcp/}, and {@code ws/} with zero JNI dependencies):</p>
 * <ul>
 *   <li>{@code <anchor>/presence/<uas-id>} via {@code DeclareToken} liveliness</li>
 *   <li>{@code <anchor>/fmv/state/v1/<uas-id>} persisted 1-10 Hz COP state JSON</li>
 *   <li>{@code volatile/<anchor>/stream/fmv/telemetry/v1/<uas-id>} 30 Hz telemetry JSON</li>
 *   <li>{@code volatile/<anchor>/stream/fmv/klv/v1/<uas-id>} 30 Hz raw BER-TLV KLV</li>
 *   <li>{@code volatile/<anchor>/stream/fmv/ts/v1/<uas-id>} 1-AU batched MPEG-TS (or IDR-only)</li>
 *   <li>{@code attest/queryable/feeds/<site>/<uas-id>} optional 0.2 Hz Feed Catalog JSON</li>
 * </ul>
 */
public final class GoatCastTransmitter implements AutoCloseable {

    public static final Encoding ENC_GOAT_TELEMETRY =
            Encoding.of(Encoding.ID_APPLICATION_JSON, GoatFmvPayloadFormatter.SCHEMA_GOAT_FMV_TELEMETRY_V1);
    public static final Encoding ENC_RAW_KLV =
            Encoding.of(Encoding.ID_APPLICATION_OCTET_STREAM);
    public static final Encoding ENC_RAW_TS =
            Encoding.of(Encoding.ID_ZENOH_BYTES, "video/mp2t");
    public static final Encoding ENC_FEED_CATALOG =
            Encoding.of(Encoding.ID_APPLICATION_JSON, GoatFmvPayloadFormatter.SCHEMA_ATTEST_FEEDS_V1);

    private static final long STABLE_SESSION_MS = 15_000L;
    private static final long CATALOG_INTERVAL_NS = 5_000_000_000L;

    private static final ScheduledExecutorService RESTART_SCHED =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "goat-cast-tx-reconnect");
                t.setDaemon(true);
                return t;
            });

    private static final class UasPublishState {
        final String streamId;
        volatile String uasId;
        volatile long declaredTokenId = -1L;
        volatile long lastStateSendNs = 0L;
        volatile long lastTelemetrySendNs = 0L;
        volatile double lastTelemetryStreamSec = -1.0;
        volatile long lastCatalogSendNs = 0L;
        volatile long firstFrameWallMs = 0L;
        volatile long telemetryFrameCount = 0L;
        volatile FmvTelemetry lastSnapshot;

        UasPublishState(String streamId, String uasId) {
            this.streamId = streamId;
            this.uasId = uasId;
        }
    }

    private final class StreamDemuxContext {
        final String streamId;
        final MpegTsDemuxer demuxer;
        volatile boolean klvBound = false;
        volatile boolean replayedInitialIdr = false;
        volatile FmvTelemetry latestTelemetry;

        StreamDemuxContext(String streamId) {
            this.streamId = streamId;
            this.demuxer = new MpegTsDemuxer(new MpegTsDemuxer.Listener() {
                @Override
                public void onAlignedTsPackets(byte[] tsBytes, int offset, int length) {
                    tsPacketsDemuxed.addAndGet(length / MpegTsDemuxer.TS_PACKET_SIZE);
                }

                @Override
                public void onKlvPesPacket(int programNumber, int pid, int streamType, long pts90k, byte[] klvPesPayload) {
                    List<FmvTelemetry> snaps = MisbKlvExtractor.parsePesPayload(
                            klvPesPayload, streamId, programNumber, pts90k, true, terrainProvider);
                    for (FmvTelemetry snap : snaps) {
                        latestTelemetry = snap;
                        boolean firstBind = !klvBound;
                        klvBound = true;
                        UasPublishState st = uasByStreamId.get(streamId);
                        long now = System.currentTimeMillis();
                        long fIdx = st != null ? ++st.telemetryFrameCount : 1L;
                        double sec = 0.0;
                        if (st != null) {
                            if (st.firstFrameWallMs <= 0L) st.firstFrameWallMs = now;
                            sec = Math.max(0.0, (now - st.firstFrameWallMs) / 1000.0);
                        }
                        publishTelemetry(streamId, fIdx, sec, snap);

                        // If Frame-0 IDR arrived slightly before the first KLV packet resolved <uas-id>, replay it now
                        if (firstBind && !replayedInitialIdr && config.getUasIdOverride().isEmpty()) {
                            byte[] cachedIdrTs = demuxer.getLastKeyframeAuTs();
                            if (cachedIdrTs != null && cachedIdrTs.length > 0) {
                                replayedInitialIdr = true;
                                publishVideoAccessUnit(
                                        streamId,
                                        demuxer.getVideoCodecStreamType(),
                                        demuxer.getLastKeyframePts90k(),
                                        true,
                                        snap,
                                        cachedIdrTs);
                            }
                        }
                    }
                }

                @Override
                public void onVideoAccessUnit(
                        int programNumber,
                        int videoStreamType,
                        long pts90k,
                        boolean keyframe,
                        byte[] auTsPackets,
                        byte[] videoElementaryBytes) {
                    if (!klvBound && config.getUasIdOverride().isEmpty() && demuxer.getTotalTsPackets() < 600L) {
                        // Allow first KLV packet (~200 ms) to bind canonical <uas-id>, then replay cached IDR
                        return;
                    }
                    if (keyframe) {
                        replayedInitialIdr = true;
                    }
                    publishVideoAccessUnit(streamId, videoStreamType, pts90k, keyframe, latestTelemetry, auTsPackets);
                }
            });
        }
    }

    private final GoatTransmitterConfig config;
    private final Qos defaultQos;
    private final Qos idrKeyframeQos;

    private volatile TerrainElevationProvider terrainProvider = TerrainElevationProvider.SEA_LEVEL;
    private volatile Consumer<String> logListener;
    private volatile BiConsumer<String, FmvTelemetry> telemetryPublishedListener;

    private volatile ZenohSession session;
    private volatile Transport transport;
    private volatile boolean active = false;
    private volatile boolean wasStarted = false;
    private volatile long lastStartMs = 0L;
    private volatile String lastError;
    private volatile ScheduledFuture<?> restartFuture;

    private final AtomicInteger restartAttempt = new AtomicInteger(0);
    private final AtomicLong sentCount = new AtomicLong();
    private final AtomicLong bytesSent = new AtomicLong();
    private final AtomicLong stateSentCount = new AtomicLong();
    private final AtomicLong telemetrySentCount = new AtomicLong();
    private final AtomicLong klvSentCount = new AtomicLong();
    private final AtomicLong tsAuSentCount = new AtomicLong();
    private final AtomicLong tsIdrSentCount = new AtomicLong();
    private final AtomicLong catalogSentCount = new AtomicLong();
    private final AtomicLong tsPacketsDemuxed = new AtomicLong();

    private final ConcurrentHashMap<String, UasPublishState> uasByStreamId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, StreamDemuxContext> demuxByStreamId = new ConcurrentHashMap<>();

    public GoatCastTransmitter(GoatTransmitterConfig config) {
        this.config = config != null ? config : GoatTransmitterConfig.builder().build();
        this.defaultQos = new Qos(this.config.getQosPriority(), this.config.getCongestionControl(), false);
        this.idrKeyframeQos = new Qos(this.config.getQosPriority(), CongestionControl.BLOCK, false);
    }

    public GoatTransmitterConfig getConfig() { return config; }
    public void setTerrainElevationProvider(TerrainElevationProvider provider) {
        this.terrainProvider = provider != null ? provider : TerrainElevationProvider.SEA_LEVEL;
    }
    public void setLogListener(Consumer<String> listener) { this.logListener = listener; }
    public void setTelemetryPublishedListener(BiConsumer<String, FmvTelemetry> listener) {
        this.telemetryPublishedListener = listener;
    }

    public long getSentCount() { return sentCount.get(); }
    public long getBytesSent() { return bytesSent.get(); }
    public long getStateSentCount() { return stateSentCount.get(); }
    public long getTelemetrySentCount() { return telemetrySentCount.get(); }
    public long getKlvSentCount() { return klvSentCount.get(); }
    public long getTsAuSentCount() { return tsAuSentCount.get(); }
    public long getTsIdrSentCount() { return tsIdrSentCount.get(); }
    public long getCatalogSentCount() { return catalogSentCount.get(); }
    public long getTsPacketsDemuxed() { return tsPacketsDemuxed.get(); }
    public String getLastError() { return lastError; }

    public boolean isConnected() {
        ZenohSession s = this.session;
        return active && s != null && s.state() == SessionState.OPEN;
    }

    /**
     * Opens the pure-Java Zenoh session (performing TLS/mTLS handshake + InitAck/OpenAck).
     */
    public synchronized void start() throws IOException {
        if (isConnected()) return;
        wasStarted = true;
        try {
            safeCloseSessionOnly();
            Transport t = config.getZenoh().createTransport();
            ZenohSession s = ZenohSession.builder(t)
                    .leaseMs(config.getZenoh().getLeaseMs())
                    .handshakeTimeoutMs(config.getZenoh().getHandshakeTimeoutMs())
                    .autoConnect(true)
                    .build();
            this.transport = t;
            this.session = s;
            s.onClose(reason -> onSessionClosed(s, reason));
            try {
                s.open();
            } catch (SessionException se) {
                this.session = null;
                this.transport = null;
                s.close();
                t.close();
                throw new IOException("Zenoh session open failed: " + se.getMessage(), se);
            }
            if (!wasStarted) {
                safeCloseSessionOnly();
                active = false;
                return;
            }
            active = true;
            lastStartMs = System.currentTimeMillis();
            lastError = null;

            if (config.isPublishPresence()) {
                for (UasPublishState st : uasByStreamId.values()) {
                    st.declaredTokenId = -1L;
                    ensurePresenceToken(s, st);
                }
            }
            emitLog("Connected to GOAT Zenoh router at " + config.getZenoh().getEndpoint()
                    + " (anchor=" + config.getAnchor() + ")");
        } catch (Throwable e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            safeCloseSessionOnly();
            active = false;
            emitLog("Transmitter connection error: " + lastError);
            if (wasStarted && config.isAutoReconnect()) {
                scheduleAutoRestart();
            }
            if (e instanceof IOException ioe) throw ioe;
            throw new IOException("Failed to start GoatCastTransmitter: " + lastError, e);
        }
    }

    /**
     * Undeclares all active presence liveliness tokens and closes the Zenoh session.
     */
    public synchronized void stop() {
        wasStarted = false;
        cancelPendingRestart();
        ZenohSession s = session;
        if (s != null && s.state() == SessionState.OPEN) {
            for (UasPublishState st : uasByStreamId.values()) {
                long tid = st.declaredTokenId;
                if (tid >= 0L) {
                    st.declaredTokenId = -1L;
                    try { s.undeclareToken(tid); } catch (Throwable ignored) {}
                }
            }
        }
        safeCloseSessionOnly();
        demuxByStreamId.clear();
        uasByStreamId.clear();
        active = false;
        emitLog("Stopped GoatCastTransmitter");
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Feeds raw STANAG 4609 MPEG-TS (or RTP-wrapped MP2T) bytes for {@code streamId}.
     * Automatically demuxes PAT/PMT, MISB ST 0601/0102/0903 KLV, and H.264/H.265 Video Access Units,
     * and publishes them onto all enabled GOAT Zenoh topic lanes.
     */
    public void feedTsBytes(String streamId, byte[] tsBytes, int offset, int length) {
        if (!wasStarted || tsBytes == null || length <= 0) return;
        String sid = (streamId != null && !streamId.isBlank()) ? streamId.trim() : "UAS";
        int cleanOff = MpegTsDemuxer.stripOptionalRtpHeader(tsBytes, offset, length);
        int cleanLen = length - (cleanOff - offset);
        if (cleanLen <= 0) return;
        StreamDemuxContext ctx = demuxByStreamId.computeIfAbsent(sid, StreamDemuxContext::new);
        ctx.demuxer.feed(tsBytes, cleanOff, cleanLen);
    }

    /**
     * Flushes any trailing Access Unit or KLV packet buffered in the demuxer for {@code streamId}.
     */
    public void flushStream(String streamId) {
        if (streamId == null) return;
        StreamDemuxContext ctx = demuxByStreamId.get(streamId.trim());
        if (ctx != null) {
            // Ensure video-only short streams still flush even if < 600 TS packets and no KLV
            ctx.klvBound = true;
            ctx.demuxer.flushPendingAccessUnit();
        }
    }

    /**
     * Publishes a decoded {@link FmvTelemetry} frame across configured GOAT state, volatile telemetry,
     * raw KLV, presence, and feed-catalog topics.
     */
    public void publishTelemetry(String streamId, long frameIndex, double streamTimeSec, FmvTelemetry snap) {
        if (!wasStarted || snap == null) return;
        String uasId = GoatFmvPayloadFormatter.resolveUasId(snap, config.getUasIdOverride(), streamId);
        UasPublishState st = getOrCreateUasState(streamId, uasId);
        st.lastSnapshot = snap;

        BiConsumer<String, FmvTelemetry> telCb = telemetryPublishedListener;
        if (telCb != null) {
            try { telCb.accept(uasId, snap); } catch (Exception ignored) {}
        }

        ZenohSession s = session;
        if (!active || s == null || s.state() != SessionState.OPEN) {
            return;
        }

        try {
            if (config.isPublishPresence()) {
                ensurePresenceToken(s, st);
            }

            long nowNs = System.nanoTime();
            long stateIntervalNs = (long) ((1_000_000_000.0 / config.getStateRateHz()) * 0.96);
            long telIntervalNs = (long) ((1_000_000_000.0 / config.getTelemetryRateHz()) * 0.94);
            double telIntervalSec = (1.0 / config.getTelemetryRateHz()) * 0.90;
            boolean telElapsed = st.lastTelemetrySendNs == 0L
                    || (nowNs - st.lastTelemetrySendNs) >= telIntervalNs
                    || (st.lastTelemetryStreamSec >= 0.0
                            && (streamTimeSec < st.lastTelemetryStreamSec
                                    || (streamTimeSec - st.lastTelemetryStreamSec) >= telIntervalSec));

            boolean dueState = config.isPublishCopState()
                    && (st.lastStateSendNs == 0L || (nowNs - st.lastStateSendNs) >= stateIntervalNs);
            boolean dueTel = config.isPublishVolatileTelemetry() && telElapsed;
            boolean dueKlv = config.isPublishVolatileRawKlv() && snap.hasRawKlvBytes() && telElapsed;

            byte[] telemetryJsonBytes = null;
            if (dueState || dueTel) {
                telemetryJsonBytes = GoatFmvPayloadFormatter.formatTelemetryJsonBytes(
                        snap, uasId, frameIndex, streamTimeSec,
                        config.getWebrtcPathTemplate(), config.getStanagUdpUri());
            }

            if (dueState && telemetryJsonBytes != null) {
                String stateKey = GoatFmvPayloadFormatter.copStateKey(config.getAnchor(), uasId);
                publishZenoh(s, stateKey, telemetryJsonBytes, ENC_GOAT_TELEMETRY, defaultQos);
                st.lastStateSendNs = nowNs;
                stateSentCount.incrementAndGet();
            }

            if (dueTel && telemetryJsonBytes != null) {
                String volTelKey = GoatFmvPayloadFormatter.volatileTelemetryKey(config.getAnchor(), uasId);
                publishZenoh(s, volTelKey, telemetryJsonBytes, ENC_GOAT_TELEMETRY, defaultQos);
                telemetrySentCount.incrementAndGet();
            }

            if (dueKlv) {
                byte[] klvBytes = snap.rawKlvBytes();
                if (klvBytes != null && klvBytes.length > 0) {
                    String volKlvKey = GoatFmvPayloadFormatter.volatileKlvKey(config.getAnchor(), uasId);
                    publishZenoh(s, volKlvKey, klvBytes, ENC_RAW_KLV, defaultQos);
                    klvSentCount.incrementAndGet();
                }
            }

            if (dueTel || dueKlv) {
                st.lastTelemetrySendNs = nowNs;
                st.lastTelemetryStreamSec = streamTimeSec;
            }

            if (config.isPublishFeedCatalog()
                    && (st.lastCatalogSendNs == 0L || (nowNs - st.lastCatalogSendNs) >= CATALOG_INTERVAL_NS)) {
                String catKey = GoatFmvPayloadFormatter.feedCatalogKey(config.getSite(), uasId);
                byte[] catBytes = GoatFmvPayloadFormatter.formatFeedCatalogJsonBytes(
                        snap, config.getAnchor(), config.getSite(), uasId,
                        config.getWebrtcPathTemplate(), config.getStanagUdpUri());
                publishZenoh(s, catKey, catBytes, ENC_FEED_CATALOG, defaultQos);
                st.lastCatalogSendNs = nowNs;
                catalogSentCount.incrementAndGet();
            }
        } catch (Throwable e) {
            handlePublishFailure(e);
        }
    }

    /**
     * Publishes a single Video Access Unit (188-byte MPEG-TS packets) onto
     * {@code volatile/<anchor>/stream/fmv/ts/v1/<uas-id>} when full TS or IDR-only TS is enabled.
     */
    public void publishVideoAccessUnit(
            String streamId,
            int videoStreamType,
            long pts90k,
            boolean keyframe,
            FmvTelemetry latestTelemetry,
            byte[] auTsPackets) {
        if (!wasStarted || (!config.isPublishVolatileRawTs() && !config.isPublishVolatileTsIdr())) {
            return;
        }
        boolean shouldPublish = config.isPublishVolatileRawTs() || (config.isPublishVolatileTsIdr() && keyframe);
        if (!shouldPublish || auTsPackets == null || auTsPackets.length == 0) {
            return;
        }
        String uasId = GoatFmvPayloadFormatter.resolveUasId(latestTelemetry, config.getUasIdOverride(), streamId);
        UasPublishState st = getOrCreateUasState(streamId, uasId);
        if (latestTelemetry != null) {
            st.lastSnapshot = latestTelemetry;
        }

        ZenohSession s = session;
        if (!active || s == null || s.state() != SessionState.OPEN) {
            return;
        }
        try {
            if (config.isPublishPresence()) {
                ensurePresenceToken(s, st);
            }
            String tsKey = GoatFmvPayloadFormatter.volatileTsKey(config.getAnchor(), uasId);
            Qos auQos = keyframe ? idrKeyframeQos : defaultQos;
            publishZenoh(s, tsKey, auTsPackets, ENC_RAW_TS, auQos);
            tsAuSentCount.incrementAndGet();
            if (keyframe) {
                tsIdrSentCount.incrementAndGet();
            }
        } catch (Throwable e) {
            handlePublishFailure(e);
        }
    }

    /**
     * Withdraws the presence liveliness token and cleans up per-stream demux state for {@code streamId}.
     */
    public void removeStream(String streamId) {
        if (streamId == null) return;
        String sid = streamId.trim();
        demuxByStreamId.remove(sid);
        UasPublishState removed = uasByStreamId.remove(sid);
        if (removed == null) return;
        long tid = removed.declaredTokenId;
        if (tid >= 0L) {
            removed.declaredTokenId = -1L;
            ZenohSession s = session;
            if (s != null && s.state() == SessionState.OPEN) {
                try { s.undeclareToken(tid); } catch (Throwable ignored) {}
            }
        }
    }

    private UasPublishState getOrCreateUasState(String streamId, String newUasId) {
        String key = (streamId != null && !streamId.isBlank()) ? streamId.trim() : newUasId;
        UasPublishState st = uasByStreamId.computeIfAbsent(key, k -> new UasPublishState(k, newUasId));
        if (!newUasId.equals(st.uasId)) {
            synchronized (st) {
                if (!newUasId.equals(st.uasId)) {
                    long oldToken = st.declaredTokenId;
                    st.declaredTokenId = -1L;
                    st.uasId = newUasId;
                    ZenohSession s = session;
                    if (oldToken >= 0L && s != null && s.state() == SessionState.OPEN) {
                        try { s.undeclareToken(oldToken); } catch (Throwable ignored) {}
                    }
                }
            }
        }
        return st;
    }

    private void ensurePresenceToken(ZenohSession s, UasPublishState st) throws SessionException {
        if (st.declaredTokenId >= 0L) return;
        synchronized (st) {
            if (st.declaredTokenId >= 0L) return;
            String presKey = GoatFmvPayloadFormatter.presenceKey(config.getAnchor(), st.uasId);
            st.declaredTokenId = s.declareToken(presKey);
            emitLog("Declared presence liveliness token: " + presKey);
        }
    }

    private void publishZenoh(ZenohSession s, String fullKeyExpr, byte[] payload, Encoding encoding, Qos qos)
            throws SessionException {
        s.publish(fullKeyExpr, payload, encoding, qos != null ? qos : defaultQos, null, 0L);
        sentCount.incrementAndGet();
        bytesSent.addAndGet(payload.length);
    }

    private void handlePublishFailure(Throwable e) {
        lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
        emitLog("Publish error: " + lastError);
        if (!isConnected()) {
            active = false;
            if (wasStarted && config.isAutoReconnect()) {
                scheduleAutoRestart();
            }
        }
    }

    private void onSessionClosed(ZenohSession source, String reason) {
        if (source != this.session || !wasStarted) return;
        if (lastStartMs > 0L && (System.currentTimeMillis() - lastStartMs) >= STABLE_SESSION_MS) {
            restartAttempt.set(0);
        }
        active = false;
        lastError = (reason != null && !reason.isEmpty()) ? reason : "Zenoh session closed";
        emitLog("Zenoh session closed: " + lastError);
        if (config.isAutoReconnect()) {
            scheduleAutoRestart();
        }
    }

    private synchronized void scheduleAutoRestart() {
        if (!wasStarted || !config.isAutoReconnect()) return;
        if (restartFuture != null && !restartFuture.isDone()) return;
        int attempt = restartAttempt.incrementAndGet();
        int exp = Math.min(5, Math.max(0, attempt - 1));
        long ceiling = Math.min(30_000L, 1000L << exp);
        long delayMs = ThreadLocalRandom.current().nextLong(Math.max(250L, ceiling / 2L), ceiling + 1L);
        restartFuture = RESTART_SCHED.schedule(() -> {
            synchronized (GoatCastTransmitter.this) {
                restartFuture = null;
            }
            if (!wasStarted) return;
            try {
                start();
            } catch (Throwable t) {
                if (wasStarted && config.isAutoReconnect()) {
                    scheduleAutoRestart();
                }
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private synchronized void cancelPendingRestart() {
        ScheduledFuture<?> f = restartFuture;
        if (f != null && !f.isDone()) {
            f.cancel(false);
        }
        restartFuture = null;
        restartAttempt.set(0);
    }

    private void safeCloseSessionOnly() {
        ZenohSession s = session;
        session = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        Transport t = transport;
        transport = null;
        if (t != null) {
            try { t.close(); } catch (Throwable ignored) {}
        }
    }

    private void emitLog(String msg) {
        Consumer<String> cb = this.logListener;
        if (cb != null) {
            try { cb.accept(msg); } catch (Exception ignored) {}
        }
    }
}
