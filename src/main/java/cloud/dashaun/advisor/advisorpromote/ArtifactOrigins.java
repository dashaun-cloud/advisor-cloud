package cloud.dashaun.advisor.advisorpromote;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Finds out where four-part versions come from. Spring Enterprise publishes its patch releases that way, and
 * models take them for versions that do not exist. The build already downloaded them, so Nexus knows them.
 */
@Component
class ArtifactOrigins {

    private static final Logger log = LoggerFactory.getLogger(ArtifactOrigins.class);
    private static final Pattern VERSION = Pattern.compile("(?<![\\w.])\\d+\\.\\d+\\.\\d+\\.\\d+(?![\\w.])");
    private static final int MAX_VERSIONS = 10;
    private static final int MAX_PAGES = 10;
    private final String nexus;
    private final GatekeeperRules rules;
    private final JsonMapper json = new JsonMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    ArtifactOrigins(GatekeeperProperties properties, GatekeeperRules rules) {
        this.nexus = properties.nexusUrl();
        this.rules = rules;
    }

    /** One line for each version and repository. Never fails a review. */
    String describe(String diff) {
        var versions = addedVersions(diff);
        if (versions.isEmpty()) {
            return "No four-part versions added";
        }
        if (nexus == null || nexus.isBlank()) {
            return "UNAVAILABLE: no Nexus configured";
        }
        try {
            var remotes = new HashMap<String, String>();
            for (JsonNode repository : get("/service/rest/v1/repositories")) {
                remotes.put(repository.path("name").asString(), repository.path("attributes").path("proxy")
                        .path("remoteUrl").asString("not a proxy"));
            }
            var result = new StringBuilder();
            for (String version : versions.stream().limit(MAX_VERSIONS).toList()) {
                var artifacts = artifacts(version);
                if (artifacts.isEmpty()) {
                    result.append(version).append(": not found in Nexus\n");
                }
                artifacts.forEach((repository, names) -> result.append(version).append(" from ").append(repository)
                        .append(" (").append(remotes.get(repository)).append("): ").append(String.join(", ", names))
                        .append('\n'));
            }
            return result.toString();
        }
        catch (IOException | RuntimeException e) {
            log.warn("Could not look up versions in Nexus: {}", e.getMessage());
            return "UNAVAILABLE: Nexus did not answer";
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Nexus lookup interrupted", e);
        }
    }

    private TreeSet<String> addedVersions(String diff) {
        var versions = new TreeSet<String>();
        boolean buildFile = false;
        for (String line : diff == null ? new String[0] : diff.split("\n")) {
            if (line.startsWith("diff --git ")) {
                buildFile = rules.buildFile(line.substring(line.lastIndexOf(" b/") + 3));
            }
            else if (buildFile && line.startsWith("+")) {
                VERSION.matcher(line).results().forEach(match -> versions.add(match.group()));
            }
        }
        return versions;
    }

    private Map<String, TreeSet<String>> artifacts(String version) throws IOException, InterruptedException {
        var result = new TreeMap<String, TreeSet<String>>();
        String next = "";
        for (int page = 0; page < MAX_PAGES && next != null; page++) {
            JsonNode found = get("/service/rest/v1/search?format=maven2&version=" + version
                    + (next.isEmpty() ? "" : "&continuationToken=" + URLEncoder.encode(next, StandardCharsets.UTF_8)));
            for (JsonNode item : found.path("items")) {
                result.computeIfAbsent(item.path("repository").asString(), name -> new TreeSet<>())
                        .add(item.path("group").asString() + ":" + item.path("name").asString());
            }
            next = found.path("continuationToken").asString(null);
        }
        return result;
    }

    private JsonNode get(String path) throws IOException, InterruptedException {
        var response = http.send(HttpRequest.newBuilder(URI.create(nexus + path)).timeout(Duration.ofSeconds(30)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("Nexus returned HTTP " + response.statusCode());
        }
        return json.readTree(response.body());
    }

}
