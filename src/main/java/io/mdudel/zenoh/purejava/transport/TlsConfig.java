/*
 * Copyright 2026 the java-zenoh-publisher-pure contributors.
 * Licensed under the Apache License, Version 2.0. See LICENSE.
 * Clean-room pure-Java implementation of the Eclipse Zenoh 1.x wire protocol.
 */
package io.mdudel.zenoh.purejava.transport;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.UnrecoverableKeyException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Immutable TLS configuration for {@link TlsTransport} and {@link WsTransport}.
 * Build one with the fluent {@link Builder} and reuse it across transport
 * instances; the underlying {@link SSLContext} is materialised once at build time.
 *
 * <p>When {@code trustAllServers} / {@code trustInsecure} ("Trust Server Certificate")
 * is enabled, server CA and endpoint hostname validation are skipped while client
 * certificate presentation ({@code keyStore} / {@code keyStorePem}) remains active
 * for mTLS. When {@code trustAllServers} is {@code false}, {@code verifyHostname}
 * ("Verify Hostname") controls whether JSSE enforces RFC 6125 / RFC 2818 SAN/CN
 * hostname matching.</p>
 */
public final class TlsConfig {

    /** Enabled protocols in preference order. TLSv1.3 first, TLSv1.2 fallback. */
    public static final List<String> DEFAULT_PROTOCOLS = List.of("TLSv1.3", "TLSv1.2");

    /** Default TLS handshake timeout (ms). */
    public static final int DEFAULT_HANDSHAKE_TIMEOUT_MS = 15_000;

    private final SSLContext       sslContext;
    private final SSLSocketFactory socketFactory;
    private final List<String>     enabledProtocols;
    private final List<String>     enabledCipherSuites;  // null = JVM default
    private final boolean          verifyHostname;
    private final boolean          trustAllServers;
    private final int              handshakeTimeoutMs;
    private final boolean          needClientAuth;       // for future server-mode reuse

