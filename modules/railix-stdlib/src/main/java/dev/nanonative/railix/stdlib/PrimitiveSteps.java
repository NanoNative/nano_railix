package dev.nanonative.railix.stdlib;

import dev.nanonative.railix.core.step.StepDefinition;
import dev.nanonative.railix.core.step.StepDefinition.Input;
import dev.nanonative.railix.core.value.RailixData;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.core.value.ValueRefinement;
import dev.nanonative.railix.core.value.ValueShape;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** Small, stateless unary Steps usable as mapped graph nodes or in an ordered nested Step input. */
public final class PrimitiveSteps {
    private PrimitiveSteps() {
    }

    /** Returns every built-in unary Step in stable catalog order. */
    public static List<StepDefinition> definitions() {
        return List.of(
                primitive("text.lowercase", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.Lowercase.class),
                primitive("text.uppercase", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.Uppercase.class),
                primitive("text.trim", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.Trim.class, "strip"),
                primitive("text.normalize-space", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.NormalizeSpace.class),
                primitive("text.normalize-nfc", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.NormalizeNfc.class),
                primitive("text.camel-case", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.CamelCase.class, "camelCase"),
                primitive("text.pascal-case", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.PascalCase.class, "pascalCase"),
                primitive("text.snake-case", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.SnakeCase.class, "snakeCase"),
                primitive("text.kebab-case", ValueShape.STRING, ValueShape.STRING,
                        PrimitiveStepHandlers.KebabCase.class, "kebabCase"),
                primitive("text.length", ValueShape.STRING, ValueShape.NUMBER,
                        PrimitiveStepHandlers.TextLength.class),
                primitive("text.is-empty", ValueShape.STRING, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.TextIsEmpty.class),
                primitive("text.is-blank", ValueShape.STRING, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.TextIsBlank.class),
                textOperation("text.contains", "needle", ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.Contains.class),
                textOperation("text.starts-with", "prefix", ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.StartsWith.class),
                textOperation("text.ends-with", "suffix", ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.EndsWith.class),
                textOperation("text.remove-prefix", "prefix", ValueShape.STRING,
                        PrimitiveStepHandlers.RemovePrefix.class),
                textOperation("text.remove-suffix", "suffix", ValueShape.STRING,
                        PrimitiveStepHandlers.RemoveSuffix.class),
                StepDefinition.named("text.substring", "1")
                        .transform(ValueShape.STRING, ValueShape.STRING)
                        .searchTerms("extract", "between", "slice")
                        .textRange("from", "to")
                        .input("fallback", Input.json(ValueShape.STRING).optional())
                        .outcome("invalid")
                        .implementation(PrimitiveStepHandlers.Substring.class),
                temporal(ValueShape.STRING, "date", PrimitiveStepHandlers.ToDate.class),
                temporal(ValueShape.NUMBER, "date", PrimitiveStepHandlers.ToDate.class),
                temporal(ValueShape.STRING, "time", PrimitiveStepHandlers.ToTime.class),
                temporal(ValueShape.NUMBER, "time", PrimitiveStepHandlers.ToTime.class),
                temporal(ValueShape.STRING, "timestamp", PrimitiveStepHandlers.ToTimestamp.class),
                temporal(ValueShape.NUMBER, "timestamp", PrimitiveStepHandlers.ToTimestamp.class),
                conversion("text.to-number", ValueShape.STRING, ValueShape.NUMBER,
                        PrimitiveStepHandlers.TextToNumber.class),
                conversion("text.to-boolean", ValueShape.STRING, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.TextToBoolean.class),
                conversion("number.to-boolean", ValueShape.NUMBER, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.NumberToBoolean.class),
                primitive("number.is-integer", ValueShape.NUMBER, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.NumberIsInteger.class),
                primitive("number.floor", ValueShape.NUMBER, ValueShape.NUMBER,
                        PrimitiveStepHandlers.Floor.class),
                primitive("number.ceil", ValueShape.NUMBER, ValueShape.NUMBER,
                        PrimitiveStepHandlers.Ceil.class),
                primitive("number.round", ValueShape.NUMBER, ValueShape.NUMBER,
                        PrimitiveStepHandlers.Round.class),
                primitive("number.abs", ValueShape.NUMBER, ValueShape.NUMBER,
                        PrimitiveStepHandlers.Absolute.class),
                primitive("number.negate", ValueShape.NUMBER, ValueShape.NUMBER,
                        PrimitiveStepHandlers.Negate.class),
                primitive("number.sign", ValueShape.NUMBER, ValueShape.NUMBER,
                        PrimitiveStepHandlers.Sign.class),
                comparison("number.greater-than", "Greater Than",
                        PrimitiveStepHandlers.GreaterThan.class, "gt"),
                comparison(
                        "number.greater-or-equal",
                        "Greater Or Equal",
                        PrimitiveStepHandlers.GreaterOrEqual.class,
                        "gte",
                        "ge"
                ),
                comparison("number.less-than", "Less Than",
                        PrimitiveStepHandlers.LessThan.class, "lt"),
                comparison(
                        "number.less-or-equal",
                        "Less Or Equal",
                        PrimitiveStepHandlers.LessOrEqual.class,
                        "lte",
                        "le"
                ),
                primitive("boolean.not", ValueShape.BOOLEAN, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.BooleanNot.class),
                primitive("list.size", ValueShape.ARRAY, ValueShape.NUMBER,
                        PrimitiveStepHandlers.ListSize.class),
                primitive("list.is-empty", ValueShape.ARRAY, ValueShape.BOOLEAN,
                        PrimitiveStepHandlers.ListIsEmpty.class),
                primitive("list.remove-nulls", ValueShape.ARRAY, ValueShape.ARRAY,
                        PrimitiveStepHandlers.RemoveNulls.class),
                primitive("object.keys", ValueShape.OBJECT, ValueShape.ARRAY,
                        PrimitiveStepHandlers.ObjectKeys.class),
                listReverse(),
                listSum(),
                listExtreme("list.min", true),
                listExtreme("list.max", false),
                listPercentile(),
                utcMillis(),
                numberToText(),
                primitive("boolean.to-text", ValueShape.BOOLEAN, ValueShape.STRING,
                        PrimitiveStepHandlers.BooleanToText.class),
                primitive("boolean.to-number", ValueShape.BOOLEAN, ValueShape.NUMBER,
                        PrimitiveStepHandlers.BooleanToNumber.class),
                valueWrapList(),
                valueToJson(),
                StepDefinition.named("value.is-type", "1")
                        .displayName("Is Type")
                        .searchTerms("type", "shape")
                        .transform(ValueShape.ANY, ValueShape.BOOLEAN)
                        .input("type", StepDefinition.Input.options(Arrays.stream(ValueShape.values())
                                .filter(shape -> shape != ValueShape.ANY)
                                .map(shape -> StepDefinition.Input.option(shape.name().toLowerCase(Locale.ROOT)))
                                .toArray(StepDefinition.Option[]::new)).defaultOption("string"))
                        .implementation(PrimitiveStepHandlers.ValueIsType.class),
                valuePredicate("value.equals", "Equals",
                        PrimitiveStepHandlers.ValueEquals.class, "eq"),
                valuePredicate(
                        "value.not-equals",
                        "Not Equals",
                        PrimitiveStepHandlers.ValueNotEquals.class,
                        "neq",
                        "ne"
                )
        );
    }

