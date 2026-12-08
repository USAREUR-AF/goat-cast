package io.goatcast.sdk.stanag4609;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.swscale.SwsContext;
import org.bytedeco.javacpp.BytePointer;
import org.bytedeco.javacpp.DoublePointer;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.util.ArrayList;
import java.util.List;

import static org.bytedeco.ffmpeg.global.avcodec.*;
import static org.bytedeco.ffmpeg.global.avutil.*;
import static org.bytedeco.ffmpeg.global.swscale.*;

/**
 * Stateful, zero-disk-I/O real-time STANAG 4609 video elementary stream decoder
 * (H.264 {@code 0x1B}, H.265/HEVC {@code 0x24}, and MPEG-2 {@code 0x02}) that converts
 * PUSI-delimited Video Access Units directly into {@link BufferedImage} frames.
 */
public final class Stanag4609VideoDecoder implements AutoCloseable {

    private int activeStreamType = -1;
    private AVCodecContext codecCtx;
    private AVFrame frame;
    private AVFrame bgrFrame;
    private AVPacket pkt;
    private SwsContext swsCtx;
    private BytePointer bgrBuffer;
    private int lastW = -1;
    private int lastH = -1;
    private int lastPixFmt = -1;

    static {
        av_log_set_level(AV_LOG_ERROR);
    }

    /**
     * Feeds a demultiplexed Annex-B Video Access Unit and returns any decoded
     * {@link BufferedImage} frames ({@code TYPE_3BYTE_BGR}) immediately.
     */
    public synchronized List<BufferedImage> decodeAccessUnit(int videoStreamType, byte[] elementaryBytes) {
        if (elementaryBytes == null || elementaryBytes.length == 0) {
            return List.of();
        }
        if (videoStreamType != activeStreamType || codecCtx == null) {
            openCodec(videoStreamType);
        }
        if (codecCtx == null) {
            return List.of();
        }

        List<BufferedImage> decoded = new ArrayList<>(2);
        byte[] padded = new byte[elementaryBytes.length + AV_INPUT_BUFFER_PADDING_SIZE];
        System.arraycopy(elementaryBytes, 0, padded, 0, elementaryBytes.length);

        BytePointer inPtr = new BytePointer(padded);
        try {
            av_packet_unref(pkt);
            pkt.data(inPtr.position(0));
            pkt.size(elementaryBytes.length);
            if (avcodec_send_packet(codecCtx, pkt) >= 0) {
                while (avcodec_receive_frame(codecCtx, frame) >= 0) {
                    BufferedImage img = convertFrameToImage(frame);
                    if (img != null) {
                        decoded.add(img);
                    }
                }
            }
            av_packet_unref(pkt);
        } finally {
            inPtr.deallocate();
        }
        return decoded;
    }

    /**
     * Flushes any B-frame reordered frames held inside the decoder at end-of-stream.
     */
    public synchronized List<BufferedImage> flush() {
        if (codecCtx == null) {
            return List.of();
        }
        List<BufferedImage> decoded = new ArrayList<>(2);
        if (avcodec_send_packet(codecCtx, (AVPacket) null) >= 0) {
            while (avcodec_receive_frame(codecCtx, frame) >= 0) {
                BufferedImage img = convertFrameToImage(frame);
                if (img != null) {
                    decoded.add(img);
                }
            }
        }
        avcodec_flush_buffers(codecCtx);
        return decoded;
    }

    public synchronized void reset() {
        closeNative();
        activeStreamType = -1;
    }

    private BufferedImage convertFrameToImage(AVFrame f) {
        int w = f.width();
        int h = f.height();
        int fmt = f.format();
        if (w <= 0 || h <= 0) {
            return null;
        }
        if (swsCtx == null || w != lastW || h != lastH || fmt != lastPixFmt) {
            if (bgrBuffer != null) { av_free(bgrBuffer); bgrBuffer = null; }
            if (bgrFrame != null) { av_frame_free(bgrFrame); bgrFrame = null; }
            if (swsCtx != null) { sws_freeContext(swsCtx); swsCtx = null; }

            swsCtx = sws_getContext(
                    w, h, fmt,
                    w, h, AV_PIX_FMT_BGR24,
                    SWS_BILINEAR, null, null, (DoublePointer) null);
            bgrFrame = av_frame_alloc();
            int numBytes = av_image_get_buffer_size(AV_PIX_FMT_BGR24, w, h, 1);
            bgrBuffer = new BytePointer(av_malloc(numBytes));
            av_image_fill_arrays(bgrFrame.data(), bgrFrame.linesize(),
                    bgrBuffer, AV_PIX_FMT_BGR24, w, h, 1);
            lastW = w;
            lastH = h;
            lastPixFmt = fmt;
        }
        sws_scale(swsCtx, f.data(), f.linesize(), 0, h, bgrFrame.data(), bgrFrame.linesize());
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        byte[] dst = ((DataBufferByte) out.getRaster().getDataBuffer()).getData();
        int stride = bgrFrame.linesize(0);
        BytePointer dp = bgrFrame.data(0);
        if (stride == w * 3) {
            dp.position(0).get(dst, 0, w * h * 3);
        } else {
            for (int row = 0; row < h; row++) {
                dp.position((long) row * stride).get(dst, row * w * 3, w * 3);
            }
        }
        return out;
    }

    private void openCodec(int videoStreamType) {
        closeNative();
        int codecId = switch (videoStreamType) {
            case 0x24 -> AV_CODEC_ID_HEVC;
            case 0x02 -> AV_CODEC_ID_MPEG2VIDEO;
            default -> AV_CODEC_ID_H264;
        };
        AVCodec codec = avcodec_find_decoder(codecId);
        if (codec == null) {
            return;
        }
        codecCtx = avcodec_alloc_context3(codec);
        codecCtx.flags(codecCtx.flags() | AV_CODEC_FLAG_LOW_DELAY);
        codecCtx.flags2(codecCtx.flags2() | AV_CODEC_FLAG2_FAST);
        codecCtx.thread_count(1); // single-thread low-delay avoids multi-frame slice/frame lag
        if (avcodec_open2(codecCtx, codec, (AVDictionary) null) < 0) {
            avcodec_free_context(codecCtx);
            codecCtx = null;
            return;
        }
        frame = av_frame_alloc();
        pkt = av_packet_alloc();
        activeStreamType = videoStreamType;
    }

    private void closeNative() {
        if (bgrBuffer != null) { av_free(bgrBuffer); bgrBuffer = null; }
        if (swsCtx != null) { sws_freeContext(swsCtx); swsCtx = null; }
        if (pkt != null) { av_packet_free(pkt); pkt = null; }
        if (bgrFrame != null) { av_frame_free(bgrFrame); bgrFrame = null; }
        if (frame != null) { av_frame_free(frame); frame = null; }
        if (codecCtx != null) { avcodec_free_context(codecCtx); codecCtx = null; }
        lastW = -1;
        lastH = -1;
        lastPixFmt = -1;
    }

    @Override
    public synchronized void close() {
        closeNative();
    }
}
