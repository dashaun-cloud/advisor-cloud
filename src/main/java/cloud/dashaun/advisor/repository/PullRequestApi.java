package cloud.dashaun.advisor.repository;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static cloud.dashaun.advisor.repository.ForgeApi.encode;
import static cloud.dashaun.advisor.repository.ForgeApi.project;
import static cloud.dashaun.advisor.repository.Repository.Forge.GITHUB;

/**
 * GitHub pull request evidence. Every method reads API data; none runs code from a pull request.
 */
@Component
public class PullRequestApi {

    private static final Set<Integer> NOT_AVAILABLE = Set.of(403, 404, 422);
    private final ForgeApi forge;
    private final JsonMapper json = new JsonMapper();

    PullRequestApi(ForgeApi forge) {
        this.forge = forge;
    }

    public record PullRequest(int number, String title, String body, String author, String branch,
            String headRepository, String head, String base, String baseSha, boolean open, boolean draft,
            List<String> labels) {
    }

    public record ChangedFile(String path, String previousPath, int added, int deleted) {
    }

    public enum CheckState {
        SUCCESS, PENDING, FAILED, CANCELLED, SKIPPED
    }

    public record Check(String name, CheckState state, boolean required) {
    }

    public enum ScanStatus {
        CLEAN, FLAGGED, UNAVAILABLE
    }

    public record Scan(ScanStatus status, String detail) {
    }

    public record Reply(long id, String updated, String body) {
    }

    public List<PullRequest> open(Repository repo) {
        return forge.list(GITHUB, project(repo) + "/pulls?state=open&base=" + encode(repo.defaultBranch())).stream()
                .map(PullRequestApi::pullRequest).toList();
    }

    public PullRequest get(Repository repo, int number) {
        return pullRequest(read(repo, "/pulls/" + number, "Get pull request"));
    }

    public List<ChangedFile> files(Repository repo, int number) {
        return forge.list(GITHUB, project(repo) + "/pulls/" + number + "/files").stream()
                .map(item -> new ChangedFile(item.path("filename").asString(),
                        item.path("previous_filename").asString(null), item.path("additions").asInt(),
                        item.path("deletions").asInt()))
                .toList();
    }

    /** The unified diff, or null when GitHub considers it too large to serve. */
    public String diff(Repository repo, int number) {
        var response = forge.request(GITHUB, "GET", project(repo) + "/pulls/" + number, null,
                "application/vnd.github.diff");
        if (response.code() == 406) {
            return null;
        }
        if (response.code() != 200) {
            throw new IllegalStateException("Get pull request diff returned HTTP " + response.code());
        }
        return response.body();
    }

    /**
     * Checks reported for the head commit. A check that the base branch requires and nobody reported is
     * pending. When the branch requires no checks, every reported check counts as required.
     */
    public List<Check> checks(Repository repo, PullRequest pr) {
        var states = new LinkedHashMap<String, CheckState>();
        for (int page = 1; ; page++) {
            JsonNode runs = read(repo, "/commits/" + pr.head() + "/check-runs?per_page=100&page=" + page, "List checks")
                    .path("check_runs");
            for (JsonNode run : runs) {
                CheckState state = "completed".equals(run.path("status").asString())
                        ? conclusion(run.path("conclusion").asString("")) : CheckState.PENDING;
                states.merge(run.path("name").asString(), state, PullRequestApi::worst);
            }
            if (runs.size() < 100) {
                break;
            }
        }
        for (int page = 1; ; page++) {
            JsonNode statuses = read(repo, "/commits/" + pr.head() + "/status?per_page=100&page=" + page,
                    "List commit statuses").path("statuses");
            for (JsonNode status : statuses) {
                CheckState state = switch (status.path("state").asString()) {
                    case "success" -> CheckState.SUCCESS;
                    case "pending" -> CheckState.PENDING;
                    default -> CheckState.FAILED;
                };
                states.merge(status.path("context").asString(), state, PullRequestApi::worst);
            }
            if (statuses.size() < 100) {
                break;
            }
        }
        Set<String> required = requiredChecks(repo, pr.base());
        required.forEach(name -> states.putIfAbsent(name, CheckState.PENDING));
        return states.entrySet().stream()
                .map(entry -> new Check(entry.getKey(), entry.getValue(),
                        required.isEmpty() || required.contains(entry.getKey())))
                .toList();
    }

    /** The newest result of a check that GitHub Actions itself reported for the commit, or null without one. */
    public CheckState actionsCheck(Repository repo, String commit, String name) {
        CheckState result = null;
        for (JsonNode run : read(repo, "/commits/" + commit + "/check-runs?filter=latest&per_page=100&check_name="
                + encode(name), "Get check").path("check_runs")) {
            if ("github-actions".equals(run.path("app").path("slug").asString(""))) {
                CheckState state = "completed".equals(run.path("status").asString())
                        ? conclusion(run.path("conclusion").asString("")) : CheckState.PENDING;
                result = result == null ? state : worst(result, state);
            }
        }
        return result;
    }

