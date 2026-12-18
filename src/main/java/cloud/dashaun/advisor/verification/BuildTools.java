package cloud.dashaun.advisor.verification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Commands;
import org.springframework.stereotype.Component;

@Component
public class BuildTools {

    private final CloudProperties properties;
    private final Commands commands;

    BuildTools(CloudProperties properties, Commands commands) {
        this.properties = properties;
        this.commands = commands;
    }

    public static boolean maven(Path dir) {
        return Files.isRegularFile(dir.resolve("pom.xml"));
    }

    public static boolean gradle(Path dir) {
        return Files.isRegularFile(dir.resolve("build.gradle")) || Files.isRegularFile(dir.resolve("build.gradle.kts"));
    }

    public Commands.Result maven(Path root, Map<String, String> environment, String... args) {
        String executable = Files.isRegularFile(root.resolve("mvnw")) ? "./mvnw" : "mvn";
        return maven(root, executable, environment, args);
    }

    public Commands.Result systemMaven(Path root, Map<String, String> environment, String... args) {
        return maven(root, "mvn", environment, args);
    }

    private Commands.Result maven(Path root, String executable, Map<String, String> environment, String... args) {
        var home = properties.mavenHome();
        var command = new ArrayList<>(List.of(executable, "-B", "-ntp",
                "-Dmaven.repo.local=" + home.resolve("repository"),
                "-Daether.syncContext.named.factory=file-lock", "-Daether.syncContext.named.nameMapper=file-gav"));
        if (Files.isRegularFile(home.resolve("settings.xml"))) {
            command.addAll(List.of("-s", home.resolve("settings.xml").toString()));
        }
        command.addAll(List.of(args));
        return run(root, environment, command);
    }

    public Commands.Result gradle(Path root, Map<String, String> environment, String... args) {
        var command = new ArrayList<>(List.of("./gradlew", "--no-daemon", "--console=plain"));
        command.addAll(List.of(args));
        return run(root, environment, command);
    }

    public Commands.Result run(Path root, Map<String, String> environment, List<String> args) {
        try {
            Files.createDirectories(properties.mavenHome().resolve("repository"));
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        var env = new java.util.HashMap<>(environment);
        env.put("GRADLE_USER_HOME", properties.data().resolve("gradle").toString());
        return commands.run(root, env, Duration.ofMinutes(25), args);
    }

}
