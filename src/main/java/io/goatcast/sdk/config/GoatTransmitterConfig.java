package io.goatcast.sdk.config;

import io.goatcast.sdk.GoatFmvPayloadFormatter;
import io.mdudel.zenoh.purejava.wire.CongestionControl;
import io.mdudel.zenoh.purejava.wire.Priority;

/**
 * Configuration for {@code GoatCastTransmitter}, controlling GOAT Zenoh key-expression
 * prefixes, QoS, rate limits, and per-lane publishing flags.
 */
public final class GoatTransmitterConfig {

    public static final double DEFAULT_STATE_RATE_HZ = 5.0;
    public static final double DEFAULT_TELEMETRY_RATE_HZ = 30.0;

    private final ZenohEndpointConfig zenoh;
    private final String anchor;
    private final String site;
    private final String uasIdOverride;
    private final Priority qosPriority;
    private final CongestionControl congestionControl;

    private final boolean publishPresence;
    private final boolean publishCopState;
    private final double stateRateHz;
    private final boolean publishVolatileTelemetry;
    private final double telemetryRateHz;
    private final boolean publishVolatileRawKlv;
    private final boolean publishVolatileRawTs;
    private final boolean publishVolatileTsIdr;
    private final boolean publishFeedCatalog;

    private final String webrtcPathTemplate;
    private final String stanagUdpUri;
    private final boolean autoReconnect;

    private GoatTransmitterConfig(Builder b) {
        this.zenoh = b.zenoh != null ? b.zenoh : ZenohEndpointConfig.builder().build();
        this.anchor = GoatFmvPayloadFormatter.sanitizeAnchor(b.anchor);
        this.site = GoatFmvPayloadFormatter.sanitizeSite(b.site);
        this.uasIdOverride = b.uasIdOverride != null ? b.uasIdOverride.trim() : "";
        this.qosPriority = b.qosPriority != null ? b.qosPriority : Priority.DATA;
        this.congestionControl = b.congestionControl != null ? b.congestionControl : CongestionControl.DROP;
        this.publishPresence = b.publishPresence;
        this.publishCopState = b.publishCopState;
        this.stateRateHz = clamp(b.stateRateHz, 0.2, 30.0, DEFAULT_STATE_RATE_HZ);
        this.publishVolatileTelemetry = b.publishVolatileTelemetry;
        this.telemetryRateHz = clamp(b.telemetryRateHz, 1.0, 120.0, DEFAULT_TELEMETRY_RATE_HZ);
        this.publishVolatileRawKlv = b.publishVolatileRawKlv;
        this.publishVolatileRawTs = b.publishVolatileRawTs;
        this.publishVolatileTsIdr = b.publishVolatileTsIdr;
        this.publishFeedCatalog = b.publishFeedCatalog;
        this.webrtcPathTemplate = (b.webrtcPathTemplate != null && !b.webrtcPathTemplate.isBlank())
                ? b.webrtcPathTemplate.trim() : GoatFmvPayloadFormatter.DEFAULT_WEBRTC_TEMPLATE;
        this.stanagUdpUri = b.stanagUdpUri != null ? b.stanagUdpUri.trim() : "";
        this.autoReconnect = b.autoReconnect;
    }

    public static Builder builder() {
        return new Builder();
    }

    public ZenohEndpointConfig getZenoh() { return zenoh; }
    public String getAnchor() { return anchor; }
    public String getSite() { return site; }
    public String getUasIdOverride() { return uasIdOverride; }
    public Priority getQosPriority() { return qosPriority; }
    public CongestionControl getCongestionControl() { return congestionControl; }
    public boolean isPublishPresence() { return publishPresence; }
    public boolean isPublishCopState() { return publishCopState; }
    public double getStateRateHz() { return stateRateHz; }
    public boolean isPublishVolatileTelemetry() { return publishVolatileTelemetry; }
    public double getTelemetryRateHz() { return telemetryRateHz; }
    public boolean isPublishVolatileRawKlv() { return publishVolatileRawKlv; }
    public boolean isPublishVolatileRawTs() { return publishVolatileRawTs; }
    public boolean isPublishVolatileTsIdr() { return publishVolatileTsIdr; }
    public boolean isPublishFeedCatalog() { return publishFeedCatalog; }
    public String getWebrtcPathTemplate() { return webrtcPathTemplate; }
    public String getStanagUdpUri() { return stanagUdpUri; }
    public boolean isAutoReconnect() { return autoReconnect; }

