package dev.nanonative.railix.creator.tools;

import dev.nanonative.railix.core.project.CompileResult;
import dev.nanonative.railix.core.project.Diagnostic;
import dev.nanonative.railix.core.project.ProjectCompiler;
import dev.nanonative.railix.core.step.StepCatalog;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Prepares production JARs using the same project files and builder as the editor. */
final class ProductionBuilds {
    private ProductionBuilds() { }

    sealed interface Result {
        record Built(Path jar) implements Result { }
        record Rejected(String message) implements Result { }
    }

    static Result build(final Path project, final boolean includeProject, final boolean observation) throws IOException {
        final var source = ProjectSources.build(project, Path.of(System.getProperty("user.home"), ".railix"), includeProject);
        if (source.result() instanceof CompileResult.Rejected rejected)
            return reject(rejected.diagnostics().getFirst());
        return new Result.Built(ApplicationBuilder.buildProduction(project, source, observation).jar());
    }

    static Result prepareRun(final Path project) throws IOException {
        if (Files.exists(ProjectSources.journal(project)))
            return new Result.Rejected("PROJECT_EDIT_PENDING: Reopen Creator to recover the interrupted edit before running.");
        final var documents = ProjectSources.read(project);
        if (Files.exists(ProjectSources.journal(project)))
            return new Result.Rejected("PROJECT_EDIT_PENDING: Project files are being edited. Retry after the edit completes.");
        if (!documents.diagnostics().isEmpty()) return reject(documents.diagnostics().getFirst());
        final StepCatalog catalog = ProjectSources.catalog(project, Path.of(System.getProperty("user.home"), ".railix"));
        final CompileResult result = ProjectCompiler.compileApplication(documents.source(), catalog);
        if (result instanceof CompileResult.Rejected rejected)
            return reject(documents.locations(rejected.diagnostics()).getFirst());
        return new Result.Built(ApplicationBuilder.buildProduction(project, (CompileResult.Compiled) result).jar());
    }

    private static Result.Rejected reject(final Diagnostic diagnostic) {
        return new Result.Rejected(diagnostic.code() + " " + diagnostic.path() + " " + diagnostic.message());
    }
}
