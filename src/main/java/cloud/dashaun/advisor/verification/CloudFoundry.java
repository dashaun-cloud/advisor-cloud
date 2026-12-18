package cloud.dashaun.advisor.verification;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.StateFiles;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

@Component
class CloudFoundry {

    private final CloudProperties properties;
    private final Commands commands;

    CloudFoundry(CloudProperties properties, Commands commands) {
        this.properties = properties;
        this.commands = commands;
    }

    record Space(String name, String org, String api) {
    }

    Deployment open(Workspace workspace) {
        cleanup(workspace);
        Path state = workspace.state().resolve("cf-space.json");
        Path home = seed(workspace);
        Space space = new Space("advisor-" + UUID.randomUUID(), properties.cfOrg(), properties.cfApi());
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

    private static String normalize(String url) {
        return url.strip().replaceAll("/+$", "");
    }

    class Deployment implements AutoCloseable {

        private final Space space;
        private final Path state;
        private final Path home;

        Deployment(Space space, Path state, Path home) {
            this.space = space;
            this.state = state;
            this.home = home;
        }

        URI push(Path artifact, Path manifest, String javaVersion) {
            var push = new ArrayList<>(List.of("push", "verify", "--random-route", "--no-start", "-t", "180"));
            if (artifact != null) {
                push.addAll(List.of("-p", artifact.toAbsolutePath().toString()));
            }
            if (manifest != null) {
                push.addAll(List.of("-f", manifest.toAbsolutePath().toString()));
            }
            run(push.toArray(String[]::new));
            if (!javaVersion.isBlank()) {
                run("set-env", "verify", "JBP_CONFIG_OPEN_JDK_JRE", "{ jre: { version: " + javaVersion + ".+ } }");
                run("set-env", "verify", "BP_JVM_VERSION", javaVersion);
            }
            run("start", "verify");
            String app = run("app", "verify", "--guid").strip();
            if (!app.matches("[0-9a-fA-F-]{36}")) {
                throw new IllegalStateException("Cloud Foundry did not return the verification app GUID");
            }
            var routes = new JsonMapper().readTree(run("curl", "-f", "/v3/apps/" + app + "/routes")).path("resources");
            if (routes.size() != 1) {
                throw new IllegalStateException("Expected a single temporary Cloud Foundry route");
            }
            return URI.create("https://" + routes.get(0).path("url").asString());
        }

        private String run(String... args) {
            var command = new ArrayList<>(List.of("cf"));
            command.addAll(List.of(args));
            return commands.run(home, Map.of("CF_HOME", home.toString(), "CF_COLOR", "false"),
                    Duration.ofMinutes(12), command).require("cf " + args[0]);
        }

        @Override
        public void close() {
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
