package dev.nanonative.railix.creator;

import dev.nanonative.railix.core.project.Diagnostic;
import dev.nanonative.railix.creator.RailixApplications.BuildOption;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Parses application command lines and presents results using the CLI exit codes and messages. */
final class RailixCommands {
    private static final String BUILD_USAGE = "       railix build [project-file] [--include-project] [--no-observation]";
    /** Command lines for the launcher's combined usage message. */
    static final String USAGE = "       railix run [arguments...]\n" + BUILD_USAGE;

    private RailixCommands() { }

    /**
     * Builds the optional project file with the supplied flags and prints the JAR path.
     * Returns zero on success or 2 for invalid options, a rejected project or a build failure.
     * @throws java.nio.file.InvalidPathException if the project path cannot be parsed
     */
    static int build(final List<String> arguments) {
        final ArrayList<String> files = new ArrayList<>(arguments);
        final ArrayList<BuildOption> options = new ArrayList<>();
        // Remove each flag once so duplicate and unknown flags both fail the usage check.
        if (files.remove("--include-project")) options.add(BuildOption.INCLUDE_PROJECT);
        if (files.remove("--no-observation")) options.add(BuildOption.DISABLE_OBSERVATION);
        if (files.size() > 1 || (!files.isEmpty() && files.getFirst().startsWith("--")))
            return reject(BUILD_USAGE.strip());
        final Path project = Path.of(files.isEmpty() ? "railix.project.json" : files.getFirst());
        try {
            return switch (RailixApplications.build(project, options.toArray(BuildOption[]::new))) {
                case RailixApplications.Rejected(Diagnostic issue) when missingFile(issue) ->
                        reject("PROJECT_SOURCE_REQUIRED: Select an existing project file: " + issue.path());
                case RailixApplications.Rejected(Diagnostic issue) -> reject(issue);
                case RailixApplications.Built(Path jar) -> {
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
    static int run(final List<String> arguments) {
        try {
            final Path project = Path.of("railix.project.json");
            return switch (RailixApplications.run(project, arguments)) {
                case RailixApplications.Rejected(Diagnostic issue) when missingFile(issue) ->
                        reject("Cannot read project: " + project);
                case RailixApplications.Rejected(Diagnostic issue) when issue.code().equals("PROJECT_EDIT_PENDING") ->
                        reject(issue.code() + ": " + issue.message());
                case RailixApplications.Rejected(Diagnostic issue) -> reject(issue);
                case RailixApplications.Finished(int status) -> status;
            };
        } catch (final IOException exception) {
            return reject(exception.getMessage());
        }
    }

    private static boolean missingFile(final Diagnostic diagnostic) {
        // The compiler uses the same code with an empty path for a blank document.
        return diagnostic.code().equals("PROJECT_SOURCE_REQUIRED") && !diagnostic.path().isEmpty();
    }

    private static int reject(final Diagnostic diagnostic) {
        return reject(diagnostic.code() + " " + diagnostic.path() + " " + diagnostic.message());
    }

    private static int reject(final String message) {
        System.err.println(message);
        return 2;
    }
}
