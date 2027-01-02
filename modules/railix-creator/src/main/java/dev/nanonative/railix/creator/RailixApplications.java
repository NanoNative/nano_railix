package dev.nanonative.railix.creator;

import dev.nanonative.railix.core.project.CompileResult;
import dev.nanonative.railix.core.project.Diagnostic;
import dev.nanonative.railix.core.project.ProjectCompiler;
import dev.nanonative.railix.core.project.RuntimeApplication;
import dev.nanonative.railix.core.step.StepCatalog;
import dev.nanonative.railix.core.util.Sha256;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Builds and runs standalone Railix applications using the current user's {@code ~/.railix} Step store.
 * Both operations call {@code projectFile.toAbsolutePath().normalize()} before checking the file.
 * This removes {@code name/..} even when {@code name} is a symbolic link or a missing directory.
 * If the project file is a symbolic link, companion files and builds stay beside the link.
 */
final class RailixApplications {
    private RailixApplications() { }

    /** Optional changes to the default standalone JAR. */
    enum BuildOption {
        /** Embed the original project documents, which may contain credentials. */
        INCLUDE_PROJECT,
        /** Omit the local observation listener. */
        DISABLE_OBSERVATION
    }

    /** A published application or the diagnostic that prevented publication. */
    sealed interface BuildResult permits Built, Rejected { }

    /** A completed run or the diagnostic that prevented launch. */
    sealed interface RunResult permits Finished, Rejected { }

    /** Absolute path to the executable JAR in the project's build cache. */
    record Built(Path jar) implements BuildResult { }

    /** The child exit status, or 130 if the waiting thread was interrupted. */
    record Finished(int status) implements RunResult { }

    /** The first project diagnostic. No application was launched. */
    record Rejected(Diagnostic diagnostic) implements BuildResult, RunResult { }

