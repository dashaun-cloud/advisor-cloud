package cloud.dashaun.advisor.advisorpromote;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.FinalDecision;
import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.Testing;
import cloud.dashaun.advisor.advisorverify.VerificationRecord;
import cloud.dashaun.advisor.repository.Attempt;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.FailedDeploy;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.ForgeApi.Proposal;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.PullRequestApi.Reply;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs the gatekeeper graph for each open pull request that targets the default branch and passed its tests.
 * At most one merges in a run: it moves the target, so the others have to be tested again.
 */
@Component
class PrGatekeeper {

    private static final Logger log = LoggerFactory.getLogger(PrGatekeeper.class);
    private final PullRequestApi pullRequests;
    private final ForgeApi forge;
    private final PrGatekeeperGraph graph;
    private final GatekeeperRules rules;
    private final GatekeeperProperties properties;
    private final CloudProperties cloud;

    PrGatekeeper(PullRequestApi pullRequests, ForgeApi forge, PrGatekeeperGraph graph, GatekeeperRules rules,
            GatekeeperProperties properties, CloudProperties cloud) {
        this.pullRequests = pullRequests;
        this.forge = forge;
        this.graph = graph;
        this.rules = rules;
        this.properties = properties;
        this.cloud = cloud;
    }

    /**
     * @param fingerprint policy, head, base, labels, and checks when the evaluation started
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
            if (pr.draft()) {
                continue;
            }
            try {
                if (review(workspace, pr)) {
                    return;
                }
            }
            catch (RuntimeException e) {
                log.warn("Gatekeeper failed for {}#{}: {}", repo.slug(), pr.number(), e.getMessage());
            }
        }
    }

    /** Returns whether the pull request was merged. */
    private boolean review(Workspace workspace, PullRequest pr) {
        var repo = workspace.repository();
        if (rules.self(repo)) {
            inform(workspace, pr);
        }
        String base = pullRequests.branchHead(repo, pr.base());
        var tested = VerificationRecord.read(workspace, pr.number());
        if (tested == null || !tested.matches(pr.number(), pr.head(), base)) {
            log.info("{}#{} waits for tests of {} against {}", repo.slug(), pr.number(), pr.head(), base);
            return false;
        }
        // Advisor Verify reported the failure on the pull request.
        if (!tested.verdict().passed()) {
            return false;
        }
        if (pushedByAdvisorCloud(TrackedChange.restoreFile(workspace), repo, pr)) {
            return restore(workspace, pr);
        }
        if (onHold(workspace, pr)) {
            return false;
        }
        var checks = pullRequests.checks(repo, pr);
        if (GatekeeperRules.pending(checks)) {
            log.info("{}#{} waits for its checks", repo.slug(), pr.number());
            return false;
        }

        Path file = workspace.state().resolve("pr-gate-" + pr.number() + ".json");
        var last = StateFiles.read(file, Evaluated.class);
        String change = GatekeeperJudges.policyFingerprint(properties) + " " + pr.head() + " " + pr.base() + " "
                + pr.labels() + " " + checks;
        Integer issue = last == null ? null : last.issue();
        String fingerprint = change + answers(graph.replies(repo, issue));
        // An approval counts only for the base it was tested on, so it is given again.
        if (last != null && last.fingerprint().equals(fingerprint)
                && (last.decision() != FinalDecision.MERGE || !cloud.merge())) {
            return false;
        }
        // When a model could not be reached, the review starts over later.
        String attempt = "gate-" + pr.number();
        String subject = fingerprint + " " + base;
        if (Attempt.recent(workspace, attempt, subject, cloud.retryAfter())) {
            return false;
        }
        Attempt.save(workspace, attempt, subject);
        var testing = new Testing(base, tested.verdict(),
                pushedByAdvisorCloud(TrackedChange.file(workspace), repo, pr));
        var result = graph.evaluate(repo, pr.number(), testing, issue);
        log.info("Gatekeeper decided {} for {}#{} at {}", result.finalDecision(), repo.slug(), pr.number(), pr.head());
        if (result.waiting()) {
            return false;
        }
        // The answers belong to their issue. A new issue has none yet.
        String evaluated = Objects.equals(issue, result.escalationIssue()) ? fingerprint : change;
        StateFiles.write(file, new Evaluated(evaluated, result.finalDecision(), result.escalationIssue()));
        return result.finalDecision() == FinalDecision.MERGE && cloud.merge();
    }

    /** Empty without answers, so results from before this check stay valid. */
    private static String answers(List<Reply> replies) {
        return replies.stream().map(reply -> " " + reply.id() + "@" + reply.updated()).collect(Collectors.joining());
    }

    /** Trust comes from the commit that Advisor Cloud recorded, never from a title, author, or branch name. */
    private static boolean pushedByAdvisorCloud(Path file, Repository repo, PullRequest pr) {
        var change = StateFiles.read(file, TrackedChange.class);
        return change != null && change.matches(proposal(pr)) && repo.slug().equalsIgnoreCase(pr.headRepository());
    }

    /** The files are the ones of the last good release and passed the tests again, so no judge is needed. */
    private boolean restore(Workspace workspace, PullRequest pr) {
        var repo = workspace.repository();
        if (!cloud.merge() || GatekeeperRules.pending(pullRequests.checks(repo, pr))) {
            return false;
        }
        boolean merged = forge.merge(repo, proposal(pr));
        if (!merged) {
            log.warn("GitHub declined to merge the restore {}#{}", repo.slug(), pr.number());
        }
        return merged;
    }

    /** After a failed deploy, only pull requests that close its issue may merge. */
    private static boolean onHold(Workspace workspace, PullRequest pr) {
        var failure = FailedDeploy.read(workspace);
        if (failure == null || !failure.active()) {
            return false;
        }
        if (failure.issue() != null && Pattern.compile("(?i)\\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?):?\\s+#"
                + failure.issue() + "\\b").matcher(pr.body()).find()) {
            return false;
        }
        log.info("{}#{} waits: the deploy of {} failed", workspace.repository().slug(), pr.number(), failure.tag());
        return true;
    }

    private void inform(Workspace workspace, PullRequest pr) {
        Path marker = workspace.state().resolve("pr-informed-" + pr.number() + ".json");
        if (Files.notExists(marker)) {
            long comment = forge.comment(workspace.repository(), pr.number(), null, "@" + properties.reviewer()
                    + " For information: this pull request changes the release pipeline itself. "
                    + "Advisor Promote decides on it without waiting for you.");
            StateFiles.write(marker, comment);
        }
    }

    private static Proposal proposal(PullRequest pr) {
        return new Proposal(pr.number(), pr.branch(), pr.head(), pr.base());
    }

}