    private Set<String> requiredChecks(Repository repo, String branch) {
        var required = new TreeSet<String>();
        read(repo, "/branches/" + encode(branch), "Get base branch").path("protection").path("required_status_checks")
                .path("contexts").forEach(context -> required.add(context.asString()));
        var rules = forge.request(GITHUB, "GET", project(repo) + "/rules/branches/" + encode(branch) + "?per_page=100",
                null);
        // Private repositories on GitHub Free have no rulesets and answer 403.
        if (!NOT_AVAILABLE.contains(rules.code())) {
            for (JsonNode rule : forge.parse(rules, "List branch rules")) {
                rule.path("parameters").path("required_status_checks")
                        .forEach(check -> required.add(check.path("context").asString()));
            }
        }
        return required;
    }

    /** The commit a branch points to now. A pull request's own base SHA can lag behind it. */
    public String branchHead(Repository repo, String branch) {
        return read(repo, "/branches/" + encode(branch), "Get branch").path("commit").path("sha").asString();
    }

    /** The login that most recently applied the label, or null. */
    public String labeledBy(Repository repo, int number, String label) {
        return forge.list(GITHUB, project(repo) + "/issues/" + number + "/events").stream()
                .filter(event -> "labeled".equals(event.path("event").asString()))
                .filter(event -> label.equals(event.path("label").path("name").asString()))
                .map(event -> event.path("actor").path("login").asString())
                .reduce((first, second) -> second).orElse(null);
    }

    /** Title and body of an issue, or null when it does not exist or is a pull request. */
    public String issue(Repository repo, int number) {
        JsonNode issue = optional(repo, "/issues/" + number);
        return issue == null || issue.has("pull_request") ? null
                : "#" + number + " " + issue.path("title").asString() + "\n\n" + issue.path("body").asString("");
    }

    public boolean issueOpen(Repository repo, int number) {
        JsonNode issue = optional(repo, "/issues/" + number);
        return issue != null && "open".equals(issue.path("state").asString());
    }

    /** Comments that one person wrote on an issue, oldest first. */
    public List<Reply> replies(Repository repo, int number, String author) {
        return forge.list(GITHUB, project(repo) + "/issues/" + number + "/comments").stream()
                .filter(comment -> author.equalsIgnoreCase(comment.path("user").path("login").asString("")))
                .map(comment -> new Reply(comment.path("id").asLong(), comment.path("updated_at").asString(""),
                        comment.path("body").asString("")))
                .toList();
    }

    public void closeIssue(Repository repo, int number) {
        forge.send(repo, "PATCH", "/issues/" + number, Map.of("state", "closed"));
    }

    public int openIssue(Repository repo, String title, String body, List<String> labels) {
        return forge.send(repo, "POST", "/issues", Map.of("title", title, "body", body, "labels", labels))
                .path("number").asInt();
    }

    public void deleteBranch(Repository repo, String branch) {
        var response = forge.request(GITHUB, "DELETE", project(repo) + "/git/refs/heads/" + branch, null);
        if (response.code() != 204 && response.code() != 422) {
            throw new IllegalStateException("Delete merged branch returned HTTP " + response.code());
        }
    }

    /** Text of a file at a commit, or null when it does not exist. */
    public String file(Repository repo, String path, String ref) {
        JsonNode file = optional(repo, "/contents/" + path + "?ref=" + encode(ref));
        return file == null || !file.isObject() ? null
                : new String(Base64.getMimeDecoder().decode(file.path("content").asString("")), StandardCharsets.UTF_8);
    }

    /**
     * Dependency differences with known vulnerabilities, from GitHub's dependency graph. VEX documents come
     * from the base commit, so a pull request cannot dismiss its own findings.
     */
    public Scan dependencies(Repository repo, PullRequest pr) {
        JsonNode changes = optional(repo, "/dependency-graph/compare/" + pr.baseSha() + "..." + pr.head());
        if (changes == null) {
            return new Scan(ScanStatus.UNAVAILABLE, "The dependency graph is not available for this repository");
        }
        Set<String> mitigated = null;
        boolean flagged = false;
        var detail = new ArrayList<String>();
        for (JsonNode change : changes) {
            boolean added = "added".equals(change.path("change_type").asString());
            detail.add((added ? "+ " : "- ") + change.path("name").asString() + " " + change.path("version").asString("")
                    + " (license: " + change.path("license").asString("unknown") + ")");
            if (!added) {
                continue;
            }
            for (JsonNode vulnerability : change.path("vulnerabilities")) {
                String id = vulnerability.path("advisory_ghsa_id").asString();
                String severity = vulnerability.path("severity").asString("").toUpperCase(java.util.Locale.ROOT);
                if (mitigated == null) {
                    mitigated = mitigatedAdvisories(repo, pr.baseSha());
                }
                boolean covered = mitigated.contains(id);
                flagged |= !covered && Set.of("CRITICAL", "HIGH").contains(severity);
                detail.add("  " + severity + " " + id + (covered ? " (mitigated by VEX)" : ""));
            }
        }
        return new Scan(flagged ? ScanStatus.FLAGGED : ScanStatus.CLEAN,
                detail.isEmpty() ? "No dependency changes" : String.join("\n", detail));
    }