    private static double clamp(double val, double min, double max, double def) {
        if (!Double.isFinite(val)) return def;
        return Math.max(min, Math.min(max, val));
    }

    public static final class Builder {
        private ZenohEndpointConfig zenoh = ZenohEndpointConfig.builder().build();
        private String anchor = GoatFmvPayloadFormatter.DEFAULT_ANCHOR;
        private String site = GoatFmvPayloadFormatter.DEFAULT_SITE;
        private String uasIdOverride = "";
        private Priority qosPriority = Priority.DATA;
        private CongestionControl congestionControl = CongestionControl.DROP;
        private boolean publishPresence = true;
        private boolean publishCopState = true;
        private double stateRateHz = DEFAULT_STATE_RATE_HZ;
        private boolean publishVolatileTelemetry = true;
        private double telemetryRateHz = DEFAULT_TELEMETRY_RATE_HZ;
        private boolean publishVolatileRawKlv = true;
        private boolean publishVolatileRawTs = true;
        private boolean publishVolatileTsIdr = false;
        private boolean publishFeedCatalog = false;
        private String webrtcPathTemplate = GoatFmvPayloadFormatter.DEFAULT_WEBRTC_TEMPLATE;
        private String stanagUdpUri = "";
        private boolean autoReconnect = true;

        public Builder zenoh(ZenohEndpointConfig zenoh) { this.zenoh = zenoh; return this; }
        public Builder anchor(String anchor) { this.anchor = anchor; return this; }
        public Builder site(String site) { this.site = site; return this; }
        public Builder uasIdOverride(String uasIdOverride) { this.uasIdOverride = uasIdOverride; return this; }
        public Builder qosPriority(Priority qosPriority) { this.qosPriority = qosPriority; return this; }
        public Builder congestionControl(CongestionControl congestionControl) { this.congestionControl = congestionControl; return this; }
        public Builder publishPresence(boolean publishPresence) { this.publishPresence = publishPresence; return this; }
        public Builder publishCopState(boolean publishCopState) { this.publishCopState = publishCopState; return this; }
        public Builder stateRateHz(double stateRateHz) { this.stateRateHz = stateRateHz; return this; }
        public Builder publishVolatileTelemetry(boolean publishVolatileTelemetry) { this.publishVolatileTelemetry = publishVolatileTelemetry; return this; }
        public Builder telemetryRateHz(double telemetryRateHz) { this.telemetryRateHz = telemetryRateHz; return this; }
        public Builder publishVolatileRawKlv(boolean publishVolatileRawKlv) { this.publishVolatileRawKlv = publishVolatileRawKlv; return this; }
        public Builder publishVolatileRawTs(boolean publishVolatileRawTs) { this.publishVolatileRawTs = publishVolatileRawTs; return this; }
        public Builder publishVolatileTsIdr(boolean publishVolatileTsIdr) { this.publishVolatileTsIdr = publishVolatileTsIdr; return this; }
        public Builder publishFeedCatalog(boolean publishFeedCatalog) { this.publishFeedCatalog = publishFeedCatalog; return this; }
        public Builder webrtcPathTemplate(String webrtcPathTemplate) { this.webrtcPathTemplate = webrtcPathTemplate; return this; }
        public Builder stanagUdpUri(String stanagUdpUri) { this.stanagUdpUri = stanagUdpUri; return this; }
        public Builder autoReconnect(boolean autoReconnect) { this.autoReconnect = autoReconnect; return this; }

        public GoatTransmitterConfig build() {
            return new GoatTransmitterConfig(this);
        }
    }
}
