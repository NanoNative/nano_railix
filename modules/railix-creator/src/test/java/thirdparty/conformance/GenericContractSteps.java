package thirdparty.conformance;

import dev.nanonative.railix.core.step.StepDefinition;
import dev.nanonative.railix.core.step.StepInput;
import dev.nanonative.railix.core.step.StepResult;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.core.value.ValueShape;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Real third-party Step implementations used by the generic contract conformance application. */
public final class GenericContractSteps {
    private GenericContractSteps() {
    }

    /** Masks a selected part of the text with provider-owned input names. */
    public static final class Mask {
        public static List<StepDefinition> definitions() {
            return List.of(StepDefinition.named("acme.mask", "1")
                    .transform(ValueShape.STRING, ValueShape.STRING)
                    .textRange("left", "right").outcome("invalid").implementation(Mask.class));
        }

        public static StepResult process(final StepInput configuration, final StepInput input) {
            final String text = input.string("value");
            return configuration.textRange("left", "right", text)
                    .map(range -> StepResult.outcome(input.primaryOutcome()).output("value", RailixValue.string(
                            text.substring(0, range.start()) + "***" + text.substring(range.end()))))
                    .orElseGet(() -> StepResult.outcome("invalid"));
        }
    }

    /** Adds the namespace used by the external field catalog. */
    public static final class FieldName {
        /** Returns the incoming string as an order field name. */
        public static StepResult process(final StepInput configuration, final StepInput input) {
            return StepResult.outcome(input.primaryOutcome())
                    .output("value", RailixValue.string("order." + input.string("value")));
        }
    }

    /** Passes control from a source Step to its primary outcome. */
    public static final class Trigger {
        /** Creates one stateless trigger handler. */
        public Trigger() {
        }

        public static StepResult process(final StepInput configuration, final StepInput input) {
            return StepResult.outcome(input.primaryOutcome());
        }
    }

    /** Runs a declared nested Step list and writes its final value to the declared field. */
    public static final class Operation {
        /** Creates one stateless operation handler. */
        public Operation() {
        }

        public static StepResult process(final StepInput configuration, final StepInput input) throws InterruptedException {
            return input.run("operations").write("field");
        }
    }

    /** Writes the value resolved by one generic tagged option when that option supplies a value. */
    public static final class Option {
        private static final ConcurrentHashMap<String, StepInput> CONFIGURATIONS = new ConcurrentHashMap<>();
        /** Creates one stateless option handler. */
        public Option() {
        }

        public static StepResult process(final StepInput configuration, final StepInput input) {
            final String choice = configuration.option("choice");
            final StepInput previous = CONFIGURATIONS.putIfAbsent(choice, configuration);
            if (configuration == input || previous != null && previous != configuration
                    || !(configuration.value("target") instanceof RailixValue.ArrayValue)
                    || !choice.equals(input.option("choice"))) {
                throw new IllegalStateException("Compiled configuration must be separate, immutable and reused.");
            }
            if (choice.equals("literal")
                    && configuration.selected("choice").value("value") != input.selected("choice").value("value")) {
                throw new IllegalStateException("Configuration and invocation must reuse literal constants.");
            }
            return input.optionalValue("choice")
                    .map(value -> StepResult.outcome(input.primaryOutcome()).write("target", value))
                    .orElseGet(() -> StepResult.outcome(input.primaryOutcome()));
        }
    }
}