    private Set<String> mitigatedAdvisories(Repository repo, String ref) {
        var result = new HashSet<String>();
        JsonNode files = optional(repo, "/contents/vex?ref=" + ref);
        if (files == null) {
            return result;
        }
        for (JsonNode file : files) {
            if (!file.path("name").asString().endsWith(".vex.json")) {
                continue;
            }
            JsonNode vex = json.readTree(file(repo, file.path("path").asString(), ref));
            for (JsonNode statement : vex.path("statements")) {
                if (Set.of("not_affected", "fixed").contains(statement.path("status").asString(""))) {
                    result.add(statement.path("vulnerability").path("name").asString(""));
                    statement.path("vulnerability").path("aliases").forEach(alias -> result.add(alias.asString()));
                }
            }
            for (JsonNode vulnerability : vex.path("vulnerabilities")) {
                if (Set.of("not_affected", "resolved", "false_positive")
                        .contains(vulnerability.path("analysis").path("state").asString(""))) {
                    result.add(vulnerability.path("id").asString(""));
                }
            }
        }
        return result;
    }

    /** Open alerts of the pull request that its target branch does not have. */
    public Scan staticAnalysis(Repository repo, PullRequest pr) {
        String ref = analyzedRef(repo, pr);
        if (ref == null) {
            return new Scan(ScanStatus.UNAVAILABLE, "No code scanning analysis covers this pull request");
        }
        String alerts = project(repo) + "/code-scanning/alerts?state=open&";
        var existing = new HashSet<Integer>();
        forge.list(GITHUB, alerts + "ref=" + encode("refs/heads/" + pr.base()))
                .forEach(alert -> existing.add(alert.path("number").asInt()));
        var detail = new ArrayList<String>();
        boolean flagged = false;
        for (JsonNode alert : forge.list(GITHUB, alerts + ref)) {
            if (existing.contains(alert.path("number").asInt())) {
                continue;
            }
            JsonNode rule = alert.path("rule");
            String severity = rule.path("security_severity_level").asString(rule.path("severity").asString("unknown"));
            flagged |= Set.of("critical", "high", "error").contains(severity);
            detail.add(severity + " " + rule.path("id").asString() + " in "
                    + alert.path("most_recent_instance").path("location").path("path").asString(""));
        }
        return new Scan(flagged ? ScanStatus.FLAGGED : ScanStatus.CLEAN,
                detail.isEmpty() ? "The change adds no code scanning alerts" : String.join("\n", detail));
    }

    /** The default setup of CodeQL analyzes the head of a pull request, and a workflow analyzes the merge commit. */
    private String analyzedRef(Repository repo, PullRequest pr) {
        String pull = "ref=refs/pull/" + pr.number();
        JsonNode head = optional(repo, "/code-scanning/analyses?per_page=100&" + pull + "/head");
        if (head != null) {
            for (JsonNode analysis : head) {
                if (pr.head().equals(analysis.path("commit_sha").asString(""))) {
                    return pull + "/head";
                }
            }
        }
        JsonNode merge = optional(repo, "/code-scanning/analyses?per_page=1&" + pull + "/merge");
        return merge == null || merge.isEmpty() ? null : pull + "/merge";
    }

    private JsonNode read(Repository repo, String path, String operation) {
        return forge.parse(forge.request(GITHUB, "GET", project(repo) + path, null), operation);
    }

    private JsonNode optional(Repository repo, String path) {
        var response = forge.request(GITHUB, "GET", project(repo) + path, null);
        return NOT_AVAILABLE.contains(response.code()) ? null : forge.parse(response, "Forge API GET " + path);
    }

    private static PullRequest pullRequest(JsonNode item) {
        var labels = new TreeSet<String>();
        item.path("labels").forEach(label -> labels.add(label.path("name").asString()));
        JsonNode head = item.path("head");
        return new PullRequest(item.path("number").asInt(), item.path("title").asString(""),
                item.path("body").asString(""), item.path("user").path("login").asString(""),
                head.path("ref").asString(), head.path("repo").path("full_name").asString(""),
                head.path("sha").asString(), item.path("base").path("ref").asString(),
                item.path("base").path("sha").asString(), "open".equals(item.path("state").asString()),
                item.path("draft").asBoolean(false), List.copyOf(labels));
    }

    private static CheckState conclusion(String conclusion) {
        return switch (conclusion) {
            case "success" -> CheckState.SUCCESS;
            case "cancelled" -> CheckState.CANCELLED;
            case "skipped", "neutral" -> CheckState.SKIPPED;
            default -> CheckState.FAILED;
        };
    }

    /** Two apps can report the same check name; keep the result that is furthest from success. */
    private static CheckState worst(CheckState first, CheckState second) {
        return first == CheckState.SUCCESS ? second : first;
    }

}
