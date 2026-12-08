package io.goatcast.sdk;

import io.goatcast.sdk.config.GoatReceiverConfig;
import io.goatcast.sdk.stanag4609.FmvTelemetry;
import io.goatcast.sdk.stanag4609.MisbKlvExtractor;
import io.goatcast.sdk.stanag4609.MpegTsDemuxer;
import io.goatcast.sdk.stanag4609.Stanag4609VideoDecoder;
import io.goatcast.sdk.stanag4609.TerrainElevationProvider;
import io.mdudel.zenoh.purejava.session.Sample;
import io.mdudel.zenoh.purejava.session.SessionState;
import io.mdudel.zenoh.purejava.session.Subscription;
import io.mdudel.zenoh.purejava.session.ZenohSession;
import io.mdudel.zenoh.purejava.transport.Transport;
import org.json.JSONObject;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java GOAT Zenoh 1.x STANAG 4609 Full Motion Video Receiver.
 *
 * <p>Subscribes to a GOAT Zenoh video topic (such as
 * {@code volatile/usareur-af/g6/stream/fmv/ts/v1/*}) and optional companion KLV / JSON
 * telemetry topics over mTLS ({@code tls/}), {@code wss/}, {@code tcp/}, or {@code ws/}
 * with zero JNI dependencies on the transport layer, automatically reassembling
 * {@code > 64 KiB} Zenoh {@code FRAGMENT} ({@code 0x06}) IDR keyframes and demuxing
 * STANAG 4609 video + MISB ST 0601 / ST 0102 / ST 0903 telemetry per UAS.</p>
 */
public final class GoatCastReceiver implements AutoCloseable {

    private static final long STABLE_SESSION_MS = 15_000L;
    private static final long IDLE_AU_FLUSH_MS = 45L;

    private static final ScheduledExecutorService SCHED =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "goat-cast-rx-maint");
                t.setDaemon(true);
                return t;
            });

    private final class UasStreamState {
        final String uasId;
        final MpegTsDemuxer demuxer;
        final Stanag4609VideoDecoder videoDecoder;
        volatile FmvTelemetry latestTelemetry;
        volatile long lastSampleWallMs = 0L;
        volatile boolean flushedIdleAu = true;

        UasStreamState(String uasId) {
            this.uasId = uasId;
            this.videoDecoder = config.isDecodeVideoFrames() ? new Stanag4609VideoDecoder() : null;
            this.demuxer = new MpegTsDemuxer(new MpegTsDemuxer.Listener() {
                @Override
                public void onAlignedTsPackets(byte[] tsBytes, int offset, int length) {
                    tsPacketsReceived.addAndGet(length / MpegTsDemuxer.TS_PACKET_SIZE);
                    for (GoatCastListener l : listeners) {
                        try { l.onRawTsPackets(uasId, tsBytes, offset, length); } catch (Exception ignored) {}
                    }
                }

                @Override
                public void onKlvPesPacket(int programNumber, int pid, int streamType, long pts90k, byte[] klvPesPayload) {
                    handleRawKlvPayload(UasStreamState.this, programNumber, pts90k, klvPesPayload);
                }

                @Override
                public void onVideoAccessUnit(
                        int programNumber,
                        int videoStreamType,
                        long pts90k,
                        boolean keyframe,
                        byte[] auTsPackets,
                        byte[] videoElementaryBytes) {
                    videoAccessUnitsReceived.incrementAndGet();
                    FmvTelemetry snap = latestTelemetry;
                    for (GoatCastListener l : listeners) {
                        try {
                            l.onVideoAccessUnit(
                                    uasId, videoStreamType, pts90k, keyframe,
                                    auTsPackets, videoElementaryBytes, snap);
                        } catch (Exception ignored) {}
                    }
                    if (videoDecoder != null && videoElementaryBytes != null && videoElementaryBytes.length > 0) {
                        List<BufferedImage> frames = videoDecoder.decodeAccessUnit(videoStreamType, videoElementaryBytes);
                        for (BufferedImage img : frames) {
                            videoFramesDecoded.incrementAndGet();
                            for (GoatCastListener l : listeners) {
                                try { l.onVideoFrame(uasId, img, pts90k, snap); } catch (Exception ignored) {}
                            }
                        }
                    }
                }

                @Override
                public void onStreamDiscontinuity() {
                    if (videoDecoder != null) {
                        videoDecoder.reset();
                    }
                }
            });
        }

        void close() {
            if (videoDecoder != null) {
                videoDecoder.close();
            }
        }
    }

    private final GoatReceiverConfig config;
    private final CopyOnWriteArrayList<GoatCastListener> listeners = new CopyOnWriteArrayList<>();
    private final ConcurrentHashMap<String, UasStreamState> streamsByUasId = new ConcurrentHashMap<>();

    private volatile TerrainElevationProvider terrainProvider = TerrainElevationProvider.SEA_LEVEL;
    private volatile ZenohSession session;
    private volatile Transport transport;
    private volatile Subscription videoSubscription;
    private volatile Subscription klvSubscription;
    private volatile Subscription telemetryJsonSubscription;
    private volatile Thread videoDrainThread;
    private volatile Thread klvDrainThread;
    private volatile Thread telemetryJsonDrainThread;
    private volatile ScheduledFuture<?> idleFlushTask;
    private volatile ScheduledFuture<?> restartFuture;

    private volatile boolean running = false;
    private volatile boolean wasStarted = false;
    private volatile long lastStartMs = 0L;
    private volatile String lastError;

    private final AtomicInteger restartAttempt = new AtomicInteger(0);
    private final AtomicLong zenohSamplesReceived = new AtomicLong();
    private final AtomicLong bytesReceived = new AtomicLong();
    private final AtomicLong tsPacketsReceived = new AtomicLong();
    private final AtomicLong klvFramesDecoded = new AtomicLong();
    private final AtomicLong videoAccessUnitsReceived = new AtomicLong();
    private final AtomicLong videoFramesDecoded = new AtomicLong();

    public GoatCastReceiver(GoatReceiverConfig config) {
        this.config = config != null ? config : GoatReceiverConfig.builder().build();
    }

    public GoatReceiverConfig getConfig() { return config; }

    public void addListener(GoatCastListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(GoatCastListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void setTerrainElevationProvider(TerrainElevationProvider provider) {
        this.terrainProvider = provider != null ? provider : TerrainElevationProvider.SEA_LEVEL;
    }

    public long getZenohSamplesReceived() { return zenohSamplesReceived.get(); }
    public long getBytesReceived() { return bytesReceived.get(); }
    public long getTsPacketsReceived() { return tsPacketsReceived.get(); }
    public long getKlvFramesDecoded() { return klvFramesDecoded.get(); }
    public long getVideoAccessUnitsReceived() { return videoAccessUnitsReceived.get(); }
    public long getVideoFramesDecoded() { return videoFramesDecoded.get(); }
    public String getLastError() { return lastError; }

    public List<String> getActiveUasIds() {
        return new ArrayList<>(Set.copyOf(streamsByUasId.keySet()));
    }

    public FmvTelemetry getLatestTelemetry(String uasId) {
        if (uasId == null) return null;
        UasStreamState st = streamsByUasId.get(uasId);
        return st != null ? st.latestTelemetry : null;
    }

    public boolean isConnected() {
        ZenohSession s = this.session;
        return running && s != null && s.state() == SessionState.OPEN;
    }

    /**
     * Opens the pure-Java Zenoh session and subscribes to configured STANAG 4609 video
     * and companion telemetry key expressions.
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
            s.open();

            if (!wasStarted) {
                safeCloseSessionOnly();
                running = false;
                return;
            }

            Subscription vSub = s.declareSubscriber(config.getVideoKeyExpr());
            this.videoSubscription = vSub;
            Thread vThread = new Thread(() -> drainVideoSubscription(vSub), "goat-cast-rx-video");
            vThread.setDaemon(true);
            this.videoDrainThread = vThread;
            vThread.start();

            if (config.isSubscribeCompanionKlv() && !config.getKlvKeyExpr().isEmpty()) {
                Subscription kSub = s.declareSubscriber(config.getKlvKeyExpr());
                this.klvSubscription = kSub;
                Thread kThread = new Thread(() -> drainKlvSubscription(kSub), "goat-cast-rx-klv");
                kThread.setDaemon(true);
                this.klvDrainThread = kThread;
                kThread.start();
            }

            if (config.isSubscribeTelemetryJson() && !config.getTelemetryJsonKeyExpr().isEmpty()) {
                Subscription jSub = s.declareSubscriber(config.getTelemetryJsonKeyExpr());
                this.telemetryJsonSubscription = jSub;
                Thread jThread = new Thread(() -> drainTelemetryJsonSubscription(jSub), "goat-cast-rx-json");
                jThread.setDaemon(true);
                this.telemetryJsonDrainThread = jThread;
                jThread.start();
            }

            if (idleFlushTask == null || idleFlushTask.isDone()) {
                idleFlushTask = SCHED.scheduleAtFixedRate(
                        this::flushIdleAccessUnits, 25L, 25L, TimeUnit.MILLISECONDS);
            }

            running = true;
            lastStartMs = System.currentTimeMillis();
            lastError = null;
            String msg = "Subscribed to '" + config.getVideoKeyExpr() + "' via " + config.getZenoh().getEndpoint();
            emitLog(msg);
            notifyConnectionState(true, msg);
        } catch (Throwable e) {
            lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            running = false;
            safeCloseSessionOnly();
            emitLog("Receiver connection error: " + lastError);
            notifyConnectionState(false, lastError);
            if (wasStarted && config.isAutoReconnect()) {
                scheduleAutoRestart();
            }
            if (e instanceof IOException ioe) throw ioe;
            throw new IOException("Failed to start GoatCastReceiver: " + lastError, e);
        }
    }

    /**
     * Stops all subscriptions, closes the Zenoh session, and releases native video decoders.
     */
    public synchronized void stop() {
        wasStarted = false;
        running = false;
        cancelPendingRestart();
        ScheduledFuture<?> ift = idleFlushTask;
        idleFlushTask = null;
        if (ift != null) {
            ift.cancel(false);
        }
        safeCloseSessionOnly();
        for (UasStreamState st : streamsByUasId.values()) {
            st.close();
        }
        streamsByUasId.clear();
        emitLog("Stopped GoatCastReceiver");
        notifyConnectionState(false, "Stopped");
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Direct offline/loopback MPEG-TS byte injection helper (useful for local testing without Zenoh).
     */
    public void ingestTsBytes(String uasId, byte[] tsBytes, int offset, int length) {
        if (tsBytes == null || length <= 0) return;
        String cleanId = (uasId != null && !uasId.isBlank()) ? uasId.trim() : "UAS";
        UasStreamState st = streamsByUasId.computeIfAbsent(cleanId, UasStreamState::new);
        int cleanOff = MpegTsDemuxer.stripOptionalRtpHeader(tsBytes, offset, length);
        int cleanLen = length - (cleanOff - offset);
        if (cleanLen > 0) {
            st.lastSampleWallMs = System.currentTimeMillis();
            st.flushedIdleAu = false;
            st.demuxer.feed(tsBytes, cleanOff, cleanLen);
        }
    }

    private void drainVideoSubscription(Subscription sub) {
        try {
            while (wasStarted && sub == this.videoSubscription && sub.isOpen()) {
                Sample sample = sub.take();
                if (!wasStarted || sample == null) continue;
                byte[] payload = sample.payload();
                if (payload == null || payload.length == 0) continue;

                zenohSamplesReceived.incrementAndGet();
                bytesReceived.addAndGet(payload.length);

                String uasId = extractFinalKeySegment(sample.key());
                ingestTsBytes(uasId, payload, 0, payload.length);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            if (wasStarted) {
                emitLog("Video subscription loop ended: " + t.getMessage());
            }
        }
    }

    private void drainKlvSubscription(Subscription sub) {
        try {
            while (wasStarted && sub == this.klvSubscription && sub.isOpen()) {
                Sample sample = sub.take();
                if (!wasStarted || sample == null) continue;
                byte[] payload = sample.payload();
                if (payload == null || payload.length == 0) continue;

                zenohSamplesReceived.incrementAndGet();
                bytesReceived.addAndGet(payload.length);

                String uasId = extractFinalKeySegment(sample.key());
                UasStreamState st = streamsByUasId.computeIfAbsent(uasId, UasStreamState::new);
                handleRawKlvPayload(st, 1, -1L, payload);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            if (wasStarted) {
                emitLog("Companion KLV subscription loop ended: " + t.getMessage());
            }
        }
    }

    private void drainTelemetryJsonSubscription(Subscription sub) {
        try {
            while (wasStarted && sub == this.telemetryJsonSubscription && sub.isOpen()) {
                Sample sample = sub.take();
                if (!wasStarted || sample == null) continue;
                byte[] payload = sample.payload();
                if (payload == null || payload.length == 0) continue;

                zenohSamplesReceived.incrementAndGet();
                bytesReceived.addAndGet(payload.length);

                String uasId = extractFinalKeySegment(sample.key());
                try {
                    JSONObject obj = new JSONObject(new String(payload, StandardCharsets.UTF_8));
                    FmvTelemetry snap = FmvTelemetry.fromGoatTelemetryJson(obj);
                    if (snap != null) {
                        UasStreamState st = streamsByUasId.computeIfAbsent(uasId, UasStreamState::new);
                        // Only apply JSON telemetry if raw KLV hasn't just updated with richer tags
                        if (st.latestTelemetry == null || !st.latestTelemetry.hasRawKlvBytes()) {
                            st.latestTelemetry = snap;
                            klvFramesDecoded.incrementAndGet();
                            for (GoatCastListener l : listeners) {
                                try { l.onTelemetry(uasId, snap); } catch (Exception ignored) {}
                            }
                        }
                    }
                } catch (Exception ignored) {}
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            if (wasStarted) {
                emitLog("Telemetry JSON subscription loop ended: " + t.getMessage());
            }
        }
    }

    private void handleRawKlvPayload(UasStreamState st, int programNumber, long pts90k, byte[] payload) {
        List<FmvTelemetry> snaps = MisbKlvExtractor.parsePesPayload(
                payload, st.uasId, programNumber, pts90k,
                config.isTerrainRayCastFallback(), terrainProvider);
        for (FmvTelemetry snap : snaps) {
            // Avoid duplicate callbacks when identical KLV arrives both embedded in TS and on companion KLV topic
            FmvTelemetry prev = st.latestTelemetry;
            if (prev != null && prev.precisionTimestampUs > 0
                    && prev.precisionTimestampUs == snap.precisionTimestampUs
                    && Math.abs(prev.sensorLat - snap.sensorLat) < 1e-8
                    && Math.abs(prev.sensorLon - snap.sensorLon) < 1e-8) {
                continue;
            }
            st.latestTelemetry = snap;
            klvFramesDecoded.incrementAndGet();
            for (GoatCastListener l : listeners) {
                try { l.onTelemetry(st.uasId, snap); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Flushes any complete single-AU sample sitting in the demuxer when no follow-up TS packet
     * has arrived within {@code IDLE_AU_FLUSH_MS} (e.g. 1 Hz IDR-only mode or final frame of clip).
     */
    private void flushIdleAccessUnits() {
        if (!wasStarted) return;
        long now = System.currentTimeMillis();
        for (UasStreamState st : streamsByUasId.values()) {
            if (!st.flushedIdleAu && st.lastSampleWallMs > 0L && (now - st.lastSampleWallMs) >= IDLE_AU_FLUSH_MS) {
                st.flushedIdleAu = true;
                st.demuxer.flushPendingAccessUnit();
            }
        }
    }

    private static String extractFinalKeySegment(String key) {
        if (key == null || key.isEmpty()) return "UAS";
        int slash = key.lastIndexOf('/');
        String seg = (slash >= 0 && slash + 1 < key.length()) ? key.substring(slash + 1) : key;
        return seg.isBlank() ? "UAS" : seg.trim();
    }

    private void onSessionClosed(ZenohSession source, String reason) {
        if (source != this.session || !wasStarted) return;
        if (lastStartMs > 0L && (System.currentTimeMillis() - lastStartMs) >= STABLE_SESSION_MS) {
            restartAttempt.set(0);
        }
        running = false;
        lastError = (reason != null && !reason.isEmpty()) ? reason : "Zenoh session closed";
        emitLog("Zenoh session closed: " + lastError);
        notifyConnectionState(false, lastError);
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
        restartFuture = SCHED.schedule(() -> {
            synchronized (GoatCastReceiver.this) {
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
        Subscription vs = videoSubscription;
        videoSubscription = null;
        if (vs != null) { try { vs.close(); } catch (Throwable ignored) {} }

        Subscription ks = klvSubscription;
        klvSubscription = null;
        if (ks != null) { try { ks.close(); } catch (Throwable ignored) {} }

        Subscription js = telemetryJsonSubscription;
        telemetryJsonSubscription = null;
        if (js != null) { try { js.close(); } catch (Throwable ignored) {} }

        Thread vt = videoDrainThread;
        videoDrainThread = null;
        if (vt != null && vt != Thread.currentThread()) vt.interrupt();

        Thread kt = klvDrainThread;
        klvDrainThread = null;
        if (kt != null && kt != Thread.currentThread()) kt.interrupt();

        Thread jt = telemetryJsonDrainThread;
        telemetryJsonDrainThread = null;
        if (jt != null && jt != Thread.currentThread()) jt.interrupt();

        ZenohSession s = session;
        session = null;
        if (s != null) { try { s.close(); } catch (Throwable ignored) {} }

        Transport t = transport;
        transport = null;
        if (t != null) { try { t.close(); } catch (Throwable ignored) {} }
    }

    private void emitLog(String msg) {
        for (GoatCastListener l : listeners) {
            try { l.onLog(msg); } catch (Exception ignored) {}
        }
    }

    private void notifyConnectionState(boolean connected, String detail) {
        for (GoatCastListener l : listeners) {
            try { l.onConnectionStateChanged(connected, detail); } catch (Exception ignored) {}
        }
    }
}