    private static StepDefinition primitive(
            final String id,
            final ValueShape input,
            final ValueShape output,
            final Class<?> implementation,
            final String... searchTerms
    ) {
        return StepDefinition.named(id, "1")
                .transform(input, output)
                .searchTerms(searchTerms)
                .implementation(implementation);
    }

    private static StepDefinition primitive(
            final String id,
            final ValueShape input,
            final ValueRefinement inputRefinement,
            final ValueShape output,
            final ValueRefinement outputRefinement,
            final Class<?> implementation
    ) {
        return StepDefinition.named(id, "1")
                .primaryOutcome("ok")
                .receive("value", input, inputRefinement)
                .returns("value", output, outputRefinement)
                .implementation(implementation);
    }

    private static StepDefinition listReverse() {
        return primitive(
                "list.reverse",
                ValueShape.ARRAY,
                ValueRefinement.canonical().withMaxDepth(64),
                ValueShape.ARRAY,
                ValueRefinement.canonical().withMaxDepth(64),
                PrimitiveStepHandlers.ListReverse.class
        );
    }

    private static StepDefinition numberToText() {
        return primitive(
                "number.to-text",
                ValueShape.NUMBER,
                ValueRefinement.canonical(),
                ValueShape.STRING,
                ValueRefinement.canonical(),
                PrimitiveStepHandlers.NumberToText.class
        );
    }

    private static StepDefinition valueWrapList() {
        return primitive(
                "value.wrap-list",
                ValueShape.ANY,
                ValueRefinement.canonical().withMaxDepth(63),
                ValueShape.ARRAY,
                ValueRefinement.canonical().withMaxDepth(64),
                PrimitiveStepHandlers.ValueWrapList.class
        );
    }

    private static StepDefinition valueToJson() {
        return primitive(
                "value.to-json",
                ValueShape.ANY,
                ValueRefinement.canonical()
                        .withMaxDepth(64)
                        .withMaxJsonBytes(RailixData.DEFAULT_MAX_SOURCE_BYTES),
                ValueShape.STRING,
                ValueRefinement.canonical().withMaxJsonBytes(
                        RailixData.DEFAULT_MAX_SOURCE_BYTES * 2 + 2
                ),
                PrimitiveStepHandlers.ValueToJson.class
        );
    }

    private static StepDefinition comparison(
            final String id,
            final String displayName,
            final Class<?> implementation,
            final String... searchTerms
    ) {
        return StepDefinition.named(id, "1")
                .displayName(displayName)
                .searchTerms(searchTerms)
                .transform(ValueShape.NUMBER, ValueShape.BOOLEAN)
                .input("than", StepDefinition.Input.json(ValueShape.NUMBER)
                        .defaultValue(RailixValue.number(0)))
                .implementation(implementation);
    }

