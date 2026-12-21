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

import cloud.dashaun.advisor.verification.BuildTools;
import org.springframework.stereotype.Component;

@Component
class ApplicationAdvisor {

    private static final String GOAL = "com.vmware.tanzu.spring:tanzu-spring-maven-plugin:1.0.2:advisor";
    private static final Set<String> NO_CHANGES = Set.of("no upgrade plans available",
            "no upgrade plans for the provided build configuration", "no patch plans available",
            "no patches available", "no updates available");

    private final BuildTools tools;

    ApplicationAdvisor(BuildTools tools) {
        this.tools = tools;
    }

    static boolean supported(Path checkout) {
        return BuildTools.maven(checkout) || BuildTools.gradle(checkout);
    }

    void apply(Path checkout) {
        Path bridge = null;
        try {
            if (!BuildTools.maven(checkout)) {
                bridge = Files.createTempFile(checkout, ".advisor-maven-", ".xml");
                Files.writeString(bridge, """
                        <project xmlns="http://maven.apache.org/POM/4.0.0">
                          <modelVersion>4.0.0</modelVersion>
                          <groupId>cloud.dashaun</groupId>
                          <artifactId>advisor-gradle-bridge</artifactId>
                          <version>1</version>
                        </project>
                        """);
            }
            command(checkout, bridge, "build-config get", false);
            command(checkout, bridge, "upgrade-plan apply --squash-all", true);
            command(checkout, bridge, "patch apply", true);
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        finally {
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

    private void command(Path root, Path bridge, String command, boolean allowNoChanges) {
        var options = new ArrayList<String>();
        if (bridge != null) {
            options.addAll(List.of("-f", bridge.getFileName().toString()));
        }
        options.addAll(List.of(GOAL, "-Dcommand=" + command));
        var env = Map.of("GIT_AUTHOR_NAME", "Advisor Cloud", "GIT_COMMITTER_NAME", "Advisor Cloud",
                "GIT_AUTHOR_EMAIL", "advisor-cloud@users.noreply.github.com",
                "GIT_COMMITTER_EMAIL", "advisor-cloud@users.noreply.github.com");
        var result = tools.systemMaven(root, env, options.toArray(String[]::new));
        if (!result.passed() && allowNoChanges) {
            String output = result.output().toLowerCase(Locale.ROOT);
            if (NO_CHANGES.stream().anyMatch(output::contains)) {
                return;
            }
        }
        result.require("Application Advisor " + command);
    }

}
