package app.alwan.colorizer;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;

/** Single frames (for previews and reference pictures) and saving to the gallery. */
final class Frames {
    private Frames() {}

    static long durationMs(Context context, Uri video) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, video);
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return value == null ? 0 : Long.parseLong(value);
        } finally {
            release(retriever);
        }
    }

    /** Clockwise degrees needed to show the stored frames upright. */
    static int rotation(Context context, Uri video) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, video);
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            return value == null ? 0 : Integer.parseInt(value);
        } finally {
            release(retriever);
        }
    }

    /** The upright frame at the given time, at most maxSide pixels on its long side. */
    static Bitmap load(Context context, Uri video, float seconds, int maxSide) throws IOException {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(context, video);
            Bitmap frame = retriever.getFrameAtTime((long) (seconds * 1_000_000L),
                    MediaMetadataRetriever.OPTION_CLOSEST);
            if (frame == null) frame = retriever.getFrameAtTime();
            if (frame == null) throw new IOException("مش قادر أقرأ صورة من الفيديو ده");
            float scale = Math.min(1f, (float) maxSide / Math.max(frame.getWidth(), frame.getHeight()));
            int w = Math.max(2, Math.round(frame.getWidth() * scale));
            int h = Math.max(2, Math.round(frame.getHeight() * scale));
            Bitmap scaled = Bitmap.createScaledBitmap(frame, w, h, true);
            return scaled.copy(Bitmap.Config.ARGB_8888, false);
        } finally {
            release(retriever);
        }
    }

    private static void release(MediaMetadataRetriever retriever) {
        try {
            retriever.release();
        } catch (Exception ignored) {
            // Nothing useful to do.
        }
    }

    static byte[] luma(Bitmap frame) {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int[] pixels = new int[w * h];
        frame.getPixels(pixels, 0, w, 0, 0, w, h);
        byte[] y = new byte[w * h];
        for (int i = 0; i < pixels.length; i++) y[i] = (byte) ColorMath.argbToLuma(pixels[i]);
        return y;
    }

    static float[] squareGray(Bitmap frame, int n) {
        float[] gray = new float[n * n];
        ColorMath.downscale(luma(frame), frame.getWidth(), frame.getHeight(), gray, n);
        return gray;
    }

    /** The frame as it will look: its own luma with the colours of the colourizer. */
    static Bitmap colorize(Bitmap frame, FrameColorizer colorizer) throws Exception {
        int w = frame.getWidth();
        int h = frame.getHeight();
        int n = colorizer.n;
        boolean hd = Math.min(w, h) >= 720;
        colorizer.update(squareGray(frame, n), hd);
        byte[] u = new byte[w * h];
        byte[] v = new byte[w * h];
        ColorMath.resize(colorizer.u, n, n, u, w, h);
        ColorMath.resize(colorizer.v, n, n, v, w, h);
        byte[] y = luma(frame);
        int[] pixels = new int[w * h];
        for (int i = 0; i < pixels.length; i++) {
            pixels[i] = ColorMath.yuvToArgb(colorizer.lumaTable[y[i] & 255] & 255, u[i] & 255, v[i] & 255, hd);
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
    }

    /** The frame with a numbered 0..100 grid, to send to the assistant. */
    static Bitmap reference(Bitmap frame, float seconds) {
        float scale = 1000f / Math.max(frame.getWidth(), frame.getHeight());
        int w = Math.round(frame.getWidth() * scale);
        int h = Math.round(frame.getHeight() * scale);
        Bitmap picture = Bitmap.createScaledBitmap(frame, w, h, true).copy(Bitmap.Config.ARGB_8888, true);
        Canvas canvas = new Canvas(picture);
        Paint line = new Paint();
        line.setColor(Color.argb(110, 255, 230, 0));
        line.setStrokeWidth(1.5f);
        Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        text.setColor(Color.YELLOW);
        text.setTextSize(Math.max(16f, Math.min(w, h) / 34f));
        text.setShadowLayer(4f, 0f, 0f, Color.BLACK);
        float size = text.getTextSize();
        for (int k = 1; k < 10; k++) {
            float x = w * k / 10f;
            float y = h * k / 10f;
            canvas.drawLine(x, 0, x, h, line);
            canvas.drawLine(0, y, w, y, line);
            canvas.drawText(String.valueOf(k * 10), x + 3, size + 2, text);
            canvas.drawText(String.valueOf(k * 10), 3, y - 3, text);
        }
        canvas.drawText(String.format(Locale.US, "t=%.1f", seconds), w - size * 5, h - size / 2, text);
        return picture;
    }

    interface Body {
        void write(OutputStream out) throws IOException;
    }

    static Uri saveImage(Context context, Bitmap picture, String name) throws IOException {
        return save(context, name, false, out -> picture.compress(Bitmap.CompressFormat.JPEG, 94, out));
    }

    /** Writes a new file into Movies/Alwan or Pictures/Alwan and returns its gallery address. */
    static Uri save(Context context, String name, boolean video, Body body) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, video ? "video/mp4" : "image/jpeg");
        Uri table = video ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String folder = video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_PICTURES;

        if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, folder + "/Alwan");
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            Uri uri = resolver.insert(table, values);
            if (uri == null) throw new IOException("تعذر الحفظ في المعرض");
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("تعذر الحفظ في المعرض");
                body.write(out);
            } catch (IOException e) {
                resolver.delete(uri, null, null);
                throw e;
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
            return uri;
        }

        File directory = new File(Environment.getExternalStoragePublicDirectory(folder), "Alwan");
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("تعذر إنشاء فولدر الحفظ");
        File file = new File(directory, name);
        try (OutputStream out = new FileOutputStream(file)) {
            body.write(out);
        }
        values.put(MediaStore.MediaColumns.DATA, file.getAbsolutePath());
        Uri uri = resolver.insert(table, values);
        if (uri == null) throw new IOException("تعذر الحفظ في المعرض");
        return uri;
    }
}
