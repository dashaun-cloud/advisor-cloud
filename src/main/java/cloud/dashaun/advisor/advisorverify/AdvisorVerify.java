package cloud.dashaun.advisor.advisorverify;

import java.util.List;

import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Job;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import cloud.dashaun.advisor.verification.Verdict;
import cloud.dashaun.advisor.verification.Verification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "advisor-cloud", name = "enabled", havingValue = "true")
class AdvisorVerify implements Job {

    private final Fleet fleet;
    private final ForgeApi forge;
    private final GitWorkspace git;
    private final Verification verification;

    AdvisorVerify(Fleet fleet, ForgeApi forge, GitWorkspace git, Verification verification) {
        this.fleet = fleet;
        this.forge = forge;
        this.git = git;
        this.verification = verification;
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
        var change = StateFiles.read(TrackedChange.file(workspace), TrackedChange.class);
        if (change == null) {
            return;
        }
        var repo = workspace.repository();
        for (var proposal : forge.proposals(repo, change.branch())) {
            if (!change.matches(proposal)) {
                continue;
            }
            git.fetch(workspace);
            String base = git.branch(workspace, proposal.base());
            if (base == null || !proposal.head().equals(git.branch(workspace, proposal.branch()))) {
                continue;
            }
            var last = VerificationRecord.read(workspace);
            if (last != null && last.matches(proposal.number(), proposal.head(), base) && last.verdict().passed()) {
                continue;
            }

            git.checkout(workspace, proposal.head());
            Verdict result = git.ancestor(workspace, base, proposal.head()) || git.mergeForTest(workspace, base)
                    ? verification.run(workspace, false)
                    : new Verdict(List.of(new Verdict.Stage("Merge candidate", "failed", "The target branch has conflicts")));
            String report = "### Advisor Verify\n\nHead `" + proposal.head() + "` tested against target `"
                    + base + "`.\n\n" + result.markdown();
            Long existing = last != null && last.number() == proposal.number() ? last.commentId() : null;
            long comment = forge.comment(repo, proposal.number(), existing, report);
            forge.status(repo, proposal.head(), result.passed());
            new VerificationRecord(proposal.number(), proposal.head(), base, result, comment).save(workspace);
        }
    }

}
