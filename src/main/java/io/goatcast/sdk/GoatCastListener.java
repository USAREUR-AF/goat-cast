package io.goatcast.sdk;

import io.goatcast.sdk.stanag4609.FmvTelemetry;

import java.awt.image.BufferedImage;

/**
 * Callback interface for receiving STANAG 4609 video, decoded frames, and MISB
 * ST 0601 / ST 0102 / ST 0903 telemetry from {@link GoatCastReceiver}.
 *
 * <p>All methods provide no-op defaults so applications only override the events
 * they need.</p>
 */
public interface GoatCastListener {

    /** Invoked when the underlying Zenoh session connects, disconnects, or fails handshake. */
    default void onConnectionStateChanged(boolean connected, String detail) {}

    /**
     * Invoked whenever a MISB ST 0601 / ST 0102 / ST 0903 KLV packet (either embedded
     * inside the STANAG 4609 MPEG-TS stream or arriving on a companion KLV / JSON topic)
     * is decoded for {@code uasId}.
     */
    default void onTelemetry(String uasId, FmvTelemetry telemetry) {}

    /**
     * Invoked for every reassembled Video Access Unit (H.264 {@code 0x1B}, H.265 {@code 0x24},
     * or MPEG-2 {@code 0x02}), providing both the 188-byte MPEG-TS packets and the Annex-B
     * elementary stream slice bytes.
     */
    default void onVideoAccessUnit(
            String uasId,
            int videoStreamType,
            long pts90k,
            boolean keyframe,
            byte[] auTsPackets,
            byte[] videoElementaryBytes,
            FmvTelemetry latestTelemetry) {}

    /**
     * Invoked when {@code GoatReceiverConfig.Builder#decodeVideoFrames(true)} is enabled
     * and a video frame has been decoded into a {@link BufferedImage}.
     */
    default void onVideoFrame(
            String uasId,
            BufferedImage image,
            long pts90k,
            FmvTelemetry latestTelemetry) {}

    /**
     * Invoked with raw 188-byte-aligned MPEG-TS packets as they arrive (useful for recording
     * `.ts` files to disk or forwarding over UDP to external players such as VLC or ATAK).
     */
    default void onRawTsPackets(String uasId, byte[] tsBytes, int offset, int length) {}

    /** Diagnostic lifecycle and transport log events. */
    default void onLog(String message) {}
}
