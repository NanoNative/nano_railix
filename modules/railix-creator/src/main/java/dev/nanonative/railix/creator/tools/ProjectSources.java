package dev.nanonative.railix.creator.tools;

import dev.nanonative.railix.core.project.CompileResult;
import dev.nanonative.railix.core.project.Diagnostic;
import dev.nanonative.railix.core.project.ProjectCompiler;
import dev.nanonative.railix.core.step.StepCatalog;
import dev.nanonative.railix.core.util.Sha256;
import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;

import java.io.IOException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Reads and compiles the project documents shared by Creator and the command line. */
public final class ProjectSources {
    public static final String EMPTY_EXAMPLES = "{\"format\":1,\"examples\":[]}";
    public static final int MAX_DOCUMENT_BYTES = 64 * 1024 * 1024;
    public static final String ARCHIVE_ROOT = "META-INF/railix/project/";
    public static final List<String> PROJECT_DOCUMENTS = List.of("railix.project.json", "railix.examples.json",
            "railix.creator.json", "railix.dependencies.lock.json", CustomSteps.FILE);

    private ProjectSources() { }

    /** Loads installed and project-owned Steps. Reports an I/O failure for unreadable or invalid dependencies. */
    public static StepCatalog catalog(final Path project, final Path home) throws IOException {
        final Path lock = project.resolveSibling("railix.dependencies.lock.json");
        final StepCatalog defaults = StepCatalog.embedded(ProjectSources.class.getClassLoader(), home.resolve("artifacts"));
        final StepCatalog base = Files.exists(lock) ? defaults.install(lock, home.resolve("artifacts")) : defaults;
        return CustomSteps.compileAndInstall(base, project, CustomSteps.read(project));
    }

    /** Identifies compiled source and locked implementations independently of Examples and presentation. */
    public static String identity(final CompileResult.Compiled compiled) {
        try {
            final var hash = Sha256.newDigest();
            hash.update(split(compiled.source(), EMPTY_EXAMPLES).project().getBytes(StandardCharsets.UTF_8));
            hash.update((byte) 0);
            compiled.applicationDependencies().stream().sorted(java.util.Comparator.comparing(StepCatalog.Implementation::className))
                    .forEach(implementation -> {
                        hash.update((byte) 0);
                        hash.update(implementation.className().getBytes(StandardCharsets.UTF_8));
                        hash.update((byte) 0);
                        hash.update(implementation.contractDigest().getBytes(StandardCharsets.UTF_8));
                        implementation.artifacts().stream().map(StepCatalog.Artifact::digest).sorted().forEach(digest -> {
                            hash.update((byte) 0); hash.update(digest.getBytes(StandardCharsets.UTF_8));
                        });
                    });
            return "sha256-" + Sha256.finishHex(hash);
        } catch (final IOException invalidCompiledSource) {
            throw new IllegalArgumentException("Compiled project source is invalid.", invalidCompiledSource);
        }
    }

    /** Compiles a consistent snapshot, returning diagnostics for rejected input. I/O failures propagate. */
    public static Build build(final Path project, final Path home, final boolean includeProject) throws IOException {
        if (Files.exists(journal(project.toAbsolutePath().normalize())))
            return new Build.Rejected(new CompileResult.Rejected(List.of(Diagnostic.atPath("PROJECT_EDIT_PENDING",
                    "Finish or recover the editor action before building.", ""))));
        final Map<String, String> documents = new TreeMap<>();
        for (final String name : PROJECT_DOCUMENTS) {
            if (!includeProject && name.equals("railix.creator.json")) continue;
            final Path file = name.equals("railix.project.json") ? project : project.resolveSibling(name);
            if (Files.exists(file)) documents.put(ARCHIVE_ROOT + name, readText(file));
        }
        final String graph = documents.get(ARCHIVE_ROOT + "railix.project.json");
        if (graph == null) return new Build.Rejected(new CompileResult.Rejected(List.of(Diagnostic.atPath("PROJECT_SOURCE_REQUIRED",
                "Select an existing project file.", ""))));
        final String examples = documents.get(ARCHIVE_ROOT + "railix.examples.json");
        final Read snapshot = examples == null ? new Read(identify(graph, true), List.of()) : combine(graph, examples);
        if (!snapshot.diagnostics().isEmpty()) return new Build.Rejected(new CompileResult.Rejected(snapshot.diagnostics()));
        final String lock = documents.get(ARCHIVE_ROOT + "railix.dependencies.lock.json");
        final StepCatalog defaults = StepCatalog.embedded(ProjectSources.class.getClassLoader(), home.resolve("artifacts"));
        final StepCatalog base = lock == null ? defaults : defaults.installSource(lock, home.resolve("artifacts"));
        final String custom = documents.get(ARCHIVE_ROOT + CustomSteps.FILE);
        final StepCatalog catalog = custom == null ? base : CustomSteps.compileAndInstall(base, project, custom);
        final var result = ProjectCompiler.compileApplication(snapshot.source(), catalog);
        if (result instanceof CompileResult.Rejected rejected) {
            return new Build.Rejected(new CompileResult.Rejected(snapshot.locations(rejected.diagnostics())));
        }
        if (Files.exists(journal(project.toAbsolutePath().normalize())))
            return new Build.Rejected(new CompileResult.Rejected(List.of(Diagnostic.atPath("PROJECT_EDIT_PENDING",
                    "Project files are being edited. Retry after the action completes.", ""))));
        for (final String name : PROJECT_DOCUMENTS) {
            if (!includeProject && name.equals("railix.creator.json")) continue;
            final Path file = name.equals("railix.project.json") ? project : project.resolveSibling(name);
            final String captured = documents.get(ARCHIVE_ROOT + name);
            if (Files.exists(file) != (captured != null) || captured != null && !captured.equals(readText(file)))
                return new Build.Rejected(new CompileResult.Rejected(List.of(Diagnostic.atPath("PROJECT_SOURCE_CHANGED",
                        "Project files changed during compilation. Build again.", ""))));
        }
        return new Build.Compiled((CompileResult.Compiled) result,
                includeProject ? java.util.Collections.unmodifiableMap(documents) : Map.of(), catalog);
    }

