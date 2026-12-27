package dev.nanonative.railix.core.value;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Standard-library JSON normalization for canonical Railix values. */
public final class RailixJson {
    /**
     * Complete-message bound. Eight structural containers accommodate case/projection/stage/input
     * envelopes around a depth-64 value. This does not change the canonical data-value limit.
     */
    public static final int MAX_DOCUMENT_DEPTH = RailixData.DEFAULT_MAX_DEPTH + 8;
    static final String NUMBER_SOURCE_LIMIT_MESSAGE = "JSON number exceeds the 1024-character source limit.";
    private static final String UNPAIRED_SURROGATE =
            "Unpaired Unicode surrogate is not allowed in JSON strings.";
    private final String source;
    private final int maxDepth;
    private int index;
    private int line = 1;
    private int column = 1;
    private int depth;
    private int remainingNodes;

    private RailixJson(final String source, final int maxDepth, final int maxNodes) {
        this.source = source;
        this.maxDepth = maxDepth;
        this.remainingNodes = maxNodes;
    }

    public static Result parse(final String source) {
        return parse(source, RailixData.DEFAULT_MAX_DEPTH);
    }

    /**
     * Reads an enclosing JSON message using the same parser and a bounded envelope allowance.
     * Callers must validate embedded application data through its ordinary data contract.
     * @param source complete JSON message, with its byte bound enforced by the caller
     * @return parsed document or a structured syntax/depth rejection
     */
    public static Result parseDocument(final String source) {
        return parse(source, MAX_DOCUMENT_DEPTH);
    }

    /**
     * @param source complete JSON message with its byte bound enforced by the caller
     * @param maxNodes maximum total field names, containers and JSON primitives
     * @return parsed document or a structured rejection
     */
    public static Result parseDocument(final String source, final int maxNodes) {
        if (maxNodes < 1) {
            throw new IllegalArgumentException("Maximum JSON nodes must be positive.");
        }
        return parse(source, MAX_DOCUMENT_DEPTH, maxNodes);
    }

    static Result parse(final String source, final int maxDepth) {
        return parse(source, maxDepth, Integer.MAX_VALUE);
    }

    private static Result parse(final String source, final int maxDepth, final int maxNodes) {
        if (source == null) {
            return new Invalid("JSON source is missing.", 1, 1);
        }
        final RailixJson parser = new RailixJson(source, maxDepth, maxNodes);
        try {
            parser.skipWhitespace();
            final RailixValue value = parser.value();
            parser.skipWhitespace();
            if (!parser.atEnd()) {
                throw parser.failure("Unexpected content after the JSON value.");
            }
            return new Parsed(value);
        } catch (final JsonFailure failure) {
            return new Invalid(failure.getMessage(), failure.line, failure.column);
        }
    }

    public static String write(final RailixValue value) {
        if (value == null) {
            throw new IllegalArgumentException("Railix JSON value cannot be Java null.");
        }
        final JsonOutput json = new JsonOutput(0);
        writeValue(value, json, 0);
        return json.value();
    }

    /**
     * Writes an enclosing JSON message without reducing the depth available to its payload.
     * @param value message containing already validated application values
     * @return complete canonical JSON
     * @throws IllegalArgumentException for Java null or invalid/unrepresentable message values
     */
    public static String writeDocument(final RailixValue value) {
        if (value == null) throw new IllegalArgumentException("Railix JSON value cannot be Java null.");
        final JsonOutput json = new JsonOutput(0, true, MAX_DOCUMENT_DEPTH);
        writeValue(value, json, 0);
        return json.value();
    }

    /**
     * Writes a bounded enclosing message through the ordinary canonical JSON writer.
     * @param value message containing already validated application values
     * @param maxBytes maximum complete UTF-8 message size, including its envelope
     * @return complete JSON, or empty when its byte budget is exceeded
     * @throws IllegalArgumentException for Java null, invalid values or a nonpositive byte budget
     */
    public static Optional<String> writeDocument(final RailixValue value, final int maxBytes) {
        final JsonOutput json = bounded(value, maxBytes, true, MAX_DOCUMENT_DEPTH);
        return json.exceeded() ? Optional.empty() : Optional.of(json.value());
    }

