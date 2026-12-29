package app.alwan.colorizer;

/** Pure colour maths. No Android imports, so it can be tested on a desktop JVM. */
final class ColorMath {
    private ColorMath() {}

    /** CIE L* for every limited-range video luma value (16 = black, 235 = white). */
    static final float[] Y_TO_L = new float[256];

    static {
        for (int y = 0; y < 256; y++) {
            double g = clamp01((y - 16) / 219.0);
            double lin = g <= 0.04045 ? g / 12.92 : Math.pow((g + 0.055) / 1.055, 2.4);
            double l = lin > 0.008856 ? 116.0 * Math.cbrt(lin) - 16.0 : 903.3 * lin;
            Y_TO_L[y] = (float) l;
        }
    }

    static double clamp01(double v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    static int clampByte(float v) {
        return v < 0 ? 0 : v > 255 ? 255 : Math.round(v);
    }

    /** CIE Lab (D65) to gamma-encoded sRGB in 0..1. */
    static void labToRgb(float l, float a, float b, float[] rgb) {
        double fy = (l + 16) / 116.0;
        double x = fInverse(fy + a / 500.0) * 0.95047;
        double y = fInverse(fy);
        // Clamped like scikit-image does, which is what the network was trained with.
        double z = fInverse(Math.max(0, fy - b / 200.0)) * 1.08883;
        rgb[0] = gamma(3.2404542 * x - 1.5371385 * y - 0.4985314 * z);
        rgb[1] = gamma(-0.9692660 * x + 1.8760108 * y + 0.0415560 * z);
        rgb[2] = gamma(0.0556434 * x - 0.2040259 * y + 1.0572229 * z);
    }

    private static double fInverse(double t) {
        double cube = t * t * t;
        return cube > 0.008856 ? cube : (t - 16.0 / 116.0) / 7.787;
    }

    private static float gamma(double c) {
        c = clamp01(c);
        return (float) (c <= 0.0031308 ? 12.92 * c : 1.055 * Math.pow(c, 1 / 2.4) - 0.055);
    }

    /** 0xRRGGBB to CIE Lab (D65). */
    static void rgbToLab(int rgb, float[] lab) {
        double r = linear(((rgb >> 16) & 255) / 255.0);
        double g = linear(((rgb >> 8) & 255) / 255.0);
        double b = linear((rgb & 255) / 255.0);
        double fx = f((0.4124564 * r + 0.3575761 * g + 0.1804375 * b) / 0.95047);
        double fy = f(0.2126729 * r + 0.7151522 * g + 0.0721750 * b);
        double fz = f((0.0193339 * r + 0.1191920 * g + 0.9503041 * b) / 1.08883);
        lab[0] = (float) (116 * fy - 16);
        lab[1] = (float) (500 * (fx - fy));
        lab[2] = (float) (200 * (fy - fz));
    }

    private static double linear(double c) {
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    private static double f(double t) {
        return t > 0.008856 ? Math.cbrt(t) : 7.787 * t + 16.0 / 116.0;
    }

    /** Limited-range chroma from gamma-encoded RGB; hd selects BT.709 instead of BT.601. */
    static int rgbToU(float r, float g, float b, boolean hd) {
        return clampByte(hd
                ? 128 - 25.664f * r - 86.336f * g + 112f * b
                : 128 - 37.797f * r - 74.203f * g + 112f * b);
    }

    static int rgbToV(float r, float g, float b, boolean hd) {
        return clampByte(hd
                ? 128 + 112f * r - 101.730f * g - 10.270f * b
                : 128 + 112f * r - 93.786f * g - 18.214f * b);
    }

    /** Limited-range YUV to packed ARGB, used for the on-screen previews. */
    static int yuvToArgb(int y, int u, int v, boolean hd) {
        float c = (y - 16) * (255f / 219f);
        float d = u - 128;
        float e = v - 128;
        float r = c + (hd ? 1.792741f : 1.596027f) * e;
        float g = c - (hd ? 0.213249f : 0.391762f) * d - (hd ? 0.532909f : 0.812968f) * e;
        float b = c + (hd ? 2.112402f : 2.017232f) * d;
        return 0xFF000000 | clampByte(r) << 16 | clampByte(g) << 8 | clampByte(b);
    }

    /** Packed ARGB to limited-range luma. */
    static int argbToLuma(int argb) {
        float gray = 0.299f * ((argb >> 16) & 255) + 0.587f * ((argb >> 8) & 255) + 0.114f * (argb & 255);
        return clampByte(16 + gray * 219f / 255f);
    }

    /** Box-filter a w*h luma plane down (or up) to n*n. */
    static void downscale(byte[] src, int w, int h, float[] dst, int n) {
        for (int j = 0; j < n; j++) {
            int y0 = j * h / n;
            int y1 = Math.max(y0 + 1, (j + 1) * h / n);
            for (int i = 0; i < n; i++) {
                int x0 = i * w / n;
                int x1 = Math.max(x0 + 1, (i + 1) * w / n);
                int sum = 0;
                for (int y = y0; y < y1; y++) {
                    int row = y * w;
                    for (int x = x0; x < x1; x++) sum += src[row + x] & 255;
                }
                dst[j * n + i] = (float) sum / ((x1 - x0) * (y1 - y0));
            }
        }
    }

    /** Bilinear resize of a single 8-bit plane. */
    static void resize(byte[] src, int sw, int sh, byte[] dst, int dw, int dh) {
        if (sw == dw && sh == dh) {
            System.arraycopy(src, 0, dst, 0, sw * sh);
            return;
        }
        int[] left = new int[dw];
        float[] weight = new float[dw];
        for (int x = 0; x < dw; x++) {
            float fx = Math.max(0f, (x + 0.5f) * sw / dw - 0.5f);
            left[x] = Math.min(sw - 1, (int) fx);
            weight[x] = fx - (int) fx;
        }
        for (int y = 0; y < dh; y++) {
            float fy = Math.max(0f, (y + 0.5f) * sh / dh - 0.5f);
            int y0 = Math.min(sh - 1, (int) fy);
            int y1 = Math.min(sh - 1, y0 + 1);
            float wy = fy - (int) fy;
            for (int x = 0; x < dw; x++) {
                int x0 = left[x];
                int x1 = Math.min(sw - 1, x0 + 1);
                float wx = weight[x];
                float top = (src[y0 * sw + x0] & 255) * (1 - wx) + (src[y0 * sw + x1] & 255) * wx;
                float bottom = (src[y1 * sw + x0] & 255) * (1 - wx) + (src[y1 * sw + x1] & 255) * wx;
                dst[y * dw + x] = (byte) Math.round(top * (1 - wy) + bottom * wy);
            }
        }
    }

    /** Index in the source that lands at (row, col) after a clockwise rotation of an n*n map. */
    private static int rotatedSource(int row, int col, int n, int degrees) {
        switch (degrees) {
            case 90:
                return (n - 1 - col) * n + row;
            case 180:
                return (n - 1 - row) * n + (n - 1 - col);
            case 270:
                return col * n + (n - 1 - row);
            default:
                return row * n + col;
        }
    }

    static void rotate(float[] src, float[] dst, int n, int degrees) {
        for (int row = 0; row < n; row++)
            for (int col = 0; col < n; col++)
                dst[row * n + col] = src[rotatedSource(row, col, n, degrees)];
    }

    static void rotate(byte[] src, byte[] dst, int n, int degrees) {
        for (int row = 0; row < n; row++)
            for (int col = 0; col < n; col++)
                dst[row * n + col] = src[rotatedSource(row, col, n, degrees)];
    }

    /** Lookup table for the "bright" and "con" settings of a colour code. */
    static byte[] lumaTable(float bright, float contrast) {
        byte[] table = new byte[256];
        boolean unchanged = bright == 0f && contrast == 1f;
        for (int y = 0; y < 256; y++) {
            float v = unchanged ? y : Math.max(16f, Math.min(235f, (y - 126) * contrast + 126 + bright * 2.19f));
            table[y] = (byte) Math.round(v);
        }
        return table;
    }
}