    /** The compiled snapshot or the diagnostics that prevented compilation. */
    public sealed interface Build {
        /** Returns the compiled project or its diagnostics. */
        CompileResult result();

        /** Returns the snapshot for embedding, empty when omitted or rejected. */
        Map<String, String> documents();

        record Compiled(CompileResult.Compiled result, Map<String, String> documents, StepCatalog catalog) implements Build { }

        record Rejected(CompileResult.Rejected result) implements Build {
            @Override public Map<String, String> documents() { return Map.of(); }
        }
    }

    /** Reads the project and any separate Examples, returning validation diagnostics or propagating I/O errors. */
    public static Read read(final Path project) throws IOException {
        final String source = readText(project);
        final Path file = project.resolveSibling("railix.examples.json");
        return Files.exists(file) ? combine(source, readText(file)) : new Read(identify(source, true), List.of());
    }

    /** Combines a graph and Example document, returning diagnostics for conflicts or invalid Examples. */
    public static Read combine(final String source, final String exampleSource) {
        final var parsed = RailixJson.parse(source);
        if (!(parsed instanceof RailixJson.Parsed valid) || !(valid.value() instanceof RailixValue.ObjectValue graph)
                || !(graph.values().get("nodes") instanceof RailixValue.ArrayValue nodes))
            return new Read(source, List.of());
        final var data = RailixJson.parse(exampleSource);
        if (!(data instanceof RailixJson.Parsed document) || !(document.value() instanceof RailixValue.ObjectValue root)
                || !root.values().keySet().equals(Set.of("format", "examples"))
                || !RailixValue.number(1).equals(root.values().get("format"))
                || !(root.values().get("examples") instanceof RailixValue.ArrayValue cases))
            return Read.rejected("EXAMPLES_DOCUMENT_INVALID", "railix.examples.json must contain format 1 and an examples array.");
        final Map<String, List<RailixValue>> byTrigger = new LinkedHashMap<>();
        final Set<String> identifiers = new java.util.HashSet<>();
        final Set<String> owners = new java.util.HashSet<>();
        for (final RailixValue node : nodes.values()) {
            if (!(node instanceof RailixValue.ObjectValue object) || !(object.values().get("id") instanceof RailixValue.StringValue id))
                return new Read(source, List.of());
            if (object.values().containsKey("examples"))
                return Read.rejected("EXAMPLES_TWO_SOURCES", "Examples exist in both project and Example files. Preserve both and resolve the conflict.");
            owners.add(id.value());
        }
        for (final RailixValue item : cases.values()) {
            if (!(item instanceof RailixValue.ObjectValue example)
                    || !Set.of("id", "trigger", "name", "payload", "context", "expectations").containsAll(example.values().keySet())
                    || !(example.values().get("id") instanceof RailixValue.StringValue id)
                    || !id.value().matches("[a-z][a-z0-9:-]{0,127}") || !identifiers.add(id.value())
                    || !(example.values().get("trigger") instanceof RailixValue.StringValue trigger)
                    || !owners.contains(trigger.value()))
                return Read.rejected("EXAMPLES_CASE_INVALID", "Each Example needs a unique stable id and an existing Trigger.");
            if (example.values().containsKey("expectations")) {
                if (!(example.values().get("expectations") instanceof RailixValue.ArrayValue expectations))
                    return Read.rejected("EXAMPLES_EXPECTATIONS_INVALID", "Example expectations must be an array.");
                final Set<String> steps = new java.util.HashSet<>();
                for (final RailixValue entry : expectations.values()) {
                    if (!(entry instanceof RailixValue.ObjectValue expectation)
                            || !expectation.values().keySet().equals(Set.of("step", "checks"))
                            || !(expectation.values().get("step") instanceof RailixValue.StringValue step)
                            || !step.value().matches("[a-z][a-z0-9-]{0,63}")
                            || !steps.add(step.value())
                            || !ExampleAssertions.parse(expectation.values().get("checks")).diagnostics().isEmpty())
                        return Read.rejected("EXAMPLES_EXPECTATIONS_INVALID", "Each expectation needs a Step id and supported field checks.");
                }
            }
            final Map<String, RailixValue> fields = new LinkedHashMap<>(example.values());
            fields.remove("trigger"); fields.remove("expectations");
            byTrigger.computeIfAbsent(trigger.value(), ignored -> new ArrayList<>()).add(RailixValue.object(fields));
        }
        final List<RailixValue> merged = new ArrayList<>();
        for (final RailixValue item : nodes.values()) {
            final var node = (RailixValue.ObjectValue) item;
            final var id = (RailixValue.StringValue) node.values().get("id");
            final var examples = byTrigger.get(id.value());
            merged.add(examples == null ? node : with(node, "examples", RailixValue.array(examples)));
        }
        final var combined = with(graph, "nodes", RailixValue.array(merged));
        return new Read(RailixJson.write(combined), List.of(), exampleSource);
    }

