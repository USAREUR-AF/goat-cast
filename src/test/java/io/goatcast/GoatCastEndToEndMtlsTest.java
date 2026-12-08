package io.goatcast;

import io.goatcast.demo.DemoIcons;
import io.goatcast.demo.EmbeddedZenohRouter;
import io.goatcast.demo.GoatCastTransmitterDemo;
import io.goatcast.sdk.GoatCastListener;
import io.goatcast.sdk.GoatCastReceiver;
import io.goatcast.sdk.GoatCastTransmitter;
import io.goatcast.sdk.GoatFmvPayloadFormatter;
import io.goatcast.sdk.config.GoatReceiverConfig;
import io.goatcast.sdk.config.GoatTransmitterConfig;
import io.goatcast.sdk.config.ZenohEndpointConfig;
import io.goatcast.sdk.stanag4609.FmvTelemetry;
import io.goatcast.sdk.stanag4609.MpegTsDemuxer;
import io.goatcast.sdk.stanag4609.Stanag4609SampleGenerator;
import io.goatcast.sdk.stanag4609.Stanag4609TsFileStreamer;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * End-to-end verification of {@code goat-cast} SDK over mutual TLS (mTLS):
 * <ul>
 *   <li>GOAT Pattern 3 key-expression sanitization and {@code goat.fmv.telemetry.v1} JSON formatting.</li>
 *   <li>Synthetic STANAG 4609 {@code .ts} generation -> {@link GoatCastTransmitter} -> mTLS Zenoh 1.x router
 *       -> {@link GoatCastReceiver} with real-time H.264 {@link BufferedImage} decoding and MISB ST 0601/0102/0903 telemetry.</li>
 *   <li>Multi-fragment ({@code > 64 KiB}) IDR keyframe delivery in {@code publishVolatileTsIdr} mode.</li>
 *   <li>Strict mTLS client certificate enforcement when an unauthenticated client attempts to connect.</li>
 * </ul>
 */
public class GoatCastEndToEndMtlsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testPayloadFormatterAndKeyExpressions() {
        String anchor = GoatFmvPayloadFormatter.sanitizeAnchor("/volatile/usareur-af//g6/");
        assertEquals("usareur-af/g6", anchor);
        String uas = GoatFmvPayloadFormatter.sanitizeUasId("REAPER / 11*");
        assertEquals("REAPER-11", uas);

        assertEquals("usareur-af/g6/presence/REAPER-11",
                GoatFmvPayloadFormatter.presenceKey(anchor, uas));
        assertEquals("usareur-af/g6/fmv/state/v1/REAPER-11",
                GoatFmvPayloadFormatter.copStateKey(anchor, uas));
        assertEquals("volatile/usareur-af/g6/stream/fmv/telemetry/v1/REAPER-11",
                GoatFmvPayloadFormatter.volatileTelemetryKey(anchor, uas));
        assertEquals("volatile/usareur-af/g6/stream/fmv/klv/v1/REAPER-11",
                GoatFmvPayloadFormatter.volatileKlvKey(anchor, uas));
        assertEquals("volatile/usareur-af/g6/stream/fmv/ts/v1/REAPER-11",
                GoatFmvPayloadFormatter.volatileTsKey(anchor, uas));

        FmvTelemetry tel = new FmvTelemetry(
                "REAPER-11", 1, 1_700_000_000_000L, 1_700_000_000_000_000L, 90_000L,
                "MSN-1", "AF-11", "MQ-9A", "REAPER-11", "MTS-B", "UNCLASSIFIED", "//USA", null,
                49.6980, 11.9390, 1350.0, 1395.0, 935.0, 90.0, 0.5, -10.0, 58.0, 60.0,
                18.0, 10.2, 0.0, -30.0, 0.0, 1850.0, 240.0,
                49.7000, 11.9500, 415.0,
                new double[]{49.702, 49.702, 49.698, 49.698},
                new double[]{11.946, 11.954, 11.954, 11.946},
                false,
                List.of(new FmvTelemetry.VmtiTarget(101, 49.7001, 11.9502, 415.0, 320, 180, 90, 1)),
                Map.of("PlatformCallSign (Tag 4)", "REAPER-11"),
                new byte[]{0x06, 0x0E, 0x2B, 0x34});

