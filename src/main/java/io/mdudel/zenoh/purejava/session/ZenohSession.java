/*
 * Copyright 2026 the java-zenoh-publisher-pure contributors.
 * Licensed under the Apache License, Version 2.0. See LICENSE.
 * Clean-room pure-Java implementation of the Eclipse Zenoh 1.x wire protocol.
 */
package io.mdudel.zenoh.purejava.session;

import io.mdudel.zenoh.purejava.transport.StreamFramer;
import io.mdudel.zenoh.purejava.transport.Transport;
import io.mdudel.zenoh.purejava.transport.TransportException;
import io.mdudel.zenoh.purejava.wire.Encoding;
import io.mdudel.zenoh.purejava.wire.KeyExpr;
import io.mdudel.zenoh.purejava.wire.Extension;
import io.mdudel.zenoh.purejava.wire.PushExts;
import io.mdudel.zenoh.purejava.wire.Qos;
import io.mdudel.zenoh.purejava.wire.RBuf;
import io.mdudel.zenoh.purejava.wire.Timestamp;
import io.mdudel.zenoh.purejava.wire.TimestampStack;
import io.mdudel.zenoh.purejava.wire.ZenohId;
import io.mdudel.zenoh.purejava.wire.messages.Close;
import io.mdudel.zenoh.purejava.wire.messages.Declare;
import io.mdudel.zenoh.purejava.wire.messages.DeclareFinal;
import io.mdudel.zenoh.purejava.wire.messages.DeclareKeyExpr;
import io.mdudel.zenoh.purejava.wire.messages.DeclareSubscriber;
import io.mdudel.zenoh.purejava.wire.messages.Fragment;
import io.mdudel.zenoh.purejava.wire.messages.Frame;
import io.mdudel.zenoh.purejava.wire.messages.Init;
import io.mdudel.zenoh.purejava.wire.messages.Interest;
import io.mdudel.zenoh.purejava.wire.messages.KeepAlive;
import io.mdudel.zenoh.purejava.wire.messages.Open;
import io.mdudel.zenoh.purejava.wire.messages.Push;
import io.mdudel.zenoh.purejava.wire.messages.Put;
import io.mdudel.zenoh.purejava.wire.messages.UndeclareSubscriber;
import io.mdudel.zenoh.purejava.wire.messages.UndeclareKeyExpr;

