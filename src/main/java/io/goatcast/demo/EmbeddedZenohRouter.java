package io.goatcast.demo;

import io.mdudel.zenoh.purejava.session.ZenohSession;
import io.mdudel.zenoh.purejava.transport.PemLoader;
import io.mdudel.zenoh.purejava.transport.StreamFramer;
import io.mdudel.zenoh.purejava.wire.Extension;
import io.mdudel.zenoh.purejava.wire.RBuf;
import io.mdudel.zenoh.purejava.wire.WBuf;
import io.mdudel.zenoh.purejava.wire.WhatAmI;
import io.mdudel.zenoh.purejava.wire.ZenohId;
import io.mdudel.zenoh.purejava.wire.messages.Declare;
import io.mdudel.zenoh.purejava.wire.messages.DeclareToken;
import io.mdudel.zenoh.purejava.wire.messages.Fragment;
import io.mdudel.zenoh.purejava.wire.messages.Frame;
import io.mdudel.zenoh.purejava.wire.messages.Init;
import io.mdudel.zenoh.purejava.wire.messages.KeepAlive;
import io.mdudel.zenoh.purejava.wire.messages.Open;
import io.mdudel.zenoh.purejava.wire.messages.Push;
import io.mdudel.zenoh.purejava.wire.messages.Put;
import io.mdudel.zenoh.purejava.wire.messages.UndeclareToken;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Lightweight, 100% pure-Java Zenoh 1.x test router supporting both mutual TLS (mTLS)
 * and plain TCP.
 *
 * <p>Intended for local developer onboarding and automated JUnit testing when a full
 * production GOAT {@code zenohd} router is not running on the developer's workstation.
 * Completes the Zenoh 1.x {@code InitSyn/InitAck} + {@code OpenSyn/OpenAck} handshake,
 * tracks {@code DeclareToken}/{@code UndeclareToken} liveliness keys, and forwards both
 * single-batch {@code FRAME} ({@code 0x05}) and multi-part {@code FRAGMENT} ({@code 0x06})
 * messages across connected publishers and subscribers with per-peer sequence numbers.</p>
 */
public final class EmbeddedZenohRouter implements AutoCloseable {

    public record CapturedPut(String keyExpr, Put put) {}

    private static final class PeerConnection {
        final Socket socket;
        final OutputStream out;
        final AtomicLong nextReliableSn = new AtomicLong(0L);
        final AtomicLong nextBestEffortSn = new AtomicLong(0L);

        PeerConnection(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        void sendFrame(boolean reliable, byte[] networkPayload) throws IOException {
            long sn = reliable ? nextReliableSn.getAndIncrement() : nextBestEffortSn.getAndIncrement();
            Frame rebuilt = new Frame(sn, reliable, List.of(), networkPayload);
            byte[] encoded = rebuilt.encode();
            synchronized (out) {
                StreamFramer.writeFrame(out, encoded);
                out.flush();
            }
        }

        void sendFragment(boolean reliable, boolean more, boolean first, byte[] slicePayload) throws IOException {
            long sn = reliable ? nextReliableSn.getAndIncrement() : nextBestEffortSn.getAndIncrement();
            List<Extension> exts = first
                    ? List.of(Extension.unit(Fragment.EXT_FIRST_ID, false))
                    : List.of();
            Fragment rebuilt = new Fragment(sn, reliable, more, exts, slicePayload);
            byte[] encoded = rebuilt.encode();
            synchronized (out) {
                StreamFramer.writeFrame(out, encoded);
                out.flush();
            }
        }
    }

    private final ServerSocket serverSocket;
    private final int port;
    private final boolean tlsEnabled;
    private final CopyOnWriteArrayList<PeerConnection> peers = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<DeclareToken> declaredTokens = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<UndeclareToken> undeclaredTokens = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<CapturedPut> capturedPuts = new CopyOnWriteArrayList<>();
    private final AtomicLong routedFrames = new AtomicLong();
    private final AtomicLong routedFragments = new AtomicLong();
    private volatile boolean running = true;
    private volatile Consumer<String> logListener;