        JSONObject json = GoatFmvPayloadFormatter.formatTelemetryJson(
                tel, "REAPER-11", 5L, 1.0, "UAS-{uas_id}", "");
        assertEquals("goat.fmv.telemetry.v1", json.getString("schema"));
        assertEquals("REAPER-11", json.getString("uas_id"));

        FmvTelemetry roundTrip = FmvTelemetry.fromGoatTelemetryJson(json);
        assertNotNull(roundTrip);
        assertEquals(49.6980, roundTrip.sensorLat, 1e-4);
        assertTrue(roundTrip.hasValidFootprintCorners());
        assertEquals(1, roundTrip.vmtiTargets.size());
    }

    @Test
    public void testEndToEndMtlsStanag4609StreamAndVideoDecode() throws Exception {
        Path caPem = Paths.get("certs/ca.pem");
        Path routerCert = Paths.get("certs/router.pem");
        Path routerKey = Paths.get("certs/router.key");
        Path senderCert = Paths.get("certs/sender.pem");
        Path senderKey = Paths.get("certs/sender.key");
        Path receiverCert = Paths.get("certs/receiver.pem");
        Path receiverKey = Paths.get("certs/receiver.key");

        assertTrue("Expected test CA certificate at certs/ca.pem", Files.isReadable(caPem));

        // 1. Generate a 3-second STANAG 4609 H.264 + MISB ST 0601/0102/0903 .ts file
        Path sampleTs = tmp.newFile("reaper11_test.ts").toPath();
        Stanag4609SampleGenerator.generateOrbitSampleTs(sampleTs, "REAPER-11", 3, 10);
        assertTrue(Files.size(sampleTs) > 188 * 20);

        // 2. Start embedded mutual-TLS Zenoh 1.x router
        try (EmbeddedZenohRouter router = EmbeddedZenohRouter.startMtls(
                "127.0.0.1", 0, caPem, routerCert, routerKey)) {

            String mtlsEndpoint = router.getConnectEndpoint("localhost");

            // 2a. Verify mTLS rejects a client without a client certificate
            ZenohEndpointConfig unauthZenoh = ZenohEndpointConfig.builder()
                    .endpoint(mtlsEndpoint)
                    .rootCaCertPath(caPem.toString())
                    .verifyHostname(true)
                    .handshakeTimeoutMs(2_500)
                    .build();
            try (GoatCastTransmitter unauthTx = new GoatCastTransmitter(
                    GoatTransmitterConfig.builder().zenoh(unauthZenoh).autoReconnect(false).build())) {
                try {
                    unauthTx.start();
                    fail("Expected mTLS handshake without client certificate to fail");
                } catch (IOException expected) {
                    // Expected: router requires client certificate (needClientAuth = true)
                }
            }

            // 3. Start GoatCastReceiver over mTLS with real-time H.264 frame decoding enabled
            ZenohEndpointConfig rxZenoh = ZenohEndpointConfig.builder()
                    .endpoint(mtlsEndpoint)
                    .rootCaCertPath(caPem.toString())
                    .clientCertPath(receiverCert.toString())
                    .clientKeyPath(receiverKey.toString())
                    .verifyHostname(true)
                    .build();
            GoatReceiverConfig rxCfg = GoatReceiverConfig.builder()
                    .zenoh(rxZenoh)
                    .videoKeyExpr("volatile/usareur-af/g6/stream/fmv/ts/v1/*")
                    .subscribeCompanionKlv(true)
                    .klvKeyExpr("volatile/usareur-af/g6/stream/fmv/klv/v1/*")
                    .decodeVideoFrames(true)
                    .autoReconnect(false)
                    .build();

            CopyOnWriteArrayList<FmvTelemetry> rxTelemetries = new CopyOnWriteArrayList<>();
            AtomicReference<BufferedImage> firstDecodedImage = new AtomicReference<>();

            try (GoatCastReceiver receiver = new GoatCastReceiver(rxCfg)) {
                receiver.addListener(new GoatCastListener() {
                    @Override
                    public void onTelemetry(String uasId, FmvTelemetry telemetry) {
                        if ("REAPER-11".equals(uasId)) {
                            rxTelemetries.add(telemetry);
                        }
                    }

                    @Override
                    public void onVideoFrame(String uasId, BufferedImage image, long pts90k, FmvTelemetry latestTelemetry) {
                        if ("REAPER-11".equals(uasId) && image != null) {
                            firstDecodedImage.compareAndSet(null, image);
                        }
                    }
                });
                receiver.start();
                assertTrue(receiver.isConnected());

                // 4. Start GoatCastTransmitter over mTLS and stream the .ts file
                ZenohEndpointConfig txZenoh = ZenohEndpointConfig.builder()
                        .endpoint(mtlsEndpoint)
                        .rootCaCertPath(caPem.toString())
                        .clientCertPath(senderCert.toString())
                        .clientKeyPath(senderKey.toString())
                        .verifyHostname(true)
                        .build();
                GoatTransmitterConfig txCfg = GoatTransmitterConfig.builder()
                        .zenoh(txZenoh)
                        .anchor("usareur-af/g6")
                        .site("goat-cast-test")
                        .publishPresence(true)
                        .publishCopState(true)
                        .publishVolatileTelemetry(true)
                        .publishVolatileRawKlv(true)
                        .publishVolatileRawTs(true)
                        .publishFeedCatalog(true)
                        .autoReconnect(false)
                        .build();

                try (GoatCastTransmitter transmitter = new GoatCastTransmitter(txCfg)) {
                    transmitter.start();
                    assertTrue(transmitter.isConnected());

                    Stanag4609TsFileStreamer.streamFile(
                            sampleTs, transmitter, null, 4.0, false, () -> false, null);

                    // Wait up to 5 seconds for decoded video frames and KLV telemetry to arrive
                    long deadline = System.currentTimeMillis() + 5_000L;
                    while (System.currentTimeMillis() < deadline
                            && (firstDecodedImage.get() == null || rxTelemetries.isEmpty())) {
                        Thread.sleep(40L);
                    }

                    assertTrue("Transmitter must send TS video AUs", transmitter.getTsAuSentCount() > 0);
                    assertTrue("Transmitter must send IDR keyframes", transmitter.getTsIdrSentCount() > 0);
                    assertTrue("Transmitter must send raw KLV", transmitter.getKlvSentCount() > 0);
                    assertTrue("Transmitter must send COP state JSON", transmitter.getStateSentCount() > 0);
                }

                assertFalse("Receiver must decode MISB ST 0601 telemetry", rxTelemetries.isEmpty());
                FmvTelemetry gotTel = rxTelemetries.get(0);
                assertEquals("REAPER-11", gotTel.displayCallsign());
                assertTrue(gotTel.hasValidOwnshipPosition());
                assertTrue(gotTel.hasValidFootprintCorners());
                assertFalse("MISB ST 0903 VMTI target must be projected", gotTel.vmtiTargets.isEmpty());
                assertFalse("MISB KLV tag map must be populated", gotTel.klvTags.isEmpty());

                BufferedImage img = firstDecodedImage.get();
                assertNotNull("Receiver must decode H.264 video into BufferedImage", img);
                assertEquals(640, img.getWidth());
                assertEquals(360, img.getHeight());

                // Presence token must have been declared and then undeclared when transmitter closed
                assertFalse(router.getDeclaredTokens().isEmpty());
                long waitUndecl = System.currentTimeMillis() + 2_000L;
                while (System.currentTimeMillis() < waitUndecl && router.getUndeclaredTokens().isEmpty()) {
                    Thread.sleep(25L);
                }
                assertFalse(router.getUndeclaredTokens().isEmpty());
            }
        }
    }

    @Test
    public void testLargeFragmentedIdrKeyframeOverMtls() throws Exception {
        Path caPem = Paths.get("certs/ca.pem");
        try (EmbeddedZenohRouter router = EmbeddedZenohRouter.startMtls(
                "127.0.0.1", 0, caPem, Paths.get("certs/router.pem"), Paths.get("certs/router.key"))) {
            String ep = router.getConnectEndpoint("localhost");

            GoatReceiverConfig rxCfg = GoatReceiverConfig.builder()
                    .zenoh(ZenohEndpointConfig.builder()
                            .endpoint(ep)
                            .rootCaCertPath(caPem.toString())
                            .clientCertPath("certs/receiver.pem")
                            .clientKeyPath("certs/receiver.key")
                            .verifyHostname(true)
                            .build())
                    .subscribeCompanionKlv(false)
                    .decodeVideoFrames(false)
                    .autoReconnect(false)
                    .build();

            AtomicReference<Integer> receivedRawTsBytes = new AtomicReference<>(0);

            try (GoatCastReceiver rx = new GoatCastReceiver(rxCfg)) {
                rx.addListener(new GoatCastListener() {
                    @Override
                    public void onRawTsPackets(String uasId, byte[] tsBytes, int offset, int length) {
                        receivedRawTsBytes.updateAndGet(prev -> prev + length);
                    }
                });
                rx.start();

                GoatTransmitterConfig txCfg = GoatTransmitterConfig.builder()
                        .zenoh(ZenohEndpointConfig.builder()
                                .endpoint(ep)
                                .rootCaCertPath(caPem.toString())
                                .clientCertPath("certs/sender.pem")
                                .clientKeyPath("certs/sender.key")
                                .verifyHostname(true)
                                .build())
                        .publishPresence(false)
                        .publishCopState(false)
                        .publishVolatileTelemetry(false)
                        .publishVolatileRawKlv(false)
                        .publishVolatileRawTs(false)
                        .publishVolatileTsIdr(true) // IDR-only mode!
                        .autoReconnect(false)
                        .build();

                // Build a synthetic > 130 KiB 188B-aligned TS burst (> 64 KiB Zenoh FRAME ceiling -> triggers FRAGMENT 0x06)
                int pktCount = 750; // 141,000 bytes (> 2 fragments)
                byte[] bigIdrAu = new byte[pktCount * MpegTsDemuxer.TS_PACKET_SIZE];
                for (int i = 0; i < pktCount; i++) {
                    bigIdrAu[i * MpegTsDemuxer.TS_PACKET_SIZE] = MpegTsDemuxer.TS_SYNC_BYTE;
                    bigIdrAu[i * MpegTsDemuxer.TS_PACKET_SIZE + 1] = 0x01;
                    bigIdrAu[i * MpegTsDemuxer.TS_PACKET_SIZE + 2] = 0x00;
                    bigIdrAu[i * MpegTsDemuxer.TS_PACKET_SIZE + 3] = 0x10;
                }

                try (GoatCastTransmitter tx = new GoatCastTransmitter(txCfg)) {
                    tx.start();
                    // Non-keyframe should be skipped in IDR-only mode
                    tx.publishVideoAccessUnit("GRAYEAGLE-22", 0x1B, 90_000L, false, null,
                            new byte[MpegTsDemuxer.TS_PACKET_SIZE]);
                    assertEquals(0L, tx.getTsAuSentCount());

                    // Keyframe > 64 KiB should fragment, route over mTLS, and reassemble cleanly at receiver
                    tx.publishVideoAccessUnit("GRAYEAGLE-22", 0x1B, 180_000L, true, null, bigIdrAu);
                    assertEquals(1L, tx.getTsIdrSentCount());

                    long deadline = System.currentTimeMillis() + 4_000L;
                    while (System.currentTimeMillis() < deadline && receivedRawTsBytes.get() < bigIdrAu.length) {
                        Thread.sleep(25L);
                    }
                    assertTrue("Router must have routed Zenoh FRAGMENT (0x06) batches", router.getRoutedFragments() >= 3);
                    assertEquals(Integer.valueOf(bigIdrAu.length), receivedRawTsBytes.get());
                }
            }
        }
    }

    @Test
    public void testIconsAndBundledBalticReconTsEndToEndMtls() throws Exception {
        // 1. Verify publisher (pub), subscriber (sub), and suite icons load at expected multi-DPI resolutions
        var pubIcons = DemoIcons.loadRoleIconSet("pub");
        var subIcons = DemoIcons.loadRoleIconSet("sub");
        assertEquals(4, pubIcons.size()); // 16x16, 32x32, 96x96, 200x200
        assertEquals(4, subIcons.size());
        assertEquals(32, pubIcons.get(1).getWidth(null));
        assertEquals(96, pubIcons.get(2).getWidth(null));
        assertEquals(200, pubIcons.get(3).getWidth(null));
        assertEquals(32, subIcons.get(1).getWidth(null));
        assertEquals(96, subIcons.get(2).getWidth(null));
        assertEquals(200, subIcons.get(3).getWidth(null));
        assertNotNull(DemoIcons.suiteIcon(48));

        // 2. Verify data/baltic_recon_demo_short.ts is selected by default and streams 1280x720 video + KLV over mTLS
        Path balticTs = Paths.get("data/baltic_recon_demo_short.ts");
        assertTrue("Expected bundled Baltic demo TS in data/", Files.isRegularFile(balticTs));
        assertEquals("data/baltic_recon_demo_short.ts", GoatCastTransmitterDemo.resolveDefaultTsPath());

        Path caPem = Paths.get("certs/ca.pem");
        try (EmbeddedZenohRouter router = EmbeddedZenohRouter.startMtls(
                "127.0.0.1", 0, caPem, Paths.get("certs/router.pem"), Paths.get("certs/router.key"))) {
            String ep = router.getConnectEndpoint("localhost");

            GoatReceiverConfig rxCfg = GoatReceiverConfig.builder()
                    .zenoh(ZenohEndpointConfig.builder()
                            .endpoint(ep)
                            .rootCaCertPath(caPem.toString())
                            .clientCertPath("certs/receiver.pem")
                            .clientKeyPath("certs/receiver.key")
                            .verifyHostname(true)
                            .build())
                    .decodeVideoFrames(true)
                    .autoReconnect(false)
                    .build();

            AtomicReference<FmvTelemetry> skydioTel = new AtomicReference<>();
            AtomicReference<BufferedImage> skydioFrame = new AtomicReference<>();

            try (GoatCastReceiver rx = new GoatCastReceiver(rxCfg)) {
                rx.addListener(new GoatCastListener() {
                    @Override
                    public void onTelemetry(String uasId, FmvTelemetry telemetry) {
                        if ("SKYDIO-01".equals(uasId)) {
                            skydioTel.compareAndSet(null, telemetry);
                        }
                    }

                    @Override
                    public void onVideoFrame(String uasId, BufferedImage image, long pts90k, FmvTelemetry latestTelemetry) {
                        if ("SKYDIO-01".equals(uasId) && image != null) {
                            skydioFrame.compareAndSet(null, image);
                        }
                    }
                });
                rx.start();

                GoatTransmitterConfig txCfg = GoatTransmitterConfig.builder()
                        .zenoh(ZenohEndpointConfig.builder()
                                .endpoint(ep)
                                .rootCaCertPath(caPem.toString())
                                .clientCertPath("certs/sender.pem")
                                .clientKeyPath("certs/sender.key")
                                .verifyHostname(true)
                                .build())
                        .publishVolatileRawTs(true)
                        .autoReconnect(false)
                        .build();

                try (GoatCastTransmitter tx = new GoatCastTransmitter(txCfg)) {
                    tx.start();
                    // Stream just the first ~2 MB of baltic_recon_demo_short.ts until SKYDIO-01 720p video + KLV decode
                    Stanag4609TsFileStreamer.streamFile(
                            balticTs, tx, null, 0.0, false,
                            () -> skydioFrame.get() != null && skydioTel.get() != null,
                            null);

                    long deadline = System.currentTimeMillis() + 5_000L;
                    while (System.currentTimeMillis() < deadline
                            && (skydioFrame.get() == null || skydioTel.get() == null)) {
                        Thread.sleep(30L);
                    }
                }

                assertNotNull("Must decode SKYDIO-01 KLV telemetry from data/baltic_recon_demo_short.ts", skydioTel.get());
                assertEquals("SKYDIO-01", skydioTel.get().displayCallsign());
                assertTrue(skydioTel.get().hasValidFootprintCorners());
                assertTrue(skydioTel.get().klvTags.size() >= 40);

                assertNotNull("Must decode 1280x720 H.264 frame from data/baltic_recon_demo_short.ts", skydioFrame.get());
                assertEquals(1280, skydioFrame.get().getWidth());
                assertEquals(720, skydioFrame.get().getHeight());
            }
        }
    }
}