import java.util.function.Consumer;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A Zenoh 1.x client session over any {@link Transport}.
 *
 * <p>Owns:</p>
 * <ul>
 *   <li>The 4-message handshake ceremony (InitSyn / InitAck /
 *       OpenSyn / OpenAck) &mdash; see {@link #open()}.</li>
 *   <li>The reader thread that consumes inbound frames after handshake
 *       and dispatches KEEP_ALIVE / CLOSE server-driven messages.</li>
 *   <li>The KEEP_ALIVE scheduler (fires at {@code lease/4} intervals
 *       when the outbound side has been quiet).</li>
 *   <li>The lease-expiry watchdog (tears down if the inbound side has
 *       been quiet for a full lease period).</li>
 *   <li>Publish serialisation over the transport (transport already
 *       serialises {@code send()}, but the session adds a monotonic
 *       sequence number per frame).</li>
 * </ul>
 *
 * <p>The transport passed in is <b>owned</b> by the session after
 * {@link #open()}: closing the session closes the transport. The
 * transport is <b>not</b> connected by the session &mdash; call
 * {@link Transport#connect()} beforehand, or use
 * {@link Builder#autoConnect(boolean)} to let the session do it.</p>
 *
 * <p>Publish-only client SPI in the MVP: {@link #publish(String, byte[])} and
 * variants. Subscribe / query are out of scope for the publisher.</p>
 *
 * <p>Threading:</p>
 * <ul>
 *   <li>{@link #open()} is single-threaded (call from one thread once).</li>
 *   <li>{@link #publish(String, byte[])} is safe from any thread; frames
 *       serialise cleanly on the underlying transport lock.</li>
 *   <li>{@link #close()} is idempotent and safe from any thread.</li>
 * </ul>
 */
public final class ZenohSession implements AutoCloseable {

    private static final Logger LOG = System.getLogger(ZenohSession.class.getName());

    // ---- protocol constants ----------------------------------------------

    /** Zenoh wire protocol version 1.x uses this byte in the InitSyn/InitAck version field. */
    public static final int  WIRE_VERSION           = 0x09;

    /** Default lease we propose in OpenSyn (ms). */
    public static final long DEFAULT_LEASE_MS       = 10_000L;

    /** Default handshake read timeout (ms). */
    public static final int  DEFAULT_HANDSHAKE_MS   = 5_000;

    /** Default close-frame flush timeout (ms). */
    public static final int  DEFAULT_CLOSE_MS       = 1_500;

    /** Transport INIT extension id for QoS capability negotiation (zextunit!(0x1, false)). */
    public static final int  INIT_EXT_QOS_ID        = 0x01;

    /**
     * Maximum payload slice per {@link Fragment} transport message (60 KiB), leaving ample
     * headroom below {@link StreamFramer#MAX_FRAME_BYTES} (65,535 B) for Fragment headers
     * and extensions.
     */
    public static final int  MAX_FRAGMENT_PAYLOAD_BYTES = 60 * 1024;

    /** Safety cap on inbound fragment reassembly buffer (16 MiB). */
    public static final int  MAX_DEFRAG_BYTES           = 16 * 1024 * 1024;

    /**
     * System property toggle for transport INIT QoS negotiation. Defaults to {@code true};
     * set {@code -Dskylord.jzenoh.negotiateQos=false} for instant runtime rollback to
     * zero-extension InitSyn behaviour without rebuilding.
     */
    public static final String PROP_NEGOTIATE_QOS   = "skylord.jzenoh.negotiateQos";

    // ---- configuration ---------------------------------------------------

    private final Transport transport;
    private final ZenohId   localId;
    private final long      proposedLeaseMs;
    private final int       handshakeTimeoutMs;
    private final int       closeTimeoutMs;
    private final boolean   autoConnect;
    private final boolean   localRouting;
    private final boolean   negotiateQos;
    private final SessionAuthenticator authenticator;

    // ---- lifecycle state -------------------------------------------------

    private final AtomicReference<SessionState> state = new AtomicReference<>(SessionState.CREATED);
    private volatile ZenohId                    remoteId;
    private volatile long                       negotiatedLeaseMs;
    private volatile long                       remoteLeaseMs;
    private volatile boolean                    qosNegotiated;
    private volatile String                     lastCloseReason;
    private final java.util.concurrent.CopyOnWriteArrayList<Consumer<String>> closeListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Object                        outboundSeqLock = new Object();
    private final AtomicLong                    outboundSn   = new AtomicLong(0);
    private final java.io.ByteArrayOutputStream defragReliableBuf = new java.io.ByteArrayOutputStream();
    private long                                defragReliableExpectedSn = -1L;
    private final java.io.ByteArrayOutputStream defragBestEffortBuf = new java.io.ByteArrayOutputStream();
    private long                                defragBestEffortExpectedSn = -1L;
    private final AtomicLong                    lastSendNanos = new AtomicLong(0);
    private final AtomicLong                    lastRecvNanos = new AtomicLong(0);
    private final AtomicLong                    subscriberIdSeq = new AtomicLong(1);
    private final AtomicLong                    interestIdSeq   = new AtomicLong(1);
    private final AtomicLong                    tokenIdSeq      = new AtomicLong(1);
    private final java.util.concurrent.ConcurrentHashMap<Long, Subscription> subscriptions =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Long, DiscoveryListener> interests =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<Integer, String> remoteKeyExprs =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Callback invoked once per DECLARE record the router returns in
     * response to an INTEREST. The record's kind determines which
     * fields are populated:
     * <ul>
     *   <li>DECLARE_SUBSCRIBER → {@link Declare.Body#asDeclareSubscriber()}
     *       gives the subscriber id + declared KeyExpr</li>
     *   <li>UNDECLARE_SUBSCRIBER → fired for future-mode interests
     *       when a peer subscription goes away</li>
     *   <li>RAW → for DECLARE bodies we don't decode yet (queryable, token,
     *       keyexpr mappings). The raw bytes are on the Body.</li>
     * </ul>
     * {@code isFinal} is true iff this DECLARE carries the interest's
     * FINAL sentinel, meaning "current-state replay complete" (for
     * CURRENT / CURRENT_FUTURE modes).
     */
    @FunctionalInterface
    public interface DiscoveryListener {
        void onDeclare(Declare declare, boolean isFinal);
    }

    private final AtomicBoolean                 closed = new AtomicBoolean(false);
    private volatile ScheduledExecutorService   scheduler;
    private volatile ScheduledFuture<?>         keepAliveTask;
    private volatile ScheduledFuture<?>         leaseWatchdogTask;
    private volatile Thread                     readerThread;

    private ZenohSession(Builder b) {
        this.transport          = b.transport;
        this.localId            = b.localId != null ? b.localId : ZenohId.random();
        this.proposedLeaseMs    = b.leaseMs;
        this.handshakeTimeoutMs = b.handshakeTimeoutMs;
        this.closeTimeoutMs     = b.closeTimeoutMs;
        this.autoConnect        = b.autoConnect;
        this.localRouting       = b.localRouting;
        this.negotiateQos       = b.negotiateQos;
        this.authenticator      = b.authenticator;
    }

    public static Builder builder(Transport transport) {
        return new Builder(transport);
    }

    // ---- public read-only state -----------------------------------------

    public SessionState state()             { return state.get(); }
    public ZenohId      localId()           { return localId; }
    public ZenohId      remoteId()          { return remoteId; }
    public long         negotiatedLeaseMs() { return negotiatedLeaseMs; }
    public long         localLeaseMs()      { return proposedLeaseMs; }
    public long         remoteLeaseMs()     { return remoteLeaseMs; }
    public boolean      isQosNegotiated()   { return qosNegotiated; }
    public String       lastCloseReason()   { return lastCloseReason; }
    public Transport    transport()         { return transport; }

    /**
     * Outbound KEEP_ALIVE tick interval (ms), paced at 1/4 of the smaller of
     * {@code localLeaseMs} (what we promised the router in OpenSyn) and
     * {@code remoteLeaseMs} (what the router advertised in OpenAck).
     */
    public long keepAliveIntervalMs() {
        long local = Math.max(100L, proposedLeaseMs);
        long remote = remoteLeaseMs > 0 ? remoteLeaseMs : local;
        long minLease = Math.max(100L, Math.min(local, remote));
        return Math.max(50L, minLease / 4);
    }

    /**
     * Effective inbound watchdog lease timeout (ms): honors the larger of
     * {@code localLeaseMs} and {@code remoteLeaseMs} plus a 50% grace margin
     * so transient network jitter does not prematurely kill the session.
     */
    public long effectiveWatchdogLeaseMs() {
        long local = Math.max(1_000L, proposedLeaseMs);
        long remote = remoteLeaseMs > 0 ? remoteLeaseMs : local;
        long baseMs = Math.max(local, remote);
        return baseMs + Math.max(250L, baseMs / 2);
    }

    /**
     * Register a callback invoked when the session transitions to CLOSED.
     * If the session is already closed, the listener is invoked immediately.
     */
    public void onClose(Consumer<String> listener) {
        Objects.requireNonNull(listener, "listener");
        closeListeners.add(listener);
        if (state.get() == SessionState.CLOSED) {
            try {
                listener.accept(lastCloseReason);
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ---- lifecycle --------------------------------------------------------

    /**
     * Perform the four-message handshake and enter {@link SessionState#OPEN}.
     * Blocks up to {@link Builder#handshakeTimeoutMs(int)} per receive step.
     *
     * @throws SessionException on any handshake failure, protocol violation,
     *                          or timeout; the session is placed in
     *                          {@link SessionState#CLOSED} before rethrow.
     */
    public void open() throws SessionException {
        if (!state.compareAndSet(SessionState.CREATED, SessionState.CONNECTING)) {
            throw new SessionException("open() may only be called once, state=" + state.get());
        }
        try {
            if (autoConnect && !transport.isOpen()) {
                transport.connect();
            } else if (!transport.isOpen()) {
                throw new SessionException(
                        "transport not connected; call transport.connect() first "
                                + "or use Builder.autoConnect(true)");
            }
            state.set(SessionState.OPENING);

            // 1. Client -> Server: InitSyn (with optional ext::QoS 0x01 before Auth 0x03)
            java.util.List<Extension> initExts = new java.util.ArrayList<>(2);
            if (negotiateQos) {
                initExts.add(Extension.unit(INIT_EXT_QOS_ID, false));
            }
            if (authenticator != null) {
                initExts.addAll(authenticator.initSynExtensions());
            }
            Init.InitSyn initSyn = new Init.InitSyn(
                    WIRE_VERSION,
                    io.mdudel.zenoh.purejava.wire.WhatAmI.CLIENT,
                    localId,
                    initExts);
            sendRaw(initSyn.encode());

            // 2. Server -> Client: InitAck
            byte[] initAckBytes = receiveExpectedFrame("InitAck");
            Init.InitAck initAck;
            try {
                initAck = Init.InitAck.decode(initAckBytes);
            } catch (RuntimeException e) {
                throw new SessionException("failed to decode InitAck: " + e.getMessage(), e);
            }
            this.remoteId = initAck.zid();
            boolean ackHasQos = false;
            if (negotiateQos) {
                for (Extension ext : initAck.extensions()) {
                    if (ext.id() == INIT_EXT_QOS_ID) {
                        if (ext.encoding() == Extension.Encoding.UNIT
                                || (ext.encoding() == Extension.Encoding.Z64 && ext.asZ64() != 0L)) {
                            ackHasQos = true;
                            break;
                        }
                    }
                }
            }
            this.qosNegotiated = ackHasQos;
            if (authenticator != null) authenticator.receiveInitAck(initAck.extensions());

            // 3. Client -> Server: OpenSyn (echo cookie)
            Open.OpenSyn openSyn = new Open.OpenSyn(
                    proposedLeaseMs,
                    /* initialSn = */ 0L,
                    initAck.cookie(),
                    authenticator == null ? java.util.List.of() : authenticator.openSynExtensions());
            sendRaw(openSyn.encode());

            // 4. Server -> Client: OpenAck
            byte[] openAckBytes = receiveExpectedFrame("OpenAck");
            Open.OpenAck openAck;
            try {
                openAck = Open.OpenAck.decode(openAckBytes);
            } catch (RuntimeException e) {
                throw new SessionException("failed to decode OpenAck: " + e.getMessage(), e);
            }
            this.negotiatedLeaseMs = openAck.leaseMillis();
            this.remoteLeaseMs = openAck.leaseMillis();
            if (authenticator != null) authenticator.receiveOpenAck(openAck.extensions());

            // Enter OPEN and spin up the periodic tasks + reader thread.
            state.set(SessionState.OPEN);
            LOG.log(Level.DEBUG, () ->
                    "session OPEN, remote=" + remoteId + " lease=" + negotiatedLeaseMs + "ms");
            long nowNs = System.nanoTime();
            lastSendNanos.set(nowNs);
            lastRecvNanos.set(nowNs);
            startBackgroundTasks();
        } catch (SessionException se) {
            forceClosed();
            throw se;
        } catch (TransportException | InterruptedException e) {
            forceClosed();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new SessionException("handshake failure: " + e.getMessage(), e);
        }
    }

    /**
     * Publish a payload under a key expression. Wraps the payload in
     * PUT &rarr; PUSH &rarr; FRAME and hands to the transport.
     */
    public void publish(String keyExpr, byte[] payload) throws SessionException {
        publish(keyExpr, payload, Encoding.EMPTY);
    }

    /** Publish with an explicit encoding. */
    public void publish(String keyExpr, byte[] payload, Encoding encoding) throws SessionException {
        publish(keyExpr, payload, encoding, /*qos=*/null, /*ts=*/null, /*nodeId=*/0L);
    }

    /**
     * Publish with explicit encoding plus optional network extensions
     * (QoS, Timestamp, NodeId).
     *
     * <p>Each of the three extension arguments is opt-in and skipped
     * when at its default value, keeping the wire output byte-identical
     * to {@link #publish(String, byte[], Encoding)} for callers that do
     * not opt in:</p>
     * <ul>
     *   <li>{@code qos == null} or {@link Qos#DEFAULT} - no QoS extension emitted.</li>
     *   <li>{@code ts == null} - no Timestamp extension emitted.</li>
     *   <li>{@code nodeId == 0} - no NodeId extension emitted.</li>
     * </ul>
     *
     * <p>{@code localRouting} still fires the same way it does on the
     * simpler overloads.</p>
     *
     * @param keyExpr  target key expression
     * @param payload  message payload (defensively copied by {@link Put})
     * @param encoding payload encoding tag
     * @param qos      QoS descriptor, or {@code null} / {@link Qos#DEFAULT} to omit
     * @param ts       source timestamp, or {@code null} to omit
     * @param nodeId   origin routing id (u32 range), or {@code 0} to omit
     */
    public void publish(String keyExpr, byte[] payload, Encoding encoding,
                        Qos qos, Timestamp ts, long nodeId) throws SessionException {
        if (state.get() != SessionState.OPEN) {
            throw new SessionException("publish requires state=OPEN, current=" + state.get());
        }
        Objects.requireNonNull(keyExpr,  "keyExpr");
        Objects.requireNonNull(payload,  "payload");
        Objects.requireNonNull(encoding, "encoding");
        Qos effectiveQos = (!qosNegotiated && qos != null && !qos.isDefault()) ? Qos.DEFAULT : qos;
        Put put = new Put(null, encoding, java.util.List.of(), payload);
        Push push = Push.ofPut(keyExpr, put, effectiveQos, ts, nodeId);
        sendNetworkMessage(push.encode(), /* reliable = */ true);
        if (localRouting) {
            routeLocalPublication(keyExpr, payload, encoding);
        }
    }

    /** Publish a UTF-8 string with the standard string-encoding tag. */
    public void publishString(String keyExpr, String payload) throws SessionException {
        publish(keyExpr, payload.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Encoding.of(Encoding.ID_ZENOH_STRING));
    }

    /** Publish a JSON string with the application/json encoding tag. */
    public void publishJson(String keyExpr, String json) throws SessionException {
        publish(keyExpr, json.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                Encoding.of(Encoding.ID_APPLICATION_JSON));
    }

    // ---- subscribe --------------------------------------------------------

    /**
     * Declare a subscription against the router for the given key
     * expression (may contain wildcards; see {@link KeyExpr}).
     * Sends a DECLARE + DeclareSubscriber to the router and returns a
     * {@link Subscription} handle backed by a blocking queue.
     *
     * <p>Repeated calls with equal KeyExprs are treated as distinct
     * subscriptions &mdash; each gets its own id, its own DECLARE, and
     * its own inbox. A single inbound message that matches N of them
     * will be delivered to all N.</p>
     */
    public Subscription declareSubscriber(KeyExpr keyExpr) throws SessionException {
        Objects.requireNonNull(keyExpr, "keyExpr");
        if (state.get() != SessionState.OPEN) {
            throw new SessionException("declareSubscriber requires state=OPEN, current=" + state.get());
        }
        long id = subscriberIdSeq.getAndIncrement();
        Subscription sub = new Subscription(id, keyExpr, this);
        // Register BEFORE emitting the DECLARE so a fast reply from the router
        // (or, more likely, an already-in-flight PUSH) has somewhere to land.
        subscriptions.put(id, sub);
        try {
            Declare declare = Declare.ofDeclareSubscriber(
                    DeclareSubscriber.ofKeyExpr(id, keyExpr.value()));
            sendNetworkMessage(declare.encode(), /* reliable = */ true);
            return sub;
        } catch (SessionException se) {
            subscriptions.remove(id);
            throw se;
        }
    }

    /**
     * Sugar for {@link #declareSubscriber(KeyExpr)} taking a string.
     */
    public Subscription declareSubscriber(String keyExpr) throws SessionException {
        return declareSubscriber(KeyExpr.of(keyExpr));
    }

    // ---- liveliness tokens (ADR 1040) -------------------------------------

    /**
     * Declare a pure-Java Zenoh liveliness token on {@code keyExpr} (e.g.
     * {@code <anchor>/presence/<uas-id>}). Returns the session-local token id
     * that can later be passed to {@link #undeclareToken(long)}; if the session
     * closes first, the router automatically withdraws the token on our behalf.
     */
    public long declareToken(String keyExpr) throws SessionException {
        KeyExpr validated = KeyExpr.of(Objects.requireNonNull(keyExpr, "keyExpr"));
        if (state.get() != SessionState.OPEN) {
            throw new SessionException("declareToken requires state=OPEN, current=" + state.get());
        }
        long id = tokenIdSeq.getAndIncrement();
        Declare declare = Declare.ofDeclareToken(
                io.mdudel.zenoh.purejava.wire.messages.DeclareToken.ofKeyExpr(id, validated.value()));
        sendNetworkMessage(declare.encode(), /* reliable = */ true);
        return id;
    }

    /**
     * Withdraw a previously declared liveliness token. Safe no-op if the
     * session has already transitioned out of {@link SessionState#OPEN}.
     */
    public void undeclareToken(long tokenId) throws SessionException {
        if (tokenId <= 0 || state.get() != SessionState.OPEN) {
            return;
        }
        Declare declare = Declare.ofUndeclareToken(
                io.mdudel.zenoh.purejava.wire.messages.UndeclareToken.of(tokenId));
        sendNetworkMessage(declare.encode(), /* reliable = */ true);
    }

    // ---- topic discovery via INTEREST -------------------------------------

    /**
     * Send an INTEREST message asking the router to notify us of DECLARE
     * records matching the given key expression. Returns the interest id;
     * pass it to {@link #finalInterest(long)} later to stop receiving
     * updates (only meaningful for Future / CurrentFuture modes).
     *
     * <p>The {@code listener} is called on the session reader thread for
     * every DECLARE the router sends carrying this interest's id, in the
     * order they arrive. Keep it fast — slow callbacks block session
     * inbound processing.</p>
     *
     * @param mode     Interest lifecycle mode
     * @param options  OR of {@code Interest.OPT_KEYEXPRS / SUBSCRIBERS /
     *                 QUERYABLES / TOKENS} bits
     * @param keyExpr  restrict to this KE, or {@code null} to interest in all
     * @param listener callback for each matching DECLARE
     * @return the interest id (use with {@link #finalInterest(long)})
     */
    public long declareInterest(Interest.Mode mode, int options, String keyExpr,
                                DiscoveryListener listener) throws SessionException {
        Objects.requireNonNull(mode,     "mode");
        Objects.requireNonNull(listener, "listener");
        if (state.get() != SessionState.OPEN) {
            throw new SessionException("declareInterest requires state=OPEN, current=" + state.get());
        }
        long id = interestIdSeq.getAndIncrement();
        interests.put(id, listener);
        try {
            Interest interest = new Interest(id, mode, options, 0, keyExpr, java.util.List.of());
            sendNetworkMessage(interest.encode(), /* reliable = */ true);
            return id;
        } catch (SessionException se) {
            interests.remove(id);
            throw se;
        }
    }

    /** Terminate a running Future / CurrentFuture interest. */
    public void finalInterest(long interestId) throws SessionException {
        if (interests.remove(interestId) == null) return;
        if (state.get() != SessionState.OPEN || !transport.isOpen()) return;
        Interest fin = Interest.finalOf(interestId);
        sendNetworkMessage(fin.encode(), /* reliable = */ true);
    }

    /**
     * Called by {@link Subscription#close()} to send the matching
     * UndeclareSubscriber and unregister. Best-effort; failures on the
     * transport are logged and swallowed since the subscription is
     * being torn down anyway.
     */
    void undeclareSubscriberInternal(Subscription sub) {
        if (subscriptions.remove(sub.id()) == null) return;   // already gone
        if (state.get() != SessionState.OPEN || !transport.isOpen()) return;
        try {
            Declare declare = Declare.ofUndeclareSubscriber(UndeclareSubscriber.of(sub.id()));
            sendNetworkMessage(declare.encode(), /* reliable = */ true);
        } catch (SessionException se) {
            LOG.log(Level.DEBUG, () -> "UndeclareSubscriber send failed: " + se.getMessage());
        }
    }

    /**
     * Transmit an encoded network message ({@link Push}, {@link Declare}, {@link Interest})
     * with strictly ordered sequence numbers. Messages that fit inside a single
     * {@link StreamFramer#MAX_FRAME_BYTES} batch go out as a {@link Frame}; larger messages
     * (such as &gt; 64 KiB STANAG 4609 IDR keyframes) are split across sequential
     * {@link Fragment} ({@code 0x06}) transport batches under {@link #outboundSeqLock} so
     * no unrelated frame can interleave mid-sequence.
     */
    private void sendNetworkMessage(byte[] networkMessageBytes, boolean reliable) throws SessionException {
        synchronized (outboundSeqLock) {
            if (networkMessageBytes.length + 16 <= StreamFramer.MAX_FRAME_BYTES) {
                long sn = outboundSn.getAndIncrement();
                byte[] frameBytes = new Frame(sn, reliable, java.util.List.of(), networkMessageBytes).encode();
                if (frameBytes.length <= StreamFramer.MAX_FRAME_BYTES) {
                    sendRaw(frameBytes);
                    return;
                }
            }
            int total = networkMessageBytes.length;
            int offset = 0;
            boolean first = true;
            while (offset < total) {
                int chunkLen = Math.min(MAX_FRAGMENT_PAYLOAD_BYTES, total - offset);
                boolean more = (offset + chunkLen) < total;
                long sn = outboundSn.getAndIncrement();
                byte[] slice = java.util.Arrays.copyOfRange(networkMessageBytes, offset, offset + chunkLen);
                java.util.List<Extension> exts = first
                        ? java.util.List.of(Extension.unit(Fragment.EXT_FIRST_ID, false))
                        : java.util.List.of();
                Fragment frag = new Fragment(sn, reliable, more, exts, slice);
                sendRaw(frag.encode());
                offset += chunkLen;
                first = false;
            }
        }
    }

    @Override public void close() {
        closeWithReason("closed by caller", true);
    }

    private void closeWithReason(String reason, boolean sendCloseFrame) {
        if (!closed.compareAndSet(false, true)) return;
        if (this.lastCloseReason == null) {
            this.lastCloseReason = reason;
        }
        SessionState prev = state.getAndSet(SessionState.CLOSING);
        try {
            if (sendCloseFrame && prev == SessionState.OPEN && transport.isOpen()) {
                // Best-effort CLOSE frame; timeout hard so a stuck peer does not hang shutdown.
                try {
                    sendRaw(Close.sessionGeneric().encode());
                } catch (SessionException ignored) { /* transport may already be down */ }
            }
        } finally {
            state.set(SessionState.CLOSED);
            closeAllSubscriptions();
            transport.close();
            cancelBackgroundTasks();
            notifyCloseListeners();
        }
    }

    private void closeAllSubscriptions() {
        for (Subscription sub : subscriptions.values()) {
            try {
                sub.close();
            } catch (RuntimeException ignored) {
            }
        }
        subscriptions.clear();
    }

    private void notifyCloseListeners() {
        String reason = this.lastCloseReason;
        for (Consumer<String> listener : closeListeners) {
            try {
                listener.accept(reason);
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ---- internals -------------------------------------------------------

    private void sendRaw(byte[] bytes) throws SessionException {
        try {
            transport.send(bytes);
            lastSendNanos.set(System.nanoTime());
        } catch (TransportException e) {
            throw new SessionException(
                    "transport send failed: " + e.getMessage(), e);
        }
    }

    private byte[] receiveExpectedFrame(String what)
            throws SessionException, TransportException, InterruptedException {
        byte[] bytes = transport.receive(handshakeTimeoutMs, TimeUnit.MILLISECONDS);
        if (bytes == null) {
            throw new SessionException(
                    what + " not received within " + handshakeTimeoutMs + "ms");
        }
        lastRecvNanos.set(System.nanoTime());
        return bytes;
    }

    private volatile Thread schedulerThread;

    private void startBackgroundTasks() {
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "zenoh-session-" + Integer.toHexString(System.identityHashCode(this)));
            t.setDaemon(true);
            this.schedulerThread = t;
            return t;
        };
        // Reader thread pulls inbound frames and dispatches session-level messages.
        Thread rt = new Thread(this::readerLoop,
                "zenoh-session-reader-" + Integer.toHexString(System.identityHashCode(this)));
        rt.setDaemon(true);
        this.readerThread = rt;
        rt.start();

        // Scheduler for KEEP_ALIVE + lease watchdog.
        ScheduledExecutorService s = Executors.newSingleThreadScheduledExecutor(tf);
        this.scheduler = s;
        long tickMs = keepAliveIntervalMs();
        this.keepAliveTask = s.scheduleAtFixedRate(
                this::maybeSendKeepAlive, tickMs, tickMs, TimeUnit.MILLISECONDS);
        // Watchdog ticks at the same interval for prompt detection.
        this.leaseWatchdogTask = s.scheduleAtFixedRate(
                this::checkLeaseExpiry, tickMs, tickMs, TimeUnit.MILLISECONDS);
    }

    private void cancelBackgroundTasks() {
        ScheduledFuture<?> k = keepAliveTask;
        if (k != null) k.cancel(false);
        ScheduledFuture<?> w = leaseWatchdogTask;
        if (w != null) w.cancel(false);
        ScheduledExecutorService s = scheduler;
        if (s != null) {
            if (Thread.currentThread() == schedulerThread) {
                s.shutdown();
            } else {
                s.shutdownNow();
                try { s.awaitTermination(closeTimeoutMs, TimeUnit.MILLISECONDS); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
        }
        Thread rt = readerThread;
        if (rt != null && rt != Thread.currentThread()) {
            try { rt.join(closeTimeoutMs); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
    }

    private void maybeSendKeepAlive() {
        if (state.get() != SessionState.OPEN) return;
        long tickMs = keepAliveIntervalMs();
        long silenceNs = System.nanoTime() - lastSendNanos.get();
        // Use 80% of tickMs as the silence threshold so scheduleAtFixedRate
        // combined with socket write latency never skips every second tick.
        long thresholdNs = TimeUnit.MILLISECONDS.toNanos(Math.max(1L, (tickMs * 4) / 5));
        if (silenceNs < thresholdNs) return;
        try {
            // KEEP_ALIVE goes on the wire as itself, NOT wrapped in FRAME.
            // In Zenoh 1.x transport, KEEP_ALIVE is a standalone transport message
            // sharing the same length-prefixed batching envelope as any other.
            sendRaw(KeepAlive.EMPTY.encode());
        } catch (SessionException e) {
            String reason = "KEEP_ALIVE send failed: " + e.getMessage();
            LOG.log(Level.WARNING, reason);
            closeWithReason(reason, false);
        }
    }

    private void checkLeaseExpiry() {
        if (state.get() != SessionState.OPEN) return;
        long silenceNs = System.nanoTime() - lastRecvNanos.get();
        long watchdogMs = effectiveWatchdogLeaseMs();
        long leaseNs = TimeUnit.MILLISECONDS.toNanos(watchdogMs);
        if (silenceNs > leaseNs) {
            String reason = "lease expired: no inbound traffic in " + (silenceNs / 1_000_000)
                    + "ms > " + watchdogMs + "ms (localLease=" + proposedLeaseMs
                    + "ms, remoteLease=" + remoteLeaseMs + "ms)";
            LOG.log(Level.WARNING, reason);
            closeWithReason(reason, true);
        }
    }

    private void readerLoop() {
        try {
            while (state.get() == SessionState.OPEN) {
                byte[] batch;
                try {
                    batch = transport.receive(100, TimeUnit.MILLISECONDS);
                } catch (TransportException te) {
                    String reason = "reader: transport error: " + te.getMessage();
                    LOG.log(Level.WARNING, reason);
                    closeWithReason(reason, false);
                    return;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (batch == null) {
                    if (!transport.isOpen()) {
                        String reason = "transport closed by peer (EOF)";
                        LOG.log(Level.DEBUG, reason);
                        closeWithReason(reason, false);
                        return;
                    }
                    continue;
                }
                lastRecvNanos.set(System.nanoTime());
                dispatch(batch);
            }
        } catch (RuntimeException re) {
            String reason = "reader crashed: " + re;
            LOG.log(Level.WARNING, reason);
            closeWithReason(reason, false);
        }
    }

    private void dispatch(byte[] batch) {
        if (batch.length == 0) return;
        int id = batch[0] & 0x1F;
        switch (id) {
            case KeepAlive.ID -> {
                // Server keep-alive; nothing to do beyond bumping lastRecv (already done).
            }
            case Close.ID -> {
                String closeDetail = "peer sent CLOSE";
                try {
                    Close c = Close.decode(batch);
                    closeDetail = "peer sent " + c;
                } catch (RuntimeException ignored) {
                }
                LOG.log(Level.WARNING, closeDetail);
                closeWithReason(closeDetail, false);
            }
            case Frame.ID -> handleInboundFrame(batch);
            case Fragment.ID -> handleInboundFragment(batch);
            default -> LOG.log(Level.DEBUG, () ->
                    "reader: unknown message id 0x" + Integer.toHexString(id));
        }
    }

    /**
     * Decode an inbound FRAME. Its payload is a concatenation of
     * network messages (typically PUSH for subscriber-side traffic).
     */
    private void handleInboundFrame(byte[] batch) {
        RBuf frame;
        try {
            frame = new RBuf(batch);
            int header = frame.u8();
            if ((header & 0x1F) != Frame.ID) throw new IllegalArgumentException("not a FRAME");
            frame.varInt(); // sequence number
            if ((header & Frame.FLAG_Z) != 0) Extension.readAll(frame);
        } catch (RuntimeException e) {
            LOG.log(Level.DEBUG, () -> "reader: FRAME decode failed: " + e.getMessage());
            return;
        }
        dispatchNetworkMessages(frame);
    }

    /**
     * Reassemble sequential inbound {@link Fragment} ({@code 0x06}) transport batches
     * on the reliable or best-effort channel and dispatch once the final slice ({@code M=0}) arrives.
     */
    private void handleInboundFragment(byte[] batch) {
        Fragment frag;
        try {
            frag = Fragment.decode(batch);
        } catch (RuntimeException e) {
            LOG.log(Level.DEBUG, () -> "reader: FRAGMENT decode failed: " + e.getMessage());
            return;
        }
        java.io.ByteArrayOutputStream buf = frag.reliable() ? defragReliableBuf : defragBestEffortBuf;
        long expectedSn = frag.reliable() ? defragReliableExpectedSn : defragBestEffortExpectedSn;

        if (frag.hasDropMarker()) {
            buf.reset();
            setDefragExpectedSn(frag.reliable(), -1L);
            return;
        }
        if (frag.hasFirstMarker()) {
            buf.reset();
            expectedSn = frag.sn();
        } else if (buf.size() == 0) {
            expectedSn = frag.sn();
        } else if (frag.sn() != expectedSn) {
            LOG.log(Level.WARNING, "reader: FRAGMENT sn mismatch (expected {0}, got {1}); dropping partial message",
                    expectedSn, frag.sn());
            buf.reset();
            setDefragExpectedSn(frag.reliable(), -1L);
            return;
        }

        byte[] slice = frag.payload();
        if (buf.size() + slice.length > MAX_DEFRAG_BYTES) {
            LOG.log(Level.WARNING, "reader: FRAGMENT exceeds MAX_DEFRAG_BYTES ({0}); dropping", MAX_DEFRAG_BYTES);
            buf.reset();
            setDefragExpectedSn(frag.reliable(), -1L);
            return;
        }
        buf.write(slice, 0, slice.length);

        if (frag.more()) {
            setDefragExpectedSn(frag.reliable(), frag.sn() + 1L);
        } else {
            byte[] fullNetMsg = buf.toByteArray();
            buf.reset();
            setDefragExpectedSn(frag.reliable(), -1L);
            dispatchNetworkMessages(new RBuf(fullNetMsg));
        }
    }

    private void setDefragExpectedSn(boolean reliable, long nextSn) {
        if (reliable) {
            defragReliableExpectedSn = nextSn;
        } else {
            defragBestEffortExpectedSn = nextSn;
        }
    }

    private void dispatchNetworkMessages(RBuf frame) {
        while (frame.hasMore()) {
            int before = frame.position();
            int msgId = frame.peekU8() & 0x1F;
            try {
                switch (msgId) {
                    case Push.ID    -> deliverPush(Push.decode(frame));
                    case Declare.ID -> handleDeclare(Declare.decode(frame));
                    default -> {
                        LOG.log(Level.WARNING, "reader: unsupported network message id 0x{0}; remaining frame dropped",
                                Integer.toHexString(msgId));
                        return;
                    }
                }
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "reader: network message decode failed at frame offset {0}: {1}", before, e.getMessage());
                return;
            }
            if (frame.position() <= before) {
                LOG.log(Level.WARNING, "reader: decoder made no progress at frame offset {0}", before);
                return;
            }
        }
    }

    private void tryDeliverPush(byte[] payload) {
        Push push;
        try { push = Push.decode(payload); }
        catch (RuntimeException e) {
            LOG.log(Level.DEBUG, () -> "reader: PUSH decode failed: " + e.getMessage());
            return;
        }
        deliverPush(push);
    }

    private void tryDeliverDeclare(byte[] payload) {
        Declare declare;
        try { declare = Declare.decode(payload); }
        catch (RuntimeException e) {
            LOG.log(Level.DEBUG, () -> "reader: DECLARE decode failed: " + e.getMessage());
            return;
        }
        handleDeclare(declare);
    }

    private void handleDeclare(Declare declare) {
        if (declare.body().kind() == Declare.Body.BodyKind.DECLARE_KEY_EXPR) {
            DeclareKeyExpr mapping = declare.body().asDeclareKeyExpr();
            String key = resolveRemoteKey(mapping.keyScope(), mapping.keySuffix());
            if (key == null) {
                LOG.log(Level.WARNING, "reader: cannot resolve DeclareKeyExpr id={0}, scope={1}", mapping.id(), mapping.keyScope());
            } else {
                remoteKeyExprs.put((int) mapping.id(), key);
                LOG.log(Level.DEBUG, "reader: remote key mapping {0} -> {1}", mapping.id(), key);
            }
        } else if (declare.body().kind() == Declare.Body.BodyKind.UNDECLARE_KEY_EXPR) {
            UndeclareKeyExpr mapping = declare.body().asUndeclareKeyExpr();
            remoteKeyExprs.remove((int) mapping.id());
        }

        Long interestId = declare.interestId();
        if (interestId == null) {
            // Server-driven DECLARE not associated with any of our interests
            // (e.g. gossip from the router about upstream declarations). Log
            // and drop; a real discovery use case would want to route these
            // to a wildcard listener but MVP scope is interest-id-matched only.
            LOG.log(Level.TRACE, () ->
                    "reader: DECLARE with no interest_id; dropped (" + declare.body().kind() + ")");
            return;
        }
        DiscoveryListener listener = interests.get(interestId);
        if (listener == null) {
            LOG.log(Level.TRACE, () ->
                    "reader: DECLARE for unknown interest_id " + interestId + "; dropped");
            return;
        }
        // The FINAL sentinel is a DeclareBody whose sub-id is D_FINAL (0x1A).
        // Decoded as BodyKind.DECLARE_FINAL (with RAW fallback if hand-constructed).
        boolean isFinal = declare.body().kind() == Declare.Body.BodyKind.DECLARE_FINAL
                || (declare.body().kind() == Declare.Body.BodyKind.RAW
                    && declare.body().rawBytes() != null
                    && declare.body().rawBytes().length >= 1
                    && (declare.body().rawBytes()[0] & 0x1F) == DeclareFinal.ID);
        try { listener.onDeclare(declare, isFinal); }
        catch (RuntimeException re) {
            LOG.log(Level.DEBUG, () ->
                    "reader: DiscoveryListener threw: " + re.getMessage());
        }
        // Auto-cleanup: after FINAL for a CURRENT-only interest, the router
        // won't send more. Remove from the map so we don't leak.
        // (CurrentFuture callers should call finalInterest() explicitly.)
        // We can't tell the mode from here, so we leave cleanup to the caller.
    }

    /** Turn one inbound PUSH into a {@link Sample} and route to matching subscriptions. */
    private void deliverPush(Push push) {
        String key = resolveRemoteKey(push.keyScope(), push.keySuffix());
        if (key == null || key.isEmpty()) {
            LOG.log(Level.WARNING, "reader: PUSH uses unknown remote key mapping scope={0}; sample dropped", push.keyScope());
            return;
        }
        // Body is a PushBody -- for now we only decode Put (id 0x01).
        byte[] body = push.body();
        if (body.length == 0 || (body[0] & 0x1F) != Put.ID) {
            LOG.log(Level.TRACE, () -> "reader: PUSH body is not PUT; dropped");
            return;
        }
        Put put;
        try { put = Put.decode(body); }
        catch (RuntimeException e) {
            LOG.log(Level.DEBUG, () -> "reader: PUT decode failed: " + e.getMessage());
            return;
        }
        Timestamp ts = put.timestamp();
        if (ts == null && !push.extensions().isEmpty()) {
            try { ts = PushExts.extractTimestamp(push.extensions()); }
            catch (RuntimeException e) {
                LOG.log(Level.DEBUG, () -> "reader: PUSH Timestamp ext decode failed: " + e.getMessage());
            }
        }
        TimestampStack tsStack = null;
        if (!push.extensions().isEmpty()) {
            try { tsStack = PushExts.extractTimestampStack(push.extensions()); }
            catch (RuntimeException e) {
                LOG.log(Level.DEBUG, () -> "reader: PUSH TimestampStack ext decode failed: " + e.getMessage());
            }
        }
        Sample sample = new Sample(
                key, put.payload(), put.encoding(),
                ts, /* sourceId */ null,
                System.nanoTime(), tsStack);
        int matched = 0;
        for (Subscription sub : subscriptions.values()) {
            if (sub.keyExpr().matches(key)) {
                sub.offer(sample);
                matched++;
            }
        }
        int matchedFinal = matched;
        LOG.log(Level.TRACE, () ->
                "reader: PUSH key='" + key + "' routed to " + matchedFinal + " subscription(s)");
    }

    /**
     * Resolve a wire key expression, which Zenoh transmits as a
     * {@code (scope, suffix)} pair, into a full key string.
     *
     * <p>A scope of 0 means the suffix is the whole key. A nonzero scope
     * references a key-expression alias the peer interned earlier with a
     * DeclareKeyExpr, in which case the real key is that alias followed by
     * the suffix. Routers intern long keys routinely, so any code that
     * reads a key off an inbound DECLARE must go through here rather than
     * using the suffix directly.</p>
     *
     * @param scope  u16 key scope from the wire, 0 for "no alias"
     * @param suffix key suffix from the wire, may be null
     * @return the full key expression, or {@code null} if the scope names
     *         an alias this session has not seen a mapping for
     */
    public String resolveRemoteKey(int scope, String suffix) {
        String tail = suffix == null ? "" : suffix;
        if (scope == 0) return tail;
        String prefix = remoteKeyExprs.get(scope);
        return prefix == null ? null : prefix + tail;
    }

    /** Match a successful local publication against subscribers on this session. */
    private void routeLocalPublication(String key, byte[] payload, Encoding encoding) {
        Sample sample = Sample.bare(key, payload, encoding);
        for (Subscription sub : subscriptions.values()) {
            if (sub.keyExpr().matches(key)) sub.offer(sample);
        }
    }

    private void forceClosed() {
        state.set(SessionState.CLOSED);
        closeAllSubscriptions();
        transport.close();
        cancelBackgroundTasks();
    }

    // ---- Builder ---------------------------------------------------------

    public static final class Builder {
        private final Transport transport;
        private       ZenohId   localId;
        private       long      leaseMs             = DEFAULT_LEASE_MS;
        private       int       handshakeTimeoutMs  = DEFAULT_HANDSHAKE_MS;
        private       int       closeTimeoutMs      = DEFAULT_CLOSE_MS;
        private       boolean   autoConnect         = true;
        private       boolean   localRouting        = true;
        private       boolean   negotiateQos        = Boolean.parseBoolean(
                System.getProperty(PROP_NEGOTIATE_QOS, "true"));
        private       SessionAuthenticator authenticator;

        private Builder(Transport transport) {
            this.transport = Objects.requireNonNull(transport, "transport");
        }

        /** Explicit local ZenohId. Default is a fresh random 16-byte id. */
        public Builder localId(ZenohId id) {
            this.localId = Objects.requireNonNull(id, "id");
            return this;
        }

        /** Lease we propose to the router (ms). Default {@value #DEFAULT_LEASE_MS}. */
        public Builder leaseMs(long ms) {
            if (ms < 1_000) throw new IllegalArgumentException("lease must be >= 1000 ms");
            this.leaseMs = ms;
            return this;
        }

        /** Per-step handshake receive timeout (ms). Default {@value #DEFAULT_HANDSHAKE_MS}. */
        public Builder handshakeTimeoutMs(int ms) {
            if (ms < 1) throw new IllegalArgumentException("ms must be >= 1");
            this.handshakeTimeoutMs = ms;
            return this;
        }

        /** Deadline for CLOSE-frame flush + scheduler shutdown (ms). Default {@value #DEFAULT_CLOSE_MS}. */
        public Builder closeTimeoutMs(int ms) {
            if (ms < 0) throw new IllegalArgumentException("ms must be >= 0");
            this.closeTimeoutMs = ms;
            return this;
        }

        /** When true (default), {@link #open()} calls {@link Transport#connect()} first if needed. */
        public Builder autoConnect(boolean on) {
            this.autoConnect = on;
            return this;
        }

        /** Deliver publications to matching subscribers on this session. Enabled by default. */
        public Builder localRouting(boolean on) {
            this.localRouting = on;
            return this;
        }

        /** Negotiate transport ext::QoS (0x01) in InitSyn/InitAck. Enabled by default. */
        public Builder negotiateQos(boolean on) {
            this.negotiateQos = on;
            return this;
        }

        /** Optional Zenoh INIT/OPEN transport authentication. */
        public Builder authenticator(SessionAuthenticator value) {
            this.authenticator = value;
            return this;
        }

        public ZenohSession build() {
            return new ZenohSession(this);
        }
    }
}