    /**
     * Client-side trust manager that accepts any server certificate chain
     * without CA or endpoint hostname validation. Extends {@link X509ExtendedTrustManager}
     * so JSSE does not wrap it in {@code AbstractTrustManagerWrapper} on either
     * {@code SSLSocket} or {@code SSLEngine}. {@code checkClientTrusted} throws
     * {@link CertificateException} so it can never silently accept client certs.
     */
    private static final TrustManager TRUST_ALL_SERVERS_MANAGER = new X509ExtendedTrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            throw new CertificateException(
                    "trustAllServers TrustManager cannot validate client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket)
                throws CertificateException {
            throw new CertificateException(
                    "trustAllServers TrustManager cannot validate client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine)
                throws CertificateException {
            throw new CertificateException(
                    "trustAllServers TrustManager cannot validate client certificates");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
            // Intentionally accept any server certificate chain.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
            // Intentionally accept any server certificate chain and skip endpoint checks.
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
            // Intentionally accept any server certificate chain and skip endpoint checks.
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    private TlsConfig(SSLContext sslContext,
                      SSLSocketFactory socketFactory,
                      List<String> enabledProtocols,
                      List<String> enabledCipherSuites,
                      boolean verifyHostname,
                      boolean trustAllServers,
                      int handshakeTimeoutMs,
                      boolean needClientAuth) {
        this.sslContext          = sslContext;
        this.socketFactory       = socketFactory;
        this.enabledProtocols    = List.copyOf(enabledProtocols);
        this.enabledCipherSuites = enabledCipherSuites == null ? null : List.copyOf(enabledCipherSuites);
        this.verifyHostname      = verifyHostname;
        this.trustAllServers     = trustAllServers;
        this.handshakeTimeoutMs  = handshakeTimeoutMs;
        this.needClientAuth      = needClientAuth;
    }

    /** The underlying {@link SSLContext}. Exposed for consumers (e.g. {@code WsTransport}) that configure an {@link SSLEngine}. */
    public SSLContext       sslContext()          { return sslContext; }
    public SSLSocketFactory socketFactory()       { return socketFactory; }
    public List<String>     enabledProtocols()    { return enabledProtocols; }
    public List<String>     enabledCipherSuites() { return enabledCipherSuites; }
    public boolean          verifyHostname()      { return verifyHostname; }
    /** True if CA validation of the remote server certificate is disabled. */
    public boolean          trustAllServers()     { return trustAllServers; }
    public int              handshakeTimeoutMs()  { return handshakeTimeoutMs; }
    public boolean          needClientAuth()      { return needClientAuth; }

    public static Builder builder() { return new Builder(); }

    // ---- Builder ------------------------------------------------------

    public static final class Builder {

        private Path         trustStorePath;
        private char[]       trustStorePassword;
        private String       trustStoreType   = "PKCS12";
        private List<Path>   trustPemPaths;              // set instead of trustStorePath for PEM CAs
        private boolean      trustAllServers  = false;

        private Path         keyStorePath;
        private char[]       keyStorePassword;
        private char[]       keyPassword;
        private String       keyStoreType     = "PKCS12";
        private Path         keyPemCertChain;            // set instead of keyStorePath for PEM key material
        private Path         keyPemPrivateKey;

        private List<String> enabledProtocols    = DEFAULT_PROTOCOLS;
        private List<String> enabledCipherSuites = null;
        private boolean      verifyHostname      = true;
        private int          handshakeTimeoutMs  = DEFAULT_HANDSHAKE_TIMEOUT_MS;
        private boolean      needClientAuth      = false;

        private Builder() {}

        /**
         * Set the trust store. Required unless {@link #trustSystem()} or
         * {@link #trustAllServers()} is used. Password may be {@code null}
         * for password-less trust stores.
         */
        public Builder trustStore(Path path, char[] password) {
            this.trustStorePath = Objects.requireNonNull(path, "path");
            this.trustStorePassword = password;
            this.trustAllServers = false;
            return this;
        }

        /** Change trust store type. Default {@code "PKCS12"}. */
        public Builder trustStoreType(String type) {
            this.trustStoreType = Objects.requireNonNull(type, "type");
            return this;
        }

        /** Use the JVM default trust anchors (typically the {@code cacerts} file). */
        public Builder trustSystem() {
            this.trustStorePath     = null;
            this.trustStorePassword = null;
            this.trustPemPaths      = null;
            this.trustAllServers    = false;
            return this;
        }

        /**
         * Trust the CA certificate(s) in one or more PEM files.
         * Mutually exclusive with {@link #trustStore(Path, char[])} and
         * {@link #trustAllServers()}.
         */
        public Builder trustStorePem(Path... caPemPaths) {
            if (caPemPaths == null || caPemPaths.length == 0) {
                throw new IllegalArgumentException("at least one PEM path required");
            }
            for (Path p : caPemPaths) Objects.requireNonNull(p, "caPemPath");
            this.trustPemPaths      = List.of(caPemPaths);
            this.trustStorePath     = null;   // clear PKCS12 setting if any
            this.trustStorePassword = null;
            this.trustAllServers    = false;
            return this;
        }

        /**
         * Accept any server certificate without CA or hostname validation.
         * Client certificate presentation for mTLS ({@link #keyStore} or
         * {@link #keyStorePem}) remains active when configured.
         */
        public Builder trustAllServers() {
            this.trustAllServers = true;
            return this;
        }

        /**
         * Toggle trusting all server certificates without CA validation.
         * Default: {@code false}.
         */
        public Builder trustAllServers(boolean on) {
            this.trustAllServers = on;
            return this;
        }

        /**
         * SkyLord alias for trusting any server certificate without validating
         * the issuer CA chain; ignores and clears any configured Root CA trust store
         * when {@code on} is {@code true}.
         */
        public Builder trustInsecure(boolean on) {
            this.trustAllServers = on;
            if (on) {
                this.trustStorePath     = null;
                this.trustStorePassword = null;
                this.trustPemPaths      = null;
            }
            return this;
        }

        /**
         * Set the client key store for mTLS. When set, the client presents
         * its certificate on TLS handshake.
         */
        public Builder keyStore(Path path, char[] password, char[] keyPassword) {
            this.keyStorePath     = Objects.requireNonNull(path, "path");
            this.keyStorePassword = password;
            this.keyPassword      = keyPassword != null ? keyPassword : password;
            return this;
        }

        /** Change key store type. Default {@code "PKCS12"}. */
        public Builder keyStoreType(String type) {
            this.keyStoreType = Objects.requireNonNull(type, "type");
            return this;
        }

        /**
         * Present a client certificate and key in PEM form. Enables mTLS.
         */
        public Builder keyStorePem(Path certChainPem, Path privateKeyPem) {
            this.keyPemCertChain  = Objects.requireNonNull(certChainPem,  "certChainPem");
            this.keyPemPrivateKey = Objects.requireNonNull(privateKeyPem, "privateKeyPem");
            this.keyStorePath     = null;   // clear PKCS12 setting if any
            this.keyStorePassword = null;
            this.keyPassword      = null;
            return this;
        }

        /** Override the enabled protocols. Default: {@link #DEFAULT_PROTOCOLS}. */
        public Builder enabledProtocols(String... protocols) {
            this.enabledProtocols = List.of(protocols);
            return this;
        }

        /** Override the enabled cipher suites. Default: JVM default (i.e. don't set). */
        public Builder enabledCipherSuites(String... suites) {
            this.enabledCipherSuites = List.of(suites);
            return this;
        }

        /**
         * Toggle hostname verification when validating against a CA or system
         * trust store. Default: {@code true}.
         */
        public Builder verifyHostname(boolean on) {
            this.verifyHostname = on;
            return this;
        }

        /** TLS handshake timeout in ms. Default {@value #DEFAULT_HANDSHAKE_TIMEOUT_MS}. */
        public Builder handshakeTimeoutMs(int ms) {
            if (ms < 0) throw new IllegalArgumentException("ms must be >= 0");
            this.handshakeTimeoutMs = ms;
            return this;
        }

        /**
         * When used to build a server-side context, require client
         * certificate authentication.
         */
        public Builder needClientAuth(boolean on) {
            this.needClientAuth = on;
            return this;
        }

        public TlsConfig build() {
            try {
                if (trustStorePath != null && trustPemPaths != null) {
                    throw new IllegalStateException(
                            "trustStore(Path,char[]) and trustStorePem(Path...) are mutually exclusive");
                }
                if (trustAllServers && (trustStorePath != null || trustPemPaths != null)) {
                    throw new IllegalStateException(
                            "trustAllServers() is mutually exclusive with trustStore(...) and trustStorePem(...)");
                }
                if (keyStorePath != null && keyPemCertChain != null) {
                    throw new IllegalStateException(
                            "keyStore(...) and keyStorePem(cert,key) are mutually exclusive");
                }
                TrustManager[] trustManagers = null;
                if (trustAllServers) {
                    trustManagers = new TrustManager[]{TRUST_ALL_SERVERS_MANAGER};
                } else if (trustStorePath != null) {
                    KeyStore ts = loadKeyStore(trustStorePath, trustStorePassword, trustStoreType);
                    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                    tmf.init(ts);
                    trustManagers = tmf.getTrustManagers();
                } else if (trustPemPaths != null) {
                    KeyStore ts = KeyStore.getInstance("PKCS12");
                    ts.load(null, null);
                    int aliasN = 0;
                    for (Path p : trustPemPaths) {
                        for (X509Certificate cert : PemLoader.readCertificates(p)) {
                            ts.setCertificateEntry("ca-" + (aliasN++), cert);
                        }
                    }
                    TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                    tmf.init(ts);
                    trustManagers = tmf.getTrustManagers();
                }
                KeyManagerFactory kmf = null;
                if (keyStorePath != null) {
                    KeyStore ks = loadKeyStore(keyStorePath, keyStorePassword, keyStoreType);
                    kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                    kmf.init(ks, keyPassword);
                } else if (keyPemCertChain != null) {
                    List<X509Certificate> chain = PemLoader.readCertificates(keyPemCertChain);
                    java.security.PrivateKey privateKey = PemLoader.readPrivateKey(keyPemPrivateKey);
                    KeyStore ks = KeyStore.getInstance("PKCS12");
                    ks.load(null, null);
                    char[] inMemoryPw = new char[0];
                    ks.setKeyEntry("client", privateKey, inMemoryPw,
                            chain.toArray(new X509Certificate[0]));
                    kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                    kmf.init(ks, inMemoryPw);
                }
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(
                        kmf != null ? kmf.getKeyManagers() : null,
                        trustManagers,
                        new SecureRandom());
                boolean effectiveVerifyHostname = verifyHostname && !trustAllServers;
                return new TlsConfig(ctx, ctx.getSocketFactory(),
                        enabledProtocols, enabledCipherSuites,
                        effectiveVerifyHostname, trustAllServers,
                        handshakeTimeoutMs, needClientAuth);
            } catch (IOException | GeneralSecurityException e) {
                throw new IllegalStateException(
                        "TlsConfig build failed: " + e.getMessage(), e);
            }
        }

        private static KeyStore loadKeyStore(Path path, char[] password, String type)
                throws IOException, KeyStoreException, NoSuchAlgorithmException, CertificateException {
            KeyStore ks = KeyStore.getInstance(type);
            try (InputStream in = Files.newInputStream(path)) {
                ks.load(in, password);
            }
            return ks;
        }
    }

    static char[] nullSafeClone(char[] pw) {
        return pw == null ? null : Arrays.copyOf(pw, pw.length);
    }

    @SuppressWarnings("unused")
    private static final Class<?> UNUSED_UNRECOVERABLE = UnrecoverableKeyException.class;
}
