package cloud.dashaun.advisor.advisorpromote;

import java.math.BigInteger;
import java.nio.file.Path;
import java.time.Duration;
import java.util.regex.Pattern;

import cloud.dashaun.advisor.repository.Attempt;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Job;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.verification.Verification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(prefix = "advisor-cloud", name = "enabled", havingValue = "true")
class AdvisorPromote implements Job {

    private static final Logger log = LoggerFactory.getLogger(AdvisorPromote.class);
    private static final Pattern VERSION = Pattern.compile("v?(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)");
    // Enough for a quick check by another job. A repository that is being tested gets its turn in the next pass.
    private static final Duration PATIENCE = Duration.ofMinutes(1);
    private final Fleet fleet;
    private final ForgeApi forge;
    private final GitWorkspace git;
    private final Verification verification;
    private final CloudProperties properties;
    private final PrGatekeeper gatekeeper;
    private final DeployRecovery recovery;

    AdvisorPromote(Fleet fleet, ForgeApi forge, GitWorkspace git, Verification verification, CloudProperties properties,
            PrGatekeeper gatekeeper, DeployRecovery recovery) {
        this.fleet = fleet;
        this.forge = forge;
        this.git = git;
        this.verification = verification;
        this.properties = properties;
        this.gatekeeper = gatekeeper;
        this.recovery = recovery;
    }

    record Pending(String tag, String sha) {
    }

    @Override
    public String name() {
        return "promote";
    }

    @Override
    @Scheduled(cron = "${advisor-cloud.promote-cron}", zone = "UTC")
    public void run() {
        fleet.forEach("advisor-promote", PATIENCE, this::patrol);
    }

    private void patrol(Workspace workspace) {
        try {
            // Without the deploy state it is not known whether merges are on hold.
            recovery.check(workspace);
            if (recovery.deploying(workspace)) {
                log.info("{} waits for the deploy of its newest release", workspace.repository().slug());
                return;
            }
            gatekeeper.review(workspace);
        }
        catch (RuntimeException e) {
            log.warn("Could not review pull requests of {}: {}", workspace.repository().slug(), e.getMessage());
        }
        inspect(workspace);
    }

    private void inspect(Workspace workspace) {
        git.fetch(workspace);
        String main = git.branch(workspace, "main");
        if (main == null) {
            return;
        }
        Path state = workspace.state().resolve("pending-release.json");
        Pending pending = StateFiles.read(state, Pending.class);
        if (pending != null && (main.equals(pending.sha()) || pending.sha().equals(git.tagCommit(workspace, pending.tag())))) {
            if (properties.release()) {
                publish(workspace, pending, state);
            }
            return;
        }
        if (pending != null) {
            StateFiles.write(state, null);
        }

        String latest = forge.latestRelease(workspace.repository());
        if (latest != null) {
            String released = git.tagCommit(workspace, latest);
            if (released == null || !git.ancestor(workspace, released, main)) {
                throw new IllegalStateException("Latest release tag is missing from main history");
            }
            if (main.equals(released)) {
                return;
            }
        }

        if (Attempt.recent(workspace, "promote", main, properties.retryAfter())) {
            return;
        }
        git.checkout(workspace, main);
        if (verification.skipsRelease(workspace)) {
            return;
        }
        var verdict = verification.run(workspace, main, true);
        StateFiles.write(workspace.state().resolve("promote-verdict.json"), verdict);
        if (!verdict.passed()) {
            Attempt.save(workspace, "promote", main);
            log.warn("Release verification failed for {} at {}", workspace.repository().slug(), main);
            return;
        }
        if (!properties.release()) {
            return;
        }
        git.fetch(workspace);
        if (!main.equals(git.branch(workspace, "main"))
                || !java.util.Objects.equals(latest, forge.latestRelease(workspace.repository()))) {
            return;
        }
        Pending release = new Pending(nextTag(latest), main);
        StateFiles.write(state, release);
        publish(workspace, release, state);
    }

    private void publish(Workspace workspace, Pending release, Path state) {
        String existing = git.tagCommit(workspace, release.tag());
        if (existing == null) {
            git.pushTag(workspace, release.tag(), release.sha());
        }
        else if (!existing.equals(release.sha())) {
            throw new IllegalStateException("Release tag already points to another commit");
        }
        forge.release(workspace.repository(), release.tag(), release.sha());
        StateFiles.write(state, null);
    }

    static String nextTag(String previous) {
        if (previous == null) {
            return "v0.1.0";
        }
        var parts = VERSION.matcher(previous);
        if (!parts.matches()) {
            throw new IllegalStateException("Latest release does not use major.minor.patch versioning");
        }
        var patch = new BigInteger(parts.group(3)).add(BigInteger.ONE);
        return (previous.startsWith("v") ? "v" : "") + parts.group(1) + "." + parts.group(2) + "." + patch;
    }

}