    /**
     * Writes a transfer document preserving decimal scale and object field order.
     * @param value message to transfer
     * @param maxBytes maximum complete UTF-8 bytes
     * @param maxNodes maximum field names, containers and primitives
     * @return complete JSON, or the empty string when a transfer limit is exceeded
     */
    public static String writeTransferDocument(final RailixValue value, final int maxBytes, final int maxNodes) {
        final JsonOutput json = bounded(value, maxBytes, true, MAX_DOCUMENT_DEPTH, maxNodes, true);
        return json.exceeded() ? "" : json.value();
    }

    /**
     * Writes canonical JSON only when its UTF-8 representation fits the supplied byte limit.
     *
     * @param value canonical value to write
     * @param maxBytes maximum UTF-8 bytes, including JSON syntax
     * @return the complete canonical JSON, or empty when it exceeds the limit
     * @throws IllegalArgumentException when the value is Java null or the limit is below one
     */
    public static Optional<String> write(final RailixValue value, final int maxBytes) {
        final JsonOutput json = bounded(value, maxBytes, true, RailixData.DEFAULT_MAX_DEPTH);
        return json.exceeded() ? Optional.empty() : Optional.of(json.value());
    }

    /**
     * Reports whether canonical JSON fits a UTF-8 byte limit without materializing the JSON.
     *
     * @param value canonical value to measure
     * @param maxBytes maximum UTF-8 bytes, including JSON syntax
     * @return true when the complete canonical JSON fits
     * @throws IllegalArgumentException when the value is Java null or the limit is below one
     */
    public static boolean fitsUtf8(final RailixValue value, final int maxBytes) {
        return !bounded(value, maxBytes, false, RailixData.DEFAULT_MAX_DEPTH).exceeded();
    }

    /** Read-only result of measuring a transfer against a byte and node budget. */
    public sealed interface TransferMeasurement permits JsonOutput {
        /** @return whether a transfer limit prevented a complete measurement */
        boolean exceeded();

        /** @return remaining UTF-8 bytes after a successful measurement */
        int remainingBytes();

        /** @return remaining field names, containers and primitives after a successful measurement */
        int remainingNodes();
    }

    /**
     * Measures the same representation written by {@link #writeTransferDocument}.
     * @param value value or document component to measure
     * @param maxBytes remaining UTF-8 bytes
     * @param maxNodes remaining field names, containers and primitives
     * @param maxDepth remaining container depth
     * @return the remaining budget, with {@link TransferMeasurement#exceeded()} indicating an incomplete measurement
     * @throws IllegalArgumentException for an invalid value, depth or budget
     */
    public static TransferMeasurement measureTransfer(final RailixValue value, final int maxBytes, final int maxNodes,
                                                      final int maxDepth) {
        if (maxDepth < 1 || maxDepth > MAX_DOCUMENT_DEPTH) {
            throw new IllegalArgumentException("Maximum JSON depth must be between 1 and " + MAX_DOCUMENT_DEPTH + ".");
        }
        return bounded(value, maxBytes, false, maxDepth, maxNodes, true);
    }

    private static JsonOutput bounded(final RailixValue value, final int maxBytes,
                                      final boolean capture, final int maxDepth) {
        return bounded(value, maxBytes, capture, maxDepth, Integer.MAX_VALUE, false);
    }

    private static JsonOutput bounded(final RailixValue value, final int maxBytes,
                                      final boolean capture, final int maxDepth, final int maxNodes,
                                      final boolean preserveValues) {
        if (value == null) {
            throw new IllegalArgumentException("Railix JSON value cannot be Java null.");
        }
        if (maxBytes < 1) {
            throw new IllegalArgumentException("Maximum JSON bytes must be at least 1.");
        }
        if (maxNodes < 1) {
            throw new IllegalArgumentException("Maximum JSON nodes must be positive.");
        }
        final JsonOutput json = new JsonOutput(maxBytes, capture, maxDepth, maxNodes, preserveValues);
        writeValue(value, json, 0);
        return json;
    }

