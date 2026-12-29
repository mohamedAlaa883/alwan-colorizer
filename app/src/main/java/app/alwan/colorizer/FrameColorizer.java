package app.alwan.colorizer;

import java.util.Arrays;
import java.util.List;

/**
 * Turns upright n*n luma maps into upright n*n chroma maps (u, v). The neural network only runs on
 * key frames (every few frames, or on a cut); the frames in between reuse the last colours.
 */
final class FrameColorizer {
    /** The colourisation network. */
    interface Model {
        /** l: n*n CIE L*. hintAb: a plane then b plane. mask: 1 where a hint is. out: a plane then b plane. */
        void run(float[] l, float[] hintAb, float[] mask, int n, float[] out) throws Exception;
    }

    private static final float CUT = 20f;

    final int n;
    final byte[] u;
    final byte[] v;
    final byte[] lumaTable;
    final HintTracker tracker;
    private final Model model;
    private final ColorCode code;
    private final int every;
    private final float[] l;
    private final float[] hintAb;
    private final float[] mask;
    private final float[] ab;
    private final float[] smooth;
    private float[] keyThumb;
    private int sinceKey;
    private Boolean lastHd;

    FrameColorizer(Model model, ColorCode code, int n, int every) {
        this.model = model;
        this.code = code;
        this.n = n;
        this.every = every;
        this.tracker = new HintTracker(n);
        this.lumaTable = ColorMath.lumaTable(code.bright, code.contrast);
        u = new byte[n * n];
        v = new byte[n * n];
        l = new float[n * n];
        hintAb = new float[2 * n * n];
        mask = new float[n * n];
        ab = new float[2 * n * n];
        smooth = new float[2 * n * n];
    }

    /** Register one reference frame of the colour code. gray is that frame as an upright n*n luma map. */
    void addReference(float[] gray, ColorCode.Reference reference) {
        float[][] points = new float[reference.points.size()][];
        float[] lab = new float[3];
        for (int i = 0; i < points.length; i++) {
            ColorCode.Point p = reference.points.get(i);
            ColorMath.rgbToLab(p.rgb, lab);
            points[i] = new float[] {p.x, p.y, lab[1], lab[2]};
        }
        tracker.add(gray, points);
    }

    /** Updates u and v for this frame. Returns true when they were recomputed. */
    boolean update(float[] gray, boolean hd) throws Exception {
        float[] thumb = HintTracker.thumbnail(gray, n);
        boolean cut = keyThumb == null || HintTracker.difference(thumb, keyThumb) > CUT;
        sinceKey++;
        if (!cut && sinceKey < every && lastHd != null && lastHd == hd) return false;

        for (int i = 0; i < n * n; i++) l[i] = ColorMath.Y_TO_L[ColorMath.clampByte(gray[i])];
        paintHints(tracker.locate(gray));
        model.run(l, hintAb, mask, n, ab);

        for (int i = 0; i < ab.length; i++) smooth[i] = cut ? ab[i] : 0.65f * ab[i] + 0.35f * smooth[i];

        float[] rgb = new float[3];
        for (int i = 0; i < n * n; i++) {
            int shown = lumaTable[ColorMath.clampByte(gray[i])] & 255;
            float a = smooth[i] * code.sat + code.tint;
            float b = smooth[n * n + i] * code.sat + code.warm;
            ColorMath.labToRgb(ColorMath.Y_TO_L[shown], a, b, rgb);
            u[i] = (byte) ColorMath.rgbToU(rgb[0], rgb[1], rgb[2], hd);
            v[i] = (byte) ColorMath.rgbToV(rgb[0], rgb[1], rgb[2], hd);
        }
        keyThumb = thumb;
        sinceKey = 0;
        lastHd = hd;
        return true;
    }

    private void paintHints(List<float[]> hints) {
        Arrays.fill(hintAb, 0f);
        Arrays.fill(mask, 0f);
        int size = Math.max(1, n * 3 / 256);
        for (float[] h : hints) {
            int cx = (int) h[0];
            int cy = (int) h[1];
            for (int y = Math.max(0, cy - size); y <= Math.min(n - 1, cy + size); y++) {
                for (int x = Math.max(0, cx - size); x <= Math.min(n - 1, cx + size); x++) {
                    hintAb[y * n + x] = h[2];
                    hintAb[n * n + y * n + x] = h[3];
                    mask[y * n + x] = 1f;
                }
            }
        }
    }

    /** ARGB picture of the current colours over an upright n*n luma map. */
    int[] render(float[] gray, boolean hd) {
        int[] argb = new int[n * n];
        for (int i = 0; i < n * n; i++) {
            int y = lumaTable[ColorMath.clampByte(gray[i])] & 255;
            argb[i] = ColorMath.yuvToArgb(y, u[i] & 255, v[i] & 255, hd);
        }
        return argb;
    }
}
