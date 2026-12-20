package dev.nanonative.railix.creator.tools;

import dev.nanonative.railix.core.project.RuntimeApplication;
import dev.nanonative.railix.creator.tools.ProductionBuilds.Result;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Handles application commands without starting the editor */
public final class RailixCommands {
    private static final String BUILD_USAGE = "       railix build [project-file] [--include-project] [--no-observation]";
    /** Command lines for the launcher's combined usage message. */
    public static final String USAGE = "       railix run [arguments...]\n" + BUILD_USAGE;

    private RailixCommands() { }

    /**
     * Builds the optional project file with the supplied flags and prints the JAR path.
     * Returns zero on success or 2 for invalid options, a rejected project or a build failure.
     * @throws java.nio.file.InvalidPathException if the project path cannot be parsed
     */
    public static int build(final List<String> arguments) {
        final List<String> files = arguments.stream().filter(argument -> !Set.of("--include-project", "--no-observation").contains(argument)).toList();
        if (files.size() > 1 || files.stream().anyMatch(argument -> argument.startsWith("--"))
                || arguments.stream().filter("--include-project"::equals).count() > 1
                || arguments.stream().filter("--no-observation"::equals).count() > 1)
            return reject(BUILD_USAGE.strip());
        final Path project = Path.of(files.isEmpty() ? "railix.project.json" : files.getFirst()).toAbsolutePath().normalize();
        try {
            if (!Files.isRegularFile(project)) return reject("PROJECT_SOURCE_REQUIRED: Select an existing project file: " + project);
            final boolean includeProject = arguments.contains("--include-project");
            final boolean observation = !arguments.contains("--no-observation");
            return switch (ProductionBuilds.build(project, includeProject, observation)) {
                case Result.Rejected(String message) -> reject(message);
                case Result.Built(Path jar) -> {
                    System.out.println(jar);
                    yield 0;
                }
            };
        } catch (final IOException | IllegalArgumentException exception) {
            return reject(exception.getMessage());
        }
    }

    /**
     * Runs the working directory's application with all arguments unchanged and inherited streams.
     * Returns the child status, 2 on preparation or launch failure, or 130 if interrupted while waiting.
     */
    public static int run(final List<String> arguments) {
        try {
            final Path project = Path.of("railix.project.json");
            final Path absoluteProject = project.toAbsolutePath().normalize();
            if (!Files.isRegularFile(absoluteProject)) return reject("Cannot read project: " + project);
            return switch (ProductionBuilds.prepareRun(absoluteProject)) {
                case Result.Rejected(String message) -> reject(message);
                case Result.Built(Path jar) -> launch(jar, arguments);
            };
        } catch (final IOException exception) {
            return reject(exception.getMessage());
        }
    }

    private static int launch(final Path jar, final List<String> arguments) throws IOException {
        final List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-jar");
        command.add(jar.toString());
        command.addAll(arguments);
        return waitFor(new ProcessBuilder(command).inheritIO().start());
    }

    private static int waitFor(final Process process) {
        final Thread shutdown = Thread.ofPlatform()
                .name("railix-run-shutdown")
                .unstarted(() -> stop(process));
        Runtime.getRuntime().addShutdownHook(shutdown);
        try {
            return process.waitFor();
        } catch (final InterruptedException exception) {
            stop(process);
            Thread.currentThread().interrupt();
            return 130;
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdown);
            } catch (final IllegalStateException ignored) {
                // JVM shutdown owns the child from this point.
            }
        }
    }

    private static void stop(final Process process) {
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

    private static int reject(final String message) {
        return reject(message, 2);
    }

    private static int reject(final String message, final int status) {
        System.err.println(message);
        return status;
    }
}
