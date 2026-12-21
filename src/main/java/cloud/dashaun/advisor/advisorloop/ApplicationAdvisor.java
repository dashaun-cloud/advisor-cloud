package cloud.dashaun.advisor.advisorloop;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import cloud.dashaun.advisor.verification.BuildTools;
import org.springframework.stereotype.Component;

@Component
class ApplicationAdvisor {

    private static final String GOAL = "com.vmware.tanzu.spring:tanzu-spring-maven-plugin:1.0.2:advisor";
    private static final Set<String> NO_CHANGES = Set.of("no upgrade plans available",
            "no upgrade plans for the provided build configuration", "no patch plans available",
            "no patches available", "no updates available");

    // 10: missing mappings, 50: blocked by dependencies, 60: excluded artifacts. A step may still have been applied.
    private static final Pattern INFORMATIONAL_EXIT = Pattern.compile("app advisor exited with code (10|50|60)\\b");

    private static final String BRIDGE = """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>cloud.dashaun</groupId>
              <artifactId>advisor-gradle-bridge</artifactId>
              <version>1</version>
            </project>
            """;

    private final BuildTools tools;

    ApplicationAdvisor(BuildTools tools) {
        this.tools = tools;
    }

    static boolean supported(Path checkout) {
        return BuildTools.maven(checkout) || BuildTools.gradle(checkout);
    }

    /**
     * Applies the next upgrade step, or the available patches when no step changes the project.
     * @param commit commits pending changes and returns whether the checkout has moved past its base
     */
    void apply(Path checkout, BooleanSupplier commit) {
        command(checkout, "build-config get", output -> false);
        command(checkout, "upgrade-plan apply",
                output -> INFORMATIONAL_EXIT.matcher(output).find() || noChanges(output));
        if (!commit.getAsBoolean()) {
            command(checkout, "patch apply", ApplicationAdvisor::noChanges);
            commit.getAsBoolean();
        }
    }

    private void command(Path checkout, String command, Predicate<String> acceptedFailure) {
        var options = new ArrayList<String>();
        Path bridge = null;
        try {
            if (!BuildTools.maven(checkout)) {
                bridge = Files.createTempFile(checkout, ".advisor-maven-", ".xml");
                Files.writeString(bridge, BRIDGE);
                options.addAll(List.of("-f", bridge.getFileName().toString()));
            }
            options.addAll(List.of(GOAL, "-Dcommand=" + command));
            var env = Map.of("GIT_AUTHOR_NAME", "Advisor Cloud", "GIT_COMMITTER_NAME", "Advisor Cloud",
                    "GIT_AUTHOR_EMAIL", "advisor-cloud@users.noreply.github.com",
                    "GIT_COMMITTER_EMAIL", "advisor-cloud@users.noreply.github.com");
            var result = tools.systemMaven(checkout, env, options.toArray(String[]::new));
            if (!result.passed() && acceptedFailure.test(result.output().toLowerCase(Locale.ROOT))) {
                return;
            }
            result.require("Application Advisor " + command);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        finally {
            // The bridge must be gone before the changes are committed.
            if (bridge != null) {
                try {
                    Files.deleteIfExists(bridge);
                }
                catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
        }
    }

    private static boolean noChanges(String output) {
        return NO_CHANGES.stream().anyMatch(output::contains);
    }

}
