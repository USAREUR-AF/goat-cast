package io.goatcast.sdk.config;

import io.mdudel.zenoh.purejava.transport.TcpTransport;
import io.mdudel.zenoh.purejava.transport.TlsConfig;
import io.mdudel.zenoh.purejava.transport.TlsTransport;
import io.mdudel.zenoh.purejava.transport.Transport;
import io.mdudel.zenoh.purejava.transport.WsTransport;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Pure-Java Zenoh 1.x transport and mTLS connection configuration shared by
 * {@code GoatCastTransmitter} and {@code GoatCastReceiver}.
 *
 * <p>Supported endpoint schemes: {@code tls/host:port} (primary GOAT mTLS),
 * {@code wss/host:port}, {@code tcp/host:port}, and {@code ws/host:port}
 * (standard {@code scheme://host:port} URIs are also accepted).</p>
 */
public final class ZenohEndpointConfig {

    public static final String DEFAULT_ENDPOINT = "tls/127.0.0.1:7447";
    public static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 15_000;
    public static final long DEFAULT_LEASE_MS = 30_000L;
    public static final String DEFAULT_KEYSTORE_PASSWORD = "changeit";

    private final String endpoint;
    private final String rootCaCertPath;
    private final String clientCertPath;
    private final String clientKeyPath;
    private final char[] keyStorePassword;
    private final boolean verifyHostname;
    private final boolean trustServerCert;
    private final int handshakeTimeoutMs;
    private final long leaseMs;

    private ZenohEndpointConfig(Builder b) {
        this.endpoint = (b.endpoint != null && !b.endpoint.isBlank())
                ? b.endpoint.trim() : DEFAULT_ENDPOINT;
        this.rootCaCertPath = b.rootCaCertPath != null ? b.rootCaCertPath.trim() : "";
        this.clientCertPath = b.clientCertPath != null ? b.clientCertPath.trim() : "";
        this.clientKeyPath = b.clientKeyPath != null ? b.clientKeyPath.trim() : "";
        String pwd = b.keyStorePassword != null ? b.keyStorePassword : DEFAULT_KEYSTORE_PASSWORD;
        this.keyStorePassword = pwd.toCharArray();
        this.verifyHostname = b.verifyHostname;
        this.trustServerCert = b.trustServerCert;
        this.handshakeTimeoutMs = b.handshakeTimeoutMs > 0
                ? b.handshakeTimeoutMs : DEFAULT_HANDSHAKE_TIMEOUT_MS;
        this.leaseMs = b.leaseMs > 0 ? b.leaseMs : DEFAULT_LEASE_MS;
    }

    public static Builder builder() {
        return new Builder();
    }

    public String getEndpoint() { return endpoint; }
    public String getRootCaCertPath() { return rootCaCertPath; }
    public String getClientCertPath() { return clientCertPath; }
    public String getClientKeyPath() { return clientKeyPath; }
    public boolean isVerifyHostname() { return verifyHostname; }
    public boolean isTrustServerCert() { return trustServerCert; }
    public int getHandshakeTimeoutMs() { return handshakeTimeoutMs; }
    public long getLeaseMs() { return leaseMs; }

    /**
     * Instantiates the pure-Java Zenoh {@link Transport} ({@link TlsTransport},
     * {@link TcpTransport}, or {@link WsTransport}) configured by this object.
     */
    public Transport createTransport() throws IOException {
        String scheme;
        String host;
        int port;
        String path = "";
        if (endpoint.contains("://")) {
            URI uri = URI.create(endpoint);
            scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            host = uri.getHost();
            port = uri.getPort();
            path = uri.getRawPath() == null ? "" : uri.getRawPath();
        } else {
            int slash = endpoint.indexOf('/');
            if (slash <= 0) {
                throw new IOException("Endpoint must be scheme/host:port or scheme://host:port: " + endpoint);
            }
            scheme = endpoint.substring(0, slash).toLowerCase(Locale.ROOT);
            String hostPort = endpoint.substring(slash + 1);
            int pathSlash = hostPort.indexOf('/');
            if (pathSlash >= 0) {
                path = hostPort.substring(pathSlash);
                hostPort = hostPort.substring(0, pathSlash);
            }
            int colon = hostPort.lastIndexOf(':');
            if (colon <= 0 || colon == hostPort.length() - 1) {
                throw new IOException("Endpoint must contain host:port: " + endpoint);
            }
            host = hostPort.substring(0, colon);
            try {
                port = Integer.parseInt(hostPort.substring(colon + 1));
            } catch (NumberFormatException nfe) {
                throw new IOException("Invalid port in endpoint: " + endpoint, nfe);
            }
        }
        if (host == null || host.isEmpty()) {
            throw new IOException("Host missing from endpoint: " + endpoint);
        }
        if (port < 1 || port > 65535) {
            throw new IOException("Port out of range in endpoint: " + endpoint);
        }
        return switch (scheme) {
            case "tcp" -> new TcpTransport(host, port);
            case "tls" -> new TlsTransport(host, port, buildTlsConfig());
            case "ws" -> new WsTransport(URI.create("ws://" + host + ":" + port + path), null);
            case "wss" -> new WsTransport(URI.create("wss://" + host + ":" + port + path), buildTlsConfig());
            default -> throw new IOException(
                    "Unsupported endpoint scheme '" + scheme + "'; expected tls, wss, tcp, or ws");
        };
    }

    public TlsConfig buildTlsConfig() throws IOException {
        TlsConfig.Builder tb = TlsConfig.builder().verifyHostname(verifyHostname);
        if (trustServerCert) {
            tb.trustInsecure(true);
        } else if (!rootCaCertPath.isEmpty()) {
            Path p = requireReadable(rootCaCertPath, "rootCaCertPath");
            if (isPem(p)) {
                tb.trustStorePem(p);
            } else if (isPkcs12(p)) {
                tb.trustStore(p, keyStorePassword);
            } else {
                throw new IOException(
                        "rootCaCertPath must end in .pem/.crt/.cer or .p12/.pfx: " + rootCaCertPath);
            }
        } else {
            tb.trustSystem();
        }

        if (!clientCertPath.isEmpty() && !clientKeyPath.isEmpty()) {
            Path cert = requireReadable(clientCertPath, "clientCertPath");
            Path key = requireReadable(clientKeyPath, "clientKeyPath");
            if (isPem(cert) && isPem(key)) {
                tb.keyStorePem(cert, key);
            } else if (isPkcs12(cert) && cert.equals(key)) {
                tb.keyStore(cert, keyStorePassword, keyStorePassword);
            } else {
                throw new IOException(
                        "clientCertPath and clientKeyPath must be a PEM pair (.pem/.crt + .key) or identical PKCS12 path");
            }
        } else if (!clientCertPath.isEmpty() || !clientKeyPath.isEmpty()) {
            String singlePath = !clientCertPath.isEmpty() ? clientCertPath : clientKeyPath;
            Path p = requireReadable(singlePath, !clientCertPath.isEmpty() ? "clientCertPath" : "clientKeyPath");
            if (isPkcs12(p)) {
                tb.keyStore(p, keyStorePassword, keyStorePassword);
            } else {
                throw new IOException(
                        "PEM mTLS requires both clientCertPath and clientKeyPath; got only " + singlePath);
            }
        }
        return tb.build();
    }

    private static Path requireReadable(String pathStr, String argName) throws IOException {
        Path p = new File(pathStr).toPath();
        if (!Files.isReadable(p)) {
            throw new IOException(argName + " not readable: " + pathStr);
        }
        return p;
    }

    private static boolean isPem(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".pem") || n.endsWith(".crt") || n.endsWith(".cer") || n.endsWith(".key");
    }

    private static boolean isPkcs12(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        return n.endsWith(".p12") || n.endsWith(".pfx");
    }

    public static final class Builder {
        private String endpoint = DEFAULT_ENDPOINT;
        private String rootCaCertPath = "";
        private String clientCertPath = "";
        private String clientKeyPath = "";
        private String keyStorePassword = DEFAULT_KEYSTORE_PASSWORD;
        private boolean verifyHostname = false;
        private boolean trustServerCert = false;
        private int handshakeTimeoutMs = DEFAULT_HANDSHAKE_TIMEOUT_MS;
        private long leaseMs = DEFAULT_LEASE_MS;

        public Builder endpoint(String endpoint) { this.endpoint = endpoint; return this; }
        public Builder rootCaCertPath(String rootCaCertPath) { this.rootCaCertPath = rootCaCertPath; return this; }
        public Builder clientCertPath(String clientCertPath) { this.clientCertPath = clientCertPath; return this; }
        public Builder clientKeyPath(String clientKeyPath) { this.clientKeyPath = clientKeyPath; return this; }
        public Builder keyStorePassword(String keyStorePassword) { this.keyStorePassword = keyStorePassword; return this; }
        public Builder verifyHostname(boolean verifyHostname) { this.verifyHostname = verifyHostname; return this; }
        public Builder trustServerCert(boolean trustServerCert) { this.trustServerCert = trustServerCert; return this; }
        public Builder handshakeTimeoutMs(int handshakeTimeoutMs) { this.handshakeTimeoutMs = handshakeTimeoutMs; return this; }
        public Builder leaseMs(long leaseMs) { this.leaseMs = leaseMs; return this; }

        public ZenohEndpointConfig build() {
            return new ZenohEndpointConfig(this);
        }
    }
}
