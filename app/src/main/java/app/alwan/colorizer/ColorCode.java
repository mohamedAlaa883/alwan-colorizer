package app.alwan.colorizer;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The "colour code" the user pastes in. Example:
 *
 *   sat=1.2 warm=3 tint=0 bright=0 con=1.1
 *   @12.4 30,42,#C68642 70,10,#6CA6D9
 *
 * The first line applies to the whole video. Each "@seconds" starts a reference frame, followed by
 * points "x,y,#RRGGBB" with x and y in percent of the picture. Any other text is ignored, so a whole
 * chat reply can be pasted as it is.
 */
final class ColorCode {
    static final class Point {
        final float x;
        final float y;
        final int rgb;

        Point(float x, float y, int rgb) {
            this.x = x;
            this.y = y;
            this.rgb = rgb;
        }
    }

    static final class Reference {
        final float seconds;
        final List<Point> points = new ArrayList<>();

        Reference(float seconds) {
            this.seconds = seconds;
        }
    }

    float sat = 1f;
    float warm = 0f;
    float tint = 0f;
    float bright = 0f;
    float contrast = 1f;
    final List<Reference> references = new ArrayList<>();
    /** Points that appeared before any "@seconds" and therefore cannot be used. */
    int orphans = 0;

    private static final String NUMBER = "(\\d+(?:\\.\\d+)?)";
    private static final Pattern TOKEN = Pattern.compile(
            "@\\s*" + NUMBER
                    + "|" + NUMBER + "\\s*,\\s*" + NUMBER + "\\s*,\\s*#([0-9a-fA-F]{6})(?![0-9a-fA-F])"
                    + "|(?<![a-zA-Z])(sat|warm|tint|bright|con)\\s*=\\s*([-+]?\\d+(?:\\.\\d+)?)");

    static ColorCode parse(String text) {
        ColorCode code = new ColorCode();
        if (text == null) return code;
        Matcher m = TOKEN.matcher(normalise(text));
        Reference current = null;
        while (m.find()) {
            if (m.group(1) != null) {
                current = new Reference(Float.parseFloat(m.group(1)));
                code.references.add(current);
            } else if (m.group(2) != null) {
                float x = limit(Float.parseFloat(m.group(2)), 0, 100) / 100f;
                float y = limit(Float.parseFloat(m.group(3)), 0, 100) / 100f;
                if (current == null) code.orphans++;
                else current.points.add(new Point(x, y, Integer.parseInt(m.group(4), 16)));
            } else {
                float v = Float.parseFloat(m.group(6));
                switch (m.group(5)) {
                    case "sat":
                        code.sat = limit(v, 0f, 2.5f);
                        break;
                    case "warm":
                        code.warm = limit(v, -40f, 40f);
                        break;
                    case "tint":
                        code.tint = limit(v, -40f, 40f);
                        break;
                    case "bright":
                        code.bright = limit(v, -30f, 30f);
                        break;
                    default:
                        code.contrast = limit(v, 0.7f, 1.6f);
                        break;
                }
            }
        }
        for (int i = code.references.size() - 1; i >= 0; i--) {
            if (code.references.get(i).points.isEmpty()) code.references.remove(i);
        }
        return code;
    }

    int pointCount() {
        int total = 0;
        for (Reference r : references) total += r.points.size();
        return total;
    }

    private static float limit(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    /** Undo what chat apps and Arabic keyboards do to digits and punctuation. */
    private static String normalise(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= '\u0660' && c <= '\u0669') c = (char) ('0' + c - '\u0660');
            else if (c >= '\u06F0' && c <= '\u06F9') c = (char) ('0' + c - '\u06F0');
            else if (c == '\u060C') c = ',';
            else if (c == '\u066B') c = '.';
            else if (c == '\u2212') c = '-';
            else if (c == '\u200E' || c == '\u200F' || (c >= '\u202A' && c <= '\u202E')
                    || (c >= '\u2066' && c <= '\u2069')) continue;
            out.append(c);
        }
        return out.toString();
    }
}