    private static void writeValue(final RailixValue value, final JsonOutput json, final int depth) {
        if (!json.tryConsumeNode()) {
            return;
        }
        switch (value) {
            case RailixValue.NullValue ignored -> json.append("null");
            case RailixValue.BooleanValue bool -> json.append(bool.value());
            case RailixValue.NumberValue number -> {
                final BigDecimal source = number.value();
                if (!RailixData.fitsCanonicalNumber(source)) {
                    throw new IllegalArgumentException(
                            "Number exceeds the " + RailixData.MAX_CANONICAL_NUMBER_CHARACTERS
                                    + "-character canonical limit."
                    );
                }
                if (json.preserveValues) {
                    writeTransferNumber(source, json);
                    return;
                }
                final BigDecimal canonical =
                        source.signum() == 0 ? BigDecimal.ZERO : source.stripTrailingZeros();
                json.append(canonical.toPlainString());
            }
            case RailixValue.StringValue string -> writeString(string.value(), json);
            case RailixValue.ArrayValue array -> {
                checkWriteDepth(depth, json.maxDepth);
                json.append('[');
                for (int index = 0; index < array.values().size() && !json.exceeded(); index++) {
                    if (index > 0) {
                        json.append(',');
                    }
                    writeValue(array.values().get(index), json, depth + 1);
                }
                json.append(']');
            }
            case RailixValue.ObjectValue object -> {
                checkWriteDepth(depth, json.maxDepth);
                // Every field needs at least one node for its key and one for its value.
                if (object.values().size() > json.remainingNodes / 2) {
                    json.exceeded = true;
                    return;
                }
                json.append('{');
                boolean first = true;
                final Set<String> keys = object.values().keySet();
                final Iterable<String> ordered = json.preserveValues ? keys : keys.stream().sorted().toList();
                for (final String key : ordered) {
                    if (!json.tryConsumeNode()) {
                        break;
                    }
                    if (!first) {
                        json.append(',');
                    }
                    first = false;
                    writeString(key, json);
                    json.append(':');
                    writeValue(object.values().get(key), json, depth + 1);
                }
                json.append('}');
            }
        }
    }

    private static void writeTransferNumber(final BigDecimal number, final JsonOutput json) {
        final int limit = RailixData.MAX_CANONICAL_NUMBER_CHARACTERS;
        if (number.precision() > limit || number.scale() == Integer.MIN_VALUE) {
            json.exceeded = true;
            return;
        }
        final String text = number.toString();
        if (text.length() - (number.signum() < 0 ? 1 : 0) > limit) {
            json.exceeded = true;
            return;
        }
        json.append(text);
    }

    private static void checkWriteDepth(final int depth, final int maxDepth) {
        if (depth >= maxDepth) {
            throw new IllegalArgumentException(
                    "Railix JSON exceeds the maximum container depth of " + maxDepth + "."
            );
        }
    }

    private static void writeString(final String value, final JsonOutput json) {
        if (invalidSurrogate(value) >= 0) {
            throw new IllegalArgumentException(UNPAIRED_SURROGATE);
        }
        json.append('"');
        for (int index = 0; index < value.length() && !json.exceeded(); index++) {
            final char character = value.charAt(index);
            switch (character) {
                case '"' -> json.append("\\\"");
                case '\\' -> json.append("\\\\");
                case '\b' -> json.append("\\b");
                case '\f' -> json.append("\\f");
                case '\n' -> json.append("\\n");
                case '\r' -> json.append("\\r");
                case '\t' -> json.append("\\t");
                default -> {
                    if (character < 0x20) {
                        json.append("\\u%04x".formatted((int) character));
                    } else {
                        final int codePoint = value.codePointAt(index);
                        json.appendCodePoint(codePoint);
                        index += Character.charCount(codePoint) - 1;
                    }
                }
            }
        }
        json.append('"');
    }

    private static final class JsonOutput implements TransferMeasurement {
        private final StringBuilder value;
        private final int maxBytes;
        private final int maxDepth;
        private final boolean preserveValues;
        private int bytes;
        private int remainingNodes;
        private boolean exceeded;

        private JsonOutput(final int maxBytes) {
            this(maxBytes, true, RailixData.DEFAULT_MAX_DEPTH);
        }

        private JsonOutput(final int maxBytes, final boolean capture, final int maxDepth) {
            this(maxBytes, capture, maxDepth, Integer.MAX_VALUE, false);
        }

        private JsonOutput(final int maxBytes, final boolean capture, final int maxDepth, final int maxNodes,
                           final boolean preserveValues) {
            this.maxBytes = maxBytes;
            this.value = capture ? new StringBuilder() : null;
            this.maxDepth = maxDepth;
            this.remainingNodes = maxNodes;
            this.preserveValues = preserveValues;
        }

