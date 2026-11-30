package rat.service.internal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small strict JSON codec used by the embedded stdio protocol without runtime dependencies. */
public final class JsonCodec {
    private JsonCodec() {}

    public static Object parse(String text) {
        Parser parser = new Parser(text);
        Object value = parser.value();
        parser.space();
        if (!parser.end())
            throw new IllegalArgumentException("Trailing JSON content.");
        return value;
    }

    public static String stringify(Object value) {
        StringBuilder output = new StringBuilder();
        write(value, output);
        return output.toString();
    }

    private static void write(Object value, StringBuilder output) {
        if (value == null) {
            output.append("null");
        } else if (value instanceof String string) {
            quote(string, output);
        } else if (value instanceof Boolean || value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long) {
            output.append(value);
        } else if (value instanceof Number number) {
            double numeric = number.doubleValue();
            if (!Double.isFinite(numeric))
                throw new IllegalArgumentException("JSON numbers must be finite.");
            output.append(number);
        } else if (value instanceof Map<?, ?> map) {
            output.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key))
                    throw new IllegalArgumentException("JSON object keys must be strings.");
                if (!first) output.append(',');
                first = false;
                quote(key, output);
                output.append(':');
                write(entry.getValue(), output);
            }
            output.append('}');
        } else if (value instanceof Iterable<?> values) {
            output.append('[');
            boolean first = true;
            for (Object item : values) {
                if (!first) output.append(',');
                first = false;
                write(item, output);
            }
            output.append(']');
        } else {
            throw new IllegalArgumentException("Unsupported JSON value.");
        }
    }

    private static void quote(String value, StringBuilder output) {
        output.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> output.append("\\\"");
                case '\\' -> output.append("\\\\");
                case '\b' -> output.append("\\b");
                case '\f' -> output.append("\\f");
                case '\n' -> output.append("\\n");
                case '\r' -> output.append("\\r");
                case '\t' -> output.append("\\t");
                default -> {
                    if (c < 0x20)
                        output.append(String.format("\\u%04x", (int) c));
                    else
                        output.append(c);
                }
            }
        }
        output.append('"');
    }

    private static final class Parser {
        private final String text;
        private int index;

        Parser(String text) {
            if (text == null) throw new IllegalArgumentException("JSON input is null.");
            this.text = text;
        }

        boolean end() { return index >= text.length(); }

        void space() {
            while (!end()) {
                char c = text.charAt(index);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r')
                    index++;
                else
                    break;
            }
        }

        Object value() {
            space();
            if (end()) throw error("Expected a JSON value.");
            return switch (text.charAt(index)) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't' -> literal("true", Boolean.TRUE);
                case 'f' -> literal("false", Boolean.FALSE);
                case 'n' -> literal("null", null);
                default -> number();
            };
        }

        private Map<String, Object> object() {
            index++;
            space();
            Map<String, Object> result = new LinkedHashMap<>();
            if (take('}')) return result;
            while (true) {
                space();
                if (end() || text.charAt(index) != '"')
                    throw error("Expected an object key.");
                String key = string();
                space();
                require(':');
                Object value = value();
                if (result.containsKey(key))
                    throw error("Duplicate object key.");
                result.put(key, value);
                space();
                if (take('}')) return result;
                require(',');
            }
        }

        private List<Object> array() {
            index++;
            space();
            List<Object> result = new ArrayList<>();
            if (take(']')) return result;
            while (true) {
                result.add(value());
                space();
                if (take(']')) return result;
                require(',');
            }
        }

        private String string() {
            require('"');
            StringBuilder result = new StringBuilder();
            while (!end()) {
                char c = text.charAt(index++);
                if (c == '"') return result.toString();
                if (c < 0x20) throw error("Unescaped control character.");
                if (c != '\\') {
                    result.append(c);
                    continue;
                }
                if (end()) throw error("Incomplete escape sequence.");
                char escaped = text.charAt(index++);
                switch (escaped) {
                    case '"', '\\', '/' -> result.append(escaped);
                    case 'b' -> result.append('\b');
                    case 'f' -> result.append('\f');
                    case 'n' -> result.append('\n');
                    case 'r' -> result.append('\r');
                    case 't' -> result.append('\t');
                    case 'u' -> result.append(unicode());
                    default -> throw error("Invalid escape sequence.");
                }
            }
            throw error("Unterminated string.");
        }

        private char unicode() {
            if (index + 4 > text.length()) throw error("Incomplete unicode escape.");
            int value = 0;
            for (int i = 0; i < 4; i++) {
                int digit = Character.digit(text.charAt(index++), 16);
                if (digit < 0) throw error("Invalid unicode escape.");
                value = value * 16 + digit;
            }
            return (char) value;
        }

        private Object number() {
            int start = index;
            take('-');
            if (take('0')) {
                if (!end() && Character.isDigit(text.charAt(index)))
                    throw error("Leading zero in number.");
            } else {
                digits(true);
            }
            boolean decimal = false;
            if (take('.')) {
                decimal = true;
                digits(true);
            }
            if (take('e') || take('E')) {
                decimal = true;
                if (!take('+')) take('-');
                digits(true);
            }
            String token = text.substring(start, index);
            try {
                if (!decimal) return Long.valueOf(token);
                double value = Double.parseDouble(token);
                if (!Double.isFinite(value)) throw error("Number must be finite.");
                return value;
            } catch (NumberFormatException e) {
                throw error("Invalid JSON number.");
            }
        }

        private void digits(boolean atLeastOne) {
            int start = index;
            while (!end() && Character.isDigit(text.charAt(index))) index++;
            if (atLeastOne && start == index) throw error("Expected a digit.");
        }

        private Object literal(String spelling, Object value) {
            if (!text.startsWith(spelling, index)) throw error("Invalid JSON literal.");
            index += spelling.length();
            return value;
        }

        private boolean take(char expected) {
            if (!end() && text.charAt(index) == expected) {
                index++;
                return true;
            }
            return false;
        }

        private void require(char expected) {
            if (!take(expected)) throw error("Expected '" + expected + "'.");
        }

        private IllegalArgumentException error(String message) {
            return new IllegalArgumentException(message + " At character " + index + ".");
        }
    }
}