    private EmbeddedZenohRouter(ServerSocket serverSocket, boolean tlsEnabled) {
        this.serverSocket = serverSocket;
        this.port = serverSocket.getLocalPort();
        this.tlsEnabled = tlsEnabled;
        Thread acceptThread = new Thread(this::acceptLoop, "embedded-zenoh-router-" + port);
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    /** Starts a plain TCP Zenoh 1.x router on {@code bindHost:port} ({@code port = 0} for ephemeral). */
    public static EmbeddedZenohRouter startTcp(String bindHost, int port) throws IOException {
        ServerSocket ss = new ServerSocket(port, 16, InetAddress.getByName(bindHost));
        return new EmbeddedZenohRouter(ss, false);
    }

    /**
     * Starts a mutual-TLS (mTLS) Zenoh 1.x router requiring client certificate authentication
     * signed by {@code caCertPem}.
     */
    public static EmbeddedZenohRouter startMtls(
            String bindHost,
            int port,
            Path caCertPem,
            Path serverCertPem,
            Path serverKeyPem) throws IOException {
        try {
            List<X509Certificate> caCerts = PemLoader.readCertificates(caCertPem);
            List<X509Certificate> srvCerts = PemLoader.readCertificates(serverCertPem);
            PrivateKey srvKey = PemLoader.readPrivateKey(serverKeyPem);

            char[] pwd = "changeit".toCharArray();
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry("router", srvKey, pwd, srvCerts.toArray(new Certificate[0]));
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pwd);

            KeyStore ts = KeyStore.getInstance("PKCS12");
            ts.load(null, null);
            for (int i = 0; i < caCerts.size(); i++) {
                ts.setCertificateEntry("ca-" + i, caCerts.get(i));
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ts);

            SSLContext sslCtx = SSLContext.getInstance("TLSv1.3");
            sslCtx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), new SecureRandom());

