package cloud.dashaun.advisor.verification;

import java.io.IOException;
import java.io.StringReader;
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

    private static final Pattern SERVICE = Pattern.compile("([a-z0-9][a-z0-9-]*):([a-z0-9][a-z0-9-]*):([a-z0-9][a-z0-9-]{0,49})");
    private final BuildTools tools;
    private final CloudFoundry cf;
    private final JarInspector jars;
    private final ActionsCheck checks;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    Verification(BuildTools tools, CloudFoundry cf, JarInspector jars, ActionsCheck checks) {
        this.tools = tools;
        this.cf = cf;
        this.jars = jars;
        this.checks = checks;
    }

    public void cleanUpInterruptedDeployment(Workspace workspace) {
        cf.cleanup(workspace);
    }

    /**
     * @param commit the pushed commit under test. The checkout can also contain a merge with the target branch.
     */
    public Verdict run(Workspace workspace, String commit, boolean release) {
        return run(workspace, commit, null, release);
    }

    /**
     * @param commit the pushed commit under test. The checkout can also contain a merge with the target branch.
     * @param baseSpec contents of {@code .advisor-cloud.properties} from the target branch, or {@code null} to read
     *            from the checkout. Pass an empty string when the target branch has no config file.
     */
    public Verdict run(Workspace workspace, String commit, String baseSpec, boolean release) {
        var stages = new ArrayList<Stage>();
        Path root = workspace.checkout();
        String running = "Prepare";
        try {
            var spec = baseSpec == null ? spec(root) : parseSpec(baseSpec);
            boolean deploy = !"false".equalsIgnoreCase(spec.getProperty("deploy", "true").strip());
            String check = spec.getProperty("tests-check", "").strip();
            var services = services(spec.getProperty("services", ""));
            if (!check.isEmpty()) {
                running = "Tests";
                checks.require(workspace.repository(), commit, check);
                stages.add(passed("Tests", "GitHub Actions check " + check));
            }
            boolean maven = BuildTools.maven(root);
            boolean gradle = !maven && BuildTools.gradle(root);
            String gradleTasks = gradle ? tools.gradle(root, Map.of(), "tasks", "--all").require("List Gradle tasks") : "";
            running = "Build";
            if (!check.isEmpty() && maven) {
                tools.maven(root, Map.of(), "package", "-DskipTests").require("Maven package");
                stages.add(passed("Build", "Maven package, tests ran in GitHub Actions"));
            }
            else if (maven) {
                tools.maven(root, Map.of(), "package").require("Maven package and unit tests");
                stages.add(passed("Build and unit tests", "Maven package"));
            }
            if (!check.isEmpty() && gradle) {
                tools.gradle(root, Map.of(), "assemble").require("Gradle assemble");
                stages.add(passed("Build", "Gradle assemble, tests ran in GitHub Actions"));
            }
            else if (gradle) {
                tools.gradle(root, Map.of(), "assemble", "test").require("Gradle assemble and unit tests");
                stages.add(passed("Build and unit tests", "Gradle assemble and test"));
            }
            if (release && hasScript(root, "unit")) {
                running = "Unit";
                stages.add(script(root, "unit", Map.of()));
            }

            if (!deploy) {
                running = "Integration";
                suites(root, "integration", maven && (check.isEmpty() || profile(root, "integration")), gradleTasks,
                        Map.of(), stages);
                running = "Smoke";
                suites(root, "smoke", maven, gradleTasks, Map.of(), stages);
                if (release) {
                    running = "End to end";
                    suites(root, "e2e", maven, gradleTasks, Map.of(), stages);
                }
                if (stages.stream().noneMatch(stage -> "passed".equals(stage.outcome()))) {
                    running = "Checks";
                    throw new IllegalStateException(
                            "deploy=false requires tests-check, a build, or a repository test script");
                }
                stages.add(new Stage("Deploy", "skipped", "Disabled by deploy=false"));
                return new Verdict(List.copyOf(stages));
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
                URI url = deployment.push(artifact, manifest, java, web, services);
                stages.add(passed("Deploy", "Cloud Foundry app started"));
                Map<String, String> environment = web
                        ? Map.of("BASE_URL", url.toString(), "ADVISOR_APP_URL", url.toString()) : Map.of();

                running = "Integration";
                // Without a profile, "integration" is Maven's verify, which would repeat the tests of the check.
                suites(root, "integration", maven && (check.isEmpty() || profile(root, "integration")), gradleTasks,
                        environment, stages);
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
        catch (ActionsCheck.NoResult e) {
            throw e;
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

    /** Repositories with {@code deploy=false} and no build have nothing to verify or release. */
    public boolean skipsRelease(Workspace workspace) {
        Path root = workspace.checkout();
        var spec = spec(root);
        return "false".equalsIgnoreCase(spec.getProperty("deploy", "true").strip())
                && !BuildTools.maven(root) && !BuildTools.gradle(root);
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

    private static Properties parseSpec(String content) {
        var settings = new Properties();
        if (content != null && !content.isBlank()) {
            try (var reader = new StringReader(content)) {
                settings.load(reader);
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return settings;
    }

    /** Parses {@code offering:plan:name} entries, separated by commas. */
    static List<CloudFoundry.Service> services(String value) {
        var result = new ArrayList<CloudFoundry.Service>();
        for (String entry : value.split(",")) {
            if (entry.isBlank()) {
                continue;
            }
            var parts = SERVICE.matcher(entry.strip());
            if (!parts.matches() || result.size() == 3) {
                throw new IllegalStateException("Invalid services");
            }
            result.add(new CloudFoundry.Service(parts.group(1), parts.group(2), parts.group(3)));
        }
        return List.copyOf(result);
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