    /**
     * Builds or reuses a standalone JAR for the supplied project file.
     * By default the JAR excludes project documents and enables local observation.
     * Supply either or both {@link BuildOption} values to change these defaults.
     * Returns {@link Built} on success or {@link Rejected} for a missing or rejected project.
     * @throws IOException if reading the documents, resolving Steps or publishing the JAR fails
     */
    static BuildResult build(final Path projectFile, final BuildOption... options) throws IOException {
        final Path project = projectFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(project)) return missing(project);
        final List<BuildOption> requested = List.of(options);
        final ProjectSources.Build source = ProjectSources.compileSnapshot(project, home(), requested.contains(BuildOption.INCLUDE_PROJECT));
        if (source.result() instanceof CompileResult.Rejected rejected)
            return new Rejected(rejected.diagnostics().getFirst());
        final boolean observation = !requested.contains(BuildOption.DISABLE_OBSERVATION);
        return new Built(ApplicationBuilder.buildProduction(project, source, observation).jar());
    }

    /**
     * Builds and runs the supplied project in its own directory with the arguments in order.
     * Rejects edits detected during project compilation or JAR generation before launching the child.
     * The child inherits standard streams and runs with observation enabled and no embedded documents.
     * Waits for completion and returns {@link Finished}, or {@link Rejected} if preparation was rejected.
     * Interrupting the wait stops the child and restores the thread's interrupt flag.
     * @throws IOException if reading the documents, resolving Steps, building or launching fails
     * @throws IllegalStateException if JVM shutdown has already begun when registering the shutdown hook
     */
    static RunResult run(final Path projectFile, final List<String> arguments) throws IOException {
        final Path project = projectFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(project)) return missing(project);
        final Path journal = ProjectSources.journal(project);
        if (Files.exists(journal))
            return new Rejected(Diagnostic.atPath("PROJECT_EDIT_PENDING",
                    "Reopen Creator to recover the interrupted edit before running.", ""));

        final List<CapturedFile> inputs = new ArrayList<>();
        final BiConsumer<Path, byte[]> capture = (path, bytes) -> inputs.add(CapturedFile.of(path, bytes));
        final ProjectSources.Read documents = ProjectSources.read(project, capture);
        if (Files.exists(journal))
            return editPending();
        if (!documents.diagnostics().isEmpty())
            return new Rejected(documents.diagnostics().getFirst());

        final StepCatalog catalog = ProjectSources.catalog(project, home(), capture);
        final RunSnapshot snapshot = new RunSnapshot(inputs);
        final CompileResult result = ProjectCompiler.compileApplication(documents.source(), catalog);
        if (Files.exists(journal))
            return editPending();
        if (result instanceof CompileResult.Rejected rejected)
            return new Rejected(documents.locations(rejected.diagnostics()).getFirst());
        if (snapshot.changed())
            return sourceChanged();

        final Path jar = ApplicationBuilder.buildProduction(project, (CompileResult.Compiled) result).jar();
        final boolean changed = snapshot.changed();
        if (Files.exists(journal))
            return editPending();
        if (changed)
            return sourceChanged();
        return new Finished(launch(project.getParent(), jar, arguments));
    }

    private record RunSnapshot(List<CapturedFile> files) {
        RunSnapshot {
            files = List.copyOf(files);
        }

        boolean changed() throws IOException {
            for (final CapturedFile file : files) {
                if (file.changed())
                    return true;
            }
            return false;
        }
    }

    private record CapturedFile(Path path, long size, String fingerprint) {
        private static final long ABSENT = -1;

        static CapturedFile of(final Path path, final byte[] bytes) {
            if (bytes == null)
                return new CapturedFile(path, ABSENT, "");
            return new CapturedFile(path, bytes.length, Sha256.hexDigest(bytes));
        }

        boolean changed() throws IOException {
            if (path.getFileName().toString().equals(CustomSteps.FILE) && Files.isSymbolicLink(path))
                return true;
            if (size == ABSENT)
                return Files.exists(path);

            try {
                return !Files.isRegularFile(path) || Files.size(path) != size
                        || !fingerprint.equals(Sha256.hexDigest(path));
            } catch (final NoSuchFileException removed) {
                return true;
            }
        }
    }

    private static Rejected editPending() {
        return new Rejected(Diagnostic.atPath("PROJECT_EDIT_PENDING",
                "Project files are being edited. Retry after the edit completes.", ""));
    }

    private static Rejected sourceChanged() {
        return new Rejected(Diagnostic.atPath("PROJECT_SOURCE_CHANGED",
                "Project files changed during compilation. Run again.", ""));
    }

    private static Path home() {
        return Path.of(System.getProperty("user.home"), ".railix");
    }

    private static Rejected missing(final Path project) {
        return new Rejected(Diagnostic.atPath("PROJECT_SOURCE_REQUIRED", "Select an existing project file.", project.toString()));
    }

    private static int launch(final Path directory, final Path jar, final List<String> arguments) throws IOException {
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-jar");
        command.add(jar.toString());
        command.addAll(arguments);
        final ProcessBuilder builder = new ProcessBuilder(command).directory(directory.toFile()).inheritIO();
        return new ChildProcess().run(builder);
    }

    private static final class ChildProcess {
        private Process process;

        private int run(final ProcessBuilder builder) throws IOException {
            final Thread shutdown = Thread.ofPlatform().name("railix-run-shutdown").unstarted(this::stop);
            try {
                // The shutdown hook must wait for start() to finish before checking for a child.
                synchronized (this) {
                    Runtime.getRuntime().addShutdownHook(shutdown);
                    process = builder.start();
                }
                return process.waitFor();
            } catch (final InterruptedException exception) {
                stop();
                Thread.currentThread().interrupt();
                return 130;
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (final IllegalStateException ignored) {
                    // Shutdown is already in progress.
                }
            }
        }

        private synchronized void stop() {
            if (process == null) return;
            final long deadline = System.nanoTime() + RuntimeApplication.DEFAULT_DRAIN_BUDGET.toNanos();
            boolean interrupted = Thread.interrupted();
            try {
                process.destroy();
                while (process.isAlive()) {
                    final long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        System.err.println("Application drain deadline expired; forcing termination.");
                        process.destroyForcibly();
                        return;
                    }
                    try {
                        process.waitFor(remaining, TimeUnit.NANOSECONDS);
                    } catch (final InterruptedException exception) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
