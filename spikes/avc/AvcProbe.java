// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

/** Decode the guest's fixed AVC clip and send back tightly packed NV12 frames. */
public final class AvcProbe {
    private static final int W = 304, H = 192, FRAMES = 12, STEP_US = 40000;
    private static final int EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM;

    private static byte[] nal(DataInputStream in, int type) throws IOException {
        int size = in.readInt();
        if (size < 5 || size > 65536) throw new IOException("Bad NAL size " + size);
        byte[] data = new byte[size];
        in.readFully(data);
        int actual = data[4] & 31;
        if (ByteBuffer.wrap(data).getInt() != 1 || actual != type)
            throw new IOException("Expected Annex B NAL type " + type);
        return data;
    }

    private static String decoder(MediaFormat format) throws IOException {
        MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        for (MediaCodecInfo info : list.getCodecInfos()) {
            if (info.isEncoder() || info.isAlias() || !info.isHardwareAccelerated()) continue;
            for (String type : info.getSupportedTypes()) {
                if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(type)
                        && info.getCapabilitiesForType(type).isFormatSupported(format))
                    return info.getName();
            }
        }
        throw new IOException("No hardware AVC decoder with flexible YUV420");
    }

    private static void copy(Image image, CameraYuv packer, byte[] dst) throws IOException {
        if (image == null || image.getFormat() != ImageFormat.YUV_420_888)
            throw new IOException("No readable YUV_420_888 image");
        Rect crop = image.getCropRect();
        if (crop.left != 0 || crop.top != 0 || crop.width() != W || crop.height() != H)
            throw new IOException("Unsupported crop " + crop);
        Image.Plane[] p = image.getPlanes();
        packer.copy(dst, 0, p[0].getBuffer(), p[0].getRowStride(), p[0].getPixelStride(),
                p[1].getBuffer(), p[1].getRowStride(), p[1].getPixelStride(),
                p[2].getBuffer(), p[2].getRowStride(), p[2].getPixelStride());
    }

    private static int decode(DataInputStream in, DataOutputStream out) throws IOException {
        // Read the entire request before writing anything back: both pipes have finite capacity.
        if (in.readInt() != 0x41564331) throw new IOException("Bad AVC1 header");
        MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, W, H);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(nal(in, 7)));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(nal(in, 8)));
        byte[][] frames = new byte[FRAMES][];
        for (int i = 0; i < FRAMES; i++) {
            if (in.readInt() != i * STEP_US) throw new IOException("Bad input PTS at " + i);
            frames[i] = nal(in, i == 0 ? 5 : 1);
        }

        CameraYuv packer = new CameraYuv(W, H, 0);
        byte[] nv12 = new byte[W * H * 3 / 2];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        MediaCodec codec = MediaCodec.createByCodecName(decoder(format));
        try {
            System.out.println("AVC decoder=" + codec.getName());
            codec.configure(format, null, null, 0);
            codec.start();
            int sent = 0, received = 0;
            boolean inputEos = false;
            while (true) {
                int i = inputEos ? -1 : codec.dequeueInputBuffer(5000);
                if (i >= 0) {
                    if (sent == FRAMES) {
                        codec.queueInputBuffer(i, 0, 0, 0, EOS);
                        inputEos = true;
                    } else {
                        codec.getInputBuffer(i).put(frames[sent]);
                        codec.queueInputBuffer(i, 0, frames[sent].length, sent * STEP_US, 0);
                        sent++;
                    }
                }
                int j = codec.dequeueOutputBuffer(info, 5000);
                if (j < 0) continue;
                boolean frame = info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                try {
                    if (frame) {
                        if (received >= sent || info.presentationTimeUs != received * STEP_US)
                            throw new IOException("Bad output PTS " + info.presentationTimeUs + " at " + received);
                        try (Image image = codec.getOutputImage(j)) { copy(image, packer, nv12); }
                    }
                } finally {
                    codec.releaseOutputBuffer(j, false);
                }
                if (frame) {
                    out.writeInt((int) info.presentationTimeUs);
                    out.write(nv12);
                    received++;
                }
                if ((info.flags & EOS) != 0) break;
            }
            if (!inputEos || received != FRAMES) throw new IOException("Early EOS at frame " + received);
            return received;
        } finally {
            codec.release();
        }
    }

    private static void run(String[] args) throws Exception {
        Process guest = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        int frames;
        try (DataInputStream in = new DataInputStream(guest.getInputStream())) {
            try (DataOutputStream out = new DataOutputStream(guest.getOutputStream())) {
                frames = decode(in, out);
            }
            // A successful write to a pipe does not imply the guest validated the last frame.
            if (in.readInt() != 0x444f4e45 || in.read() != -1) throw new IOException("Expected DONE");
        } finally {
            // Closing the pipes signals EOF. The app-UID timeout also bounds a stuck guest.
            guest.waitFor();
        }
        if (guest.exitValue() != 0) throw new IOException("Guest exited " + guest.exitValue());
        System.out.println("ok AVC frames=" + frames);
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception e) {
            e.printStackTrace();
            System.exit(1);
        }
    }
}
