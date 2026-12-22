package cloud.dashaun.advisor.advisorverify;

import java.util.ArrayList;
import java.util.List;

import cloud.dashaun.advisor.repository.Attempt;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.ForgeApi.Proposal;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Job;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import cloud.dashaun.advisor.verification.Verdict;
import cloud.dashaun.advisor.verification.Verification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "advisor-cloud", name = "enabled", havingValue = "true")
class AdvisorVerify implements Job {

    private static final Logger log = LoggerFactory.getLogger(AdvisorVerify.class);
    private final Fleet fleet;
    private final ForgeApi forge;
    private final PullRequestApi pullRequests;
    private final GitWorkspace git;
    private final Verification verification;
    private final CloudProperties properties;

    AdvisorVerify(Fleet fleet, ForgeApi forge, PullRequestApi pullRequests, GitWorkspace git,
            Verification verification, CloudProperties properties) {
        this.fleet = fleet;
        this.forge = forge;
        this.pullRequests = pullRequests;
        this.git = git;
        this.verification = verification;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "verify";
    }

    @Override
    @Scheduled(cron = "${advisor-cloud.verify-cron}", zone = "UTC")
    public void run() {
        fleet.forEach("advisor-verify", this::verify);
    }

    private void verify(Workspace workspace) {
        verification.cleanUpInterruptedDeployment(workspace);
        for (var proposal : candidates(workspace)) {
            try {
                verify(workspace, proposal);
            }
            catch (RuntimeException e) {
                log.warn("Could not verify {}#{}: {}", workspace.repository().slug(), proposal.number(), e.getMessage());
            }
        }
    }

    /**
     * The changes Advisor Cloud pushed itself and, when enabled, other pull requests. Verification runs the
     * build code of a change, so forks never qualify.
     */
    private List<Proposal> candidates(Workspace workspace) {
        var repo = workspace.repository();
        var result = new ArrayList<Proposal>();
        for (var file : List.of(TrackedChange.restoreFile(workspace), TrackedChange.file(workspace))) {
            var change = StateFiles.read(file, TrackedChange.class);
            if (change != null) {
                forge.proposals(repo, change.branch()).stream().filter(change::matches).forEach(result::add);
            }
        }
        if (properties.verifyPullRequests() && repo.forge() == Repository.Forge.GITHUB) {
            pullRequests.open(repo).stream()
                    .filter(pr -> !pr.draft() && repo.slug().equalsIgnoreCase(pr.headRepository()))
                    .map(pr -> new Proposal(pr.number(), pr.branch(), pr.head(), pr.base()))
                    .filter(pr -> !result.contains(pr)).forEach(result::add);
        }
        return result;
    }

    private void verify(Workspace workspace, Proposal proposal) {
        var repo = workspace.repository();
        // Fetch for each change: testing the previous one took minutes.
        git.fetch(workspace);
        String base = git.branch(workspace, proposal.base());
        if (base == null || !proposal.head().equals(git.branch(workspace, proposal.branch()))) {
            return;
        }
        var last = VerificationRecord.read(workspace, proposal.number());
        boolean sameCommits = last != null && last.matches(proposal.number(), proposal.head(), base);
        String attempt = "verify-" + proposal.number();
        String subject = proposal.head() + " " + base;
        if (sameCommits && last.settled() || Attempt.recent(workspace, attempt, subject, properties.retryAfter())) {
            return;
        }

        forge.pending(repo, proposal.head(), base);
        git.checkout(workspace, proposal.head());
        Verdict result = git.ancestor(workspace, base, proposal.head()) || git.mergeForTest(workspace, base)
                ? verification.run(workspace, proposal.head(), false)
                : new Verdict(List.of(new Verdict.Stage("Merge candidate", "failed", "The target branch has conflicts")));
        Attempt.save(workspace, attempt, subject);
        int attempts = sameCommits && last.attempts() != null ? last.attempts() + 1 : 1;
        String report = "### Advisor Verify\n\nHead `" + proposal.head() + "` tested against target `"
                + base + "`.\n\n" + result.markdown();
        if (!result.passed()) {
            report += "\nAttempt " + attempts + " of " + VerificationRecord.MAX_ATTEMPTS
                    + ". A new commit here or on the target branch starts over.\n";
        }
        long comment = forge.comment(repo, proposal.number(), last == null ? null : last.commentId(), report);
        forge.status(repo, proposal.head(), result.passed());
        new VerificationRecord(proposal.number(), proposal.head(), base, result, comment, attempts).save(workspace);
    }

}