    /** Assigns identity once. Position is used only while importing an old embedded document. */
    public static String identify(final String source, final boolean importing) {
        final var parsed = RailixJson.parse(source);
        if (!(parsed instanceof RailixJson.Parsed valid) || !(valid.value() instanceof RailixValue.ObjectValue graph)
                || !(graph.values().get("nodes") instanceof RailixValue.ArrayValue nodes)) return source;
        final List<RailixValue> identified = new ArrayList<>();
        for (final RailixValue item : nodes.values()) {
            if (!(item instanceof RailixValue.ObjectValue node)
                    || !(node.values().get("id") instanceof RailixValue.StringValue trigger)
                    || !(node.values().get("examples") instanceof RailixValue.ArrayValue examples)) {
                identified.add(item); continue;
            }
            final List<RailixValue> cases = new ArrayList<>();
            for (int index = 0; index < examples.values().size(); index++) {
                final var example = examples.values().get(index);
                cases.add(example instanceof RailixValue.ObjectValue object && !object.values().containsKey("id")
                        ? with(object, "id", RailixValue.string(importing ? trigger.value() + ":" + index
                        : "example-" + UUID.randomUUID())) : example);
            }
            final Map<String, RailixValue> fields = new LinkedHashMap<>(node.values());
            fields.remove("examples");
            fields.put("examples", RailixValue.array(cases));
            identified.add(RailixValue.object(fields));
        }
        return RailixJson.write(with(graph, "nodes", RailixValue.array(identified)));
    }

    /** Splits a graph while retaining existing expectations. Rejects invalid documents with an I/O error. */
    public static Documents split(final String source, final String retained) throws IOException {
        final var parsed = RailixJson.parse(source);
        final var previous = RailixJson.parse(retained);
        if (!(parsed instanceof RailixJson.Parsed valid) || !(valid.value() instanceof RailixValue.ObjectValue graph)
                || !(graph.values().get("nodes") instanceof RailixValue.ArrayValue nodes)
                || !(previous instanceof RailixJson.Parsed stored) || !(stored.value() instanceof RailixValue.ObjectValue root)
                || !(root.values().get("examples") instanceof RailixValue.ArrayValue saved))
            throw new IOException("Cannot save invalid project or Example documents.");
        final Map<RailixValue, RailixValue> expectations = new LinkedHashMap<>();
        for (final RailixValue item : saved.values()) if (item instanceof RailixValue.ObjectValue example
                && example.values().containsKey("expectations"))
            expectations.put(example.values().get("id"), example.values().get("expectations"));
        final List<RailixValue> stripped = new ArrayList<>(), cases = new ArrayList<>();
        for (final RailixValue item : nodes.values()) {
            final var node = (RailixValue.ObjectValue) item;
            final Map<String, RailixValue> fields = new LinkedHashMap<>(node.values());
            final var embedded = fields.remove("examples");
            if (embedded instanceof RailixValue.ArrayValue examples) for (final RailixValue entry : examples.values()) {
                final Map<String, RailixValue> example = new LinkedHashMap<>(((RailixValue.ObjectValue) entry).values());
                example.put("trigger", node.values().get("id"));
                final var checks = expectations.get(example.get("id"));
                if (checks instanceof RailixValue.ArrayValue values && !values.values().isEmpty()) example.put("expectations", checks);
                cases.add(RailixValue.object(example));
            }
            stripped.add(RailixValue.object(fields));
        }
        return new Documents(RailixJson.write(with(graph, "nodes", RailixValue.array(stripped))),
                RailixJson.write(RailixValue.object(Map.of("format", RailixValue.number(1), "examples", RailixValue.array(cases)))));
    }

