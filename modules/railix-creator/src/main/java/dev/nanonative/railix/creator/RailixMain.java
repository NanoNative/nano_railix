package dev.nanonative.railix.creator;

import dev.nanonative.railix.creator.tools.RailixCommands;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Starts Railix Creator. Generated project applications are independent executable JARs. */
public final class RailixMain {
    private static final int DEFAULT_PORT = 0;
    private static final String CREATOR_USAGE = "Usage: railix creator [project-file] [port] [--application application.jar]";
    private static final String USAGE = CREATOR_USAGE + "\n" + RailixCommands.USAGE;

    private RailixMain() {
    }

    public static void main(final String[] arguments) {
        final int status = run(arguments);
        if (status != 0) {
            System.exit(status);
        }
    }

    static int run(final String[] arguments) {
        if (arguments.length == 0) {
            return reject(USAGE);
        }
        return switch (arguments[0]) {
            case "creator" -> creator(arguments);
            case "run" -> RailixCommands.run(List.of(arguments).subList(1, arguments.length));
            case "build" -> RailixCommands.build(List.of(arguments).subList(1, arguments.length));
            default -> reject("Unknown Railix command: " + arguments[0] + ".");
        };
    }

    private static int creator(final String[] arguments) {
        final List<String> options = new ArrayList<>(List.of(arguments).subList(1, arguments.length));
        final int applicationIndex = options.indexOf("--application");
        final Path artifact;
        if (applicationIndex >= 0) {
            if (applicationIndex + 1 >= options.size() || options.get(applicationIndex + 1).startsWith("--"))
                return reject(CREATOR_USAGE);
            artifact = Path.of(options.remove(applicationIndex + 1));
            options.remove(applicationIndex);
        } else artifact = null;
        if (options.size() > 2 || options.stream().anyMatch(option -> option.startsWith("--"))) {
            return reject(CREATOR_USAGE);
        }
        try {
            final Path selected = !options.isEmpty()
                    ? Path.of(options.getFirst())
                    : Path.of("railix.project.json");
            final int port = options.size() > 1 ? Integer.parseInt(options.get(1)) : DEFAULT_PORT;
            if (port < 0 || port > 65_535) return reject("Creator port must be from 0 through 65535.");
            final Path home = Path.of(System.getProperty("user.home"), ".railix");
            final ProjectFiles.ApplicationSource source = artifact == null
                    ? new ProjectFiles.ApplicationSource(selected, "")
                    : ProjectFiles.fromApplication(artifact, selected, home);
            final Path project = source.project();
            try (CreatorServer creator = CreatorServer.start(port, project, home, source.revision())) {
                final Thread shutdown = Thread.ofPlatform()
                        .name("railix-creator-shutdown")
                        .unstarted(creator::close);
                Runtime.getRuntime().addShutdownHook(shutdown);
                System.out.println("Railix Creator " + creator.baseUri());
                System.out.println("Project " + project.toAbsolutePath().normalize());
                creator.awaitClose();
                return 0;
            }
        } catch (final NumberFormatException exception) {
            return reject("Creator port must be a number.");
        } catch (final IllegalArgumentException exception) {
            return reject(exception.getMessage());
        } catch (final IOException exception) {
            return reject(exception.getMessage());
        } catch (final InterruptedException exception) {
            Thread.currentThread().interrupt();
            return 130;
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