            SSLServerSocket sss = (SSLServerSocket) sslCtx.getServerSocketFactory()
                    .createServerSocket(port, 16, InetAddress.getByName(bindHost));
            sss.setNeedClientAuth(true);
            sss.setEnabledProtocols(new String[]{"TLSv1.3", "TLSv1.2"});
            return new EmbeddedZenohRouter(sss, true);
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            throw new IOException("Failed to initialize mTLS Zenoh router: " + e.getMessage(), e);
        }
    }

    public int getPort() { return port; }
    public boolean isTlsEnabled() { return tlsEnabled; }
    public String getConnectEndpoint(String host) {
        return (tlsEnabled ? "tls/" : "tcp/") + host + ":" + port;
    }
    public List<DeclareToken> getDeclaredTokens() { return declaredTokens; }
    public List<UndeclareToken> getUndeclaredTokens() { return undeclaredTokens; }
    public List<CapturedPut> getCapturedPuts() { return capturedPuts; }
    public long getRoutedFrames() { return routedFrames.get(); }
    public long getRoutedFragments() { return routedFragments.get(); }
    public int getConnectedPeerCount() { return peers.size(); }
    public void setLogListener(Consumer<String> listener) { this.logListener = listener; }

    private void acceptLoop() {
        while (running && !serverSocket.isClosed()) {
            try {
                Socket sock = serverSocket.accept();
                Thread worker = new Thread(() -> handleClient(sock), "embedded-zenoh-peer-" + port);
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                break;
            }
        }
    }

    private void handleClient(Socket sock) {
        PeerConnection peer = null;
        try (Socket s = sock) {
            s.setTcpNoDelay(true);
            if (s instanceof SSLSocket ssl) {
                ssl.startHandshake();
            }
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            // 1. InitSyn -> InitAck
            byte[] initSyn = StreamFramer.readFrame(in);
            if (initSyn.length == 0 || (initSyn[0] & 0x1F) != Init.ID) {
                return;
            }
            StreamFramer.writeFrame(out, encodeInitAck());
            out.flush();

            // 2. OpenSyn -> OpenAck
            byte[] openSyn = StreamFramer.readFrame(in);
            if (openSyn.length == 0 || (openSyn[0] & 0x1F) != Open.ID) {
                return;
            }
            StreamFramer.writeFrame(out, encodeOpenAck(30_000L));
            out.flush();

            peer = new PeerConnection(s, out);
            peers.add(peer);
            emitLog("Peer connected (" + s.getRemoteSocketAddress() + "), active peers=" + peers.size());

            ByteArrayOutputStream defragBuf = new ByteArrayOutputStream();

            while (running && !s.isClosed()) {
                byte[] batch = StreamFramer.readFrame(in);
                if (batch.length == 0) continue;
                int msgId = batch[0] & 0x1F;
                if (msgId == KeepAlive.ID) {
                    synchronized (out) {
                        StreamFramer.writeFrame(out, KeepAlive.EMPTY.encode());
                        out.flush();
                    }
                    continue;
                }
                if (msgId == Frame.ID) {
                    Frame frame = Frame.decode(batch);
                    byte[] netPay = frame.payload();
                    inspectNetworkPayload(netPay);
                    if (netPay.length > 0 && (netPay[0] & 0x1F) == Push.ID) {
                        routedFrames.incrementAndGet();
                        for (PeerConnection dst : peers) {
                            if (dst != peer) {
                                try {
                                    dst.sendFrame(frame.reliable(), netPay);
                                } catch (IOException ignored) {}
                            }
                        }
                    }
                } else if (msgId == Fragment.ID) {
                    Fragment frag = Fragment.decode(batch);
                    routedFragments.incrementAndGet();
                    if (frag.hasFirstMarker() || defragBuf.size() == 0) {
                        defragBuf.reset();
                    }
                    defragBuf.write(frag.payload());
                    for (PeerConnection dst : peers) {
                        if (dst != peer) {
                            try {
                                dst.sendFragment(frag.reliable(), frag.more(), frag.hasFirstMarker(), frag.payload());
                            } catch (IOException ignored) {}
                        }
                    }
                    if (!frag.more()) {
                        byte[] fullPayload = defragBuf.toByteArray();
                        defragBuf.reset();
                        inspectNetworkPayload(fullPayload);
                    }
                }
            }
        } catch (EOFException ignored) {
        } catch (Exception e) {
            if (running) {
                emitLog("Peer disconnected: " + e.getMessage());
            }
        } finally {
            if (peer != null) {
                peers.remove(peer);
            }
        }
    }

    private void inspectNetworkPayload(byte[] payload) {
        try {
            RBuf cursor = new RBuf(payload);
            while (cursor.remaining() > 0) {
                int netHdr = cursor.peekU8();
                int netId = netHdr & 0x1F;
                if (netId == Declare.ID) {
                    Declare dec = Declare.decode(cursor);
                    if (dec.body().kind() == Declare.Body.BodyKind.DECLARE_TOKEN) {
                        declaredTokens.add(dec.body().asDeclareToken());
                    } else if (dec.body().kind() == Declare.Body.BodyKind.UNDECLARE_TOKEN) {
                        undeclaredTokens.add(dec.body().asUndeclareToken());
                    }
                } else if (netId == Push.ID) {
                    byte[] rest = cursor.bytes(cursor.remaining());
                    Push push = Push.decode(rest);
                    Put put = Put.decode(push.body());
                    // Bound captured history so long-running interactive demos do not grow heap unboundedly
                    if (capturedPuts.size() < 500) {
                        capturedPuts.add(new CapturedPut(push.keySuffix(), put));
                    }
                } else {
                    break;
                }
            }
        } catch (Exception ignored) {}
    }

    private static byte[] encodeInitAck() {
        ZenohId routerZid = ZenohId.random();
        WBuf w = new WBuf(32);
        w.u8(Init.ID | Init.FLAG_A);
        w.u8(ZenohSession.WIRE_VERSION);
        int lenWai = ((routerZid.encodedLenNibble() & 0x0F) << 4) | (WhatAmI.ROUTER.bits & 0x03);
        w.u8(lenWai);
        w.bytes(routerZid.bytes());
        w.lenBytes(new byte[]{9, 8, 7, 6});
        return w.toByteArray();
    }

    private static byte[] encodeOpenAck(long leaseMs) {
        WBuf w = new WBuf(16);
        w.u8(Open.ID | Open.FLAG_A);
        w.varInt(leaseMs);
        w.varInt(0L);
        return w.toByteArray();
    }

    private void emitLog(String msg) {
        Consumer<String> cb = this.logListener;
        if (cb != null) {
            try { cb.accept(msg); } catch (Exception ignored) {}
        }
    }

    @Override
    public void close() {
        running = false;
        try { serverSocket.close(); } catch (IOException ignored) {}
        for (PeerConnection p : peers) {
            try { p.socket.close(); } catch (IOException ignored) {}
        }
        peers.clear();
    }
}
