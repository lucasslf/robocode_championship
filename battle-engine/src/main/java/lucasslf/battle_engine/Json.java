package lucasslf.battle_engine;

import java.util.Locale;

/**
 * Minimal JSON helpers for the recording writer. Zero dependencies
 * on purpose — the engine must not drag in a JSON library.
 *
 * <p>Number formatting is fixed (up to 4 decimal places, trailing
 * zeros trimmed) so recordings are byte-for-byte reproducible for a
 * given config + seed, which the determinism check relies on.
 */
final class Json {

    private Json() {
    }

    static String string(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    /** Fixed formatting: 4 decimals max, no trailing zeros, no "-0". */
    static String number(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "0";
        }
        if (v == 0.0) {
            return "0";
        }
        String s = String.format(Locale.ROOT, "%.4f", v);
        int dot = s.indexOf('.');
        if (dot >= 0) {
            int end = s.length();
            while (end > dot + 1 && s.charAt(end - 1) == '0') {
                end--;
            }
            if (end == dot + 1) {
                end--; // drop the dot too
            }
            s = s.substring(0, end);
        }
        return s.equals("-0") ? "0" : s;
    }
}
