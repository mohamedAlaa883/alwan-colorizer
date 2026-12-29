package app.alwan.colorizer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decides which reference frame (if any) looks like the current frame, and where each of its colour
 * points has moved to. All frames are upright n*n luma maps.
 */
final class HintTracker {
    static final int THUMB = 32;
    /** Mean absolute difference (0..255) above which two frames are different shots. */
    static final float SCENE_LIMIT = 24f;
    private static final float PATCH_LIMIT = 16f;
    private static final float FLAT = 4f;

    private static final class Ref {
        float[] gray;
        float[] thumb;
        int[] startX;
        int[] startY;
        int[] x;
        int[] y;
        boolean[] lost;
        float[] a;
        float[] b;
    }

    private final int n;
    private final int half;
    private final List<Ref> refs = new ArrayList<>();
    private Ref active;

    HintTracker(int n) {
        this.n = n;
        this.half = Math.max(4, n / 32);
    }

    /** points: {x in 0..1, y in 0..1, a, b}. */
    void add(float[] gray, float[][] points) {
        Ref r = new Ref();
        r.gray = blur(gray, n);
        r.thumb = thumbnail(gray, n);
        int count = points.length;
        r.startX = new int[count];
        r.startY = new int[count];
        r.x = new int[count];
        r.y = new int[count];
        r.lost = new boolean[count];
        r.a = new float[count];
        r.b = new float[count];
        for (int i = 0; i < count; i++) {
            r.startX[i] = r.x[i] = Math.min(n - 1, (int) (points[i][0] * n));
            r.startY[i] = r.y[i] = Math.min(n - 1, (int) (points[i][1] * n));
            r.a[i] = points[i][2];
            r.b[i] = points[i][3];
        }
        refs.add(r);
    }

    /** True when the last call to locate() found a matching reference frame. */
    boolean matched() {
        return active != null;
    }

    /** Colour points to apply to this frame, as {x, y, a, b} in n*n coordinates. */
    List<float[]> locate(float[] gray) {
        List<float[]> found = new ArrayList<>();
        if (refs.isEmpty()) return found;
        float[] thumb = thumbnail(gray, n);
        Ref best = null;
        float bestDifference = SCENE_LIMIT;
        for (Ref r : refs) {
            float d = difference(thumb, r.thumb);
            if (d < bestDifference) {
                bestDifference = d;
                best = r;
            }
        }
        boolean fresh = best != active;
        active = best;
        if (best == null) return found;
        if (fresh) {
            System.arraycopy(best.startX, 0, best.x, 0, best.x.length);
            System.arraycopy(best.startY, 0, best.y, 0, best.y.length);
            Arrays.fill(best.lost, false);
        }
        float[] soft = blur(gray, n);
        for (int i = 0; i < best.x.length; i++) {
            boolean tracked = track(best, i, soft, fresh || best.lost[i] ? n / 5 : n / 12);
            best.lost[i] = !tracked;
            if (tracked) {
                found.add(new float[] {best.x[i], best.y[i], best.a[i], best.b[i]});
            }
        }
        return found;
    }

    private boolean track(Ref r, int i, float[] current, int radius) {
        int rx = r.startX[i];
        int ry = r.startY[i];
        float referenceMean = patchMean(r.gray, rx, ry);
        float spread = 0;
        for (int dy = -half; dy <= half; dy++)
            for (int dx = -half; dx <= half; dx++)
                spread += Math.abs(at(r.gray, rx + dx, ry + dy) - referenceMean);
        spread /= (2 * half + 1) * (2 * half + 1);
        if (spread < FLAT) {
            // Sky or a plain wall: nothing to lock on to, so stay put while the brightness agrees.
            r.x[i] = rx;
            r.y[i] = ry;
            return Math.abs(patchMean(current, rx, ry) - referenceMean) < 30f;
        }
        int cx = r.x[i];
        int cy = r.y[i];
        float bestScore = Float.MAX_VALUE;
        float bestError = Float.MAX_VALUE;
        int bx = cx;
        int by = cy;
        for (int y = Math.max(0, cy - radius); y <= Math.min(n - 1, cy + radius); y++) {
            for (int x = Math.max(0, cx - radius); x <= Math.min(n - 1, cx + radius); x++) {
                float penalty = 0.02f * (Math.abs(x - cx) + Math.abs(y - cy));
                float error = patchError(r.gray, rx, ry, referenceMean, current, x, y, bestScore - penalty);
                if (error + penalty < bestScore) {
                    bestScore = error + penalty;
                    bestError = error;
                    bx = x;
                    by = y;
                }
            }
        }
        if (bestError >= PATCH_LIMIT) return false;
        r.x[i] = bx;
        r.y[i] = by;
        return true;
    }

    private float at(float[] map, int x, int y) {
        x = x < 0 ? 0 : x >= n ? n - 1 : x;
        y = y < 0 ? 0 : y >= n ? n - 1 : y;
        return map[y * n + x];
    }

    private float patchMean(float[] map, int cx, int cy) {
        float sum = 0;
        for (int dy = -half; dy <= half; dy++)
            for (int dx = -half; dx <= half; dx++) sum += at(map, cx + dx, cy + dy);
        return sum / ((2 * half + 1) * (2 * half + 1));
    }

    /** Mean absolute difference of two patches; gives up early once it cannot beat "limit". */
    private float patchError(float[] ref, int rx, int ry, float refMean, float[] cur, int x, int y, float limit) {
        float shift = patchMean(cur, x, y) - refMean;
        float area = (2 * half + 1) * (2 * half + 1);
        float stop = limit * area;
        float sum = 0;
        for (int dy = -half; dy <= half && sum < stop; dy++)
            for (int dx = -half; dx <= half; dx++)
                sum += Math.abs(at(cur, x + dx, y + dy) - shift - at(ref, rx + dx, ry + dy));
        return sum / area;
    }

    /** 3*3 box blur. */
    private static float[] blur(float[] gray, int n) {
        float[] out = new float[n * n];
        for (int y = 0; y < n; y++) {
            for (int x = 0; x < n; x++) {
                float sum = 0;
                int count = 0;
                for (int j = Math.max(0, y - 1); j <= Math.min(n - 1, y + 1); j++) {
                    for (int i = Math.max(0, x - 1); i <= Math.min(n - 1, x + 1); i++) {
                        sum += gray[j * n + i];
                        count++;
                    }
                }
                out[y * n + x] = sum / count;
            }
        }
        return out;
    }

    /** 32*32 picture with its mean removed, so exposure changes do not look like a new shot. */
    static float[] thumbnail(float[] gray, int n) {
        float[] t = new float[THUMB * THUMB];
        float total = 0;
        for (int j = 0; j < THUMB; j++) {
            for (int i = 0; i < THUMB; i++) {
                int y0 = j * n / THUMB;
                int y1 = (j + 1) * n / THUMB;
                int x0 = i * n / THUMB;
                int x1 = (i + 1) * n / THUMB;
                float sum = 0;
                for (int y = y0; y < y1; y++)
                    for (int x = x0; x < x1; x++) sum += gray[y * n + x];
                t[j * THUMB + i] = sum / ((y1 - y0) * (x1 - x0));
                total += t[j * THUMB + i];
            }
        }
        float mean = total / t.length;
        for (int k = 0; k < t.length; k++) t[k] -= mean;
        return t;
    }

    static float difference(float[] a, float[] b) {
        float sum = 0;
        for (int i = 0; i < a.length; i++) sum += Math.abs(a[i] - b[i]);
        return sum / a.length;
    }
}
