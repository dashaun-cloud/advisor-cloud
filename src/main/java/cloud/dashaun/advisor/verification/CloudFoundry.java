package cloud.dashaun.advisor.verification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.StateFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

@Component
class CloudFoundry {

    private static final Logger log = LoggerFactory.getLogger(CloudFoundry.class);
    private static final Pattern EXIT = Pattern.compile("\\[APP/PROC/WEB/\\d+] OUT Exit status (\\d+)");
    private static final Duration SETTLE = Duration.ofSeconds(15);
    private final CloudProperties properties;
    private final Commands commands;

    CloudFoundry(CloudProperties properties, Commands commands) {
        this.properties = properties;
        this.commands = commands;
    }

    /** @param services whether the space can contain service instances. Older state files do not have it. */
    record Space(String name, String org, String api, Boolean services) {
    }

    record Service(String offering, String plan, String name) {
    }

    Deployment open(Workspace workspace) {
        cleanup(workspace);
        Path state = workspace.state().resolve("cf-space.json");
        Path home = seed(workspace);
        Space space = new Space("advisor-" + UUID.randomUUID(), properties.cfOrg(), properties.cfApi(), false);
        var deployment = new Deployment(space, state, home);
        StateFiles.write(state, space);
        try {
            deployment.run("create-space", space.name(), "-o", space.org());
            deployment.run("target", "-o", space.org(), "-s", space.name());
        }
        catch (RuntimeException e) {
            try {
                deployment.close();
            }
            catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        return deployment;
    }

    void cleanup(Workspace workspace) {
        Path state = workspace.state().resolve("cf-space.json");
        Space previous = StateFiles.read(state, Space.class);
        if (previous == null) {
            return;
        }
        if (!previous.api().equals(properties.cfApi()) || !previous.org().equals(properties.cfOrg())
                || !previous.name().matches("advisor-[a-f0-9-]{36}")) {
            throw new IllegalStateException("Pending space does not match the managed Cloud Foundry target");
        }
        new Deployment(previous, state, seed(workspace)).close();
    }

    private Path seed(Workspace workspace) {
        if (properties.cfOrg().isBlank() || properties.cfApi().isBlank()) {
            throw new IllegalStateException("Configure the Cloud Foundry API and verification org");
        }
        Path home = workspace.state().resolve("cf-home");
        if (properties.cfLogin()) {
            login(home);
            return home;
        }
        Path config = home.resolve(".cf/config.json");
        try {
            var target = new JsonMapper().readTree(Files.readString(properties.cfConfig())).path("Target").asString();
            if (!normalize(target).equals(normalize(properties.cfApi()))) {
                throw new IllegalStateException("Cloud Foundry credentials target a different API");
            }
            Files.createDirectories(config.getParent());
            Files.copy(properties.cfConfig(), config, StandardCopyOption.REPLACE_EXISTING);
        }
        catch (IOException e) {
            throw new UncheckedIOException("Could not seed private Cloud Foundry CLI state", e);
        }
        return home;
    }

    // Log in again for each space: refresh tokens in a copied CLI config expire.
    private void login(Path home) {
        if (properties.cfPassword() == null || properties.cfPassword().isBlank()) {
            throw new IllegalStateException("Configure the Cloud Foundry password");
        }
        try {
            Files.deleteIfExists(home.resolve(".cf/config.json"));
            Files.createDirectories(home);
        }
        catch (IOException e) {
            throw new UncheckedIOException("Could not reset private Cloud Foundry CLI state", e);
        }
        var api = new ArrayList<>(List.of("cf", "api", properties.cfApi()));
        if (properties.cfSkipSslValidation()) {
            api.add("--skip-ssl-validation");
        }
        var env = Map.of("CF_HOME", home.toString(), "CF_COLOR", "false");
        commands.run(home, env, Duration.ofMinutes(2), api).require("cf api");
        // The password stays out of the command line.
        var auth = new HashMap<>(env);
        auth.put("CF_USERNAME", properties.cfUsername());
        auth.put("CF_PASSWORD", properties.cfPassword());
        commands.run(home, auth, Duration.ofMinutes(2), List.of("cf", "auth")).require("cf auth");
    }

    static String reason(String logs) {
        if (logs.contains("APPLICATION FAILED TO START") || logs.contains("Application run failed")) {
            return "the application failed to start";
        }
        if (logs.contains("OutOfMemoryError")) {
            return "the application ran out of memory";
        }
        var exit = EXIT.matcher(logs);
        return exit.find() ? "the application exited with status " + exit.group(1)
                : "the application was not healthy within 180 seconds";
    }

    private static String normalize(String url) {
        return url.strip().replaceAll("/+$", "");
    }

    class Deployment implements AutoCloseable {

        private Space space;
        private final Path state;
        private final Path home;

        Deployment(Space space, Path state, Path home) {
            this.space = space;
            this.state = state;
            this.home = home;
        }

        /**
         * Starts the app and returns its URL, or null for an app without an HTTP server.
         */
        URI push(Path artifact, Path manifest, String javaVersion, boolean web, List<Service> services) {
            if (!services.isEmpty()) {
                space = new Space(space.name(), space.org(), space.api(), true);
                StateFiles.write(state, space);
            }
            for (var service : services) {
                run("create-service", service.offering(), service.plan(), service.name(), "--wait");
            }
            var push = new ArrayList<>(List.of("push", "verify", "--no-start", "-t", "180"));
            push.addAll(web ? List.of("--random-route") : List.of("--no-route", "-u", "process"));
            if (artifact != null) {
                push.addAll(List.of("-p", artifact.toAbsolutePath().toString()));
            }
            if (manifest != null) {
                push.addAll(List.of("-f", manifest.toAbsolutePath().toString()));
            }
            run(push.toArray(String[]::new));
            for (var service : services) {
                run("bind-service", "verify", service.name(), "--wait");
            }
            if (!javaVersion.isBlank()) {
                run("set-env", "verify", "JBP_CONFIG_OPEN_JDK_JRE", "{ jre: { version: " + javaVersion + ".+ } }");
                run("set-env", "verify", "BP_JVM_VERSION", javaVersion);
            }
            // A test copy must not join the production Eureka registry. The network policy drops its
            // connections there anyway, and each attempt blocks startup for about two minutes.
            run("set-env", "verify", "EUREKA_CLIENT_REGISTERWITHEUREKA", "false");
            run("set-env", "verify", "EUREKA_CLIENT_FETCHREGISTRY", "false");
            start();
            String app = run("app", "verify", "--guid").strip();
            if (!app.matches("[0-9a-fA-F-]{36}")) {
                throw new IllegalStateException("Cloud Foundry did not return the verification app GUID");
            }
            if (!web) {
                requireStable(app);
                return null;
            }
            var routes = new JsonMapper().readTree(run("curl", "-f", "/v3/apps/" + app + "/routes")).path("resources");
            if (routes.size() != 1) {
                throw new IllegalStateException("Expected a single temporary Cloud Foundry route");
            }
            return URI.create("https://" + routes.get(0).path("url").asString());
        }

        private void start() {
            var result = cf("start", "verify");
            if (result.passed()) {
                return;
            }
            // The log stays in the service state directory. Reports only get the reason.
            String output = cf("logs", "verify", "--recent").output();
            Path file = state.resolveSibling("cf-failure.log");
            try {
                Files.writeString(file, result.output() + "\n" + output);
            }
            catch (IOException e) {
                log.warn("Could not keep the Cloud Foundry log: {}", e.getMessage());
            }
            log.warn("cf start failed in {}. Log: {}", space.name(), file);
            throw new IllegalStateException("cf start failed: " + reason(output));
        }

        /** An app without a port has no health check, so make sure it keeps running. */
        private void requireStable(String app) {
            try {
                Thread.sleep(SETTLE);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Stability check interrupted", e);
            }
            var instances = new JsonMapper().readTree(run("curl", "-f", "/v3/apps/" + app + "/processes/web/stats"))
                    .path("resources");
            boolean stable = !instances.isEmpty();
            for (var instance : instances) {
                stable &= "RUNNING".equals(instance.path("state").asString(""))
                        && instance.path("uptime").asInt(0) >= SETTLE.toSeconds() - 5;
            }
            if (!stable) {
                throw new IllegalStateException("The app does not keep running");
            }
        }

        /** Deleting a space fails while a broker still removes an instance, so that has to happen first. */
        private void deleteServices() {
            if (!cf("target", "-o", space.org(), "-s", space.name()).passed()) {
                return; // The space is already gone, or deleting it reports the problem.
            }
            run("delete", "verify", "-f");
            String guid = run("space", space.name(), "--guid").strip();
            if (!guid.matches("[0-9a-fA-F-]{36}")) {
                throw new IllegalStateException("Cloud Foundry did not return the verification space GUID");
            }
            for (var service : new JsonMapper().readTree(run("curl", "-f", "/v3/service_instances?space_guids=" + guid))
                    .path("resources")) {
                run("delete-service", service.path("name").asString(), "-f", "--wait");
            }
        }

        private String run(String... args) {
            return cf(args).require("cf " + args[0]);
        }

        private Commands.Result cf(String... args) {
            var command = new ArrayList<>(List.of("cf"));
            command.addAll(List.of(args));
            return commands.run(home, Map.of("CF_HOME", home.toString(), "CF_COLOR", "false"),
                    Duration.ofMinutes(12), command);
        }

        @Override
        public void close() {
            if (Boolean.TRUE.equals(space.services())) {
                deleteServices();
            }
            run("delete-space", space.name(), "-o", space.org(), "-f");
            try {
                Files.deleteIfExists(state);
            }
            catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

    }

}
