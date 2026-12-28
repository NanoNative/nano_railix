package dev.nanonative.railix.stdlib;

import dev.nanonative.railix.core.step.StepInput;
import dev.nanonative.railix.core.step.StepResult;
import dev.nanonative.railix.core.value.RailixData;
import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.core.value.ValueShape;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.ResolverStyle;
import java.time.temporal.TemporalQueries;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Stateless primitive implementations kept separate from Creator catalog metadata. */
public final class PrimitiveStepHandlers {
    private static final BigDecimal MIN_MILLIS = BigDecimal.valueOf(Long.MIN_VALUE);
    private static final BigDecimal MAX_MILLIS = BigDecimal.valueOf(Long.MAX_VALUE);

    private PrimitiveStepHandlers() {
    }

    public static final class Lowercase {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.string(text(value).toLowerCase(Locale.ROOT)));
        }
    }

    public static final class Uppercase {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.string(text(value).toUpperCase(Locale.ROOT)));
        }
    }

    public static final class Trim {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.string(text(value).strip()));
        }
    }

    public static final class CamelCase {
        /** Formats the input value in camel case. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return identifier(input, "", false);
        }
    }

    public static final class PascalCase {
        /** Formats the input value in pascal case. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return identifier(input, "", true);
        }
    }

    public static final class SnakeCase {
        /** Formats the input value in snake case. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return identifier(input, "_", false);
        }
    }

    public static final class KebabCase {
        /** Formats the input value in kebab case. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return identifier(input, "-", false);
        }
    }

    public static final class NormalizeSpace {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.string(normalizeSpace(text(value))));
        }
    }

    public static final class NormalizeNfc {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.string(Normalizer.normalize(text(value), Normalizer.Form.NFC)));
        }
    }

    public static final class TextLength {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(textLength(value)));
        }
    }

    public static final class TextIsEmpty {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.bool(text(value).isEmpty()));
        }
    }

    public static final class TextIsBlank {
        /** Tests whether the value is empty or consists entirely of Java whitespace. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return value(RailixValue.bool(text(input.value("value")).isBlank()));
        }
    }

    public static final class RemovePrefix {
        /** Removes a matching literal prefix once. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final String source = text(input.value("value"));
            final String prefix = text(input.value("prefix"));
            return value(RailixValue.string(source.startsWith(prefix)
                    ? source.substring(prefix.length()) : source));
        }
    }

    public static final class RemoveSuffix {
        /** Removes a matching literal suffix once. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final String source = text(input.value("value"));
            final String suffix = text(input.value("suffix"));
            return value(RailixValue.string(source.endsWith(suffix)
                    ? source.substring(0, source.length() - suffix.length()) : source));
        }
    }

    public static final class Contains {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, text(input.value("value")).contains(text(input.value("needle"))));
        }
    }

    public static final class StartsWith {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, text(input.value("value")).startsWith(text(input.value("prefix"))));
        }
    }

    public static final class EndsWith {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, text(input.value("value")).endsWith(text(input.value("suffix"))));
        }
    }

    /** Extracts a half-open range from the original text without splitting it into pieces. */
    public static final class Substring {
        /** Returns the selected text, including an empty selection, or the fallback or invalid for missing bounds. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final String source = input.string("value");
            return configuration.textRange("from", "to", source)
                    .map(range -> value(RailixValue.string(source.substring(range.start(), range.end()))))
                    .orElseGet(() -> invalid(input));
        }
    }

    public static final class TextToBoolean {
        /** Accepts exact JSON boolean literals, otherwise uses the fallback or returns invalid. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return switch (text(input.value("value"))) {
                case "true" -> value(RailixValue.bool(true));
                case "false" -> value(RailixValue.bool(false));
                default -> invalid(input);
            };
        }
    }

    public static final class NumberToBoolean {
        /** Accepts zero and one, otherwise uses the fallback or returns invalid. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final BigDecimal source = number(input.value("value"));
            if (source.signum() == 0) return value(RailixValue.bool(false));
            if (source.compareTo(BigDecimal.ONE) == 0) return value(RailixValue.bool(true));
            return invalid(input);
        }
    }

    public static final class NumberIsInteger {
        /** Tests for a whole number without rounding to floating point. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return value(RailixValue.bool(number(input.value("value")).stripTrailingZeros().scale() <= 0));
        }
    }

    public static final class TextToNumber {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final String source = text(input.value("value"));
            if (source.isEmpty()
                    || source.charAt(source.length() - 1) < '0'
                    || source.charAt(source.length() - 1) > '9'
                    || source.charAt(0) != '-' && (source.charAt(0) < '0' || source.charAt(0) > '9')) {
                return invalid(input);
            }
            final RailixData.Result parsed = RailixData.normalize(
                    RailixData.Format.JSON,
                    source.getBytes(StandardCharsets.UTF_8)
            );
            return parsed instanceof RailixData.Normalized normalized
                    && normalized.value() instanceof RailixValue.NumberValue number
                    ? value(number) : invalid(input);
        }
    }

    public static final class Floor {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(number(value).setScale(0, RoundingMode.FLOOR)));
        }
    }

    public static final class Ceil {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(number(value).setScale(0, RoundingMode.CEILING)));
        }
    }

    public static final class Round {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(number(value).setScale(0, RoundingMode.HALF_UP)));
        }
    }

    public static final class Absolute {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(number(value).abs()));
        }
    }

    public static final class Negate {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(
                    number(value).signum() == 0 ? BigDecimal.ZERO : number(value).negate()
            ));
        }
    }

    public static final class Sign {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(number(value).signum()));
        }
    }

    public static final class GreaterThan {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, comparison(input) > 0);
        }
    }

    public static final class GreaterOrEqual {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, comparison(input) >= 0);
        }
    }

    public static final class LessThan {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, comparison(input) < 0);
        }
    }

    public static final class LessOrEqual {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, comparison(input) <= 0);
        }
    }

    public static final class BooleanNot {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.bool(!((RailixValue.BooleanValue) value).value()));
        }
    }

    public static final class ListSize {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.number(((RailixValue.ArrayValue) value).values().size()));
        }
    }

    public static final class ListIsEmpty {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, value -> RailixValue.bool(((RailixValue.ArrayValue) value).values().isEmpty()));
        }
    }

    public static final class RemoveNulls {
        /** Drops only top-level nulls and preserves list order. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final var source = (RailixValue.ArrayValue) input.value("value");
            if (!source.values().contains(RailixValue.nullValue())) return value(source);
            return value(RailixValue.array(source.values().stream()
                    .filter(item -> !(item instanceof RailixValue.NullValue)).toList()));
        }
    }

    public static final class ObjectKeys {
        /** Lists keys in canonical JSON order. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final var source = (RailixValue.ObjectValue) input.value("value");
            return value(RailixValue.array(source.values().keySet().stream()
                    .sorted().<RailixValue>map(RailixValue::string).toList()));
        }
    }

    public static final class ListReverse {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final List<RailixValue> source = ((RailixValue.ArrayValue) input.value("value")).values();
            final List<RailixValue> reversed = new ArrayList<>(source.size());
            for (int index = source.size() - 1; index >= 0; index--) {
                reversed.add(source.get(index));
            }
            return value(RailixValue.array(reversed));
        }
    }

    public static final class ListSum {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final Optional<List<RailixValue.NumberValue>> values = numbers(input.value("value"));
            if (values.isEmpty()) {
                return StepResult.outcome("invalid");
            }
            BigDecimal sum = BigDecimal.ZERO;
            for (final RailixValue.NumberValue number : values.get()) {
                sum = sum.add(number.value());
            }
            return RailixData.fitsCanonicalNumber(sum)
                    ? value(RailixValue.number(sum))
                    : StepResult.outcome("invalid");
        }
    }

    public static final class ListMinimum {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return listExtreme(input, true);
        }
    }

    public static final class ListMaximum {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return listExtreme(input, false);
        }
    }

    public static final class ListPercentile {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final Optional<List<RailixValue.NumberValue>> values = numbers(input.value("value"));
            if (values.isEmpty()) {
                return StepResult.outcome("invalid");
            }
            if (values.get().isEmpty()) {
                return StepResult.outcome("empty");
            }
            final List<RailixValue.NumberValue> ordered = new ArrayList<>(values.get());
            ordered.sort(Comparator.comparing(RailixValue.NumberValue::value));
            final BigDecimal percentile = number(input.value("percentile"));
            final int rank = percentile.signum() == 0
                    ? 0
                    : percentile.multiply(BigDecimal.valueOf(ordered.size()))
                            .divide(BigDecimal.valueOf(100), 0, RoundingMode.CEILING)
                            .intValueExact() - 1;
            return value(ordered.get(rank));
        }
    }

    /** Formats an instant or a calendar date, defaulting to ISO. */
    public static final class ToDate {
        /** Formats the date in the selected zone, or the source's date when no zone was supplied. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return Temporal.DATE.convert(configuration, input);
        }
    }

    /** Projects an instant or a clock reading onto a millisecond clock. */
    public static final class ToTime {
        /** Returns HH:mm:ss.SSS without borrowing the server's date or zone. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return Temporal.TIME.convert(configuration, input);
        }
    }

    /** Resolves unambiguous instants to epoch milliseconds. */
    public static final class ToTimestamp {
        /** Returns a signed, integral millisecond count without rounding or guessing a unit. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return Temporal.TIMESTAMP.convert(configuration, input);
        }
    }

    private enum Temporal {
        DATE, TIME, TIMESTAMP;

        private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.ROOT);
        private static final DateTimeFormatter DOTTED = strict("dd.MM.uuuu");
        private static final DateTimeFormatter DAY_FIRST = strict("dd/MM/uuuu");
        private static final DateTimeFormatter MONTH_FIRST = strict("MM/dd/uuuu");
        private static final DateTimeFormatter COMPACT = strict("uuuuMMdd");
        private static final DateTimeFormatter DATE_TIME = new DateTimeFormatterBuilder()
                .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME).optionalStart().appendOffsetId().optionalEnd()
                .toFormatter(Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
        private static final Pattern EPOCH = Pattern.compile("[+-]?[0-9]++(?:\\.[0-9]++)?");

        static DateTimeFormatter strict(final String pattern) {
            return DateTimeFormatter.ofPattern(pattern, Locale.ROOT).withResolverStyle(ResolverStyle.STRICT);
        }

        StepResult convert(final StepInput configuration, final StepInput input) {
            final RailixValue source = input.value("value");
            try {
                if (source instanceof RailixValue.StringValue raw
                        && raw.value().length() > RailixData.MAX_CANONICAL_NUMBER_CHARACTERS) return invalid(input);
                final Optional<ZoneId> zone = configuration.optionalValue("zone")
                        .map(PrimitiveStepHandlers::text).map(ZoneId::of);
                if (source instanceof RailixValue.NumberValue || EPOCH.matcher(text(source)).matches()) {
                    final BigDecimal count = source instanceof RailixValue.NumberValue numeric
                            ? numeric.value() : new BigDecimal(text(source));
                    final boolean seconds = configuration.option("unit").equals("seconds");
                    final long millis = (seconds ? count.scaleByPowerOfTen(3) : count).longValueExact();
                    if (this == TIMESTAMP) return value(RailixValue.number(millis));
                    return project(configuration, LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), zone.orElse(ZoneOffset.UTC)));
                }

                final String raw = text(source);
                if (raw.indexOf('T') < 0) {
                    if (this == TIME && zone.isEmpty()) return clock(LocalTime.parse(raw), input);
                    if (this != DATE) return invalid(input);
                    final DateTimeFormatter format = raw.indexOf('.') >= 0 ? DOTTED
                            : raw.indexOf('/') < 0 ? DateTimeFormatter.ISO_LOCAL_DATE
                            : switch (configuration.option("date_order")) {
                                case "day_first" -> DAY_FIRST;
                                case "month_first" -> MONTH_FIRST;
                                default -> DateTimeFormatter.ISO_LOCAL_DATE;
                            };
                    return date(configuration, LocalDate.parse(raw, format));
                }

                final var parsed = DATE_TIME.parse(raw);
                final LocalDateTime local = LocalDateTime.from(parsed);
                if (this != DATE && local.getNano() % 1_000_000 != 0) return invalid(input);
                final ZoneOffset offset = parsed.query(TemporalQueries.offset());
                if (offset != null) {
                    if (this == TIMESTAMP) return value(RailixValue.number(local.toInstant(offset).toEpochMilli()));
                    return project(configuration, zone.isPresent() ? LocalDateTime.ofInstant(local.toInstant(offset), zone.get()) : local);
                }
                if (zone.isEmpty()) return this == TIMESTAMP ? invalid(input) : project(configuration, local);
                final List<ZoneOffset> offsets = zone.get().getRules().getValidOffsets(local);
                if (offsets.size() != 1) return invalid(input);
                return this == TIMESTAMP ? value(RailixValue.number(local.toInstant(offsets.getFirst()).toEpochMilli()))
                        : project(configuration, local);
            } catch (final DateTimeException | ArithmeticException | NumberFormatException invalid) {
                return invalid(input);
            }
        }

        StepResult project(final StepInput configuration, final LocalDateTime local) {
            return this == DATE ? date(configuration, local.toLocalDate()) : value(RailixValue.string(CLOCK.format(local)));
        }

        static StepResult date(final StepInput configuration, final LocalDate date) {
            final String result = switch (configuration.option("output_format")) {
                case "dd.MM.yyyy" -> DOTTED.format(date);
                case "dd/MM/yyyy" -> DAY_FIRST.format(date);
                case "MM/dd/yyyy" -> MONTH_FIRST.format(date);
                case "yyyyMMdd" -> COMPACT.format(date);
                case "custom" -> strict(configuration.selected("output_format").string("pattern")
                        .replace("yyyy", "uuuu")).format(date);
                default -> date.toString();
            };
            return value(RailixValue.string(result));
        }

        static StepResult clock(final LocalTime time, final StepInput input) {
            return time.getNano() % 1_000_000 == 0 ? value(RailixValue.string(CLOCK.format(time))) : invalid(input);
        }
    }

    public static final class UtcMillis {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final BigDecimal integer = number(input.value("value")).stripTrailingZeros();
            return predicate(input, integer.scale() <= 0
                    && integer.compareTo(MIN_MILLIS) >= 0
                    && integer.compareTo(MAX_MILLIS) <= 0);
        }
    }

    public static final class NumberToText {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            final BigDecimal source = number(input.value("value"));
            final BigDecimal canonical = source.signum() == 0 ? BigDecimal.ZERO : source.stripTrailingZeros();
            return value(RailixValue.string(canonical.toPlainString()));
        }
    }

    public static final class BooleanToText {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, source -> RailixValue.string(
                    Boolean.toString(((RailixValue.BooleanValue) source).value())
            ));
        }
    }

    public static final class BooleanToNumber {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, source -> RailixValue.number(
                    ((RailixValue.BooleanValue) source).value() ? 1 : 0
            ));
        }
    }

    public static final class ValueWrapList {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, source -> RailixValue.array(List.of(source)));
        }
    }

    public static final class ValueToJson {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return unary(input, source -> RailixValue.string(RailixJson.write(source)));
        }
    }

    public static final class ValueEquals {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, equalValues(input.value("value"), input.value("expected")));
        }
    }

    public static final class ValueIsType {
        /**
         * Tests a JSON value's type without converting it; JSON null is a value, not absence.
         *
         * @param configuration compiled configuration with the validated type option
         * @param input invocation containing the required value
         * @return an ok result with a Boolean value indicating an exact type match
         */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, ValueShape.shapeOf(input.value("value")).name()
                    .equalsIgnoreCase(configuration.option("type")));
        }
    }

    public static final class ValueNotEquals {
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return predicate(input, !equalValues(input.value("value"), input.value("expected")));
        }
    }

    private static StepResult invalid(final StepInput input) {
        return input.optionalValue("fallback").map(PrimitiveStepHandlers::value)
                .orElseGet(() -> StepResult.outcome("invalid"));
    }

    private static StepResult identifier(final StepInput input, final String separator, final boolean capitalizeFirst) {
        final String source = text(input.value("value"));
        final StringBuilder result = new StringBuilder(source.length());
        int previous = -1;
        for (int offset = 0; offset < source.length();) {
            final int point = source.codePointAt(offset);
            offset += Character.charCount(point);
            if (!Character.isLetterOrDigit(point)) {
                final int type = Character.getType(point);
                if (previous != -1 && (type == Character.NON_SPACING_MARK
                        || type == Character.COMBINING_SPACING_MARK || type == Character.ENCLOSING_MARK)) {
                    result.appendCodePoint(point);
                } else {
                    previous = -1;
                }
                continue;
            }
            // Split "itemID" before I and "HTTPServer" before S.
            final boolean boundary = previous == -1 || Character.isUpperCase(point)
                    && (!Character.isUpperCase(previous)
                    || offset < source.length() && Character.isLowerCase(source.codePointAt(offset)));
            final boolean capitalize = boundary && (result.isEmpty() ? capitalizeFirst : separator.isEmpty());
            if (boundary && !result.isEmpty()) result.append(separator);
            result.appendCodePoint(capitalize ? Character.toTitleCase(point) : Character.toLowerCase(point));
            previous = point;
        }
        return value(RailixValue.string(result.toString()));
    }

    private static StepResult unary(
            final StepInput input,
            final Function<RailixValue, RailixValue> operation
    ) {
        return value(operation.apply(input.value("value")));
    }

    private static StepResult predicate(final StepInput input, final boolean result) {
        return value(RailixValue.bool(result));
    }

    private static int comparison(final StepInput input) {
        return number(input.value("value")).compareTo(number(input.value("than")));
    }

    private static StepResult listExtreme(final StepInput input, final boolean minimum) {
        final Optional<List<RailixValue.NumberValue>> values = numbers(input.value("value"));
        if (values.isEmpty()) {
            return StepResult.outcome("invalid");
        }
        if (values.get().isEmpty()) {
            return StepResult.outcome("empty");
        }
        RailixValue.NumberValue result = values.get().getFirst();
        for (final RailixValue.NumberValue candidate : values.get()) {
            final int compared = candidate.value().compareTo(result.value());
            if (minimum ? compared < 0 : compared > 0) {
                result = candidate;
            }
        }
        return value(result);
    }

    private static StepResult value(final RailixValue value) {
        return StepResult.outcome("ok").output("value", value);
    }

    private static Optional<List<RailixValue.NumberValue>> numbers(final RailixValue value) {
        final List<RailixValue.NumberValue> numbers = new ArrayList<>();
        for (final RailixValue item : ((RailixValue.ArrayValue) value).values()) {
            if (!(item instanceof RailixValue.NumberValue number)) {
                return Optional.empty();
            }
            numbers.add(number);
        }
        return Optional.of(numbers);
    }

    private static boolean equalValues(final RailixValue first, final RailixValue second) {
        final List<RailixValue> firstValues = new ArrayList<>(List.of(first));
        final List<RailixValue> secondValues = new ArrayList<>(List.of(second));
        for (int index = 0; index < firstValues.size(); index++) {
            final RailixValue left = firstValues.get(index);
            final RailixValue right = secondValues.get(index);
            if (ValueShape.shapeOf(left) != ValueShape.shapeOf(right)) {
                return false;
            }
            switch (left) {
                case RailixValue.NullValue ignored -> {
                }
                case RailixValue.BooleanValue value -> {
                    if (value.value() != ((RailixValue.BooleanValue) right).value()) {
                        return false;
                    }
                }
                case RailixValue.NumberValue value -> {
                    if (value.value().compareTo(((RailixValue.NumberValue) right).value()) != 0) {
                        return false;
                    }
                }
                case RailixValue.StringValue value -> {
                    if (!value.value().equals(((RailixValue.StringValue) right).value())) {
                        return false;
                    }
                }
                case RailixValue.ArrayValue value -> {
                    final List<RailixValue> other = ((RailixValue.ArrayValue) right).values();
                    if (value.values().size() != other.size()) {
                        return false;
                    }
                    firstValues.addAll(value.values());
                    secondValues.addAll(other);
                }
                case RailixValue.ObjectValue value -> {
                    final var other = ((RailixValue.ObjectValue) right).values();
                    if (!value.values().keySet().equals(other.keySet())) {
                        return false;
                    }
                    for (final String name : value.values().keySet()) {
                        firstValues.add(value.values().get(name));
                        secondValues.add(other.get(name));
                    }
                }
            }
        }
        return true;
    }

    private static BigDecimal number(final RailixValue value) {
        return ((RailixValue.NumberValue) value).value();
    }

    private static String text(final RailixValue value) {
        return ((RailixValue.StringValue) value).value();
    }

    private static int textLength(final RailixValue value) {
        final String source = text(value);
        return source.codePointCount(0, source.length());
    }

    private static String normalizeSpace(final String source) {
        final StringBuilder normalized = new StringBuilder(source.length());
        boolean whitespace = false;
        for (int offset = 0; offset < source.length();) {
            final int codePoint = source.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.isWhitespace(codePoint)) {
                whitespace = !normalized.isEmpty();
            } else {
                if (whitespace) {
                    normalized.append(' ');
                }
                normalized.appendCodePoint(codePoint);
                whitespace = false;
            }
        }
        return normalized.toString();
    }
}
