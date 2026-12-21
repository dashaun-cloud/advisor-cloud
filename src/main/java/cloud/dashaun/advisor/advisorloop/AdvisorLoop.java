package cloud.dashaun.advisor.advisorloop;

import cloud.dashaun.advisor.advisorverify.VerificationRecord;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Job;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;

import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.chatclient.ChatClientAgent;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "advisor-cloud", name = "enabled", havingValue = "true")
class AdvisorLoop implements Job {

    private final Fleet fleet;
    private final ForgeApi forge;
    private final GitWorkspace git;
    private final ApplicationAdvisor advisor;
    private final CloudProperties properties;
    private final Agent<String, String> agent;

    AdvisorLoop(Fleet fleet, ForgeApi forge, GitWorkspace git, ApplicationAdvisor advisor, CloudProperties properties,
            ChatClient.Builder client) {
        this.fleet = fleet;
        this.forge = forge;
        this.git = git;
        this.advisor = advisor;
        this.properties = properties;
        this.agent = ChatClientAgent.of(client.defaultSystem("""
                You review structured Cloud Foundry verification results for a dependency change.
                Answer MERGE only when verification passed. Otherwise answer HOLD.
                Return exactly one of those two words.
                """).build());
    }

    record Decision(int number, String head, String text, long comment) {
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
        if (base == null) {
            return;
        }
        var tracked = StateFiles.read(TrackedChange.file(workspace), TrackedChange.class);
        if (tracked != null) {
            var open = forge.proposals(repo, tracked.branch());
            if (!open.isEmpty()) {
                open.forEach(proposal -> decide(workspace, tracked, proposal, base));
                return;
            }
            if (tracked.originalBase().equals(base)) {
                if (!tracked.opened()) {
                    publish(workspace, tracked);
                }
                return;
            }
        }

        git.checkout(workspace, base);
        if (!ApplicationAdvisor.supported(workspace.checkout())) {
            return;
        }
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

    private void publish(Workspace workspace, TrackedChange tracked) {
        git.pushProposal(workspace, tracked.branch(), tracked.head());
        forge.propose(workspace.repository(), tracked.branch());
        StateFiles.write(TrackedChange.file(workspace), new TrackedChange(tracked.branch(), tracked.head(),
                tracked.baseBranch(), tracked.originalBase(), true));
    }

    private void decide(Workspace workspace, TrackedChange change, ForgeApi.Proposal proposal, String base) {
        var result = VerificationRecord.read(workspace);
        if (!change.matches(proposal) || !proposal.head().equals(git.branch(workspace, proposal.branch()))) {
            explain(workspace, proposal, "The source or target no longer matches the change created by Advisor Cloud.");
            return;
        }
        if (result == null || !result.matches(proposal.number(), proposal.head(), base)) {
            explain(workspace, proposal, "Waiting for verification of the current head and target commits.");
            return;
        }
        if (!result.verdict().passed()) {
            String failed = result.verdict().stages().stream().filter(stage -> stage.outcome().equals("failed"))
                    .map(stage -> stage.name() + ": " + stage.detail()).findFirst().orElse("Verification did not pass.");
            explain(workspace, proposal, "Verification failed. " + failed);
            return;
        }
        if (!properties.merge()) {
            explain(workspace, proposal, "Verification passed. Automatic merging is disabled.");
            return;
        }
        String decision;
        try {
            String stages = result.verdict().stages().stream().map(stage -> stage.outcome())
                    .reduce((first, second) -> first + ", " + second).orElse("");
            decision = agent.result("Verification passed. Stage outcomes: " + stages).output();
        }
        catch (RuntimeException e) {
            explain(workspace, proposal, "Verification passed. The merge agent is unavailable.");
            return;
        }
        if (!"MERGE".equalsIgnoreCase(decision == null ? "" : decision.strip())) {
            explain(workspace, proposal, "Verification passed. The agent did not approve the merge.");
            return;
        }

        git.fetch(workspace);
        if (!base.equals(git.branch(workspace, proposal.base()))) {
            explain(workspace, proposal, "The target moved after verification. Waiting for the new test result.");
        }
        else if (!forge.proposals(workspace.repository(), change.branch()).contains(proposal)) {
            explain(workspace, proposal, "The change request moved after verification. Waiting for the new test result.");
        }
        else if (!forge.merge(workspace.repository(), proposal)) {
            explain(workspace, proposal, "The forge declined the merge. Check branch protection, approvals, and checks.");
        }
    }

    private void explain(Workspace workspace, ForgeApi.Proposal proposal, String text) {
        var state = workspace.state().resolve("merge-decision.json");
        var previous = StateFiles.read(state, Decision.class);
        boolean same = previous != null && previous.number() == proposal.number();
        if (same && previous.head().equals(proposal.head()) && previous.text().equals(text)) {
            return;
        }
        long comment = forge.comment(workspace.repository(), proposal.number(), same ? previous.comment() : null,
                "### Advisor Loop\n\n" + text);
        StateFiles.write(state, new Decision(proposal.number(), proposal.head(), text, comment));
    }

}
