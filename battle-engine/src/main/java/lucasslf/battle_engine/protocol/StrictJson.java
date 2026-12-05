package lucasslf.battle_engine.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Strict JSON reader/writer for the Phase 2 protocol
 * (docs/phase2-design.md section 3.1). The supervisor's parser is
 * the one place untrusted bytes enter trusted code, so this parser
 * is deliberately small, dependency-free (the engine has zero
 * runtime dependencies), and stricter than JSON requires:
 *
 * <ul>
 *   <li>duplicate object keys are rejected;</li>
 *   <li>nesting depth and string length are capped;</li>
 *   <li>numbers follow the JSON grammar exactly (no leading zeros,
 *       no {@code +}, no NaN/Infinity extensions) and must be
 *       finite; integer tokens become {@link Long} (overflow is a
 *       violation) and fraction/exponent tokens become
 *       {@link Double}, so schema checks can tell {@code 412} from
 *       {@code 412.0};</li>
 *   <li>unescaped control characters and lone surrogates in strings
 *       are rejected;</li>
 *   <li>trailing content after the top-level value is rejected.</li>
 * </ul>
 *
 * <p>Schema strictness (unknown fields, per-field types and caps)
 * lives in {@link ProtocolCodec}, on top of the tree this returns:
 * {@link Map} (insertion-ordered), {@link List}, {@link String},
 * {@link Long}, {@link Double}, {@link Boolean}, or {@code null}.
 *
 * <p>The writer emits doubles via {@link Double#toString} — the
 * shortest round-trip decimal — so state a robot sees is
 * bit-identical to engine state (section 3.1).
 */
final class StrictJson {

    static final int MAX_DEPTH = 32;
    static final int MAX_STRING_CHARS = 8192;

    private StrictJson() {
    }

    static Object parse(String text) throws ProtocolViolationException {
        Parser parser = new Parser(text);
        Object value = parser.value(0);
        parser.whitespace();
        if (!parser.atEnd()) {
            throw new ProtocolViolationException(
                    "trailing content after JSON value at " + parser.pos);
        }
        return value;
    }

    static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        writeValue(sb, value);
        return sb.toString();
    }

    private static void writeValue(StringBuilder sb, Object value) {
        switch (value) {
            case null -> sb.append("null");
            case String s -> writeString(sb, s);
            case Boolean b -> sb.append(b);
            case Long l -> sb.append(l.longValue());
            case Integer i -> sb.append(i.intValue());
            case Double d -> {
                if (!Double.isFinite(d)) {
                    throw new IllegalArgumentException(
                            "non-finite number cannot be encoded: " + d);
                }
                sb.append(Double.toString(d));
            }
            case Map<?, ?> map -> {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    writeString(sb, (String) entry.getKey());
                    sb.append(':');
                    writeValue(sb, entry.getValue());
                }
                sb.append('}');
            }
            case List<?> list -> {
                sb.append('[');
                boolean first = true;
                for (Object element : list) {
                    if (!first) {
                        sb.append(',');
                    }
                    first = false;
                    writeValue(sb, element);
                }
                sb.append(']');
            }
            default -> throw new IllegalArgumentException(
                    "unencodable value: " + value.getClass());
        }
    }

    private static void writeString(StringBuilder sb, String s) {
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
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class Parser {
        private final String text;
        private int pos;

        Parser(String text) {
            this.text = text;
        }

        boolean atEnd() {
            return pos >= text.length();
        }

        void whitespace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    return;
                }
            }
        }

        private ProtocolViolationException error(String what) {
            return new ProtocolViolationException(
                    what + " at offset " + pos);
        }

        private char peek() throws ProtocolViolationException {
            if (atEnd()) {
                throw error("unexpected end of input");
            }
            return text.charAt(pos);
        }

        Object value(int depth) throws ProtocolViolationException {
            if (depth > MAX_DEPTH) {
                throw error("nesting deeper than " + MAX_DEPTH);
            }
            whitespace();
            char c = peek();
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield number();
                    }
                    throw error("unexpected character '" + c + "'");
                }
            };
        }

        private Object literal(String word, Object value)
                throws ProtocolViolationException {
            if (!text.startsWith(word, pos)) {
                throw error("invalid literal");
            }
            pos += word.length();
            return value;
        }

        private Map<String, Object> object(int depth)
                throws ProtocolViolationException {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            whitespace();
            if (peek() == '}') {
                pos++;
                return map;
            }
            while (true) {
                whitespace();
                if (peek() != '"') {
                    throw error("object key must be a string");
                }
                String key = string();
                if (map.containsKey(key)) {
                    throw error("duplicate key \"" + key + "\"");
                }
                whitespace();
                if (peek() != ':') {
                    throw error("expected ':' after object key");
                }
                pos++;
                map.put(key, value(depth + 1));
                whitespace();
                char c = peek();
                if (c == '}') {
                    pos++;
                    return map;
                }
                if (c != ',') {
                    throw error("expected ',' or '}' in object");
                }
                pos++;
            }
        }

        private List<Object> array(int depth)
                throws ProtocolViolationException {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            whitespace();
            if (peek() == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(value(depth + 1));
                whitespace();
                char c = peek();
                if (c == ']') {
                    pos++;
                    return list;
                }
                if (c != ',') {
                    throw error("expected ',' or ']' in array");
                }
                pos++;
            }
        }

        private String string() throws ProtocolViolationException {
            pos++; // opening quote
            StringBuilder sb = new StringBuilder();
            while (true) {
                if (atEnd()) {
                    throw error("unterminated string");
                }
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c < 0x20) {
                    throw error("unescaped control character in string");
                }
                if (c == '\\') {
                    appendEscape(sb);
                } else if (Character.isHighSurrogate(c)) {
                    if (atEnd()
                            || !Character.isLowSurrogate(text.charAt(pos))) {
                        throw error("lone high surrogate in string");
                    }
                    sb.append(c).append(text.charAt(pos++));
                } else if (Character.isLowSurrogate(c)) {
                    throw error("lone low surrogate in string");
                } else {
                    sb.append(c);
                }
                if (sb.length() > MAX_STRING_CHARS) {
                    throw error("string longer than "
                            + MAX_STRING_CHARS + " chars");
                }
            }
        }

        private void appendEscape(StringBuilder sb)
                throws ProtocolViolationException {
            if (atEnd()) {
                throw error("unterminated escape");
            }
            char e = text.charAt(pos++);
            switch (e) {
                case '"' -> sb.append('"');
                case '\\' -> sb.append('\\');
                case '/' -> sb.append('/');
                case 'b' -> sb.append('\b');
                case 'f' -> sb.append('\f');
                case 'n' -> sb.append('\n');
                case 'r' -> sb.append('\r');
                case 't' -> sb.append('\t');
                case 'u' -> {
                    char unit = hexUnit();
                    if (Character.isHighSurrogate(unit)) {
                        // Must be followed by a \uDC00-\uDFFF escape.
                        if (pos + 1 < text.length()
                                && text.charAt(pos) == '\\'
                                && text.charAt(pos + 1) == 'u') {
                            pos += 2;
                            char low = hexUnit();
                            if (!Character.isLowSurrogate(low)) {
                                throw error("high surrogate escape not "
                                        + "followed by low surrogate");
                            }
                            sb.append(unit).append(low);
                        } else {
                            throw error("lone high surrogate escape");
                        }
                    } else if (Character.isLowSurrogate(unit)) {
                        throw error("lone low surrogate escape");
                    } else {
                        sb.append(unit);
                    }
                }
                default -> throw error("invalid escape '\\" + e + "'");
            }
        }

        private char hexUnit() throws ProtocolViolationException {
            if (pos + 4 > text.length()) {
                throw error("truncated \\u escape");
            }
            int value = 0;
            for (int i = 0; i < 4; i++) {
                int digit = Character.digit(text.charAt(pos++), 16);
                if (digit < 0) {
                    throw error("non-hex digit in \\u escape");
                }
                value = (value << 4) | digit;
            }
            return (char) value;
        }

        private Object number() throws ProtocolViolationException {
            int start = pos;
            if (peek() == '-') {
                pos++;
            }
            // Integer part: 0, or [1-9][0-9]*. No leading zeros.
            char first = peek();
            if (first == '0') {
                pos++;
            } else if (first >= '1' && first <= '9') {
                while (!atEnd() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            } else {
                throw error("invalid number");
            }
            boolean floating = false;
            if (!atEnd() && text.charAt(pos) == '.') {
                floating = true;
                pos++;
                if (atEnd() || !isDigit(text.charAt(pos))) {
                    throw error("digits required after decimal point");
                }
                while (!atEnd() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (!atEnd() && (text.charAt(pos) == 'e'
                    || text.charAt(pos) == 'E')) {
                floating = true;
                pos++;
                if (!atEnd() && (text.charAt(pos) == '+'
                        || text.charAt(pos) == '-')) {
                    pos++;
                }
                if (atEnd() || !isDigit(text.charAt(pos))) {
                    throw error("digits required in exponent");
                }
                while (!atEnd() && isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            String token = text.substring(start, pos);
            if (!floating) {
                try {
                    return Long.valueOf(token);
                } catch (NumberFormatException overflow) {
                    throw error("integer out of range: " + token);
                }
            }
            double value = Double.parseDouble(token);
            if (!Double.isFinite(value)) {
                throw error("non-finite number: " + token);
            }
            return value;
        }

        private static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }
}