        private boolean tryConsumeNode() {
            if (exceeded || remainingNodes == 0) {
                exceeded = true;
                return false;
            }
            remainingNodes--;
            return true;
        }

        private void append(final boolean source) {
            append(Boolean.toString(source));
        }

        private void append(final char source) {
            appendCodePoint(source);
        }

        private void append(final String source) {
            for (int index = 0; index < source.length() && !exceeded; ) {
                final int codePoint = source.codePointAt(index);
                appendCodePoint(codePoint);
                index += Character.charCount(codePoint);
            }
        }

        private void appendCodePoint(final int codePoint) {
            final int added = codePoint <= 0x7f ? 1 : codePoint <= 0x7ff ? 2 : codePoint <= 0xffff ? 3 : 4;
            if (maxBytes > 0 && bytes > maxBytes - added) {
                exceeded = true;
                return;
            }
            if (value != null) {
                value.appendCodePoint(codePoint);
            }
            bytes += added;
        }

        @Override
        public boolean exceeded() {
            return exceeded;
        }

        @Override
        public int remainingBytes() {
            return maxBytes - bytes;
        }

        @Override
        public int remainingNodes() {
            return remainingNodes;
        }

        private String value() {
            return value.toString();
        }
    }

    private RailixValue value() {
        if (atEnd()) {
            throw failure("Expected a JSON value.");
        }
        consumeNode();
        return switch (current()) {
            case '{' -> container(true);
            case '[' -> container(false);
            case '"' -> RailixValue.string(string());
            case 't' -> literal("true", RailixValue.bool(true));
            case 'f' -> literal("false", RailixValue.bool(false));
            case 'n' -> literal("null", RailixValue.nullValue());
            default -> {
                if (current() != '-' && !digit(current())) {
                    throw failure("Expected a JSON value.");
                }
                yield number();
            }
        };
    }

    private void consumeNode() {
        if (remainingNodes == 0) {
            throw failure("JSON exceeds the maximum node count.");
        }
        remainingNodes--;
    }

    private RailixValue container(final boolean object) {
        if (depth >= maxDepth) {
            throw failure("JSON exceeds the maximum container depth of " + maxDepth + ".");
        }
        depth++;
        try {
            return object ? object() : array();
        } finally {
            depth--;
        }
    }

    private RailixValue.ObjectValue object() {
        consume('{');
        skipWhitespace();
        final Map<String, RailixValue> values = new LinkedHashMap<>();
        if (consumeIf('}')) {
            return RailixValue.object(values);
        }
        while (true) {
            if (atEnd() || current() != '"') {
                throw failure("Expected an object field name.");
            }
            final int keyLine = line;
            final int keyColumn = column;
            consumeNode();
            final String key = string();
            if (values.containsKey(key)) {
                throw new JsonFailure("Duplicate object field: " + key, keyLine, keyColumn);
            }
            skipWhitespace();
            consume(':');
            skipWhitespace();
            values.put(key, value());
            skipWhitespace();
            if (consumeIf('}')) {
                return RailixValue.object(values);
            }
            consume(',');
            skipWhitespace();
        }
    }

    private RailixValue.ArrayValue array() {
        consume('[');
        skipWhitespace();
        final List<RailixValue> values = new ArrayList<>();
        if (consumeIf(']')) {
            return RailixValue.array(values);
        }
        while (true) {
            values.add(value());
            skipWhitespace();
            if (consumeIf(']')) {
                return RailixValue.array(values);
            }
            consume(',');
            skipWhitespace();
        }
    }

    private String string() {
        consume('"');
        final StringBuilder result = new StringBuilder();
        while (!atEnd()) {
            final char character = current();
            advance();
            if (character == '"') {
                final String value = result.toString();
                if (invalidSurrogate(value) >= 0) {
                    throw failure(UNPAIRED_SURROGATE);
                }
                return value;
            }
            if (character == '\\') {
                result.append(escape());
            } else {
                if (character < 0x20) {
                    throw failure("Control characters are not allowed in JSON strings.");
                }
                result.append(character);
            }
        }
        throw failure("Unterminated JSON string.");
    }

