package cloud.dashaun.advisor.trafficcop;

import java.nio.file.Path;

import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.trafficcop.PrEvaluationState.FinalDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs the gatekeeper graph once for each state of each open pull request that targets the default branch.
 */
@Component
class PrGatekeeper {

    private static final Logger log = LoggerFactory.getLogger(PrGatekeeper.class);
    private final PullRequestApi pullRequests;
    private final PrGatekeeperGraph graph;
    private final GatekeeperProperties properties;

    PrGatekeeper(PullRequestApi pullRequests, PrGatekeeperGraph graph, GatekeeperProperties properties) {
        this.pullRequests = pullRequests;
        this.graph = graph;
        this.properties = properties;
    }

    /**
     * @param fingerprint head, base, labels, and checks when the evaluation started
     * @param issue the escalation issue, null if there never was one
     */
    record Evaluated(String fingerprint, FinalDecision decision, Integer issue) {
    }

    void review(Workspace workspace) {
        var repo = workspace.repository();
        if (!properties.enabled() || repo.forge() != Repository.Forge.GITHUB) {
            return;
        }
        for (PullRequest pr : pullRequests.open(repo)) {
            // Advisor Verify and Advisor Loop own the changes that Advisor Cloud proposes.
            if (pr.draft() || pr.title().startsWith(ForgeApi.TITLE_PREFIX)) {
                continue;
            }
            try {
                review(workspace, pr);
            }
            catch (RuntimeException e) {
                log.warn("Gatekeeper failed for {}#{}: {}", repo.slug(), pr.number(), e.getMessage());
            }
        }
    }

    private void review(Workspace workspace, PullRequest pr) {
        var repo = workspace.repository();
        Path file = workspace.state().resolve("pr-gate-" + pr.number() + ".json");
        var last = StateFiles.read(file, Evaluated.class);
        String fingerprint = pr.head() + " " + pr.base() + " " + pr.labels() + " " + pullRequests.checks(repo, pr);
        if (last != null && last.fingerprint().equals(fingerprint)) {
            return;
        }
        var result = graph.evaluate(repo, pr.number(), last == null ? null : last.issue());
        log.info("Gatekeeper decided {} for {}#{} at {}", result.finalDecision(), repo.slug(), pr.number(), pr.head());
        StateFiles.write(file, new Evaluated(fingerprint, result.finalDecision(), result.escalationIssue()));
    }

}
