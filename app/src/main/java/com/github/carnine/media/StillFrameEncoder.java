package com.github.carnine.media;

import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import java.nio.ByteBuffer;

/**
 * 把一张静态图编码成一帧 H.264（IDR，Annex-B，带 SPS/PPS）。
 *
 * <p>只用于「画面加载中」占位帧：进来先给仪表一帧，等 CarLife 真画面到了再覆盖。
 */
public final class StillFrameEncoder {

    private static final int BITRATE = 1_500_000;

    private StillFrameEncoder() {
    }

    /** @return Annex-B 的一帧（含 SPS/PPS），失败抛异常。 */
    public static byte[] encode(Bitmap bitmap) throws Exception {
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();

        MediaFormat format = MediaFormat.createVideoFormat("video/avc", w, h);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar);
        format.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 20);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        try {
            format.setInteger(MediaFormat.KEY_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
        } catch (Exception ignored) {
            // 个别编码器不支持显式 profile，用默认即可。
        }

        byte[] nv12 = toNv12(bitmap);
        MediaCodec codec = MediaCodec.createEncoderByType("video/avc");
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();

            int inIndex = codec.dequeueInputBuffer(1_000_000);
            if (inIndex < 0) {
                throw new IllegalStateException("拿不到编码输入缓冲");
            }
            ByteBuffer in = codec.getInputBuffer(inIndex);
            if (in == null) {
                throw new IllegalStateException("输入缓冲为 null");
            }
            in.clear();
            in.put(nv12);
            codec.queueInputBuffer(inIndex, 0, nv12.length, 0, MediaCodec.BUFFER_FLAG_KEY_FRAME);

            byte[] config = null;
            byte[] frame = null;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = System.currentTimeMillis() + 3_000;
            while ((frame == null || config == null) && System.currentTimeMillis() < deadline) {
                int outIndex = codec.dequeueOutputBuffer(info, 500_000);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    ByteBuffer csd0 = codec.getOutputFormat().getByteBuffer("csd-0");
                    ByteBuffer csd1 = codec.getOutputFormat().getByteBuffer("csd-1");
                    if (csd0 != null) {
                        config = merge(csd0, csd1);
                    }
                    continue;
                }
                if (outIndex < 0) {
                    continue;
                }
                ByteBuffer out = codec.getOutputBuffer(outIndex);
                if (out != null && info.size > 0) {
                    byte[] data = new byte[info.size];
                    out.position(info.offset);
                    out.limit(info.offset + info.size);
                    out.get(data);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        config = data;
                    } else {
                        frame = data;
                    }
                }
                codec.releaseOutputBuffer(outIndex, false);
            }

            if (frame == null) {
                throw new IllegalStateException("3 秒内没有编码输出");
            }
            if (config != null) {
                // 编码器把 SPS/PPS 单独吐出时，IDR 帧本身往往不带，必须拼回去。
                return concat(config, frame);
            }
            return frame;
        } finally {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            codec.release();
        }
    }

    private static boolean containsSps(byte[] annexB) {
        for (byte b : annexB) {
            if ((b & 0x1F) == 7) {
                return true;
            }
        }
        return false;
    }

    private static byte[] merge(ByteBuffer a, ByteBuffer b) {
        int la = a.remaining();
        int lb = b == null ? 0 : b.remaining();
        byte[] out = new byte[la + lb];
        a.get(out, 0, la);
        if (b != null) {
            b.get(out, la, lb);
        }
        return out;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    /** ARGB → NV12（Y 平面 + 交错 UV），按 848×480 的 4:2:0 采样。 */
    private static byte[] toNv12(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        byte[] out = new byte[w * h * 3 / 2];
        int[] argb = new int[w * h];
        bmp.getPixels(argb, 0, w, 0, 0, w, h);

        int yOff = 0;
        for (int j = 0; j < h; j++) {
            for (int i = 0; i < w; i++) {
                int c = argb[j * w + i];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;
                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                out[yOff++] = (byte) Math.max(0, Math.min(255, y));
            }
        }
        for (int j = 0; j < h; j += 2) {
            for (int i = 0; i < w; i += 2) {
                int c1 = argb[j * w + i];
                int c2 = argb[j * w + Math.min(i + 1, w - 1)];
                int r = ((c1 >> 16) & 0xFF) + ((c2 >> 16) & 0xFF);
                int g = ((c1 >> 8) & 0xFF) + ((c2 >> 8) & 0xFF);
                int b = (c1 & 0xFF) + (c2 & 0xFF);
                r /= 2;
                g /= 2;
                b /= 2;
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;
                out[yOff++] = (byte) Math.max(0, Math.min(255, u));
                out[yOff++] = (byte) Math.max(0, Math.min(255, v));
            }
        }
        return out;
    }
}