    private char escape() {
        if (atEnd()) {
            throw failure("Unterminated JSON escape.");
        }
        final char escaped = current();
        advance();
        return switch (escaped) {
            case '"', '\\', '/' -> escaped;
            case 'b' -> '\b';
            case 'f' -> '\f';
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case 'u' -> unicodeEscape();
            default -> throw failure("Unsupported JSON escape: \\" + escaped);
        };
    }

    private char unicodeEscape() {
        if (index + 4 > source.length()) {
            throw failure("Incomplete Unicode escape.");
        }
        final String digits = source.substring(index, index + 4);
        for (int offset = 0; offset < 4; offset++) {
            advance();
        }
        try {
            return (char) Integer.parseInt(digits, 16);
        } catch (final NumberFormatException exception) {
            throw failure("Invalid Unicode escape: " + digits);
        }
    }

    private RailixValue number() {
        final int start = index;
        consumeIf('-');
        integerDigits();
        if (consumeIf('.')) {
            digits();
        }
        if (consumeIf('e') || consumeIf('E')) {
            if (!atEnd() && (current() == '+' || current() == '-')) {
                advance();
            }
            digits();
        }
        final String encoded = source.substring(start, index);
        final int magnitudeCharacters = encoded.length() - (encoded.charAt(0) == '-' ? 1 : 0);
        if (magnitudeCharacters > RailixData.MAX_CANONICAL_NUMBER_CHARACTERS) {
            throw failure(NUMBER_SOURCE_LIMIT_MESSAGE);
        }
        try {
            return RailixValue.number(new BigDecimal(encoded));
        } catch (final NumberFormatException exception) {
            throw failure("Invalid JSON number: " + encoded);
        }
    }

    private void integerDigits() {
        if (atEnd() || !digit(current())) {
            throw failure("Expected a digit.");
        }
        if (consumeIf('0')) {
            if (!atEnd() && digit(current())) {
                throw failure("Leading zeroes are not allowed in JSON numbers.");
            }
            return;
        }
        digits();
    }

    private void digits() {
        final int start = index;
        while (!atEnd() && digit(current())) {
            advance();
        }
        if (start == index) {
            throw failure("Expected a digit.");
        }
    }

    private RailixValue literal(final String expected, final RailixValue value) {
        for (int offset = 0; offset < expected.length(); offset++) {
            if (atEnd() || current() != expected.charAt(offset)) {
                throw failure("Expected JSON literal: " + expected);
            }
            advance();
        }
        return value;
    }

    private void skipWhitespace() {
        while (!atEnd() && whitespace(current())) {
            advance();
        }
    }

    private void consume(final char expected) {
        if (atEnd() || current() != expected) {
            throw failure("Expected '" + expected + "'.");
        }
        advance();
    }

    private boolean consumeIf(final char expected) {
        if (!atEnd() && current() == expected) {
            advance();
            return true;
        }
        return false;
    }

    private char current() {
        return source.charAt(index);
    }

    private boolean atEnd() {
        return index >= source.length();
    }

    private void advance() {
        final char character = source.charAt(index++);
        if (character == '\r') {
            line++;
            column = 1;
        } else if (character == '\n') {
            if (index < 2 || source.charAt(index - 2) != '\r') {
                line++;
            }
            column = 1;
        } else {
            column++;
        }
    }

    private JsonFailure failure(final String message) {
        return new JsonFailure(message, line, column);
    }

    private static boolean digit(final char character) {
        return character >= '0' && character <= '9';
    }

    private static boolean whitespace(final char character) {
        return character == ' ' || character == '\t' || character == '\n' || character == '\r';
    }

    private static int invalidSurrogate(final String value) {
        for (int index = 0; index < value.length(); index++) {
            final char character = value.charAt(index);
            if (Character.isHighSurrogate(character)) {
                if (index + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(index + 1))) {
                    return index;
                }
                index++;
            } else if (Character.isLowSurrogate(character)) {
                return index;
            }
        }
        return -1;
    }

    public sealed interface Result permits Parsed, Invalid {
    }

    public record Parsed(RailixValue value) implements Result {
    }

    public record Invalid(String message, int line, int column) implements Result {
    }

    private static final class JsonFailure extends RuntimeException {
        private final int line;
        private final int column;

        private JsonFailure(final String message, final int line, final int column) {
            super(message, null, false, false);
            this.line = line;
            this.column = column;
        }
    }
}
