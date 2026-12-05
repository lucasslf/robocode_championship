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

    /**
     * Fixed formatting: 4 decimals max, no trailing zeros, no "-0".
     *
     * <p>Hand-rolled instead of {@code String.format("%.4f")}:
     * recording a battle formats tens of thousands of numbers and
     * Formatter was the top engine-side hotspot for lightweight
     * robots (JFR, 2026-12-04). Rounding is half-up on the scaled
     * value, matching %.4f except possibly in the last digit for
     * values whose binary representation sits exactly on a
     * 4-decimal boundary — recordings are parsed back as doubles
     * and the validator is truncation-aware, so that is inert.
     */
    static String number(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v) || v == 0.0) {
            return "0";
        }
        long scaled = Math.round(v * 10_000.0);
        if (scaled == 0) {
            return "0";
        }
        StringBuilder sb = new StringBuilder(16);
        if (scaled < 0) {
            sb.append('-');
            scaled = -scaled;
        }
        sb.append(scaled / 10_000);
        long frac = scaled % 10_000;
        if (frac != 0) {
            // 4 fraction digits, trailing zeros trimmed.
            char[] digits = {
                    (char) ('0' + frac / 1000),
                    (char) ('0' + frac / 100 % 10),
                    (char) ('0' + frac / 10 % 10),
                    (char) ('0' + frac % 10)};
            int end = 4;
            while (digits[end - 1] == '0') {
                end--;
            }
            sb.append('.').append(digits, 0, end);
        }
        return sb.toString();
    }
}