    private static StepDefinition textOperation(
            final String id,
            final String input,
            final ValueShape output,
            final Class<?> implementation
    ) {
        return StepDefinition.named(id, "1")
                .transform(ValueShape.STRING, output)
                .input(input, StepDefinition.Input.json(ValueShape.STRING)
                        .defaultValue(RailixValue.string("")))
                .implementation(implementation);
    }

    private static StepDefinition valuePredicate(
            final String id,
            final String displayName,
            final Class<?> implementation,
            final String... searchTerms
    ) {
        return StepDefinition.named(id, "1")
                .displayName(displayName)
                .searchTerms(searchTerms)
                .transform(ValueShape.ANY, ValueShape.BOOLEAN)
                .input("expected", StepDefinition.Input.json(ValueShape.ANY)
                        .defaultValue(RailixValue.nullValue()))
                .implementation(implementation);
    }

    private static StepDefinition conversion(
            final String id,
            final ValueShape from,
            final ValueShape to,
            final Class<?> implementation
    ) {
        return StepDefinition.named(id, "1")
                .transform(from, to)
                .input("fallback", StepDefinition.Input.json(to).optional())
                .outcome("invalid")
                .implementation(implementation);
    }

    private static StepDefinition temporal(
            final ValueShape source, final String name, final Class<?> implementation
    ) {
        final boolean timestamp = name.equals("timestamp");
        final ValueShape result = timestamp ? ValueShape.NUMBER : ValueShape.STRING;
        final String prefix = source == ValueShape.STRING ? "text" : "number";
        final var definition = StepDefinition.named(prefix + ".to-" + name, "1")
                .transform(source, result)
                .searchTerms("to" + name, "epoch");
        if (name.equals("date")) {
            definition.input("output_format", Input.options(
                    Input.option("ISO"), Input.option("dd.MM.yyyy"), Input.option("dd/MM/yyyy"),
                    Input.option("MM/dd/yyyy"), Input.option("yyyyMMdd"),
                    Input.option("custom").input("pattern", Input.json(ValueShape.STRING)
                            .defaultValue(RailixValue.string("yyyy/MM/dd"))
                            .validation(String.class, PrimitiveSteps::validateDatePattern))
            ).defaultOption("ISO"));
        }
        definition.input("unit", Input.options(Input.option("milliseconds"), Input.option("seconds"))
                .defaultOption("milliseconds"));
        if (source == ValueShape.STRING && name.equals("date")) {
            definition.input("date_order", Input.options(Input.option("unambiguous"), Input.option("day_first"),
                    Input.option("month_first")).defaultOption("unambiguous"));
        }
        if (!timestamp || source == ValueShape.STRING) {
            definition.input("zone", Input.json(ValueShape.STRING).optional().validation(String.class, zone -> {
                try {
                    ZoneId.of(zone);
                    return Optional.empty();
                } catch (final DateTimeException invalid) {
                    return Optional.of("Use UTC, an offset like +02:00 or a zone like Europe/Berlin.");
                }
            }));
        }
        return definition.input("fallback", Input.json(result).optional())
                .outcome("invalid").implementation(implementation);
    }

    static Optional<String> validateDatePattern(final String pattern) {
        final String part = "(?:yyyy|uuuu|MM?|dd?)";
        if (pattern.length() <= 10 && pattern.matches(part + "(?:[-./ _]?" + part + "){2}")
                && pattern.contains("d") && pattern.contains("M")
                && (pattern.contains("yyyy") || pattern.contains("uuuu"))) return Optional.empty();
        return Optional.of("Use yyyy, MM and dd once each, for example yyyy/MM/dd.");
    }

    private static StepDefinition utcMillis() {
        return StepDefinition.named("date.is-utc-millis", "1")
                .displayName("Is UTC Millis")
                .transform(ValueShape.NUMBER, ValueShape.BOOLEAN)
                .implementation(PrimitiveStepHandlers.UtcMillis.class);
    }

    private static StepDefinition listSum() {
        return collection("list.sum", false, PrimitiveStepHandlers.ListSum.class);
    }

    private static StepDefinition listExtreme(final String id, final boolean minimum) {
        return minimum
                ? collection(id, true, PrimitiveStepHandlers.ListMinimum.class)
                : collection(id, true, PrimitiveStepHandlers.ListMaximum.class);
    }

    private static StepDefinition listPercentile() {
        return StepDefinition.named("list.percentile", "1")
                .transform(ValueShape.ARRAY, ValueShape.NUMBER)
                .input("percentile", StepDefinition.Input.json(ValueShape.NUMBER)
                        .defaultValue(RailixValue.number(95))
                        .between(RailixValue.number(0), RailixValue.number(100)))
                .outcome("empty")
                .outcome("invalid")
                .implementation(PrimitiveStepHandlers.ListPercentile.class);
    }

    private static StepDefinition collection(
            final String id,
            final boolean emptyAware,
            final Class<?> implementation
    ) {
        final StepDefinition.Builder builder = StepDefinition.named(id, "1")
                .transform(ValueShape.ARRAY, ValueShape.NUMBER);
        if (emptyAware) {
            builder.outcome("empty");
        }
        return builder.outcome("invalid").implementation(implementation);
    }

}
