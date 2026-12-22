package cloud.dashaun.advisor.verification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.verification.Verdict.Stage;
import org.springframework.stereotype.Component;

@Component
public class Verification {

    private final BuildTools tools;
    private final CloudFoundry cf;
    private final JarInspector jars;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    Verification(BuildTools tools, CloudFoundry cf, JarInspector jars) {
        this.tools = tools;
        this.cf = cf;
        this.jars = jars;
    }

    public void cleanUpInterruptedDeployment(Workspace workspace) {
        cf.cleanup(workspace);
    }

    public Verdict run(Workspace workspace, boolean release) {
        var stages = new ArrayList<Stage>();
        Path root = workspace.checkout();
        String running = "Prepare";
        try {
            var spec = spec(root);
            boolean maven = BuildTools.maven(root);
            boolean gradle = !maven && BuildTools.gradle(root);
            String gradleTasks = gradle ? tools.gradle(root, Map.of(), "tasks", "--all").require("List Gradle tasks") : "";
            running = "Build";
            if (maven) {
                tools.maven(root, Map.of(), "package").require("Maven package and unit tests");
                stages.add(passed("Build and unit tests", "Maven package"));
            }
            if (gradle) {
                tools.gradle(root, Map.of(), "assemble", "test").require("Gradle assemble and unit tests");
                stages.add(passed("Build and unit tests", "Gradle assemble and test"));
            }
            if (release && hasScript(root, "unit")) {
                running = "Unit";
                stages.add(script(root, "unit", Map.of()));
            }

            running = "Deploy";
            Path manifest = path(root, spec.getProperty("manifest"));
            Path artifact = path(root, spec.getProperty("artifact"));
            if (artifact == null && manifest == null) {
                artifact = findArtifact(root);
            }
            String java = spec.getProperty("java-version", artifact == null ? ""
                    : jars.requiredJavaVersion(artifact).map(String::valueOf).orElse(""));
            if (!java.matches("[0-9]*")) {
                throw new IllegalStateException("Invalid java-version");
            }
            try (var deployment = cf.open(workspace)) {
                boolean web = !"false".equalsIgnoreCase(spec.getProperty("web", "true").strip());
                URI url = deployment.push(artifact, manifest, java, web);
                stages.add(passed("Deploy", "Cloud Foundry app started"));
                Map<String, String> environment = web
                        ? Map.of("BASE_URL", url.toString(), "ADVISOR_APP_URL", url.toString()) : Map.of();

                running = "Integration";
                suites(root, "integration", maven, gradleTasks, environment, stages);
                running = "Smoke";
                if (!suites(root, "smoke", maven, gradleTasks, environment, stages)) {
                    if (web) {
                        health(url, spec.getProperty("health-path", "/actuator/health"));
                    }
                    stages.add(passed("Smoke", web ? "HTTP health probe" : "The process kept running"));
                }
                if (release) {
                    running = "End to end";
                    suites(root, "e2e", maven, gradleTasks, environment, stages);
                }
                running = "Clean up";
            }
        }
        catch (RuntimeException e) {
            stages.add(new Stage(running, "failed", summary(e)));
        }
        return new Verdict(List.copyOf(stages));
    }

    private boolean suites(Path root, String name, boolean maven, String gradleTasks, Map<String, String> env,
            List<Stage> stages) {
        boolean ran = false;
        if (hasScript(root, name)) {
            stages.add(script(root, name, env));
            ran = true;
        }
        if (maven) {
            boolean profile = profile(root, name);
            if (profile || name.equals("integration")) {
                var args = new ArrayList<>(List.of("verify"));
                if (env.containsKey("BASE_URL")) {
                    args.add("-DbaseUrl=" + env.get("BASE_URL"));
                }
                if (profile) {
                    args.add("-P" + name);
                }
                tools.maven(root, env, args.toArray(String[]::new)).require("Maven " + name);
                stages.add(passed(name, profile ? "Maven profile " + name : "Maven verify lifecycle"));
                ran = true;
            }
        }
        String task = name + "Test";
        if (Pattern.compile("(?m)^(?:" + task + "|" + name + ")(?: - |$)").matcher(gradleTasks).find()) {
            String selected = Pattern.compile("(?m)^" + task + "(?: - |$)").matcher(gradleTasks).find() ? task : name;
            var args = new ArrayList<>(List.of(selected));
            if (env.containsKey("BASE_URL")) {
                args.add("-DbaseUrl=" + env.get("BASE_URL"));
            }
            tools.gradle(root, env, args.toArray(String[]::new)).require("Gradle " + selected);
            stages.add(passed(name, "Gradle " + selected));
            ran = true;
        }
        if (!ran && !name.equals("smoke")) {
            stages.add(new Stage(name, "skipped", "No supported suite declared"));
        }
        return ran;
    }

    private Stage script(Path root, String name, Map<String, String> env) {
        tools.run(root, env, List.of("/bin/bash", "ci/" + name + ".sh")).require("ci/" + name + ".sh");
        return passed(name, "Repository test script");
    }

    private static boolean hasScript(Path root, String name) {
        return Files.isRegularFile(root.resolve("ci/" + name + ".sh"));
    }

    private static boolean profile(Path root, String name) {
        try {
            String pom = Files.readString(root.resolve("pom.xml"));
            return Pattern.compile("<profile(?:\\s[^>]*)?>\\s*<id>\\s*" + name + "\\s*</id>").matcher(pom).find();
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Properties spec(Path root) {
        var settings = new Properties();
        Path path = root.resolve(".advisor-cloud.properties");
        if (Files.isRegularFile(path)) {
            try (var reader = Files.newBufferedReader(path)) {
                settings.load(reader);
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return settings;
    }

    private Path findArtifact(Path root) {
        try (var files = Files.find(root, 8, (path, attrs) -> attrs.isRegularFile() && path.toString().endsWith(".jar")
                && (path.getParent().endsWith("target") || path.getParent().endsWith("build/libs")))) {
            var candidates = files.filter(jars::isExecutableBootJar).limit(2).toList();
            if (candidates.size() != 1) {
                throw new IllegalStateException("Expected one executable Spring Boot jar or a configured artifact or manifest");
            }
            return candidates.getFirst();
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path path(Path root, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        Path path = root.resolve(name).normalize();
        try {
            if (!path.startsWith(root) || !Files.exists(path) || !path.toRealPath().startsWith(root.toRealPath())) {
                throw new IllegalStateException("Invalid deployment path");
            }
            return path;
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void health(URI application, String path) {
        if (!path.startsWith("/") || path.startsWith("//")) {
            throw new IllegalStateException("Health path must be an absolute path on the deployed app");
        }
        URI url = application.resolve(path);
        for (int attempt = 0; attempt < 12; attempt++) {
            try {
                var request = HttpRequest.newBuilder(url).GET().timeout(Duration.ofSeconds(10)).build();
                int status = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (status >= 200 && status < 300) {
                    return;
                }
            }
            catch (IOException ignored) {
                // Retry while the temporary route comes up.
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Smoke probe interrupted", e);
            }
            try {
                Thread.sleep(Duration.ofSeconds(5));
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Smoke probe interrupted", e);
            }
        }
        throw new IllegalStateException("Temporary route did not pass the health probe");
    }

    private static Stage passed(String name, String detail) {
        return new Stage(name, "passed", detail);
    }

    private static String summary(RuntimeException e) {
        String message = e.getMessage();
        if (message == null || message.length() > 180 || message.contains("\n") || message.contains("|")) {
            return e.getClass().getSimpleName();
        }
        return message;
    }

}
