package io.github.tanmay0922.webhooks.admin;

import java.lang.reflect.RecordComponent;
import java.util.Iterator;

/** Writes records, lists and simple values as JSON, so the library needs no JSON dependency. */
final class Json {
    private Json() {}

    static String write(Object value) {
        StringBuilder out = new StringBuilder();
        append(out, value);
        return out.toString();
    }

    private static void append(StringBuilder out, Object value) {
        switch (value) {
            case null -> out.append("null");
            case Number n -> out.append(n);
            case Boolean b -> out.append(b);
            case Iterable<?> items -> {
                out.append('[');
                for (Iterator<?> i = items.iterator(); i.hasNext();) {
                    append(out, i.next());
                    out.append(i.hasNext() ? "," : "");
                }
                out.append(']');
            }
            case Record r -> {
                String separator = "{";
                for (RecordComponent c : r.getClass().getRecordComponents()) {
                    out.append(separator);
                    text(out, c.getName());
                    out.append(':');
                    try {
                        append(out, c.getAccessor().invoke(r));
                    } catch (ReflectiveOperationException e) {
                        throw new IllegalStateException(e);
                    }
                    separator = ",";
                }
                out.append('}');
            }
            default -> text(out, value.toString());
        }
    }

    private static void text(StringBuilder out, String s) {
        out.append('"');
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        out.append('"');
    }
}
