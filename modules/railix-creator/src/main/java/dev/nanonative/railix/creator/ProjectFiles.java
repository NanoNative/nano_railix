package dev.nanonative.railix.creator;

import dev.nanonative.railix.core.project.Diagnostic;
import dev.nanonative.railix.core.project.CompileResult;
import dev.nanonative.railix.core.project.ProjectCompiler;
import dev.nanonative.railix.core.step.StepCatalog;
import dev.nanonative.railix.core.value.RailixJson;
import dev.nanonative.railix.core.value.RailixValue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Owns editor writes, recovery, and opening saved applications for observation. */
final class ProjectFiles {
    static final Set<String> FILES = Set.of("project", "creator", "examples");

    private ProjectFiles() { }

    /** Opens ordinary project files after matching an artifact, without loading artifact classes. */
    static ApplicationSource fromApplication(final Path artifact, final Path destination, final Path home) throws IOException {
        final Path project = destination.toAbsolutePath().normalize();
        if (project.getFileName() == null || Files.isDirectory(project))
            throw new IOException("PROJECT_DESTINATION_INVALID: Select a project file inside a workspace directory.");
        if (ProjectSources.PROJECT_DOCUMENTS.contains(project.getFileName().toString())
                && !project.getFileName().toString().equals("railix.project.json"))
            throw new IOException("PROJECT_DESTINATION_INVALID: Select a project filename, not another project document.");
        Path staging = null;
        IOException failure = null;
        try {
            final String expected;
            try (JarFile jar = new JarFile(artifact.toFile())) {
                expected = applicationRevision(jar);
                if (Files.exists(project)) {
                    if (Files.exists(ProjectSources.journal(project)))
                        throw new IOException("PROJECT_EDIT_PENDING: Open the project normally to recover its interrupted editor action first.");
                    return new ApplicationSource(project, expected);
                }
                final var embedded = projectEntries(jar);
                if (Files.exists(project.getParent(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("PROJECT_DESTINATION_EXISTS: Select a new workspace directory. Existing files are never replaced.");
                if (!Files.isDirectory(project.getParent().getParent()))
                    throw new IOException("PROJECT_DESTINATION_PARENT_REQUIRED: Create the workspace parent directory first.");
                try { staging = Files.createTempDirectory(project.getParent().getParent(), ".railix-project-"); }
                catch (final IOException destinationFailure) {
                    throw new IOException("PROJECT_DESTINATION_WRITE_FAILED: Cannot create the temporary workspace.", destinationFailure);
                }
                extractProject(jar, embedded, staging, project.getFileName().toString());
            } catch (final SecurityException invalidSignature) {
                throw new IOException("PROJECT_SOURCE_INVALID: Application signature verification failed.", invalidSignature);
            } catch (final IOException unreadable) {
                throw archiveFailure(unreadable);
            }
            final Path candidate = staging.resolve(project.getFileName());
            if (Files.exists(ProjectSources.journal(candidate))) throw new IOException("PROJECT_EDIT_PENDING: Recover the project in Creator first.");
            final ProjectSources.Read documents = ProjectSources.read(candidate);
            if (!documents.diagnostics().isEmpty()) {
                final Diagnostic diagnostic = documents.diagnostics().getFirst();
                throw new IOException(diagnostic.code() + " " + diagnostic.path() + " " + diagnostic.message());
            }
            final CompileResult result = ProjectCompiler.compileApplication(documents.source(), ProjectSources.catalog(candidate, home));
            if (!(result instanceof CompileResult.Compiled compiled)) {
                final Diagnostic diagnostic = documents.locations(((CompileResult.Rejected) result).diagnostics()).getFirst();
                throw new IOException(diagnostic.code() + " " + diagnostic.path() + " " + diagnostic.message());
            }
            if (!expected.equals(ProjectSources.identity(compiled)))
                throw new IOException("PROJECT_SOURCE_MISMATCH: Project files do not match this application build.");
            if (staging != null) {
                try { Files.move(staging, project.getParent()); }
                catch (final java.nio.file.FileAlreadyExistsException | java.nio.file.DirectoryNotEmptyException occupied) {
                    throw new IOException("PROJECT_DESTINATION_EXISTS: Another workspace now occupies this destination.", occupied);
                }
                staging = null;
            }
            return new ApplicationSource(project, expected);
        } catch (final IOException rejected) {
            failure = rejected;
            throw rejected;
        } finally {
            if (staging != null) {
                try {
                    deleteTemporaryWorkspace(staging);
                } catch (final IOException cleanup) {
                    if (failure != null) failure.addSuppressed(cleanup);
                    else throw cleanup;
                }
            }
        }
    }

    record ApplicationSource(Path project, String revision) { }

    private static String applicationRevision(final JarFile jar) throws IOException {
        final var manifestEntry = jar.getJarEntry(JarFile.MANIFEST_NAME);
        if (manifestEntry == null || manifestEntry.getSize() < 0 || manifestEntry.getSize() > ProjectSources.MAX_DOCUMENT_BYTES)
            throw new IOException("PROJECT_SOURCE_ID_REQUIRED: Application has no supported project identity.");
        final var manifest = jar.getManifest();
        final String revision = manifest == null ? null : manifest.getMainAttributes().getValue("Railix-Project-Id");
        if (revision == null || !revision.matches("sha256-[a-f0-9]{64}"))
            throw new IOException("PROJECT_SOURCE_ID_REQUIRED: Application has no supported project identity.");
        return revision;
    }

    private static Map<String, JarEntry> projectEntries(final JarFile jar) throws IOException {
        final Map<String, JarEntry> embedded = new TreeMap<>();
        final var entries = jar.entries();
        while (entries.hasMoreElements()) {
            final var entry = entries.nextElement();
            if (!entry.getName().startsWith(ProjectSources.ARCHIVE_ROOT)) continue;
            final String name = entry.getName().substring(ProjectSources.ARCHIVE_ROOT.length());
            if (!ProjectSources.PROJECT_DOCUMENTS.contains(name) || embedded.containsKey(name) || entry.isDirectory()
                    || entry.getSize() < 0 || entry.getSize() > ProjectSources.MAX_DOCUMENT_BYTES)
                throw new IOException("PROJECT_SOURCE_INVALID: Unexpected or oversized project entry: " + entry.getName());
            embedded.put(name, entry);
        }
        if (embedded.isEmpty())
            throw new IOException("PROJECT_SOURCE_REQUIRED: Select matching local project files for this application.");
        if (!embedded.containsKey("railix.project.json"))
            throw new IOException("PROJECT_SOURCE_INVALID: Embedded project data have no project document.");
        return embedded;
    }

    /** Extracts checked entries into a caller-owned temporary workspace. */
    private static void extractProject(final JarFile jar, final Map<String, JarEntry> embedded,
                                       final Path directory, final String projectName) throws IOException {
        final byte[] buffer = new byte[8192];
        for (final var entry : embedded.entrySet()) {
            final Path file = directory.resolve(entry.getKey().equals("railix.project.json") ? projectName : entry.getKey());
            final java.io.OutputStream output;
            try { output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW); }
            catch (final IOException destinationFailure) {
                throw new IOException("PROJECT_DESTINATION_WRITE_FAILED: Cannot create a project document.", destinationFailure);
            }
            try (output; var input = jar.getInputStream(entry.getValue())) {
                long size = 0;
                for (int count = input.read(buffer); count >= 0; count = input.read(buffer)) {
                    size += count;
                    if (size > ProjectSources.MAX_DOCUMENT_BYTES || size > entry.getValue().getSize())
                        throw new IOException("PROJECT_SOURCE_INVALID: Project entry exceeds its declared size.");
                    try { output.write(buffer, 0, count); }
                    catch (final IOException destinationFailure) {
                        throw new IOException("PROJECT_DESTINATION_WRITE_FAILED: Cannot write a project document.", destinationFailure);
                    }
                }
                if (size != entry.getValue().getSize()) throw new IOException("PROJECT_SOURCE_INVALID: Project entry size changed.");
            }
        }
    }

    private static IOException archiveFailure(final IOException failure) {
        if (failure.getMessage() != null && failure.getMessage().startsWith("PROJECT_")) return failure;
        return new IOException("PROJECT_SOURCE_INVALID: Cannot read or extract the application archive.", failure);
    }

    /** Captures original project documents for an observed build, never persisting a derived topology. */
    static Snapshot snapshot(final Path artifact, final Path local, final Path home, final String revision) throws IOException {
        if (Files.isRegularFile(local)) {
            final ProjectSources.Build result = ProjectSources.compileSnapshot(local, home, true);
            if (result instanceof ProjectSources.Build.Compiled compiled && ProjectSources.identity(compiled.result()).equals(revision))
                return snapshot(compiled);
        }
        return embeddedSnapshot(artifact, home, revision);
    }

    private static Snapshot embeddedSnapshot(final Path artifact, final Path home, final String revision) throws IOException {
        final Path temporary = Files.createTempDirectory("railix-observed-source-");
        try {
            final String expected;
            try (JarFile jar = new JarFile(artifact.toFile())) {
                expected = applicationRevision(jar);
                extractProject(jar, projectEntries(jar), temporary, "railix.project.json");
            } catch (final SecurityException invalidSignature) {
                throw new IOException("PROJECT_SOURCE_INVALID: Application signature verification failed.", invalidSignature);
            } catch (final IOException unreadable) {
                throw archiveFailure(unreadable);
            }
            final ProjectSources.Build result = ProjectSources.compileSnapshot(temporary.resolve("railix.project.json"), home, true);
            if (!(result instanceof ProjectSources.Build.Compiled compiled)) {
                final Diagnostic diagnostic = ((ProjectSources.Build.Rejected) result).result().diagnostics().getFirst();
                throw new IOException(diagnostic.code() + " " + diagnostic.path() + " " + diagnostic.message());
            }
            final String identity = ProjectSources.identity(compiled.result());
            if (!expected.equals(identity))
                throw new IOException("PROJECT_SOURCE_MISMATCH: Project files do not match this application build.");
            if (!revision.equals(identity))
                throw new IOException("PROJECT_SOURCE_MISMATCH: Select the project files for this running build.");
            return snapshot(compiled);
        } finally {
            deleteTemporaryWorkspace(temporary);
        }
    }

    private static Snapshot snapshot(final ProjectSources.Build.Compiled build) throws IOException {
        final CreatorDocument.Result metadata = CreatorDocument.parse(build.documents().getOrDefault(ProjectSources.ARCHIVE_ROOT + "railix.creator.json", CreatorDocument.EMPTY),
                build.result().source(), build.catalog());
        if (!metadata.diagnostics().isEmpty()) throw new IOException("Observed Creator metadata is invalid.");
        return new Snapshot(build.result().source(), metadata.value(), build.catalog());
    }

    record Snapshot(String source, RailixValue.ObjectValue creator, StepCatalog catalog) { }

    /** Deletes temporary workspaces created including project-local compiler artifacts. */
    private static void deleteTemporaryWorkspace(final Path directory) throws IOException {
        try (var paths = Files.walk(directory)) {
            for (final Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        }
    }

    /** A flow-only edit retains the current cases. Explicit case edits replace their own array. */
    static String inputs(final String source, final String current) {
        final var parsed = RailixJson.parse(source);
        final var retained = RailixJson.parse(current);
        if (!(parsed instanceof RailixJson.Parsed valid) || !(valid.value() instanceof RailixValue.ObjectValue graph)
                || !(graph.values().get("nodes") instanceof RailixValue.ArrayValue nodes)
                || !(retained instanceof RailixJson.Parsed previous) || !(previous.value() instanceof RailixValue.ObjectValue old)
                || !(old.values().get("nodes") instanceof RailixValue.ArrayValue existing)) return source;
        final Map<RailixValue, RailixValue.ObjectValue> cases = new LinkedHashMap<>();
        for (final var item : existing.values()) if (item instanceof RailixValue.ObjectValue node
                && node.values().containsKey("examples")) cases.put(node.values().get("id"), node);
        final List<RailixValue> merged = new ArrayList<>();
        for (final var item : nodes.values()) {
            if (!(item instanceof RailixValue.ObjectValue node) || !cases.containsKey(node.values().get("id"))
                    || !java.util.Objects.equals(node.values().get("use"), cases.get(node.values().get("id")).values().get("use"))) {
                merged.add(item); continue;
            }
            final var previousCases = cases.get(node.values().get("id")).values().get("examples");
            if (!node.values().containsKey("examples")) {
                merged.add(CreatorChanges.with(node, "examples", previousCases)); continue;
            }
            merged.add(node);
        }
        return ProjectSources.identify(RailixJson.write(CreatorChanges.with(graph, "nodes", RailixValue.array(merged))), false);
    }

    static RailixValue.ObjectValue expectations(final String source) {
        final var root = (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(source)).value();
        final var result = new LinkedHashMap<String, RailixValue>();
        for (final var item : ((RailixValue.ArrayValue) root.values().get("examples")).values()) {
            final var example = (RailixValue.ObjectValue) item;
            if (example.values().containsKey("expectations"))
                result.put(((RailixValue.StringValue) example.values().get("id")).value(), example.values().get("expectations"));
        }
        return RailixValue.object(result);
    }

    /** Applies history only to expectation fields. Example inputs remain owned by the accepted edit. */
    static String restoreExpectations(final String source, final RailixValue.ObjectValue changes) {
        final var root = (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(source)).value();
        final List<RailixValue> cases = new ArrayList<>();
        for (final var item : ((RailixValue.ArrayValue) root.values().get("examples")).values()) {
            final var example = (RailixValue.ObjectValue) item;
            final var change = changes.values().get(((RailixValue.StringValue) example.values().get("id")).value());
            if (change == null) cases.add(example);
            else {
                final var fields = new LinkedHashMap<>(example.values());
                if (change instanceof RailixValue.NullValue) fields.remove("expectations");
                else fields.put("expectations", change);
                cases.add(RailixValue.object(fields));
            }
        }
        return RailixJson.write(CreatorChanges.with(root, "examples", RailixValue.array(cases)));
    }

    static String backup(final Path project) throws IOException {
        final Map<String, RailixValue> files = new LinkedHashMap<>();
        for (final String key : List.of("project", "creator", "examples")) {
            final Path file = target(project, key);
            files.put(key, Files.exists(file) ? RailixValue.string(ProjectSources.readText(file)) : RailixValue.nullValue());
        }
        return RailixJson.write(RailixValue.object(files));
    }

    static void begin(final Path project, final Map<String, String> candidates) throws IOException {
        final var before = (RailixValue.ObjectValue) ((RailixJson.Parsed) RailixJson.parse(backup(project))).value();
        final var after = new LinkedHashMap<>(before.values());
        candidates.forEach((key, value) -> after.put(key, RailixValue.string(value)));
        if (candidates.containsKey("project")) {
            final var examples = before.values().get("examples");
            final ProjectSources.Documents documents = ProjectSources.split(candidates.get("project"), examples instanceof RailixValue.StringValue text
                    ? text.value() : ProjectSources.EMPTY_EXAMPLES);
            after.put("project", RailixValue.string(documents.project()));
            after.put("examples", RailixValue.string(candidates.getOrDefault("examples", documents.examples())));
        }
        persist(ProjectSources.journal(project), RailixJson.write(RailixValue.object(Map.of("before", before, "after", RailixValue.object(after)))));
    }

    /** Updates the two data owners under the same recovery journal used by complete editor actions. */
    static void writeProject(final Path project, final String source) throws IOException {
        final Path examples = target(project, "examples");
        final Path journal = ProjectSources.journal(project);
        final boolean owner = !Files.exists(journal);
        String retained = Files.exists(examples) ? ProjectSources.readText(examples) : ProjectSources.EMPTY_EXAMPLES;
        ProjectSources.Documents documents = ProjectSources.split(source, retained);
        if (!owner) {
            final var plan = readPlan(project);
            for (final String key : List.of("project", "examples")) if (!matchesPlan(project, key, plan))
                throw new IOException("Project files changed outside Creator during the edit.");
            final var before = (RailixValue.ObjectValue) plan.values().get("before");
            final var original = before.values().get("examples");
            retained = original instanceof RailixValue.StringValue text ? text.value() : ProjectSources.EMPTY_EXAMPLES;
            documents = ProjectSources.split(source, retained);
            final var after = (RailixValue.ObjectValue) plan.values().get("after");
            if (!(after.values().get("project") instanceof RailixValue.StringValue nextProject)
                    || !(after.values().get("examples") instanceof RailixValue.StringValue nextExamples))
                throw new IOException("The planned project documents are invalid.");
            final ProjectSources.Read next = ProjectSources.combine(nextProject.value(), nextExamples.value());
            if (!next.diagnostics().isEmpty()) throw new IOException("The planned project documents are invalid.");
            // History restoration must write its expectations with the case, not in a later partial state.
            if (next.source().equals(source)) documents = new ProjectSources.Documents(nextProject.value(), nextExamples.value());
        }
        if (owner) begin(project, Map.of("project", source));
        try {
            persist(examples, documents.examples());
            persist(project, documents.project());
            if (owner) Files.delete(journal);
        } catch (final IOException failure) {
            if (owner) try { recover(project, Map.of("project", source)); }
            catch (final IOException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static RailixValue.ObjectValue readPlan(final Path project) throws IOException {
        final RailixJson.Result parsed = RailixJson.parse(Files.readString(ProjectSources.journal(project), StandardCharsets.UTF_8));
        if (!(parsed instanceof RailixJson.Parsed valid) || !(valid.value() instanceof RailixValue.ObjectValue root)
                || !(root.values().get("before") instanceof RailixValue.ObjectValue)
                || !(root.values().get("after") instanceof RailixValue.ObjectValue))
            throw new IOException("An interrupted edit must be recovered before saving.");
        return root;
    }

    static boolean matchesPlan(final Path project, final String key, final RailixValue.ObjectValue plan) throws IOException {
        final var before = (RailixValue.ObjectValue) plan.values().get("before");
        final var after = (RailixValue.ObjectValue) plan.values().get("after");
        final RailixValue current;
        try { current = RailixValue.string(ProjectSources.readText(target(project, key))); }
        catch (final NoSuchFileException absent) {
            return RailixValue.nullValue().equals(before.values().get(key)) || RailixValue.nullValue().equals(after.values().get(key));
        }
        return current.equals(before.values().get(key)) || current.equals(after.values().get(key));
    }

    static List<String> recover(final Path project, final Map<String, String> candidates) throws IOException {
        final Path journal = ProjectSources.journal(project);
        if (!Files.exists(journal)) return List.of();
        final var parsed = RailixJson.parse(Files.readString(journal, StandardCharsets.UTF_8));
        if (!(parsed instanceof RailixJson.Parsed valid) || !(valid.value() instanceof RailixValue.ObjectValue root))
            throw new IOException("The interrupted editor transaction is invalid. Preserve " + journal + " for recovery.");
        final boolean planned = root.values().keySet().equals(Set.of("before", "after"));
        final RailixValue.ObjectValue backup;
        final Map<String, String> desired = new LinkedHashMap<>(candidates);
        if (planned) {
            if (!(root.values().get("before") instanceof RailixValue.ObjectValue before)
                    || !(root.values().get("after") instanceof RailixValue.ObjectValue after)
                    || !before.values().keySet().equals(FILES) || !after.values().keySet().equals(FILES)
                    || after.values().values().stream().anyMatch(value -> !(value instanceof RailixValue.StringValue)
                    && !(value instanceof RailixValue.NullValue)))
                throw new IOException("The interrupted editor transaction is invalid. Preserve " + journal + " for recovery.");
            backup = before;
            desired.clear();
            after.values().forEach((key, value) -> { if (value instanceof RailixValue.StringValue text) desired.put(key, text.value()); });
        } else backup = root;
        if (!(backup.values().keySet().equals(FILES) || backup.values().keySet().equals(Set.of("project", "creator")))
                || backup.values().values().stream().anyMatch(value -> !(value instanceof RailixValue.StringValue)
                && !(value instanceof RailixValue.NullValue)))
            throw new IOException("The interrupted editor transaction is invalid. Preserve " + journal + " for recovery.");
        if (!planned && backup.values().containsKey("examples") && candidates.containsKey("project")) {
            final var previous = backup.values().get("examples");
            final ProjectSources.Documents documents = ProjectSources.split(candidates.get("project"), previous instanceof RailixValue.StringValue text
                    ? text.value() : ProjectSources.EMPTY_EXAMPLES);
            desired.put("project", documents.project()); desired.put("examples", documents.examples());
        }
        final List<String> preserved = new ArrayList<>();
        for (final var entry : backup.values().entrySet()) {
            final Path file = target(project, entry.getKey());
            final String current;
            try { current = ProjectSources.readText(file); }
            catch (final NoSuchFileException absent) {
                if (!planned && candidates.isEmpty() && entry.getValue() instanceof RailixValue.StringValue old) persist(file, old.value());
                else if (entry.getValue() instanceof RailixValue.StringValue) preserved.add(file.getFileName().toString());
                continue;
            }
            if ((!planned && candidates.isEmpty()) || current.equals(desired.get(entry.getKey()))) {
                if (entry.getValue() instanceof RailixValue.StringValue old) persist(file, old.value());
                else Files.delete(file);
            } else if (!(entry.getValue() instanceof RailixValue.StringValue old) || !current.equals(old.value()))
                preserved.add(file.getFileName().toString());
        }
        Files.delete(journal);
        return List.copyOf(preserved);
    }

    static Path target(final Path project, final String key) {
        return switch (key) {
            case "project" -> project;
            case "creator" -> project.resolveSibling("railix.creator.json");
            case "examples" -> project.resolveSibling("railix.examples.json");
            default -> throw new IllegalArgumentException("Unknown project document: " + key);
        };
    }

    static void persist(final Path file, final String source) throws IOException {
        Files.createDirectories(file.getParent());
        final Path temporary = Files.createTempFile(file.getParent(), "." + file.getFileName(), ".tmp");
        try {
            Files.writeString(temporary, source, StandardCharsets.UTF_8);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
}
