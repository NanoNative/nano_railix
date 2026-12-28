package dev.nanonative.railix.creator;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.Route;
import dev.nanonative.railix.creator.CreatorFirstExecutionArtifacts.ProcessResult;
import dev.nanonative.railix.core.step.StepDefinition;
import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;
import dev.nanonative.railix.core.value.ValueShape;
import dev.nanonative.railix.creator.tools.ApplicationBuilder;
import dev.nanonative.railix.creator.tools.ProjectSources;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import thirdparty.conformance.GenericContractSteps;
import thirdparty.conformance.MatcherConformanceSteps;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static dev.nanonative.railix.creator.CreatorFirstExecutionArtifacts.runJavaIn;

final class RailixCreatorDataFlowBrowserIT extends RailixCreatorBrowserSupport {
    @Test
    @Tag("responsive")
    void chooseWhichCodeToChangeBeforeInsertingBuiltInAndInstalledSteps() throws Exception {
        creator.close();
        final var definition = StepDefinition.named("acme.field-name", "1")
                .transform(ValueShape.STRING, ValueShape.STRING).implementation(GenericContractSteps.FieldName.class);
        GeneratedApplicationFixture.installedCatalog(directory, List.of(definition), GenericContractSteps.FieldName.class);
        creator = CreatorServer.start(0, directory.resolve("project.json"), directory.resolve("railix-home"));
        page.navigate(creator.baseUri().toString());
        openProject("""
                {"format":1,"id":"order","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"Order","payload":[],"context":{"payload":{
                      "billing":{"code":"de-17"},"shipping":{"code":"at-42"}}}}]}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"end"}]}
                """);
        selectWorldNode("command");
        chooseVisibleExample("command:0");
        final var project = directory.resolve("project.json");
        final var before = Files.readString(project);
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("uppercase");
        final var upper = page.locator("[data-add-step='text.uppercase']");
        upper.press("Enter");
        final var fields = page.locator("[data-pick-field]");
        assertThat(fields).hasCount(2);
        assertThat(fields.first()).containsText("de-17");
        assertThat(fields.last()).containsText("at-42");
        page.keyboard().press("Escape");
        assertThat(upper).isFocused();
        org.assertj.core.api.Assertions.assertThat(Files.readString(project)).isEqualTo(before);
        page.keyboard().press("Enter");
        assertThat(fields.first()).isFocused();
        page.keyboard().press("Enter");
        assertThat(page.locator("[data-preview-output=value]")).hasText("\"DE-17\"");

        clickOverview("#add-next-step");
        page.locator("#step-search").fill("acme.field-name");
        page.locator("[data-add-step='acme.field-name']").click();
        assertThat(fields.first()).containsText("DE-17");
        fields.first().click();
        assertThat(page.locator("[data-preview-output=value]")).hasText("\"order.DE-17\"");
        page.locator("[data-input-name=source] .path-button").click();
        page.locator(".path-choice").filter(new Locator.FilterOptions()
                .setHasText("shipping")).click();
        page.locator("#apply-path").click();
        assertThat(page.locator("[data-preview-output=value]")).hasText("\"order.at-42\"");
        page.reload();
        waitForText("#build-state", "Running");
        final var context = (RailixValue.ObjectValue) exampleResult("command", 0).values().get("context");
        final var payload = (RailixValue.ObjectValue) context.values().get("payload");
        org.assertj.core.api.Assertions.assertThat(RailixJson.write(payload.values().get("billing")))
                .isEqualTo("{\"code\":\"DE-17\"}");
        org.assertj.core.api.Assertions.assertThat(RailixJson.write(payload.values().get("shipping")))
                .isEqualTo("{\"code\":\"order.at-42\"}");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void filterByArrayIndexWithoutConfusingFieldsWithTheSameName() {
        openProject("""
                {"format":1,"id":"batches","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"Codes","payload":[],"context":{"payload":{"items":[
                      {"code":"a"},{"code":"b"},{"code":"c"},{"code":"d"},{"code":"e"},{"code":"f"}]}}}]}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"end"}]}
                """);
        selectWorldNode("command");
        chooseVisibleExample("command:0");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("uppercase");
        page.locator("[data-add-step='text.uppercase']").click();
        final var search = page.locator("#field-search");
        search.fill("items[9]");
        assertThat(page.locator("#step-options")).containsText("No matching field");
        search.fill("items[3].code");
        assertThat(page.locator("[data-pick-field]")).hasCount(1);
        search.press("ArrowDown");
        page.keyboard().press("Enter");
        assertThat(page.locator("[data-preview-input-value=value]")).hasText("\"d\"");
        assertThat(page.locator("[data-preview-output=value]")).hasText("\"D\"");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void correctAMissingSourceWithoutChangingTheFixedDestination() {
        openProject("""
                {"format":1,"id":"repair","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"Absent","payload":[],"context":{"payload":{"code":"at-42"}}},
                    {"name":"Null","payload":[],"context":{"payload":{"previous":null,"code":"de-17"}}},
                    {"name":"Empty","payload":[],"context":{"payload":{"previous":"","code":"fr-11"}}}]},
                  {"id":"upper","use":"text.uppercase","inputs":{},
                    "receives":{"value":["context","payload","previous"]},"returns":{"value":["context","result"]}}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"upper"},
                           {"from":"upper.ok","to":"end"}]}
                """);
        selectWorldNode("upper");
        chooseVisibleExample("command:1");
        final var value = page.locator("[data-input-name=source] [data-path-value]");
        assertThat(value).hasText("null");
        chooseVisibleExample("command:2");
        assertThat(value).hasText("\"\"");
        chooseVisibleExample("command:0");
        assertThat(value).hasText("Missing");
        final var repair = page.locator("[data-input-name=source] [data-open-path]");
        assertThat(repair).hasAttribute("aria-invalid", "true");
        assertThat(page.locator("[data-preview-output=value]")).hasCount(0);
        repair.press("Enter");
        assertThat(page.locator("[data-path-part=code]")).isFocused();
        page.keyboard().press("Enter");
        assertThat(page.locator("#apply-path")).isFocused();
        page.keyboard().press("Escape");
        assertThat(repair).isFocused();
        assertThat(value).hasText("Missing");
        page.keyboard().press("Enter");
        page.keyboard().press("Enter");
        page.keyboard().press("Enter");
        assertThat(page.locator("[data-preview-output=value]")).hasText("\"AT-42\"");
        assertThat(repair).isFocused();
        assertThat(repair).isInViewport(new LocatorAssertions.IsInViewportOptions().setRatio(1));
        assertThat(repair).not().hasAttribute("aria-invalid", "true");
        assertThat(page.locator("[data-input-name=target] .path-button")).containsText("result");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    @Timeout(120)
    void reuseOneProcessWithIndependentFieldsInCreatorAndTheBuiltApplication(
            @TempDir final Path workspace
    ) throws Exception {
        addTrigger();
        openInspectorTab("examples");
        replaceExamplePayloads("[\"  de-17 \",\" at-42  \"]", "[\"  xY \",\" zu \"]", "[\" one \"]");
        chooseExampleIndex(0);
        waitForText("#build-state", "Running");
        addManipulationAfterSelected();
        choosePath("field", "result");
        page.locator("#value-0-option").selectOption("literal");
        waitForText("#build-state", "Running");
        page.locator("#value-0-literal-value").fill("{\"billing\":{\"code\":\"\"},\"shipping\":{\"code\":\"\"}}");
        page.locator("#value-0-literal-value").press("Tab");
        waitForText("#build-state", "Running");

        addManipulationAfterSelected();
        final String billing = page.locator("#inspector").getAttribute("data-selection");
        choosePath("field", "result", "billing", "code");
        waitForText("#build-state", "Running");
        page.locator("#value-0-option").selectOption("field");
        choosePath("value-0-source", "payload", "arguments", "[0]");
        waitForText("#build-state", "Running");
        for (final String action : List.of("trim", "uppercase")) {
            fillStepSearch("#steps-search", action);
            page.locator("#steps-options [data-add-nested='text." + action + "']").click();
            waitForText("#build-state", "Running");
        }
        page.locator("[data-name-process]").click();
        assertThat(page.locator("#presentation-name")).isFocused();
        presentationName().fill("Normalize code");
        presentationName().press("Tab");
        assertThat(page.locator("#inspector-identity h2")).hasText("Normalize code");
        addManipulationAfterSelected();
        final String shipping = page.locator("#inspector").getAttribute("data-selection");
        choosePath("field", "result", "shipping", "code");
        waitForText("#build-state", "Running");
        page.locator("#value-0-option").selectOption("field");
        choosePath("value-0-source", "payload", "arguments", "[0]");
        waitForText("#build-state", "Running");
        final var process = page.locator("select[aria-label='Process']");
        assertThat(process.locator("option")).containsText(new String[]{"Normalize code"});
        process.selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("Normalize code"));
        assertThat(page.locator(".nested-step")).hasCount(2);
        waitForText("#build-state", "Running");
        choosePath("value-0-source", "payload", "arguments", "[1]");
        waitForText("#build-state", "Running");
        final String original = RailixJson.write(runResult(0));
        Assertions.assertThat(original).isEqualTo("{\"billing\":{\"code\":\"DE-17\"},\"shipping\":{\"code\":\"AT-42\"}}");
        final Path project = directory.resolve("project.json");
        final Path deployment = Files.createDirectory(workspace.resolve("deployment"));
        final Path jar = Files.copy(buildSavedProject(project), deployment.resolve("application.jar"));
        page.reload();
        waitForText("#build-state", "Running");
        Assertions.assertThat(RailixJson.write(runResult(0))).isEqualTo(original);
        selectWorldNode(shipping);
        openInspectorTab("inspect");
        assertThat(process.locator("option:checked")).hasText("Normalize code");
        assertThat(page.locator(".process-choice")).containsText("Shared by 2 Steps");
        page.locator(".nested-step").last().scrollIntoViewIfNeeded();
        page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                .resolve("shared-process-" + page.viewportSize().width + ".png")));
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Running");
        openInspectorTab("overview");
        page.locator("[aria-label='Steps sharing this process']").selectOption(billing);
        assertThat(page.locator("#inspector")).hasAttribute("data-selection", billing);
        openInspectorTab("inspect");
        assertThat(page.locator(".nested-step")).hasCount(1);
        Assertions.assertThat(RailixJson.write(runResult(0)))
                .isEqualTo("{\"billing\":{\"code\":\"de-17\"},\"shipping\":{\"code\":\"at-42\"}}");
        page.locator("#editor-undo").click();
        waitForText("#build-state", "Running");
        Assertions.assertThat(RailixJson.write(runResult(0))).isEqualTo(original);
        Assertions.assertThat(pageErrors).isEmpty();
        final var application = ProcessHandle.of(Long.parseLong(applicationPid())).orElseThrow();
        creator.close();
        Assertions.assertThat(application.isAlive()).isFalse();

        // Build from the saved graph and trigger Examples alone, without the layout or the previous build cache.
        final Path clean = Files.createDirectory(workspace.resolve("build"));
        Files.copy(project, clean.resolve("railix.project.json"));
        Files.copy(directory.resolve("railix.examples.json"), clean.resolve("railix.examples.json"));
        final var rebuilt = runJavaIn(clean, "-cp", System.getProperty("java.class.path"),
                RailixMain.class.getName(), "build");
        Assertions.assertThat(rebuilt.exitCode()).as(rebuilt.output()).isZero();
        Assertions.assertThat(Files.mismatch(jar, Path.of(rebuilt.output()))).isEqualTo(-1);
        Assertions.assertThat(runJavaIn(deployment, "-jar", "application.jar", "  de-17 ", " at-42  "))
                .isEqualTo(new ProcessResult(0, original));
        Assertions.assertThat(runJavaIn(deployment, "-jar", "application.jar", " xY ", " new-8 "))
                .isEqualTo(new ProcessResult(0, "{\"billing\":{\"code\":\"XY\"},\"shipping\":{\"code\":\"NEW-8\"}}"));
        Assertions.assertThat(runJavaIn(deployment, "-jar", "application.jar", " one "))
                .isEqualTo(new ProcessResult(0, "{\"billing\":{\"code\":\"ONE\"},\"shipping\":{\"code\":\"\"}}"));
    }

