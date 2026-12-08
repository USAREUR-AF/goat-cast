package io.goatcast.sdk.stanag4609;

import io.goatcast.sdk.GoatCastTransmitter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Streams a recorded NATO STANAG 4609 {@code .ts} file into a {@link GoatCastTransmitter},
 * pacing transmission accurately using embedded 90 kHz video/KLV Presentation Time Stamps (PTS)
 * (with automatic nominal byte-rate fallback when PTS is absent) and optional seamless looping.
 */
public final class Stanag4609TsFileStreamer {

    private Stanag4609TsFileStreamer() {}

    /**
     * Streams {@code tsFile} through {@code transmitter} until EOF (or continuously while
     * {@code loop == true}) until {@code stopSignal.getAsBoolean()} returns {@code true}.
     *
     * @param tsFile          path to STANAG 4609 {@code .ts} file
     * @param transmitter     started {@link GoatCastTransmitter}
     * @param streamId        logical stream identifier (fallback if KLV callsign is absent)
     * @param speedMultiplier {@code 1.0} for real-time PTS pacing, {@code > 1.0} faster, {@code <= 0} unthrottled burst
     * @param loop            whether to loop back to byte 0 upon reaching EOF
     * @param stopSignal      cancellation check (nullable)
     * @param progressCb      optional status listener (nullable)
     */
    public static void streamFile(
            Path tsFile,
            GoatCastTransmitter transmitter,
            String streamId,
            double speedMultiplier,
            boolean loop,
            BooleanSupplier stopSignal,
            Consumer<String> progressCb) throws IOException {
        if (tsFile == null || !Files.isRegularFile(tsFile)) {
            throw new IOException("STANAG 4609 .ts file not found: " + tsFile);
        }
        String sid = (streamId != null && !streamId.isBlank())
                ? streamId.trim()
                : stripExt(tsFile.getFileName().toString());

        int pass = 0;
        do {
            pass++;
            if (progressCb != null) {
                progressCb.accept("Streaming '" + tsFile.getFileName() + "' (pass " + pass + ")...");
            }
            streamSinglePass(tsFile, transmitter, sid, speedMultiplier, stopSignal);
            transmitter.flushStream(sid);
            if (loop && !isStopped(stopSignal)) {
                try {
                    Thread.sleep(150L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } while (loop && !isStopped(stopSignal) && !Thread.currentThread().isInterrupted());
    }

    private static void streamSinglePass(
            Path tsFile,
            GoatCastTransmitter transmitter,
            String streamId,
            double speedMultiplier,
            BooleanSupplier stopSignal) throws IOException {
        byte[] buf = new byte[7 * MpegTsDemuxer.TS_PACKET_SIZE]; // standard 1316-byte STANAG chunk
        long startWallNs = System.nanoTime();
        long firstPts90k = -1L;
        long lastPts90k = -1L;
        long bytesSentInPass = 0L;

        try (InputStream in = Files.newInputStream(tsFile)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                if (isStopped(stopSignal) || Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (speedMultiplier > 0.0) {
                    long pktPts = scanChunkPts90k(buf, n);
                    if (pktPts >= 0L) {
                        if (firstPts90k < 0L || (lastPts90k >= 0L && pktPts < lastPts90k - 45_000L)) {
                            firstPts90k = pktPts;
                            startWallNs = System.nanoTime();
                        }
                        lastPts90k = pktPts;
                        double mediaElapsedSec = (pktPts - firstPts90k) / 90_000.0;
                        long targetWallNs = (long) ((mediaElapsedSec / speedMultiplier) * 1_000_000_000.0);
                        long actualWallNs = System.nanoTime() - startWallNs;
                        long sleepMs = (targetWallNs - actualWallNs) / 1_000_000L;
                        if (sleepMs > 2L && sleepMs < 2_500L) {
                            sleepInterruptibly(sleepMs, stopSignal);
                        }
                    } else if (firstPts90k < 0L) {
                        // Fallback ~4 Mbps nominal pacing if stream omits PES PTS
                        double nominalBps = 500_000.0 * speedMultiplier;
                        long targetWallNs = (long) ((bytesSentInPass / nominalBps) * 1_000_000_000.0);
                        long actualWallNs = System.nanoTime() - startWallNs;
                        long sleepMs = (targetWallNs - actualWallNs) / 1_000_000L;
                        if (sleepMs > 3L && sleepMs < 500L) {
                            sleepInterruptibly(sleepMs, stopSignal);
                        }
                    }
                }
                transmitter.feedTsBytes(streamId, buf, 0, n);
                bytesSentInPass += n;
            }
        }
    }

    private static long scanChunkPts90k(byte[] buf, int len) {
        for (int p = 0; p + MpegTsDemuxer.TS_PACKET_SIZE <= len; p += MpegTsDemuxer.TS_PACKET_SIZE) {
            if (buf[p] != MpegTsDemuxer.TS_SYNC_BYTE) continue;
            int b1 = buf[p + 1] & 0xFF;
            int b3 = buf[p + 3] & 0xFF;
            boolean pusi = (b1 & 0x40) != 0;
            if (!pusi) continue;
            int afc = (b3 >>> 4) & 0x03;
            if (afc == 2) continue;
            int off = p + 4;
            if (afc == 3) {
                off += 1 + (buf[off] & 0xFF);
            }
            if (off + 14 <= p + MpegTsDemuxer.TS_PACKET_SIZE
                    && buf[off] == 0x00 && buf[off + 1] == 0x00 && buf[off + 2] == 0x01) {
                int streamId = buf[off + 3] & 0xFF;
                if (streamId >= 0xE0 && streamId <= 0xEF) { // Video PES
                    int flags2 = buf[off + 7] & 0xFF;
                    int hdrLen = buf[off + 8] & 0xFF;
                    if ((flags2 & 0x80) != 0 && hdrLen >= 5) {
                        long p32_30 = (buf[off + 9] >>> 1) & 0x07L;
                        long p29_15 = ((buf[off + 10] & 0xFFL) << 7) | ((buf[off + 11] >>> 1) & 0x7FL);
                        long p14_0 = ((buf[off + 12] & 0xFFL) << 7) | ((buf[off + 13] >>> 1) & 0x7FL);
                        return (p32_30 << 30) | (p29_15 << 15) | p14_0;
                    }
                }
            }
        }
        return -1L;
    }

    private static void sleepInterruptibly(long totalMs, BooleanSupplier stopSignal) {
        long deadline = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < deadline) {
            if (isStopped(stopSignal) || Thread.currentThread().isInterrupted()) return;
            long step = Math.min(25L, Math.max(1L, deadline - System.currentTimeMillis()));
            try {
                Thread.sleep(step);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private static boolean isStopped(BooleanSupplier stopSignal) {
        return stopSignal != null && stopSignal.getAsBoolean();
    }

    private static String stripExt(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }
}
