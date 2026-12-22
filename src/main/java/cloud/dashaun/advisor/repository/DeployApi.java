package cloud.dashaun.advisor.repository;

import java.time.Instant;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

import static cloud.dashaun.advisor.repository.ForgeApi.encode;
import static cloud.dashaun.advisor.repository.ForgeApi.project;
import static cloud.dashaun.advisor.repository.Repository.Forge.GITHUB;

/**
 * Results of the {@code deploy.yml} workflow, which deploys each release and rolls back when it is unhealthy.
 */
@Component
public class DeployApi {

    private final ForgeApi forge;

    DeployApi(ForgeApi forge) {
        this.forge = forge;
    }

    public enum Outcome {
        RUNNING, HEALTHY, FAILED
    }

    /**
     * @param release whether a release started the run, and not a person or an agent
     */
    public record Deploy(long id, int attempt, Outcome outcome, boolean release, Instant createdAt) {
    }

    /** The newest deploy that was not skipped, or null when the repository does not deploy. */
    public Deploy latest(Repository repo) {
        var response = forge.request(GITHUB, "GET", project(repo) + "/actions/workflows/deploy.yml/runs?per_page=20", null);
        if (response.code() == 404) {
            return null;
        }
        for (JsonNode run : forge.parse(response, "List deploys").path("workflow_runs")) {
            String conclusion = run.path("conclusion").asString("");
            if (conclusion.equals("skipped") || conclusion.equals("cancelled")) {
                continue;
            }
            Outcome outcome = !"completed".equals(run.path("status").asString()) ? Outcome.RUNNING
                    : conclusion.equals("success") ? Outcome.HEALTHY : Outcome.FAILED;
            return new Deploy(run.path("id").asLong(), run.path("run_attempt").asInt(1), outcome,
                    "workflow_run".equals(run.path("event").asString()),
                    Instant.parse(run.path("created_at").asString()));
        }
        return null;
    }

    /** Whether the release reached the platform and failed there. Otherwise a check before the deploy stopped it. */
    public boolean reachedPlatform(Repository repo, Deploy deploy) {
        for (JsonNode job : forge.parse(forge.request(GITHUB, "GET", project(repo) + "/actions/runs/" + deploy.id()
                + "/jobs?per_page=100", null), "List deploy jobs").path("jobs")) {
            if (job.path("name").asString().equals("deploy / deploy")
                    && "failure".equals(job.path("conclusion").asString(""))) {
                return true;
            }
        }
        return false;
    }

    public boolean retry(Repository repo, Deploy deploy) {
        int code = forge.request(GITHUB, "POST", project(repo) + "/actions/runs/" + deploy.id() + "/rerun-failed-jobs",
                null).code();
        return code >= 200 && code < 300;
    }

    public Instant publishedAt(Repository repo, String tag) {
        return Instant.parse(forge.parse(forge.request(GITHUB, "GET", project(repo) + "/releases/tags/" + encode(tag),
                null), "Get release").path("published_at").asString());
    }

    public String url(Repository repo, long run) {
        return "https://github.com/" + repo.slug() + "/actions/runs/" + run;
    }

}
