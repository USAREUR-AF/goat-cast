package io.goatcast.sdk.config;

/**
 * Configuration for {@code GoatCastReceiver}, controlling GOAT Zenoh subscription key
 * expressions, companion KLV / JSON telemetry topics, 3D pinhole footprint fallback,
 * and optional built-in real-time H.264/H.265 {@code BufferedImage} frame decoding.
 */
public final class GoatReceiverConfig {

    public static final String DEFAULT_VIDEO_KEY_EXPR = "volatile/usareur-af/g6/stream/fmv/ts/v1/*";
    public static final String DEFAULT_KLV_KEY_EXPR = "volatile/usareur-af/g6/stream/fmv/klv/v1/*";
    public static final String DEFAULT_TELEMETRY_JSON_KEY_EXPR = "volatile/usareur-af/g6/stream/fmv/telemetry/v1/*";

    private final ZenohEndpointConfig zenoh;
    private final String videoKeyExpr;
    private final boolean subscribeCompanionKlv;
    private final String klvKeyExpr;
    private final boolean subscribeTelemetryJson;
    private final String telemetryJsonKeyExpr;
    private final boolean terrainRayCastFallback;
    private final boolean decodeVideoFrames;
    private final boolean autoReconnect;

    private GoatReceiverConfig(Builder b) {
        this.zenoh = b.zenoh != null ? b.zenoh : ZenohEndpointConfig.builder().build();
        this.videoKeyExpr = (b.videoKeyExpr != null && !b.videoKeyExpr.isBlank())
                ? b.videoKeyExpr.trim() : DEFAULT_VIDEO_KEY_EXPR;
        this.subscribeCompanionKlv = b.subscribeCompanionKlv;
        this.klvKeyExpr = (b.klvKeyExpr != null && !b.klvKeyExpr.isBlank())
                ? b.klvKeyExpr.trim() : DEFAULT_KLV_KEY_EXPR;
        this.subscribeTelemetryJson = b.subscribeTelemetryJson;
        this.telemetryJsonKeyExpr = (b.telemetryJsonKeyExpr != null && !b.telemetryJsonKeyExpr.isBlank())
                ? b.telemetryJsonKeyExpr.trim() : DEFAULT_TELEMETRY_JSON_KEY_EXPR;
        this.terrainRayCastFallback = b.terrainRayCastFallback;
        this.decodeVideoFrames = b.decodeVideoFrames;
        this.autoReconnect = b.autoReconnect;
    }

    public static Builder builder() {
        return new Builder();
    }

    public ZenohEndpointConfig getZenoh() { return zenoh; }
    public String getVideoKeyExpr() { return videoKeyExpr; }
    public boolean isSubscribeCompanionKlv() { return subscribeCompanionKlv; }
    public String getKlvKeyExpr() { return klvKeyExpr; }
    public boolean isSubscribeTelemetryJson() { return subscribeTelemetryJson; }
    public String getTelemetryJsonKeyExpr() { return telemetryJsonKeyExpr; }
    public boolean isTerrainRayCastFallback() { return terrainRayCastFallback; }
    public boolean isDecodeVideoFrames() { return decodeVideoFrames; }
    public boolean isAutoReconnect() { return autoReconnect; }

    public static final class Builder {
        private ZenohEndpointConfig zenoh = ZenohEndpointConfig.builder().build();
        private String videoKeyExpr = DEFAULT_VIDEO_KEY_EXPR;
        private boolean subscribeCompanionKlv = true;
        private String klvKeyExpr = DEFAULT_KLV_KEY_EXPR;
        private boolean subscribeTelemetryJson = false;
        private String telemetryJsonKeyExpr = DEFAULT_TELEMETRY_JSON_KEY_EXPR;
        private boolean terrainRayCastFallback = true;
        private boolean decodeVideoFrames = false;
        private boolean autoReconnect = true;

        public Builder zenoh(ZenohEndpointConfig zenoh) { this.zenoh = zenoh; return this; }
        public Builder videoKeyExpr(String videoKeyExpr) { this.videoKeyExpr = videoKeyExpr; return this; }
        public Builder subscribeCompanionKlv(boolean subscribeCompanionKlv) { this.subscribeCompanionKlv = subscribeCompanionKlv; return this; }
        public Builder klvKeyExpr(String klvKeyExpr) { this.klvKeyExpr = klvKeyExpr; return this; }
        public Builder subscribeTelemetryJson(boolean subscribeTelemetryJson) { this.subscribeTelemetryJson = subscribeTelemetryJson; return this; }
        public Builder telemetryJsonKeyExpr(String telemetryJsonKeyExpr) { this.telemetryJsonKeyExpr = telemetryJsonKeyExpr; return this; }
        public Builder terrainRayCastFallback(boolean terrainRayCastFallback) { this.terrainRayCastFallback = terrainRayCastFallback; return this; }
        public Builder decodeVideoFrames(boolean decodeVideoFrames) { this.decodeVideoFrames = decodeVideoFrames; return this; }
        public Builder autoReconnect(boolean autoReconnect) { this.autoReconnect = autoReconnect; return this; }

        public GoatReceiverConfig build() {
            return new GoatReceiverConfig(this);
        }
    }
}
