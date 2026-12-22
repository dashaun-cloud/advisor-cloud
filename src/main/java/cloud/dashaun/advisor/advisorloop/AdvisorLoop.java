package cloud.dashaun.advisor.advisorloop;

import cloud.dashaun.advisor.repository.Attempt;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.FailedDeploy;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.ForgeApi.Proposal;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Job;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Proposes Application Advisor changes. Advisor Verify tests them and Advisor Promote merges them.
 */
@Component
@ConditionalOnProperty(prefix = "advisor-cloud", name = "enabled", havingValue = "true")
class AdvisorLoop implements Job {

    private static final Logger log = LoggerFactory.getLogger(AdvisorLoop.class);
    private final Fleet fleet;
    private final ForgeApi forge;
    private final PullRequestApi pullRequests;
    private final GitWorkspace git;
    private final ApplicationAdvisor advisor;
    private final CloudProperties properties;

    AdvisorLoop(Fleet fleet, ForgeApi forge, PullRequestApi pullRequests, GitWorkspace git,
            ApplicationAdvisor advisor, CloudProperties properties) {
        this.fleet = fleet;
        this.forge = forge;
        this.pullRequests = pullRequests;
        this.git = git;
        this.advisor = advisor;
        this.properties = properties;
    }

    @Override
    public String name() {
        return "loop";
    }

    @Override
    @Scheduled(cron = "${advisor-cloud.advisor-cron}", zone = "UTC")
    public void run() {
        fleet.forEach("advisor-loop", this::process);
    }

    private void process(Workspace workspace) {
        var repo = workspace.repository();
        git.fetch(workspace);
        String base = git.branch(workspace, repo.defaultBranch());
        if (base == null || deployFailureOpen(workspace)) {
            return;
        }
        var tracked = StateFiles.read(TrackedChange.file(workspace), TrackedChange.class);
        if (tracked != null) {
            var open = forge.proposals(repo, tracked.branch());
            for (var proposal : open) {
                if (!replaceable(workspace, tracked, proposal, base)) {
                    return;
                }
            }
            if (open.isEmpty() && tracked.originalBase().equals(base)) {
                if (!tracked.opened()) {
                    publish(workspace, tracked);
                }
                return;
            }
            for (var proposal : open) {
                forge.comment(repo, proposal.number(), null, "### Advisor Loop\n\n`" + proposal.base()
                        + "` moved to `" + base + "` and this change no longer merges. Closing it. "
                        + "Advisor Cloud proposes the upgrade again from the new commit.");
                forge.close(repo, proposal);
            }
        }

        // New Spring versions also arrive without a commit, so the same commit gets another run later.
        if (Attempt.recent(workspace, "loop", base, properties.retryAfter())) {
            return;
        }
        git.checkout(workspace, base);
        if (!ApplicationAdvisor.supported(workspace.checkout())) {
            return;
        }
        Attempt.save(workspace, "loop", base);
        advisor.apply(workspace.checkout(), () -> {
            git.commitChanges(workspace);
            return !base.equals(git.head(workspace));
        });
        String head = git.head(workspace);
        if (!base.equals(head)) {
            String branch = "advisor-cloud/" + head;
            var change = new TrackedChange(branch, head, repo.defaultBranch(), base, false);
            StateFiles.write(TrackedChange.file(workspace), change);
            publish(workspace, change);
        }
    }

    /** The upgrade may be what broke the deploy, so wait until someone or some agent closes the issue. */
    private boolean deployFailureOpen(Workspace workspace) {
        var failure = FailedDeploy.read(workspace);
        if (failure == null || !failure.active()
                && (failure.issue() == null || !pullRequests.issueOpen(workspace.repository(), failure.issue()))) {
            return false;
        }
        log.info("No proposals for {} while the failed deploy of {} is open", workspace.repository().slug(), failure.tag());
        return true;
    }

    /** Only an untouched change that conflicts with the target is rebuilt. Commits by others are kept. */
    private boolean replaceable(Workspace workspace, TrackedChange tracked, Proposal proposal, String base) {
        return tracked.matches(proposal) && proposal.head().equals(git.branch(workspace, proposal.branch()))
                && !tracked.originalBase().equals(base) && git.conflicts(workspace, base, proposal.head());
    }

    private void publish(Workspace workspace, TrackedChange tracked) {
        git.pushProposal(workspace, tracked.branch(), tracked.head());
        forge.propose(workspace.repository(), tracked.branch());
        StateFiles.write(TrackedChange.file(workspace), new TrackedChange(tracked.branch(), tracked.head(),
                tracked.baseBranch(), tracked.originalBase(), true));
    }

}
