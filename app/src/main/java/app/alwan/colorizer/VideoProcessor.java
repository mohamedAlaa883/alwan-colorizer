package app.alwan.colorizer;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;

import java.io.File;
import java.io.IOException;
import java.nio.Buffer;
import java.nio.ByteBuffer;

/**
 * Decodes the video frame by frame, keeps every luma plane as it is, writes new chroma planes and
 * encodes the result as H.264. The sound track is copied without re-encoding.
 */
final class VideoProcessor {
    interface Listener {
        boolean cancelled();

        /** done is 0..1. preview, when not null, is an upright n*n picture of the current frame. */
        void progress(float done, int[] preview, int n);
    }

    static final class Cancelled extends Exception {
    }

    private static final long WAIT_US = 10_000;

    private final Context context;
    private final Uri input;
    private final File output;
    private final FrameColorizer colorizer;
    private final Listener listener;

    private MediaExtractor video;
    private MediaExtractor audio;
    private MediaCodec decoder;
    private MediaCodec encoder;
    private MediaMuxer muxer;
    private MediaFormat audioFormat;
    private int videoOut = -1;
    private int audioOut = -1;
    private boolean muxing;
    private boolean audioDone;
    private long lastAudioUs = -1;
    private final ByteBuffer audioBuffer = ByteBuffer.allocateDirect(1 << 20);
    private final MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo encoded = new MediaCodec.BufferInfo();

    private int rotation;
    private int fps = 30;
    private long durationUs;
    private int width;
    private int height;
    private int outWidth;
    private int outHeight;
    private boolean hd;
    private boolean fullRange;
    private int frames;

    /** True when the source had sound that the MP4 container could not take. */
    boolean soundDropped;

    VideoProcessor(Context context, Uri input, File output, FrameColorizer colorizer, Listener listener) {
        this.context = context;
        this.input = input;
        this.output = output;
        this.colorizer = colorizer;
        this.listener = listener;
    }

    void run() throws Exception {
        try {
            open();
            transcode();
            muxer.stop();
        } finally {
            close();
        }
    }

    private void open() throws IOException {
        rotation = Frames.rotation(context, input);
        video = new MediaExtractor();
        video.setDataSource(context, input, null);
        int videoTrack = -1;
        int audioTrack = -1;
        for (int i = 0; i < video.getTrackCount(); i++) {
            String mime = video.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
            if (mime == null) continue;
            if (videoTrack < 0 && mime.startsWith("video/")) videoTrack = i;
            else if (audioTrack < 0 && mime.startsWith("audio/")) audioTrack = i;
        }
        if (videoTrack < 0) throw new IOException("الملف ده مفيهوش فيديو");
        video.selectTrack(videoTrack);
        MediaFormat format = video.getTrackFormat(videoTrack);
        if (format.containsKey(MediaFormat.KEY_DURATION)) durationUs = format.getLong(MediaFormat.KEY_DURATION);
        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            try {
                fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
            } catch (ClassCastException e) {
                fps = Math.round(format.getFloat(MediaFormat.KEY_FRAME_RATE));
            }
        }
        if (fps < 1 || fps > 120) fps = 30;

        if (audioTrack >= 0) {
            audio = new MediaExtractor();
            audio.setDataSource(context, input, null);
            audio.selectTrack(audioTrack);
            audioFormat = audio.getTrackFormat(audioTrack);
        }

        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
        decoder.configure(format, null, null, 0);
        decoder.start();

        muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        muxer.setOrientationHint(rotation);
    }

    private void transcode() throws Exception {
        MediaCodec.BufferInfo decoded = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        long lastUs = -1;
        int idle = 0;
        byte[] luma = null;
        byte[] outY = null;

        while (!outputDone) {
            if (listener.cancelled()) throw new Cancelled();
            if (!inputDone) {
                int in = decoder.dequeueInputBuffer(WAIT_US);
                if (in >= 0) {
                    ByteBuffer buffer = decoder.getInputBuffer(in);
                    int size = video.readSampleData(buffer, 0);
                    if (size < 0) {
                        decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(in, 0, size, video.getSampleTime(), 0);
                        video.advance();
                    }
                }
            }

            int out = decoder.dequeueOutputBuffer(decoded, WAIT_US);
            if (out >= 0) {
                idle = 0;
                boolean end = (decoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                if (decoded.size > 0) {
                    Image image = decoder.getOutputImage(out);
                    if (image == null || image.getFormat() != ImageFormat.YUV_420_888) {
                        throw new IOException("صيغة الفيديو دي مش مدعومة على الموبايل ده");
                    }
                    if (encoder == null) {
                        startEncoder(image.getCropRect(), decoder.getOutputFormat(out));
                        luma = new byte[width * height];
                        outY = new byte[outWidth * outHeight];
                    }
                    readLuma(image, luma);
                    image.close();
                    // The MP4 writer needs timestamps that start at zero or later and always increase.
                    lastUs = Math.max(lastUs + 1, decoded.presentationTimeUs);
                    encodeFrame(luma, outY, lastUs);
                }
                decoder.releaseOutputBuffer(out, false);
                if (end) outputDone = true;
            } else if (inputDone && ++idle > 500) {
                outputDone = true; // Some decoders never flag the last frame.
            }
            if (encoder != null) drain(false);
        }

        if (encoder == null || frames == 0) throw new IOException("مقدرتش أقرأ أي فريم من الفيديو");
        encoder.queueInputBuffer(encoderInput(), 0, 0, lastUs + 1_000_000L / fps,
                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        drain(true);
        copySound(Long.MAX_VALUE);
    }

    private void startEncoder(Rect crop, MediaFormat decodedFormat) throws IOException {
        width = crop.width();
        height = crop.height();
        if (decodedFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
            fullRange = decodedFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL;
        }

        encoder = MediaCodec.createEncoderByType("video/avc");
        MediaCodecInfo.VideoCapabilities limits = encoder.getCodecInfo()
                .getCapabilitiesForType("video/avc").getVideoCapabilities();
        int alignW = Math.max(2, limits.getWidthAlignment());
        int alignH = Math.max(2, limits.getHeightAlignment());
        // 720p at most; smaller again if this phone's encoder cannot take it.
        float scale = Math.min(1f, Math.min(1280f / Math.max(width, height), 720f / Math.min(width, height)));
        for (int attempt = 0; attempt < 4; attempt++) {
            outWidth = Math.max(alignW, (int) (width * scale) / alignW * alignW);
            outHeight = Math.max(alignH, (int) (height * scale) / alignH * alignH);
            if (limits.isSizeSupported(outWidth, outHeight)) break;
            scale *= 0.75f;
        }
        hd = Math.min(outWidth, outHeight) >= 720;

        MediaFormat format = MediaFormat.createVideoFormat("video/avc", outWidth, outHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
        int bitRate = (int) Math.max(1_500_000L, Math.min(12_000_000L, (long) outWidth * outHeight * fps / 5));
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        format.setInteger(MediaFormat.KEY_COLOR_STANDARD,
                hd ? MediaFormat.COLOR_STANDARD_BT709 : MediaFormat.COLOR_STANDARD_BT601_NTSC);
        format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
        format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
    }

    private void readLuma(Image image, byte[] target) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        Rect crop = image.getCropRect();
        int base = buffer.position();
        for (int y = 0; y < height; y++) {
            int start = base + (crop.top + y) * rowStride + crop.left * pixelStride;
            if (pixelStride == 1) {
                ((Buffer) buffer).position(start);
                buffer.get(target, y * width, width);
            } else {
                for (int x = 0; x < width; x++) target[y * width + x] = buffer.get(start + x * pixelStride);
            }
        }
        if (fullRange) {
            for (int i = 0; i < target.length; i++) {
                target[i] = (byte) (16 + ((target[i] & 255) * 219 + 127) / 255);
            }
        }
    }

    private void encodeFrame(byte[] luma, byte[] outY, long timeUs) throws Exception {
        int n = colorizer.n;
        ColorMath.resize(luma, width, height, outY, outWidth, outHeight);

        // The network sees an upright square; its colours are then turned back to the stored orientation.
        float[] stored = new float[n * n];
        ColorMath.downscale(outY, outWidth, outHeight, stored, n);
        float[] upright = new float[n * n];
        ColorMath.rotate(stored, upright, n, rotation);
        boolean fresh = colorizer.update(upright, hd);

        byte[] u = new byte[n * n];
        byte[] v = new byte[n * n];
        int back = (360 - rotation) % 360;
        ColorMath.rotate(colorizer.u, u, n, back);
        ColorMath.rotate(colorizer.v, v, n, back);

        int cw = outWidth / 2;
        int ch = outHeight / 2;
        byte[] planeU = new byte[cw * ch];
        byte[] planeV = new byte[cw * ch];
        ColorMath.resize(u, n, n, planeU, cw, ch);
        ColorMath.resize(v, n, n, planeV, cw, ch);

        for (int i = 0; i < outY.length; i++) outY[i] = colorizer.lumaTable[outY[i] & 255];

        int in = encoderInput();
        int capacity = encoder.getInputBuffer(in).capacity();
        Image image = encoder.getInputImage(in);
        if (image == null) throw new IOException("الإنكودر في الموبايل ده مش مدعوم");
        writePlane(image.getPlanes()[0], outY, outWidth, outHeight);
        writePlane(image.getPlanes()[1], planeU, cw, ch);
        writePlane(image.getPlanes()[2], planeV, cw, ch);
        // The whole buffer: rows may be padded, so width*height*3/2 can be too small.
        encoder.queueInputBuffer(in, 0, capacity, timeUs, 0);
        frames++;

        float done = durationUs > 0 ? Math.min(1f, (float) timeUs / durationUs) : 0f;
        listener.progress(done, fresh ? colorizer.render(upright, hd) : null, n);
    }

    private static void writePlane(Image.Plane plane, byte[] source, int w, int h) {
        ByteBuffer buffer = plane.getBuffer();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        int base = buffer.position();
        for (int y = 0; y < h; y++) {
            int start = base + y * rowStride;
            if (pixelStride == 1) {
                ((Buffer) buffer).position(start);
                buffer.put(source, y * w, w);
            } else {
                // U and V may share one buffer, so only touch every pixelStride-th byte.
                for (int x = 0; x < w; x++) buffer.put(start + x * pixelStride, source[y * w + x]);
            }
        }
    }

    private int encoderInput() throws Exception {
        for (int attempt = 0; attempt < 1000; attempt++) {
            int in = encoder.dequeueInputBuffer(WAIT_US);
            if (in >= 0) return in;
            if (listener.cancelled()) throw new Cancelled();
            drain(false);
        }
        throw new IOException("الإنكودر وقف عن الاستجابة");
    }

    private void drain(boolean toEnd) throws Exception {
        int idle = 0;
        while (true) {
            int out = encoder.dequeueOutputBuffer(encoded, toEnd ? WAIT_US : 0);
            if (out == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!toEnd) return;
                if (listener.cancelled()) throw new Cancelled();
                if (++idle > 1000) throw new IOException("الإنكودر وقف عن الاستجابة");
            } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                startMuxer(encoder.getOutputFormat());
            } else if (out >= 0) {
                idle = 0;
                if ((encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encoded.size > 0) {
                    ByteBuffer data = encoder.getOutputBuffer(out);
                    ((Buffer) data).position(encoded.offset);
                    ((Buffer) data).limit(encoded.offset + encoded.size);
                    copySound(encoded.presentationTimeUs);
                    muxer.writeSampleData(videoOut, data, encoded);
                }
                boolean end = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                encoder.releaseOutputBuffer(out, false);
                if (end) return;
            }
        }
    }

    private void startMuxer(MediaFormat encodedFormat) {
        videoOut = muxer.addTrack(encodedFormat);
        if (audio != null) {
            try {
                audioOut = muxer.addTrack(audioFormat);
            } catch (IllegalArgumentException | IllegalStateException e) {
                soundDropped = true;
            }
        }
        muxer.start();
        muxing = true;
    }

    private void copySound(long upToUs) {
        while (muxing && audioOut >= 0 && !audioDone) {
            ((Buffer) audioBuffer).clear();
            int size = audio.readSampleData(audioBuffer, 0);
            if (size < 0) {
                audioDone = true;
                return;
            }
            long time = audio.getSampleTime();
            if (time > upToUs) return;
            time = Math.max(time, lastAudioUs + 1);
            int flags = (audio.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            audioInfo.set(0, size, time, flags);
            muxer.writeSampleData(audioOut, audioBuffer, audioInfo);
            lastAudioUs = time;
            audio.advance();
        }
    }

    private void close() {
        if (decoder != null) {
            try {
                decoder.release();
            } catch (Exception ignored) {
                // Already broken; nothing to do.
            }
        }
        if (encoder != null) {
            try {
                encoder.release();
            } catch (Exception ignored) {
                // Already broken; nothing to do.
            }
        }
        if (muxer != null) {
            try {
                muxer.release();
            } catch (Exception ignored) {
                // Already broken; nothing to do.
            }
        }
        if (video != null) video.release();
        if (audio != null) audio.release();
    }
}