    @Test
    void aProviderProcessKeepsLocalRoutesAndTheWorkingBuildOnAnInvalidEdit(
            @TempDir final Path deployment
    ) throws Exception {
        openConversion("""
                {"use":"text.trim","inputs":{}},{"use":"text.length","inputs":{}},
                {"use":"number.to-text","inputs":{}},{"use":"text.to-number","inputs":{}}
                """);
        selectWorldNode("convert");
        presentationName().fill("Parse length");
        presentationName().press("Tab");
        assertThat(page.locator("#inspector-identity h2")).hasText("Parse length");
        selectWorldNode("command");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("Parse length");
        page.locator("[data-reuse-item='convert']").click();
        page.locator("[data-reuse-boundary='exits']").selectOption("convert.next");
        page.locator("[data-apply-reuse='copy']").click();
        openInspectorTab("inspect");
        page.locator("[data-remove-nested='3']").click();
        waitForText("#build-state", "Running");
        assertThat(page.locator("[data-add-outcome='invalid']")).hasCount(0);
        final var choice = page.locator("[data-process-input='operations']");
        choice.selectOption("convert");
        assertThat(page.locator(".process-choice")).containsText("Shared by 2 Steps");
        assertThat(page.locator(".next-routes span:has(strong:text-is('Invalid')) small")).hasText("End");
        final String pid = applicationPid();
        final Path project = directory.resolve("project.json");
        final String saved = Files.readString(project);
        final Path metadata = directory.resolve("railix.creator.json");
        final String shared = Files.readString(metadata);
        final Path jar = buildSavedProject(project);
        final Path accepted = Files.copy(jar, deployment.resolve("application.jar"));
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Not built");
        assertThat(page.locator(".nested-step").nth(1).locator("[data-field-error]")).isVisible();
        Assertions.assertThat(applicationPid()).isEqualTo(pid);
        Assertions.assertThat(Files.readString(project)).isEqualTo(saved);
        Assertions.assertThat(Files.readString(metadata)).isEqualTo(shared);
        Assertions.assertThat(Files.mismatch(accepted, jar)).isEqualTo(-1);
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Running");
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Running");
        selectWorldNode("convert");
        openInspectorTab("inspect");
        assertThat(page.locator(".nested-step")).hasCount(1);
        assertThat(page.locator("[data-navigate-step='archive']")).isVisible();
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        selectWorldNode("convert");
        openInspectorTab("inspect");
        choice.selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("Make local copy"));
        assertThat(page.locator(".process-choice span")).hasCount(0);
        assertThat(page.locator(".nested-step")).hasCount(1);
        page.locator("#editor-undo").click();
        assertThat(page.locator(".process-choice")).containsText("Shared by 2 Steps");
        choice.selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("No processing"));
        assertThat(page.locator(".nested-step")).hasCount(0);
        waitForText("#build-state", "Running");
        Assertions.assertThat(pageErrors).isEmpty();
        creator.close();
        Assertions.assertThat(runJavaIn(deployment, "-jar", "application.jar", " 123 "))
                .isEqualTo(new ProcessResult(0, "3"));
    }

    Path buildSavedProject(final Path project) throws java.io.IOException {
        final var build = ProjectSources.build(project, directory.resolve("railix-home"), false);
        return ApplicationBuilder.buildProduction(project, build).jar();
    }

    @ParameterizedTest
    @ValueSource(strings = {"end", "archive"})
    @Tag("responsive")
    void removingAConversionConnectsItsSingleDistinctDestinationOnlyOnce(final String next) throws Exception {
        openConversion("""
                {"use":"text.trim","inputs":{}},{"use":"text.to-number","inputs":{}}
                """, next);
        selectWorldNode("convert");
        openInspectorTab("overview");
        assertThat(page.locator("[data-add-outcome='missing']")).isVisible();
        assertThat(page.locator("[data-add-outcome='invalid']")).isEnabled();
        final var archive = page.locator("[data-navigate-step='archive']");
        assertThat(archive).hasCount(next.equals("end") ? 1 : 2);
        if (next.equals("end")) {
            page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                    .resolve("conversion-routes-" + page.viewportSize().width + ".png")));
        }
        openInspectorTab("inspect");
        page.locator("[data-remove-nested='1']").click();
        assertThat(page.locator("[data-remove-nested='1']")).hasCount(0);
        assertThat(page.locator(".nested-step")).containsText("Trim");
        waitForText("#build-state", "Running");
        assertThat(page.locator("[data-add-outcome='invalid']")).hasCount(0);
        assertThat(archive).hasCount(1);
        assertThat(page.locator(".next-routes span:has([data-navigate-step='archive']) strong")).hasText("Next");
        assertThat(page.locator(".issue-message")).hasCount(0);
        page.reload();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(runResult(2)).isEqualTo(RailixValue.string("missing"));
        page.locator("#editor-undo").click();
        waitForText("#build-state", "Running");
        selectWorldNode("convert");
        assertThat(page.locator("[data-add-outcome='invalid']")).isVisible();
        org.assertj.core.api.Assertions.assertThat(runResult(0))
                .isEqualTo(next.equals("end") ? RailixValue.number(123) : RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void removingAConversionRunsBothExistingDestinationsAfterReload() throws Exception {
        openConversion("""
                {"use":"text.trim","inputs":{}},{"use":"text.to-number","inputs":{}}
                """, "record");
        selectWorldNode("convert");
        page.locator("[data-remove-nested='1']").click();
        assertThat(page.locator("#build-state")).hasText("Running");
        page.reload();
        waitForText("#build-state", "Running");
        selectWorldNode("convert");
        openInspectorTab("overview");
        assertThat(page.locator("[data-add-outcome='invalid']")).hasCount(0);
        page.locator(".next-routes").getByText("Branch").click();
        assertThat(page.locator("#inspector-identity h2")).hasText("Branch");
        openInspectorTab("overview");
        final var destinations = page.locator(".next-routes [data-navigate-step]");
        assertThat(destinations).hasCount(2);
        assertThat(destinations.first()).hasAttribute("data-navigate-step", "record");
        assertThat(destinations.last()).hasAttribute("data-navigate-step", "archive");
        page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                .resolve("conversion-after-" + page.viewportSize().width + ".png")));
        assertThat(destinations.last()).hasAccessibleName("Field Manipulation via Route 2");
        assertThat(page.locator("[data-add-outcome='route-2']")).hasAccessibleName("Add Step to Route 2");
        destinations.last().press("Enter");
        assertThat(page.locator("#inspector-identity h2")).hasText("Field Manipulation");
        assertThat(page.locator("#inspector-tab-inspect")).isFocused();
        if (page.viewportSize().width > 650) {
            awaitScene();
            final var station = stationBounds("archive");
            org.assertj.core.api.Assertions.assertThat(page.evaluate("""
                    point => document.elementFromPoint(point[0], point[1])?.closest('#graph')?.id
                    """, List.of(station.x + station.width / 2, station.y + station.height / 2))).isEqualTo("graph");
        }
        page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("target", "screenshots", "route-keyboard-" + page.viewportSize().width + ".png")));
        for (final int index : List.of(0, 1)) {
            final var run = exampleResult("command", index);
            org.assertj.core.api.Assertions.assertThat(run.values().get("status")).isEqualTo(RailixValue.string("completed"));
            final var paths = ((RailixValue.ArrayValue) run.values().get("paths")).values();
            org.assertj.core.api.Assertions.assertThat(paths).hasSize(2).allSatisfy(path -> {
                final var result = (RailixValue.ObjectValue) ((RailixValue.ObjectValue) path).values().get("result");
                org.assertj.core.api.Assertions.assertThat(result.values().get("status")).isEqualTo(RailixValue.string("succeeded"));
            });
            org.assertj.core.api.Assertions.assertThat(((RailixValue.ObjectValue) run.values().get("context")).values())
                    .containsEntry("recorded", RailixValue.bool(true))
                    .containsEntry("result", RailixValue.string("archived"));
        }
        org.assertj.core.api.Assertions.assertThat(((RailixValue.ObjectValue) exampleResult("command", 2).values().get("context")).values())
                .containsEntry("result", RailixValue.string("missing")).doesNotContainKey("recorded");
        page.locator("#editor-undo").click();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.number(123));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void removingASharedConversionKeepsEachPlacementsOwnDestinationsInOneUndo() throws Exception {
        openConversion("""
                {"use":"text.trim","inputs":{}},{"use":"text.to-number","inputs":{}}
                """, "record");
        selectWorldNode("command");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("convert");
        page.locator("[data-reuse-item='convert']").click();
        page.locator("[data-reuse-boundary='exits']").selectOption("convert.invalid");
        page.locator("[data-apply-reuse='reuse']").click();
        assertThat(page.locator("[data-linked-use] option")).hasCount(2);
        final String first = page.locator("#inspector").getAttribute("data-selection");
        final Path project = directory.resolve("project.json");
        final String before = Files.readString(project);

        openInspectorTab("inspect");
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Running");
        page.reload();
        waitForText("#build-state", "Running");
        selectWorldNode(first);
        openInspectorTab("overview");
        assertThat(page.locator("[data-add-outcome='invalid']")).hasCount(0);
        page.locator("[data-navigate-step='convert']").click();
        assertThat(page.locator("#inspector")).hasAttribute("data-selection", "convert");
        openInspectorTab("overview");
        assertThat(page.locator("[data-add-outcome='invalid']")).hasCount(0);
        assertThat(page.locator(".next-routes").getByText("Branch")).isVisible();
        final var run = exampleResult("command", 1);
        org.assertj.core.api.Assertions.assertThat(((RailixValue.ObjectValue) run.values().get("context")).values())
                .containsEntry("recorded", RailixValue.bool(true))
                .containsEntry("result", RailixValue.string("archived"));
        final String after = Files.readString(project);
        page.waitForResponse(response -> response.url().endsWith("/api/editor") && response.request().method().equals("POST"),
                () -> page.locator("#editor-undo").click());
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(Files.readString(project)).isEqualTo(before);
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.number(123));
        page.waitForResponse(response -> response.url().endsWith("/api/editor") && response.request().method().equals("POST"),
                () -> page.locator("#editor-redo").click());
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(Files.readString(project)).isEqualTo(after);
        selectWorldNode(first);
        chooseVisibleExample("command:0");
        fillStepSearch("#operations-search", "to number");
        page.locator("[data-add-nested='text.to-number']").click();
        waitForText("#build-state", "Running");
        selectWorldNode("convert");
        openInspectorTab("overview");
        assertThat(page.locator(".next-routes span:has(strong:text-is('Invalid')) small")).hasText("End");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void removingAnIntermediateStepKeepsTheNextStepEditableEvenWhenTypesNoLongerMatch() throws Exception {
        openConversion("""
                {"use":"text.trim","inputs":{}},{"use":"text.length","inputs":{}},
                {"use":"number.to-text","inputs":{}},{"use":"text.to-number","inputs":{}}
                """);
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.number(3));
        selectWorldNode("convert");
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Not built");
        assertThat(page.locator(".nested-step").nth(1).locator("[data-field-error]")).isVisible();
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Running");
        assertThat(page.locator(".nested-step")).hasCount(2);
        assertThat(page.locator("[data-navigate-step='archive']")).isVisible();
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.number(123));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void nestedConversionsShareOneRouteUntilTheLastUseIsRemoved() throws Exception {
        openConversion("""
                {"use":"text.to-number","inputs":{}},{"use":"number.to-text","inputs":{}},
                {"use":"text.to-number","inputs":{}}
                """);
        selectWorldNode("convert");
        final var invalid = page.locator("[data-add-outcome='invalid']");
        assertThat(invalid).hasCount(1);
        page.locator("[data-remove-nested='2']").click();
        waitForText("#build-state", "Running");
        assertThat(invalid).hasCount(1);
        assertThat(page.locator("[data-navigate-step='archive']")).isVisible();
        selectWorldNode("archive");
        deleteAcceptedStep();
        selectWorldNode("convert");
        page.locator("[data-remove-nested='1']").click();
        waitForText("#build-state", "Running");
        page.locator("[data-remove-nested='0']").click();
        waitForText("#build-state", "Running");
        assertThat(invalid).hasCount(0);
        chooseVisibleExample("command:0");
        fillStepSearch("#operations-search", "to number");
        page.locator("[data-add-nested='text.to-number']").click();
        waitForText("#build-state", "Running");
        page.reload();
        waitForText("#build-state", "Running");
        selectWorldNode("convert");
        assertThat(invalid).hasCount(1);
        assertThat(invalid).isEnabled();
        invalid.click();
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        waitForText("#build-state", "Running");
        openInspectorTab("inspect");
        chooseCustomPathFor("target", "result");
        waitForText("#build-state", "Running");
        page.reload();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.number(123));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("abc"));
        org.assertj.core.api.Assertions.assertThat(runResult(2)).isEqualTo(RailixValue.string("missing"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void selectingExampleTextComparesRulesBeforeApplyingOneUndoableStep() throws Exception {
        openProject("""
                {"format":1,"id":"invoice-name","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"PDF","payload":["shop/invoices/INV-42.pdf"]},
                    {"name":"CSV","payload":["uk/invoices/INV-7.csv"]},
                    {"name":"No extension","payload":["fr/invoices/INV-9"]}]},
                  {"id":"result","use":"railix.field-manipulation","inputs":{"field":["context","result"],
                    "value":[{"option":"field","inputs":{"source":["context","payload","arguments",0]}}],"steps":[]}}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"result"},
                  {"from":"result.next","to":"end"}]}
                """);
        selectWorldNode("result");
        chooseVisibleExample("command:0");
        final var value = page.locator("#preview-source textarea");
        assertThat(value).isVisible();
        final String before = Files.readString(directory.resolve("project.json"));
        value.focus();
        value.press("Home");
        for (int i = 0; i < 15; i++) value.press("ArrowRight");
        value.press("Shift+ArrowRight");
        assertThat(page.locator(".range-rules")).isVisible();
        value.press("Escape");
        assertThat(page.locator(".range-rules")).hasCount(0);
        value.press("Home");
        for (int i = 0; i < 15; i++) value.press("ArrowRight");
        for (int i = 0; i < 6; i++) value.press("Shift+ArrowRight");
        final var rules = page.locator(".range-rules");
        assertThat(rules).containsText("INV-42");
        assertThat(rules).containsText("INV-7");
        assertThat(rules).containsText("invalid");
        assertThat(rules).containsText("2 of 3");
        org.assertj.core.api.Assertions.assertThat(Files.readString(directory.resolve("project.json"))).isEqualTo(before);
        rules.scrollIntoViewIfNeeded();
        page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                .resolve("substring-rules-" + page.viewportSize().width + ".png")));
        rules.locator("[data-range-rule='markers']").click();
        waitForText("#build-state", "Running");
        assertThat(page.locator("[data-preview-stage='0']")).hasText("\"INV-42\"");
        assertThat(page.locator(".value-origin mark")).hasText("INV-42");
        page.locator(".nested-step").scrollIntoViewIfNeeded();
        page.screenshot(new Page.ScreenshotOptions().setPath(Path.of("target", "screenshots")
                .resolve("substring-settings-" + page.viewportSize().width + ".png")));
        page.locator("#steps-compare > summary").click();
        page.locator("#steps-compare button").last().click();
        assertThat(page.locator("[data-preview-stage='0']")).hasText("invalid");
        assertThat(page.locator(".value-origin mark")).hasCount(0);
        assertThat(page.locator("#inspector-identity")).isInViewport();
        page.locator("#editor-undo").click();
        waitForText("#build-state", "Running");
        assertThat(page.locator(".nested-step")).hasCount(0);
        page.locator("#editor-redo").click();
        waitForText("#build-state", "Running");
        page.reload();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("INV-7"));
        org.assertj.core.api.Assertions.assertThat(runResult(2)).isEqualTo(RailixValue.nullValue());
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void invalidConversionCanUseZeroWithoutLosingItsRoute() throws Exception {
        openConversion("""
                {"use":"text.to-number","inputs":{}}
                """);
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        selectWorldNode("convert");
        chooseVisibleExample("command:1");
        final var preview = page.locator("[data-preview-stage='0']");
        assertThat(preview).hasText("invalid");
        final var fallback = page.locator("#operations-0-fallback-present");
        fallback.scrollIntoViewIfNeeded();
        final Path screenshots = Files.createDirectories(Path.of("target", "screenshots"));
        page.screenshot(new Page.ScreenshotOptions().setPath(screenshots.resolve(
                "inline-invalid-" + page.viewportSize().width + ".png")));
        fallback.check();
        waitForText("#build-state", "Running");
        assertThat(preview).hasText("0");
        page.screenshot(new Page.ScreenshotOptions().setPath(screenshots.resolve(
                "inline-fallback-" + page.viewportSize().width + ".png")));
        page.reload();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.number(123));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.number(0));
        org.assertj.core.api.Assertions.assertThat(runResult(2)).isEqualTo(RailixValue.string("missing"));
        selectWorldNode("convert");
        fallback.uncheck();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void compareRecordedValuesAndRepairOneStageOfAnInstalledProcess() throws Exception {
        openConversion("""
                {"use":"text.to-number","inputs":{}},{"use":"number.to-text","inputs":{}},
                {"use":"text.to-number","inputs":{}}
                """);
        selectWorldNode("convert");
        chooseVisibleExample("command:0");
        final var compare = page.locator("#operations-compare > summary");
        assertThat(compare).containsText("1 of 3");
        final var identity = page.locator("#inspector-identity");
        assertThat(identity).isInViewport();
        assertThat(identity.locator("small")).hasText("Step");
        assertThat(identity.locator("h2")).hasText("Convert");
        final String before = Files.readString(directory.resolve("project.json"));
        compare.press("Enter");
        final var cases = page.locator("#operations-compare button");
        assertThat(cases).hasCount(3);
        assertThat(cases.nth(1)).containsText("Invalid");
        assertThat(cases.nth(1)).containsText("Not run");
        assertThat(cases.last()).containsText("Missing");
        cases.nth(1).click();
        assertThat(page.locator("#visible-example")).hasValue("command:1");
        assertThat(page.locator("[data-preview-stage='0']")).hasText("invalid");
        final var skipped = page.locator(".value-step").getByText("Not run");
        assertThat(skipped).hasCount(2);
        final var first = page.locator("#operations-0-fallback-present");
        final var last = page.locator("#operations-2-fallback-present");
        assertThat(first).isVisible();
        assertThat(last).isHidden();
        assertThat(identity).isInViewport();
        page.locator("#operations-2-toggle").press("Space");
        assertThat(last).isVisible();
        assertThat(first).isHidden();
        cases.nth(1).click();
        final var value = page.locator("[data-preview-stage='0']");
        assertThat(value).isInViewport();
        org.assertj.core.api.Assertions.assertThat(Files.readString(directory.resolve("project.json"))).isEqualTo(before);
        first.check();
        assertThat(compare).containsText("2 of 3");
        assertThat(value).isInViewport();
        assertThat(first).isInViewport();
        assertThat(first).isFocused();
        assertThat(cases.nth(1)).containsText("0");
        assertThat(page.locator("[data-preview-stage='2']")).hasText("0");
        assertThat(skipped).hasCount(0);
        assertThat(first).isChecked();
        page.locator("#editor-undo").click();
        assertThat(compare).containsText("1 of 3");
        assertThat(value).hasText("invalid");
        assertThat(first).isInViewport();
        cases.last().click();
        assertThat(page.locator(".value-origin")).hasText("Missing");
        assertThat(page.locator("[data-preview-stage]")).hasCount(0);
        assertThat(skipped).hasCount(3);
        page.locator("[data-clear-example]").click();
        assertThat(skipped).hasCount(0);
        assertThat(page.locator(".value-origin")).isEmpty();
        assertThat(identity).isInViewport();
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.string("archived"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void tabAfterEditingFallbackKeepsFocusOnTheNextSettingAfterRebuild() throws Exception {
        openConversion("""
                {"use":"text.to-date","inputs":{}}
                """);
        selectWorldNode("convert");
        chooseVisibleExample("command:1");
        final var value = page.locator("[data-preview-stage='0']");
        assertThat(value).hasText("invalid");
        page.locator("#operations-0-fallback-present").check();
        final var fallback = page.locator("#operations-0-fallback-value");
        fallback.fill("review");
        fallback.press("Tab");
        assertThat(value).hasText("\"review\"");
        final var options = page.locator("#operations-0-more > summary");
        assertThat(options).isFocused();
        page.keyboard().press("Enter");
        assertThat(page.locator("#operations-0-unit-option")).isVisible();
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void dateOutputFormatChangesTheResultWithoutReinterpretingTheSource() throws Exception {
        preparePrimitiveSearch("{\"payload\":{\"value\":\" 2025-04-03 \"}}", "trim");
        page.locator("#steps-options [data-add-nested='text.trim']").click();
        waitForText("#build-state", "Running");
        fillStepSearch("#steps-search", "toDate");
        page.locator("#steps-options [data-add-nested='text.to-date']").click();
        final var result = page.locator("[data-preview-stage='1']");
        assertThat(result).hasText("\"2025-04-03\"");
        final var format = page.locator("#steps-1-output-format-option");
        assertThat(format).hasValue("ISO");
        format.selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("dd.MM.yyyy"));
        assertThat(result).hasText("\"03.04.2025\"");
        final var unit = page.locator("#steps-1-unit-option");
        assertThat(unit).isHidden();
        page.locator("#steps-1-more > summary").click();
        assertThat(unit).hasValue("milliseconds");
        unit.selectOption("seconds");
        waitForText("#build-state", "Running");
        assertThat(result).hasText("\"03.04.2025\"");
        org.assertj.core.api.Assertions.assertThat(format.boundingBox().width)
                .as("space for dd.MM.yyyy beside the dropdown arrow").isGreaterThanOrEqualTo(160);
        format.selectOption("custom");
        final var pattern = page.locator("#steps-1-output-format-pattern-value");
        pattern.fill("HH:mm");
        pattern.press("Tab");
        assertThat(page.locator("#steps-1-output-format-pattern-error")).containsText("yyyy");
        final var feedback = page.locator("[data-input-name='pattern']").getByText("Use yyyy");
        assertThat(feedback).hasCount(1);
        pattern.fill("yyyy_MM_dd");
        pattern.press("Tab");
        assertThat(result).hasText("\"2025_04_03\"");
        assertThat(feedback).hasCount(0);
        page.locator(".nested-step").last().scrollIntoViewIfNeeded();
        page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                .resolve("date-format-" + page.viewportSize().width + ".png")));
        page.reload();
        waitForText("#build-state", "Running");
        org.assertj.core.api.Assertions.assertThat(runResult()).isEqualTo(RailixValue.string("2025_04_03"));
        selectWorldNode("result");
        assertThat(unit).isVisible();
        assertThat(unit).hasValue("seconds");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("responsive")
    void timeSelectionShowsMillisecondsAndAcceptsAnExplicitOffset() {
        preparePrimitiveSearch("{\"payload\":{\"value\":1.023}}", "toTime");
        assertThat(page.locator("#steps-options [data-add-nested='text.to-time']")).hasCount(0);
        page.locator("#steps-options [data-add-nested='number.to-time']").click();
        final var result = page.locator("[data-preview-stage='0']");
        assertThat(result).hasText("invalid");
        page.locator("#steps-0-unit-option").selectOption("seconds");
        assertThat(result).hasText("\"00:00:01.023\"");
        page.locator("#steps-0-zone-present").check();
        final var zone = page.locator("#steps-0-zone-value");
        zone.fill("No/Such_Zone");
        zone.press("Tab");
        assertThat(page.locator("#steps-0-zone-error")).containsText("Europe/Berlin");
        zone.fill("+05:30");
        zone.press("Tab");
        assertThat(result).hasText("\"05:30:01.023\"");
        org.assertj.core.api.Assertions.assertThat(runResult()).isEqualTo(RailixValue.string("05:30:01.023"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    void installedRangeUsesItsOwnNamesOnTheLastTransformation() throws Exception {
        creator.close();
        GeneratedApplicationFixture.installedCatalog(directory, GenericContractSteps.Mask.class,
                GenericContractSteps.Mask.definitions(), GenericContractSteps.Mask.class);
        creator = CreatorServer.start(0, directory.resolve("project.json"), directory.resolve("railix-home"));
        page.navigate(creator.baseUri().toString());
        preparePrimitiveSearch("{\"payload\":{\"value\":\"A-123-Z\"}}", "lowercase");
        page.locator("#steps-options [data-add-nested='text.lowercase']").click();
        waitForText("#build-state", "Running");
        final var value = page.locator("[data-preview-stage='0'] textarea");
        value.focus();
        value.press("Home");
        for (int i = 0; i < 3; i++) value.press("ArrowRight");
        for (int i = 0; i < 3; i++) value.press("Shift+ArrowRight");
        final var rules = page.locator(".range-rules");
        rules.locator("select").selectOption(new com.microsoft.playwright.options.SelectOption().setLabel("Mask"));
        rules.locator("[data-range-rule='positions']").click();
        waitForText("#build-state", "Running");
        assertThat(page.locator("#steps-1-left-option")).hasValue("position");
        assertThat(page.locator("#steps-1-right-option")).hasValue("position");
        org.assertj.core.api.Assertions.assertThat(runResult()).isEqualTo(RailixValue.string("a-***-z"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    void installedTransformationsComposeWithTheBuiltInCatalog() throws Exception {
        creator.close();
        final var field = StepDefinition.named("acme.field-name", "1")
                .transform(ValueShape.STRING, ValueShape.STRING)
                .implementation(GenericContractSteps.FieldName.class);
        GeneratedApplicationFixture.installedCatalog(directory, List.of(field), GenericContractSteps.FieldName.class);
        creator = CreatorServer.start(0, directory.resolve("project.json"), directory.resolve("railix-home"));
        page.navigate(creator.baseUri().toString());
        preparePrimitiveSearch("{\"payload\":{\"value\":\"Shipping ZIP\"}}", "camelCase");
        page.locator("#steps-options [data-add-nested='text.camel-case']").click();
        waitForText("#build-state", "Built");
        fillStepSearch("#steps-search", "acme.field-name");
        page.locator("#steps-options [data-add-nested='acme.field-name']").click();
        waitForText("#build-state", "Built");
        assertThat(page.locator("[data-preview-stage='1']")).hasText("\"order.shippingZip\"");
        page.locator("#steps-compare > summary").click();
        assertThat(page.locator("#steps-compare button").first()).containsText("order.shippingZip");
        org.assertj.core.api.Assertions.assertThat(runResult()).isEqualTo(RailixValue.string("order.shippingZip"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @ParameterizedTest
    @Tag("responsive")
    @CsvSource({"text.to-boolean, '\"TRUE\"'", "number.to-boolean, 2"})
    void booleanConversionsOfferOnlyTheMatchingTypeAndAcceptFalse(final String id, final String input) {
        preparePrimitiveSearch("{\"payload\":{\"value\":" + input + "}}", "to boolean");
        final var choice = page.locator("#steps-options [data-add-nested]");
        assertThat(choice).hasCount(1);
        assertThat(choice).hasAttribute("data-add-nested", id);
        assertThat(choice).containsText("boolean or Invalid");
        choice.click();
        waitForText("#build-state", "Running");
        final var preview = page.locator("[data-preview-stage='0']");
        assertThat(preview).hasText("invalid");
        page.locator("#steps-0-fallback-present").check();
        waitForText("#build-state", "Running");
        assertThat(preview).hasText("false");
        org.assertj.core.api.Assertions.assertThat(runResult()).isEqualTo(RailixValue.bool(false));
    }

    void openConversion(final String operations) throws Exception {
        openConversion(operations, "end");
    }

    void openConversion(final String operations, final String next) throws Exception {
        final boolean recordNumbers = next.equals("record");
        creator.close();
        final var definition = StepDefinition.named("acme.convert", "1")
                .input("source", StepDefinition.Input.path(StepDefinition.PathAccess.READ))
                .input("field", StepDefinition.Input.path(StepDefinition.PathAccess.WRITE))
                .input("operations", StepDefinition.Input.steps(StepDefinition.ValueSource.from("source")
                        .onMissing("missing")).propagateOutcomes())
                .implementation(GenericContractSteps.Operation.class);
        GeneratedApplicationFixture.installedCatalog(directory, List.of(definition), GenericContractSteps.Operation.class);
        creator = CreatorServer.start(0, directory.resolve("project.json"), directory.resolve("railix-home"));
        page.navigate(creator.baseUri().toString());
        openProject("""
                {"format":1,"id":"invoice-code","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"valid","payload":["123"]},{"name":"invalid","payload":["ABC"]},{"name":"missing","payload":[]}]},
                  {"id":"convert","use":"acme.convert","inputs":{
                    "source":["context","payload","arguments",0],"field":["context","result"],
                    "operations":[%s]}},%s
                  {"id":"absent","use":"railix.field-manipulation","inputs":{"field":["context","result"],
                    "value":[{"option":"literal","inputs":{"literal":"missing"}}]}},
                  {"id":"archive","use":"railix.field-manipulation","inputs":{"field":["context","result"],
                    "value":[{"option":"literal","inputs":{"literal":"archived"}}]}}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"convert"},
                  {"from":"convert.next","to":"%s"},%s
                  {"from":"convert.missing","to":"absent"},{"from":"convert.invalid","to":"archive"},
                  {"from":"absent.next","to":"end"},{"from":"archive.next","to":"end"}]}
                """.formatted(operations, recordNumbers ? """
                  {"id":"record","use":"railix.field-manipulation","inputs":{"field":["context","recorded"],
                    "value":[{"option":"literal","inputs":{"literal":true}}]}},
                """ : "", next, recordNumbers ? "{\"from\":\"record.next\",\"to\":\"end\"}," : ""));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Tag("responsive")
    @Tag("browser-diagnostics")
    @Timeout(120)
    void nestedRoutesCanInsertMapAndRunAValueStepWithoutCountingOtherRoutes(final boolean external) throws Exception {
        if (external) {
            creator.close();
            GeneratedApplicationFixture.installedCatalog(directory, List.of(
                    StepDefinition.named("acme.string", "1")
                            .displayName("External string")
                            .receive("value", ValueShape.STRING)
                            .returns("value", ValueShape.STRING)
                            .implementation(MatcherConformanceSteps.Identity.class)
            ), MatcherConformanceSteps.Identity.class);
            creator = CreatorServer.start(0, directory.resolve("project.json"), directory.resolve("railix-home"));
            page.navigate(creator.baseUri().toString());
        }
        openProject(routedRequests("{\"email\":\"SECOND@EXAMPLE.COM\"}"));
        selectWorldNode("method");
        chooseVisibleExample("http:0");
        clickOverview("[data-add-outcome='post']");
        page.locator("#step-search").fill(external ? "external string" : "lowercase");
        page.locator("[data-add-step='" + (external ? "acme.string" : "text.lowercase") + "']").click();
        page.locator("[data-pick-field] span:text-is('email')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        final String inserted = page.locator("#inspector").getAttribute("data-selection");
        chooseCustomPathFor("target", "body");
        waitForText("#build-state", "Built");

        final String first = external ? "FIRST@EXAMPLE.COM" : "first@example.com";
        final String second = external ? "SECOND@EXAMPLE.COM" : "second@example.com";
        final var firstContext = caseContext(0);
        org.assertj.core.api.Assertions.assertThat(firstContext.values().get("body")).isEqualTo(RailixValue.string(first));
        final var request = (RailixValue.ObjectValue) firstContext.values().get("request");
        org.assertj.core.api.Assertions.assertThat(((RailixValue.ObjectValue) request.values().get("body")).values().get("email"))
                .isEqualTo(RailixValue.string("FIRST@EXAMPLE.COM"));
        org.assertj.core.api.Assertions.assertThat(caseContext(1).values().get("body")).isEqualTo(RailixValue.string(second));
        for (int index = 2; index < 8; index++) {
            org.assertj.core.api.Assertions.assertThat(caseContext(index).values().get("body"))
                    .as("Example %s must not run the Step on the POST route", index).isEqualTo(RailixValue.nullValue());
        }
        page.reload();
        waitForText("#build-state", "Built");
        selectWorldNode(inserted);
        assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("email");
        assertThat(page.locator("[data-input-name='target'] .path-button")).containsText("body");
        chooseVisibleExample("http:1");
        assertThat(page.locator("[data-preview-input-value='value']")).hasText("\"SECOND@EXAMPLE.COM\"");
        assertThat(page.locator("[data-preview-output='value']")).hasText("\"" + second + "\"");
        page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                .resolve("routed-value-step-" + external + "-" + page.viewportSize().width + ".png")));
        deleteAcceptedStep();
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(caseContext(0).values().get("body")).isEqualTo(RailixValue.nullValue());
        page.locator("#editor-undo").click();
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(caseContext(0).values().get("body")).isEqualTo(RailixValue.string(first));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "Mixed CASE", "A\nB\"C"})
    @Tag("browser-diagnostics")
    void emptyWhitespaceAndEscapedStringsRemainUsableOnTheirOwnRoute(final String email) {
        openProject(routedRequests(RailixJson.write(RailixValue.object(Map.of("email", RailixValue.string(email))))));
        selectWorldNode("post-entry");
        chooseVisibleExample("http:0");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        page.locator("[data-pick-field] span:text-is('email')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        chooseCustomPathFor("target", "body");
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(caseContext(1).values().get("body"))
                .isEqualTo(RailixValue.string(email.toLowerCase(Locale.ROOT)));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"email\":null}", "{\"email\":7}", "{\"email\":[]}"})
    @Tag("browser-diagnostics")
    void typedFieldChoicesStillRejectMissingOrIncompatibleDataAmongActualArrivals(final String secondBody) {
        openProject(routedRequests(secondBody));
        selectWorldNode("post-entry");
        chooseVisibleExample("http:0");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        assertThat(page.locator("[data-pick-field] span:text-is('email')")).hasCount(0);
        page.locator("[data-pick-field] span:text-is('method')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        page.locator("[data-input-name='source'] .path-button").click();
        page.locator("[data-path-depth='0']").click();
        page.locator("[data-path-part='request']").click();
        assertThat(page.locator("[data-path-part='method']")).isVisible();
        assertThat(page.locator("[data-path-part='body']")).hasCount(0);
        assertThat(page.locator("#apply-path")).isDisabled();
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    void aConvergingStepMustConsiderAllOfItsIncomingRoutes() {
        openProject(routedRequests("{\"email\":\"SECOND@EXAMPLE.COM\"}"));
        selectWorldNode("finished");
        chooseVisibleExample("http:0");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        assertThat(page.locator("[data-pick-field] span:text-is('email')")).hasCount(0);
        page.locator("[data-pick-field] span:text-is('method')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        page.locator("[data-input-name='source'] .path-button").click();
        page.locator("[data-path-depth='0']").click();
        page.locator("[data-path-part='request']").click();
        assertThat(page.locator("[data-path-part='method']")).isVisible();
        assertThat(page.locator("[data-path-part='body']")).hasCount(0);
        page.locator("[data-path-part='method']").click();
        page.locator("#apply-path").click();
        waitForText("#build-state", "Built");
        chooseCustomPathFor("target", "body");
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(caseContext(0).values().get("body")).isEqualTo(RailixValue.string("post"));
        org.assertj.core.api.Assertions.assertThat(caseContext(2).values().get("body")).isEqualTo(RailixValue.string("get"));
        org.assertj.core.api.Assertions.assertThat(caseContext(5).values().get("body")).isEqualTo(RailixValue.string("delete"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Tag("browser-diagnostics")
    void aRepeatedBranchVisitCannotHideAnEarlierArrivalToAnotherExit(final boolean fieldCreatedOnLastVisit) {
        final String source = """
                {"format":1,"id":"repeated-branch","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"different-exits","payload":[],"context":{"payload":{"left":true,"right":false}}},
                    {"name":"both-matched","payload":[],"context":{"payload":{"left":true,"right":true,"g":"UPPERCASE"}}}]},
                  {"id":"dispatch","use":"railix.branch","inputs":{"selection":{"option":"all","inputs":{}},
                    "routes":[{"outcome":"left","groups":[],"inputs":{}},{"outcome":"right","groups":[],"inputs":{}}]}},
                  {"id":"left","use":"railix.field-manipulation","inputs":{"field":["context","selected"],
                    "value":[{"option":"field","inputs":{"source":["context","payload","left"]}}]}},
                  {"id":"right","use":"railix.field-manipulation","inputs":{"field":["context","selected"],
                    "value":[{"option":"field","inputs":{"source":["context","payload","right"]}}]}},
                  {"id":"gate","use":"railix.branch","inputs":{"routes":[{"outcome":"matched","inputs":{},"groups":[[{
                    "option":"field","inputs":{"field":["context","selected"]},
                    "when":{"transforms":[],"all":[[{"use":"value.equals","inputs":{"expected":true}}]]}
                  }]]}]}}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"dispatch"},
                  {"from":"dispatch.left","to":"left"},{"from":"dispatch.right","to":"right"},
                  {"from":"dispatch.otherwise","to":"end"},{"from":"left.next","to":"gate"},
                  {"from":"right.next","to":"gate"},{"from":"gate.matched","to":"end"},
                  {"from":"gate.otherwise","to":"end"}]}
                """;
        openProject(fieldCreatedOnLastVisit ? source
                .replace("{\"id\":\"gate\"", "{\"id\":\"late\",\"use\":\"railix.field-manipulation\",\"inputs\":{"
                        + "\"field\":[\"context\",\"g\"],\"value\":[{\"option\":\"literal\",\"inputs\":{\"literal\":\"LATE\"}}]}},{\"id\":\"gate\"")
                .replace("{\"from\":\"right.next\",\"to\":\"gate\"}",
                        "{\"from\":\"right.next\",\"to\":\"late\"},{\"from\":\"late.next\",\"to\":\"gate\"}") : source);
        selectWorldNode("gate");
        chooseVisibleExample("command:1");
        clickOverview("[data-add-outcome='matched']");
        page.locator("#step-search").fill("lowercase");
        assertThat(page.locator("#step-options")).hasText("No Step matches.");
        assertThat(page.locator("[data-add-step='text.lowercase']")).hasCount(0);
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Tag("browser-diagnostics")
    void aPendingObservationCannotReuseAnotherStepsCompatibleFields(final boolean throughBelt) {
        openProject("""
                {"format":1,"id":"delayed-step-evidence","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{"target":["context","arguments"]},"examples":[
                    {"name":"text","payload":[],"context":{"approved":true}},
                    {"name":"number","payload":[],"context":{"approved":false}}]},
                  {"id":"gate","use":"railix.branch","inputs":{"routes":[{"outcome":"text","inputs":{},"groups":[[{
                    "option":"field","inputs":{"field":["context","approved"]},
                    "when":{"transforms":[],"all":[[{"use":"value.equals","inputs":{"expected":true}}]]}
                  }]]}]}},
                  {"id":"text","use":"railix.field-manipulation","inputs":{"field":["context","payload"],
                    "value":[{"option":"literal","inputs":{"literal":"UPPERCASE"}}]}},
                  {"id":"number","use":"railix.field-manipulation","inputs":{"field":["context","payload"],
                    "value":[{"option":"literal","inputs":{"literal":7}}]}}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"gate"},
                  {"from":"gate.text","to":"text"},{"from":"gate.otherwise","to":"number"},
                  {"from":"text.next","to":"end"},{"from":"number.next","to":"end"}]}
                """);
        selectWorldNode("text");
        chooseVisibleExample("command:0");
        assertThat(page.locator("#preview-source")).hasText("\"UPPERCASE\"");
        final var held = new ArrayList<Route>();
        page.route("**/api/examples/steps/*", held::add);
        try {
            if (throughBelt) {
                page.evaluate("() => void state.world.focus('number', 1)");
                awaitScene();
                final var point = (List<?>) page.evaluate("""
                        () => {
                          const world=state.world,link=world.scene.links.find(item=>item.from==='number' && item.outcome==='next');
                          const stations=new Map(world.scene.nodes.map(node=>[node.id,{node,look:world._appearance(node),box:world._planeBounds(node)}]));
                          const points=world._linkPoints(link,stations);
                          const runs=points.slice(1).map((b,i)=>({a:points[i],b,length:Math.hypot(b[0]-points[i][0],b[1]-points[i][1])}));
                          const {a,b}=runs.sort((a,b)=>b.length-a.length)[0];
                          return world._view((a[0]+b[0])/2,(a[1]+b[1])/2,6*world._camera.scale*link.station_scale);
                        }
                        """);
                final var graph = page.locator("#graph").boundingBox();
                page.mouse().click(graph.x + ((Number) point.get(0)).doubleValue(),
                        graph.y + ((Number) point.get(1)).doubleValue());
                page.locator(".step-picker").waitFor();
            } else {
                selectWorldNode("number");
                chooseVisibleExample("command:1");
                clickOverview("#add-next-step");
            }
            page.locator("#step-search").fill("lowercase");
            assertThat(page.locator("#step-options")).hasText("Loading Example values...");
            assertThat(page.locator("[data-add-step='text.lowercase']")).hasCount(0);
            page.waitForCondition(() -> !held.isEmpty());
        } finally {
            page.unroute("**/api/examples/steps/*");
            held.forEach(Route::resume);
        }
        page.locator("[data-close-picker]").click();
        chooseVisibleExample("command:1");
        openInspectorTab("inspect");
        assertThat(page.locator("#preview-source")).hasText("7");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("floor");
        page.locator("[data-add-step='number.floor']").click();
        page.locator("[data-pick-field] span:text-is('payload')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("payload");
        chooseCustomPathFor("target", "result");
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.nullValue());
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.number(7));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    @Timeout(120)
    void anAnyPortCannotAutomaticallyChooseAFieldBeforeOtherExamplesFinish() throws Exception {
        final Path gate = directory.resolve("pending-example");
        creator.close();
        GeneratedApplicationFixture.installedCatalog(directory, List.of(
                StepDefinition.named("test.gate", "1")
                        .input("root", StepDefinition.Input.json(ValueShape.STRING).defaultValue(RailixValue.string(gate.toString())))
                        .input("case", StepDefinition.Input.json(ValueShape.STRING).defaultValue(RailixValue.string("work")))
                        .input("ignore_interrupt", StepDefinition.Input.json(ValueShape.BOOLEAN).defaultValue(RailixValue.bool(false)))
                        .implementation(thirdparty.conformance.ChunkGateStepHandler.class),
                StepDefinition.named("acme.consume", "1").displayName("Consume any")
                        .receive("value", ValueShape.ANY).implementation(MatcherConformanceSteps.Trigger.class)
        ), thirdparty.conformance.ChunkGateStepHandler.class, MatcherConformanceSteps.Trigger.class);
        creator = CreatorServer.start(0, directory.resolve("project.json"), directory.resolve("railix-home"));
        page.navigate(creator.baseUri().toString());
        try {
            openProject("""
                    {"format":1,"id":"pending-field-coverage","nodes":[
                      {"id":"app","use":"railix.app","inputs":{}},
                      {"id":"command","use":"railix.trigger.cli","inputs":{"target":["context","arguments"]},"examples":[
                        {"name":"fast","payload":[],"context":{"slow":false,"payload":"EARLY"}},
                        {"name":"slow","payload":[],"context":{"slow":true}}]},
                      {"id":"route","use":"railix.branch","inputs":{"routes":[{"outcome":"slow","inputs":{},"groups":[[{
                        "option":"field","inputs":{"field":["context","slow"]},
                        "when":{"transforms":[],"all":[[{"use":"value.equals","inputs":{"expected":true}}]]}
                      }]]}]}},
                      {"id":"work","use":"test.gate","inputs":{}},
                      {"id":"probe","use":"railix.field-manipulation","inputs":{"field":["context","result"]}}
                    ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"route"},
                      {"from":"route.slow","to":"work"},{"from":"route.otherwise","to":"probe"},
                      {"from":"work.next","to":"probe"},{"from":"probe.next","to":"end"}]}
                    """);
            chooseVisibleExample("command:0");
            page.locator("#edit-example").click();
            openInspectorTab("inspect");
            assertThat(page.locator("#visible-example option[value='command:0']")).hasAttribute("data-status", "succeeded");
            assertThat(page.locator("#visible-example option[value='command:1']")).hasAttribute("data-status", "running");
            page.locator("#inspector-content [data-navigate-step='route']").click();
            assertThat(page.locator("#inspector")).hasAttribute("data-selection", "route");
            openInspectorTab("inspect");
            page.locator("#inspector-content [data-navigate-step='probe']").click();
            assertThat(page.locator("#inspector")).hasAttribute("data-selection", "probe");
            openInspectorTab("inspect");
            assertThat(page.locator("#preview-source")).hasText("null");
            clickOverview("#add-next-step");
            page.locator("#step-search").fill("consume any");
            page.locator("[data-add-step='acme.consume']").click();
            openInspectorTab("inspect");
            assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("context");
            assertThat(page.locator("[data-input-name='source'] .path-button")).not().containsText("payload");
        } finally {
            Files.createDirectories(gate);
            Files.writeString(gate.resolve("release"), "release");
        }
        waitForText("#build-state", "Built");
        page.locator("#edit-example").click();
        openInspectorTab("inspect");
        assertThat(page.locator(".run-result")).containsText("\"status\": \"succeeded\"");
        chooseVisibleExample("command:1");
        assertThat(page.locator(".run-result")).containsText("\"example\": \"slow\"");
        assertThat(page.locator(".run-result")).containsText("\"status\": \"succeeded\"");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    void anUnreachedStepMustNotBorrowCompatibleFieldsFromOtherRoutes() {
        openProject(routedRequests("{\"email\":\"SECOND@EXAMPLE.COM\"}")
                .replace("\"expected\":\"/auth\"", "\"expected\":\"/unreached\""));
        selectWorldNode("http");
        chooseVisibleExample("http:0");
        selectWorldNode("method");
        assertThat(page.locator("#preview-observation [role='img']"))
                .hasAttribute("aria-label", "Not reached by this Example");
        clickOverview("[data-add-outcome='post']");
        page.locator("#step-search").fill("lowercase");
        assertThat(page.locator("#step-options")).hasText("No Step matches.");
        assertThat(page.locator("[data-add-step='text.lowercase']")).hasCount(0);
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    void anEarlierFailedExampleDoesNotHideFieldsOfHealthyArrivals() {
        openProject(routedRequests("{\"email\":null}", true));
        selectWorldNode("method");
        chooseVisibleExample("http:0");
        clickOverview("[data-add-outcome='post']");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        page.locator("[data-pick-field] span:text-is('email')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        chooseCustomPathFor("target", "body");
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(caseContext(0).values().get("body"))
                .isEqualTo(RailixValue.string("first@example.com"));
        selectWorldNode("http");
        chooseVisibleExample("http:1");
        openInspectorTab("inspect");
        assertThat(page.locator(".run-result")).containsText("\"status\": \"rejected\"");
        assertThat(page.locator(".run-result")).containsText("RUN_STEP_RECEIVE_INCOMPATIBLE");
        assertThat(page.locator(".run-result")).containsText("\"node\": \"preflight\"");
        assertThat(page.locator("#build-state")).hasText("Running");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    void aSharedStepsChoicesFollowTheSelectedIngressWithoutLeakingTheOtherSourcesShape() {
        openProject("""
                {"format":1,"id":"shared-types","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"cli","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"text","payload":[],"context":{"shared":"UPPERCASE"}}]},
                  {"id":"http","use":"railix.trigger.http","inputs":{"port":0},"examples":[
                    {"name":"number","payload":{},"context":{"shared":7}}]},
                  {"id":"shared","use":"railix.field-manipulation","inputs":{"field":["context","shared"]}}
                ],"links":[{"from":"app.start","to":"cli"},{"from":"app.start","to":"http"},
                  {"from":"cli.next","to":"shared"},{"from":"http.next","to":"shared"},
                  {"from":"shared.next","to":"end"}]}
                """);
        selectWorldNode("shared");
        chooseVisibleExample("cli:0");
        assertThat(page.locator("#preview-source")).hasText("\"UPPERCASE\"");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        assertThat(page.locator("[data-add-step='text.lowercase']")).isVisible();
        page.locator("[data-close-picker]").click();

        chooseVisibleExample("http:0");
        openInspectorTab("inspect");
        assertThat(page.locator("#preview-source")).hasText("7");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("floor");
        assertThat(page.locator("[data-add-step='number.floor']")).isVisible();
        page.locator("#step-search").fill("lowercase");
        assertThat(page.locator("#step-options")).hasText("No Step matches.");
        page.locator("[data-close-picker]").click();

        chooseVisibleExample("cli:0");
        openInspectorTab("inspect");
        assertThat(page.locator("#preview-source")).hasText("\"UPPERCASE\"");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("shared");
        assertThat(page.locator("[data-preview-output='value']")).hasText("\"uppercase\"");
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    void eachBranchExitUsesItsOwnExamplesWhenThePayloadTypesDiffer() {
        openProject("""
                {"format":1,"id":"branch-payload-types","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"command","use":"railix.trigger.cli","inputs":{},"examples":[
                    {"name":"text","payload":[],"context":{"payload":{"approved":true,"value":"UPPERCASE"}}},
                    {"name":"number","payload":[],"context":{"payload":{"approved":false,"value":7}}}]},
                  {"id":"gate","use":"railix.branch","inputs":{"routes":[{"outcome":"text","inputs":{},"groups":[[{
                    "option":"field","inputs":{"field":["context","payload","approved"]},
                    "when":{"transforms":[],"all":[[{"use":"value.equals","inputs":{"expected":true}}]]}
                  }]]}]}}
                ],"links":[{"from":"app.start","to":"command"},{"from":"command.next","to":"gate"},
                  {"from":"gate.text","to":"end"},{"from":"gate.otherwise","to":"end"}]}
                """);
        selectWorldNode("gate");
        chooseVisibleExample("command:0");
        clickOverview("[data-add-outcome='otherwise']");
        page.locator("#step-search").fill("floor");
        assertThat(page.locator("[data-add-step='number.floor']")).isVisible();
        page.locator("#step-search").fill("lowercase");
        assertThat(page.locator("#step-options")).hasText("No Step matches.");
        page.locator("[data-close-picker]").click();

        clickOverview("[data-add-outcome='text']");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("value");
        chooseCustomPathFor("target", "result");
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.string("uppercase"));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.nullValue());
        selectWorldNode("gate");
        clickOverview("[data-add-outcome='otherwise']");
        page.locator("#step-search").fill("floor");
        page.locator("[data-add-step='number.floor']").click();
        page.locator("[data-pick-field] span:text-is('value')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("value");
        chooseCustomPathFor("target", "result");
        waitForText("#build-state", "Built");
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.string("uppercase"));
        org.assertj.core.api.Assertions.assertThat(runResult(1)).isEqualTo(RailixValue.number(7));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    @Timeout(120)
    void sixtyFourRequestsKeepNestedRouteEvidenceSeparateDuringInsertionAndReload() {
        final var source = (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(
                routedRequests("{\"email\":\"SECOND@EXAMPLE.COM\"}"))).value();
        final var nodes = new ArrayList<>(((RailixValue.ArrayValue) source.values().get("nodes")).values());
        final var trigger = (RailixValue.ObjectValue) nodes.get(1);
        final var examples = new ArrayList<RailixValue>();
        for (int repetition = 0; repetition < 8; repetition++) {
            for (final var example : ((RailixValue.ArrayValue) trigger.values().get("examples")).values()) {
                final var fields = new LinkedHashMap<>(((RailixValue.ObjectValue) example).values());
                fields.put("name", RailixValue.string(((RailixValue.StringValue) fields.get("name")).value() + "-" + repetition));
                examples.add(RailixValue.object(fields));
            }
        }
        final var triggerFields = new LinkedHashMap<>(trigger.values());
        triggerFields.put("examples", RailixValue.array(examples));
        nodes.set(1, RailixValue.object(triggerFields));
        final var project = new LinkedHashMap<>(source.values());
        project.put("nodes", RailixValue.array(nodes));
        openProject(RailixJson.write(RailixValue.object(project)));
        selectWorldNode("post-entry");
        chooseVisibleExample("http:0");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        page.locator("[data-pick-field] span:text-is('email')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        final String inserted = page.locator("#inspector").getAttribute("data-selection");
        chooseCustomPathFor("target", "body");
        waitForText("#build-state", "Built");
        page.reload();
        waitForText("#build-state", "Built");
        selectWorldNode(inserted);
        chooseVisibleExample("http:57");
        assertThat(page.locator("[data-preview-output='value']")).hasText("\"second@example.com\"");
        org.assertj.core.api.Assertions.assertThat(caseContext(0).values().get("body"))
                .isEqualTo(RailixValue.string("first@example.com"));
        org.assertj.core.api.Assertions.assertThat(caseContext(57).values().get("body"))
                .isEqualTo(RailixValue.string("second@example.com"));
        org.assertj.core.api.Assertions.assertThat(caseContext(55).values().get("body")).isEqualTo(RailixValue.nullValue());
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sequential", "parallel"})
    @Tag("browser-diagnostics")
    @Timeout(120)
    void aLargeMultiPathApplicationCanInsertAValueStepAfterAContinuationOwner(final String execution) throws Exception {
        openProject(RailixCreatorBranchBrowserIT.project()
                .replace("\"execution\":{\"option\":\"parallel\",\"inputs\":{}}",
                        "\"execution\":{\"option\":\"" + execution + "\",\"inputs\":{}}")
                .replace("{\"name\":\"order\",\"payload\":[]}",
                        "{\"name\":\"order\",\"payload\":[],\"context\":{\"payload\":{\"label\":\"UPPERCASE\"}}}"));
        selectWorldNode("dispatch");
        chooseVisibleExample("command:0");
        clickOverview("[data-add-outcome='stock']");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        assertThat(page.locator("[data-input-name='source'] .path-button")).containsText("label");
        chooseCustomPathFor("target", "result");
        waitForText("#build-state", "Built");
        assertThat(page.locator("[data-preview-output='value']")).hasText("\"uppercase\"");
        page.screenshot(new Page.ScreenshotOptions().setPath(Files.createDirectories(Path.of("target", "screenshots"))
                .resolve("large-branch-insertion-" + execution + ".png")));
        org.assertj.core.api.Assertions.assertThat(runResult(0)).isEqualTo(RailixValue.string("uppercase"));
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    @Test
    @Tag("browser-diagnostics")
    void changingARouteRebuildsFieldEvidenceWithoutReusingThePreviousSubset() {
        openProject(routedRequests("{\"email\":\"SECOND@EXAMPLE.COM\"}"));
        selectWorldNode("post-entry");
        chooseVisibleExample("http:0");
        clickOverview("#add-next-step");
        page.locator("#step-search").fill("lowercase");
        page.locator("[data-add-step='text.lowercase']").click();
        page.locator("[data-pick-field] span:text-is('email')").click();
        waitForText("#build-state", "Built");
        openInspectorTab("inspect");
        final String inserted = page.locator("#inspector").getAttribute("data-selection");
        chooseCustomPathFor("target", "body");
        waitForText("#build-state", "Built");

        selectWorldNode("area");
        final var expected = visibleControl("[data-input-name='expected'] [data-input-json]");
        expected.fill("\"/shop\"");
        expected.press("Tab");
        waitForText("#build-state", "Built");
        selectWorldNode(inserted);
        chooseVisibleExample("http:4");
        page.locator("[data-input-name='source'] .path-button").click();
        page.locator("[data-path-depth='0']").click();
        page.locator("[data-path-part='request']").click();
        assertThat(page.locator("[data-path-part='method']")).isVisible();
        assertThat(page.locator("[data-path-part='body']")).hasCount(0);
        page.locator("#cancel-path").click();
        org.assertj.core.api.Assertions.assertThat(caseContext(0).values().get("body")).isEqualTo(RailixValue.nullValue());
        org.assertj.core.api.Assertions.assertThat(pageErrors).isEmpty();
    }

    RailixValue.ObjectValue caseContext(final int index) {
        final var result = exampleResult("http", index);
        org.assertj.core.api.Assertions.assertThat(result.values().get("status")).isEqualTo(RailixValue.string("succeeded"));
        return (RailixValue.ObjectValue) result.values().get("context");
    }

    RailixValue.ObjectValue exampleResult(final String trigger, final int index) {
        selectWorldNode(trigger);
        chooseVisibleExample(trigger + ":" + index);
        final String name = page.locator("#visible-example option:checked").textContent().substring(2);
        openInspectorTab("inspect");
        assertThat(page.locator(".run-result")).containsText("\"example\": \"" + name + "\"");
        assertThat(page.locator(".run-result")).containsText("\"context\"");
        return (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(
                page.locator(".run-result").textContent())).value();
    }

    static String routedRequests(final String secondBody) {
        return routedRequests(secondBody, false);
    }

    static String routedRequests(final String secondBody, final boolean preflight) {
        return """
                {"format":1,"id":"routed-http-requests","nodes":[
                  {"id":"app","use":"railix.app","inputs":{}},
                  {"id":"http","use":"railix.trigger.http","inputs":{"port":0,"target":["context","request"]},"examples":[
                    {"name":"auth-post-first","payload":{"method":"POST","path":"/auth","body":{"email":"FIRST@EXAMPLE.COM"}}},
                    {"name":"auth-post-second","payload":{"method":"POST","path":"/auth","body":%s}},
                    {"name":"auth-get-first","payload":{"method":"GET","path":"/auth","body":{"email":"GET@EXAMPLE.COM"}}},
                    {"name":"auth-get-second","payload":{"method":"GET","path":"/auth","body":{"email":"OTHER@EXAMPLE.COM"}}},
                    {"name":"shop-post-number","payload":{"method":"POST","path":"/shop","body":{"email":42}}},
                    {"name":"shop-delete","payload":{"method":"DELETE","path":"/shop","body":{}}},
                    {"name":"shop-get","payload":{"method":"GET","path":"/shop","body":{"email":null}}},
                    {"name":"shop-post-list","payload":{"method":"POST","path":"/shop","body":{"email":[]}}}
                  ]},
                  {"id":"area","use":"railix.branch","inputs":{"routes":[{"outcome":"auth","inputs":{},"groups":[[{
                    "option":"field","inputs":{"field":["context","request","path"]},
                    "when":{"transforms":[],"all":[[{"use":"value.equals","inputs":{"expected":"/auth"}}]]}
                  }]]}]}},
                  {"id":"auth-entry","use":"railix.field-manipulation","inputs":{"field":["context","auth"],
                    "value":[{"option":"literal","inputs":{"literal":true}}],"steps":[]}},
                  %s
                  {"id":"method","use":"railix.branch","inputs":{"routes":[{"outcome":"post","inputs":{},"groups":[[{
                    "option":"field","inputs":{"field":["context","request","method"]},
                    "when":{"transforms":[],"all":[[{"use":"value.equals","inputs":{"expected":"POST"}}]]}
                  }]]}]}},
                  {"id":"post-entry","use":"railix.field-manipulation","inputs":{"field":["context","post"],
                    "value":[{"option":"literal","inputs":{"literal":true}}],"steps":[]}},
                  {"id":"get-entry","use":"railix.field-manipulation","inputs":{"field":["context","get"],
                    "value":[{"option":"literal","inputs":{"literal":true}}],"steps":[]}},
                  {"id":"shop-entry","use":"railix.field-manipulation","inputs":{"field":["context","shop"],
                    "value":[{"option":"literal","inputs":{"literal":true}}],"steps":[]}},
                  {"id":"finished","use":"railix.field-manipulation","inputs":{"field":["context","finished"],
                    "value":[{"option":"literal","inputs":{"literal":true}}],"steps":[]}}
                ],"links":[
                  {"from":"app.start","to":"http"},{"from":"http.next","to":"area"},
                  {"from":"area.auth","to":"auth-entry"},{"from":"area.otherwise","to":"shop-entry"},
                  {"from":"auth-entry.next","to":"%s"},%s{"from":"method.post","to":"post-entry"},
                  {"from":"method.otherwise","to":"get-entry"},{"from":"post-entry.next","to":"finished"},
                  {"from":"get-entry.next","to":"finished"},{"from":"shop-entry.next","to":"finished"},
                  {"from":"finished.next","to":"end"}
                ]}
                """.formatted(secondBody, preflight ? """
                        {"id":"preflight","use":"text.lowercase","inputs":{},
                         "receives":{"value":["context","request","body","email"]},
                         "returns":{"value":["context","request","body","email"]}},
                        """ : "", preflight ? "preflight" : "method",
                        preflight ? "{\"from\":\"preflight.ok\",\"to\":\"method\"}," : "");
    }
}
