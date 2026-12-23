package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static cloud.dashaun.advisor.repository.Repository.Forge.GITHUB;

@Component
public class ForgeApi {

    public static final String TITLE_PREFIX = "[Advisor Cloud]";
    private static final int CACHED = 1000;
    private static final int CACHED_LENGTH = 1024 * 1024;
    private final CloudProperties properties;
    private final String github;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
    private final JsonMapper json = new JsonMapper();
    // GitHub does not count a request against the rate limit when the answer has not changed.
    private final Map<String, Cached> cache = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > CACHED;
        }
    });

    public record Proposal(int number, String branch, String head, String base) {
    }

    record Response(int code, String body) {
    }

    private record Cached(String etag, String body) {
    }

    @Autowired
    ForgeApi(CloudProperties properties) {
        this(properties, "https://api.github.com");
    }

    ForgeApi(CloudProperties properties, String github) {
        this.properties = properties;
        this.github = github;
    }

    public List<Repository> repositories(Repository.Forge forge, String namespace) {
        boolean github = forge == GITHUB;
        String path = github ? "/orgs/" + encode(namespace) + "/repos?type=all"
                : "/groups/" + encode(namespace) + "/projects?include_subgroups=true&with_shared=false";
        return list(forge, path).stream()
                .filter(item -> !item.path("archived").asBoolean())
                .filter(item -> item.hasNonNull("default_branch"))
                .map(item -> new Repository(forge, item.path(github ? "full_name" : "path_with_namespace").asString(),
                        item.path("default_branch").asString()))
                .filter(repo -> repo.slug().regionMatches(true, 0, namespace + "/", 0, namespace.length() + 1))
                .toList();
    }

    public List<Proposal> proposals(Repository repo, String branch) {
        boolean github = repo.forge() == GITHUB;
        String path = project(repo) + (github ? "/pulls?state=open&head=" + encode(repo.slug().split("/")[0] + ":" + branch)
                : "/merge_requests?state=opened&source_branch=" + encode(branch));
        var proposals = new ArrayList<Proposal>();
        for (JsonNode item : list(repo.forge(), path)) {
            if (!item.path("title").asString().startsWith(TITLE_PREFIX)) {
                continue;
            }
            if (github && repo.slug().equalsIgnoreCase(item.path("head").path("repo").path("full_name").asString())) {
                proposals.add(new Proposal(item.path("number").asInt(), item.path("head").path("ref").asString(),
                        item.path("head").path("sha").asString(), item.path("base").path("ref").asString()));
            }
            if (!github && item.path("source_project_id").asLong(-1) == item.path("target_project_id").asLong(-2)) {
                proposals.add(new Proposal(item.path("iid").asInt(), item.path("source_branch").asString(),
                        item.path("sha").asString(), item.path("target_branch").asString()));
            }
        }
        return proposals;
    }

    public void propose(Repository repo, String branch) {
        propose(repo, branch, "Spring Application Advisor changes",
                "Advisor Verify will build this change, deploy it to an ephemeral Cloud Foundry space, "
                        + "and report the test results here. Advisor Promote merges it when everything passes.");
    }

    public void propose(Repository repo, String branch, String summary, String body) {
        String title = TITLE_PREFIX + " " + summary;
        if (repo.forge() == GITHUB) {
            send(repo, "POST", "/pulls", Map.of("head", branch, "base", repo.defaultBranch(), "title", title, "body", body));
        }
        else {
            send(repo, "POST", "/merge_requests", Map.of("source_branch", branch, "target_branch", repo.defaultBranch(),
                    "title", title, "description", body));
        }
    }

    public void close(Repository repo, Proposal proposal) {
        boolean github = repo.forge() == GITHUB;
        send(repo, github ? "PATCH" : "PUT", (github ? "/pulls/" : "/merge_requests/") + proposal.number(),
                github ? Map.of("state", "closed") : Map.of("state_event", "close"));
    }

    public long comment(Repository repo, int id, Long previousComment, String body) {
        boolean github = repo.forge() == GITHUB;
        String path = github ? "/issues/" + id + "/comments" : "/merge_requests/" + id + "/notes";
        if (previousComment != null) {
            String edit = github ? "/issues/comments/" + previousComment : path + "/" + previousComment;
            Response response = request(repo.forge(), github ? "PATCH" : "PUT", project(repo) + edit, Map.of("body", body));
            if (response.code() != 404) {
                return parse(response, "Update verification comment").path("id").asLong();
            }
        }
        return send(repo, "POST", path, Map.of("body", body)).path("id").asLong();
    }

    public void status(Repository repo, String sha, boolean passed) {
        boolean github = repo.forge() == GITHUB;
        status(repo, sha, passed ? "success" : github ? "failure" : "failed",
                passed ? "Cloud Foundry verification passed" : "Cloud Foundry verification failed");
    }

    /** Withdraws an earlier result while the change is tested again. */
    public void pending(Repository repo, String sha, String base) {
        status(repo, sha, "pending", "Testing against " + base.substring(0, Math.min(12, base.length())));
    }

    private void status(Repository repo, String sha, String state, String description) {
        boolean github = repo.forge() == GITHUB;
        send(repo, "POST", "/statuses/" + sha, Map.of("state", state, github ? "context" : "name",
                "advisor-cloud/verify", "description", description));
    }

    public boolean merge(Repository repo, Proposal proposal) {
        boolean github = repo.forge() == GITHUB;
        String path = (github ? "/pulls/" : "/merge_requests/") + proposal.number() + "/merge";
        var fields = github ? Map.of("sha", proposal.head(), "merge_method", "squash")
                : Map.of("sha", proposal.head(), "squash", true, "should_remove_source_branch", false);
        Response response = request(repo.forge(), "PUT", project(repo) + path, fields);
        if (List.of(403, 405, 409, 422).contains(response.code())) {
            return false;
        }
        JsonNode result = parse(response, "Merge verified change");
        return github ? result.path("merged").asBoolean() : "merged".equals(result.path("state").asString());
    }

    public String latestRelease(Repository repo) {
        boolean github = repo.forge() == GITHUB;
        String path = project(repo) + (github ? "/releases/latest" : "/releases/permalink/latest");
        Response response = request(repo.forge(), "GET", path, null);
        return response.code() == 404 ? null : parse(response, "Get latest release").path("tag_name").asString();
    }

    public void release(Repository repo, String tag, String sha) {
        boolean github = repo.forge() == GITHUB;
        String path = github ? "/releases/tags/" + encode(tag) : "/releases/" + encode(tag);
        Response existing = request(repo.forge(), "GET", project(repo) + path, null);
        if (existing.code() != 404) {
            parse(existing, "Get release by tag");
            return;
        }
        String message = "Cloud Foundry verification passed for " + sha + ".";
        send(repo, "POST", "/releases", github ? Map.of("tag_name", tag, "target_commitish", sha, "name", tag,
                "body", message, "generate_release_notes", true)
                : Map.of("tag_name", tag, "ref", sha, "name", tag, "description", message));
    }

    /** Reads every page of a list. */
    List<JsonNode> list(Repository.Forge forge, String path) {
        var result = new ArrayList<JsonNode>();
        String separator = path.contains("?") ? "&" : "?";
        for (int page = 1; ; page++) {
            JsonNode items = parse(request(forge, "GET", path + separator + "per_page=100&page=" + page, null),
                    "List forge resources");
            if (!items.isArray()) {
                throw new IllegalStateException("Forge returned an invalid list response");
            }
            items.forEach(result::add);
            if (items.size() < 100) {
                return result;
            }
        }
    }

    JsonNode send(Repository repo, String method, String path, Map<String, ?> body) {
        return parse(request(repo.forge(), method, project(repo) + path, body), "Forge API " + method + " " + path);
    }

    Response request(Repository.Forge forge, String method, String path, Map<String, ?> body) {
        return request(forge, method, path, body, "application/json");
    }

    Response request(Repository.Forge forge, String method, String path, Map<String, ?> body, String accept) {
        boolean github = forge == GITHUB;
        String token = github ? properties.githubToken() : properties.gitlabToken();
        if (token.isBlank()) {
            throw new IllegalStateException(forge + " credentials are missing");
        }
        String base = github ? this.github : "https://gitlab.com/api/v4";
        var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(45))
                .header(github ? "Authorization" : "PRIVATE-TOKEN", github ? "Bearer " + token : token)
                .header("Accept", accept).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        boolean cacheable = github && method.equals("GET");
        String key = accept + " " + path;
        Cached known = cacheable ? cache.get(key) : null;
        if (known != null) {
            request.header("If-None-Match", known.etag());
        }
        try {
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (known != null && response.statusCode() == 304) {
                return new Response(200, known.body());
            }
            if (cacheable && response.statusCode() == 200 && response.body().length() <= CACHED_LENGTH) {
                response.headers().firstValue("ETag")
                        .ifPresent(etag -> cache.put(key, new Cached(etag, response.body())));
            }
            return new Response(response.statusCode(), response.body());
        }
        catch (IOException e) {
            throw new IllegalStateException(forge + " API unavailable", e);
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(forge + " API interrupted", e);
        }
    }

    JsonNode parse(Response response, String operation) {
        if (response.code() < 200 || response.code() >= 300) {
            throw new IllegalStateException(operation + " returned HTTP " + response.code());
        }
        return json.readTree(response.body());
    }

    static String project(Repository repo) {
        return repo.forge() == GITHUB ? "/repos/" + repo.slug() : "/projects/" + encode(repo.slug());
    }

    static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

}
