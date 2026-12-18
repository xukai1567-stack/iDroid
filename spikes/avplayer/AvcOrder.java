// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo.CodecCapabilities;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
import android.os.SystemClock;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.zip.CRC32;

/** API 31+. Submit exactly one AVC packet at a time and verify its tag before advancing. */
public final class AvcOrder {
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final String ORDER = "vendor.qti-ext-dec-picture-order.enable";

    private static int picture(MediaCodec codec, int tag) throws IOException {
        // 不送下一包或 EOS，格式变更也不能重置等待期限。
        long deadline = SystemClock.elapsedRealtime() + 250;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long left;
        while ((left = deadline - SystemClock.elapsedRealtime()) > 0) {
            int out = codec.dequeueOutputBuffer(info, left * 1000);
            if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && codec.getOutputFormat().getInteger(
                    MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL)
                throw new IOException("Unexpected full-range output");
            if (out < 0) continue;
            if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) throw new IOException("Early EOS");
            if (info.size == 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                codec.releaseOutputBuffer(out, false);
                continue;
            }
            if (info.presentationTimeUs != tag * 1000L)
                throw new IOException("Expected tag=" + tag + ", got PTS=" + info.presentationTimeUs);
            return out;
        }
        throw new IOException("No picture in 250 ms for tag=" + tag);
    }

    private static ByteBuffer origin(Image.Plane p, int x, int y) {
        ByteBuffer b = p.getBuffer();
        b.position(b.position() + y * p.getRowStride() + x * p.getPixelStride());
        return b;
    }

    private static void decode(MediaExtractor input, MediaFormat track, boolean baseline) throws IOException {
        int w = track.getInteger(MediaFormat.KEY_WIDTH), h = track.getInteger(MediaFormat.KEY_HEIGHT);
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || ((w | h) & 1) != 0 ||
                track.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL)
            throw new IOException("Expected even, limited-range AVC");
        MediaFormat format = MediaFormat.createVideoFormat(AVC, w, h);
        format.setByteBuffer("csd-0", track.getByteBuffer("csd-0"));
        format.setByteBuffer("csd-1", track.getByteBuffer("csd-1"));
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, CodecCapabilities.COLOR_FormatYUV420Flexible);
        CameraYuv packer = new CameraYuv(w, h, 0);
        byte[] pixels = new byte[w * h * 3 / 2];
        MediaCodec codec = VideoDecoderLink.decoder(format, AVC, false);
        try {
            if (!codec.getSupportedVendorParameters().contains(ORDER))
                throw new IOException("Selected hardware AVC decoder does not advertise " + ORDER);
            System.out.println("decoder=" + codec.getName() + " mode=" + (baseline ? "default" : "decode-order"));
            if (baseline) {
                codec.configure(format, null, null, 0);
                codec.start();
            } else if (!VideoDecoderLink.startDecoder(codec, format)) {
                throw new IOException("Decoder did not enable decode order");
            }
            int tag = 0;
            do {
                int index = codec.dequeueInputBuffer(500000);
                if (index < 0) throw new IOException("No input buffer");
                int size = input.readSampleData(codec.getInputBuffer(index), 0);
                if (size <= 0) throw new IOException("Empty AVC packet");
                codec.queueInputBuffer(index, 0, size, ++tag * 1000L, 0);
                int out = picture(codec, tag);
                try (Image image = codec.getOutputImage(out)) {
                    if (image == null || image.getFormat() != ImageFormat.YUV_420_888)
                        throw new IOException("Expected readable 8-bit YUV");
                    Rect c = image.getCropRect();
                    if (c.width() != w || c.height() != h || ((c.left | c.top) & 1) != 0)
                        throw new IOException("Unsupported crop");
                    Image.Plane[] p = image.getPlanes();
                    packer.copy(pixels, 0,
                            origin(p[0], c.left, c.top), p[0].getRowStride(), p[0].getPixelStride(),
                            origin(p[1], c.left / 2, c.top / 2), p[1].getRowStride(), p[1].getPixelStride(),
                            origin(p[2], c.left / 2, c.top / 2), p[2].getRowStride(), p[2].getPixelStride());
                } finally {
                    codec.releaseOutputBuffer(out, false);
                }
                CRC32 crc = new CRC32();
                crc.update(pixels, 0, w * h);
                long y = crc.getValue();
                crc.reset();
                crc.update(pixels, w * h, w * h / 2);
                System.out.printf(Locale.ROOT, "tag=%d y=%08x uv=%08x%n", tag, y, crc.getValue());
            } while (input.advance());
        } finally {
            codec.release();
        }
    }

    public static void main(String[] args) {
        MediaExtractor input = new MediaExtractor();
        try {
            if (Build.VERSION.SDK_INT < 31 || !(args.length == 1 || args.length == 2 && "--default".equals(args[1])))
                throw new IOException("API 31+: AvcOrder FILE.mp4 [--default]");
            try (FileInputStream file = new FileInputStream(args[0])) {
                input.setDataSource(file.getFD());
            }
            for (int i = 0; i < input.getTrackCount(); i++) {
                MediaFormat track = input.getTrackFormat(i);
                if (AVC.equals(track.getString(MediaFormat.KEY_MIME))) {
                    input.selectTrack(i);
                    decode(input, track, args.length == 2);
                    return;
                }
            }
            throw new IOException("No AVC track");
        } catch (IOException | RuntimeException e) {
            System.err.println("FAIL " + e);
        } finally {
            input.release();
        }
        System.exit(1);
    }
}