    /** Returns the edit journal path for a project with an absolute path. */
    public static Path journal(final Path project) { return project.getParent().resolve(".railix/run/editor-transaction.json"); }

    /** Reads a bounded UTF-8 document or reports an I/O failure for unreadable, invalid or oversized input. */
    public static String readText(final Path file) throws IOException {
        if (Files.size(file) > MAX_DOCUMENT_BYTES)
            throw new IOException("PROJECT_DOCUMENT_TOO_LARGE: " + file.getFileName() + " exceeds 64 MiB.");
        try (var input = Files.newInputStream(file)) {
            final byte[] bytes = input.readNBytes(MAX_DOCUMENT_BYTES + 1);
            if (bytes.length > MAX_DOCUMENT_BYTES)
                throw new IOException("PROJECT_DOCUMENT_TOO_LARGE: " + file.getFileName() + " exceeds 64 MiB.");
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        } catch (final CharacterCodingException invalid) {
            throw new IOException("Creator project is not valid UTF-8.", invalid);
        }
    }

    private static RailixValue.ObjectValue with(final RailixValue.ObjectValue value, final String key, final RailixValue field) {
        final Map<String, RailixValue> result = new LinkedHashMap<>(value.values());
        result.put(key, field);
        return RailixValue.object(result);
    }

    /** The separate project and Example documents for a combined graph. */
    public record Documents(String project, String examples) { }

    /** A combined source or diagnostics, together with the original Example text when present. */
    public record Read(String source, List<Diagnostic> diagnostics, String examples) {
        public Read { diagnostics = List.copyOf(diagnostics); }
        /** Represents a project without a separate Example document. */
        public Read(final String source, final List<Diagnostic> diagnostics) { this(source, diagnostics, ""); }

        /** Maps diagnostics from the combined graph back to the original Example positions. */
        public List<Diagnostic> locations(final List<Diagnostic> problems) {
            if (examples.isEmpty()) return problems;
            final var graph = (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(source)).value();
            final var nodes = (RailixValue.ArrayValue) graph.values().get("nodes");
            final var document = (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(examples)).value();
            final var cases = (RailixValue.ArrayValue) document.values().get("examples");
            final Map<RailixValue, List<Integer>> byTrigger = new LinkedHashMap<>();
            for (int index = 0; index < cases.values().size(); index++) {
                final var example = (RailixValue.ObjectValue) cases.values().get(index);
                byTrigger.computeIfAbsent(example.values().get("trigger"), ignored -> new ArrayList<>()).add(index);
            }
            final var pattern = java.util.regex.Pattern.compile("^nodes\\[(\\d+)]\\.examples(?:\\[(\\d+)])?(.*)$");
            return problems.stream().map(problem -> {
                final var match = pattern.matcher(problem.path());
                if (!match.matches()) return problem;
                final int node = Integer.parseInt(match.group(1));
                if (node >= nodes.values().size() || !(nodes.values().get(node) instanceof RailixValue.ObjectValue owner)) return problem;
                final var positions = byTrigger.getOrDefault(owner.values().get("id"), List.of());
                final int position = match.group(2) == null ? -1 : Integer.parseInt(match.group(2));
                final String path = "railix.examples.json.examples" + (position >= 0 && position < positions.size()
                        ? "[" + positions.get(position) + "]" : "") + match.group(3);
                return Diagnostic.atPath(problem.code(), problem.message(), path);
            }).toList();
        }

        static Read rejected(final String code, final String message) {
            return new Read("", List.of(Diagnostic.atPath(code, message, "railix.examples.json")));
        }
    }
}
