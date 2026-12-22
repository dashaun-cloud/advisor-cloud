package cloud.dashaun.advisor.advisorpromote;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import cloud.dashaun.advisor.repository.Attempt;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.DeployApi;
import cloud.dashaun.advisor.repository.DeployApi.Deploy;
import cloud.dashaun.advisor.repository.DeployApi.Outcome;
import cloud.dashaun.advisor.repository.FailedDeploy;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Brings {@code main} back in line with production after a failed deploy. The deploy workflow already rolled the
 * running app back, but {@code main} and the newest release still hold the bad version.
 *
 * <ol>
 * <li>Retry the deploy once, in case the environment caused the failure.
 * <li>Open an issue. While the failure is active, only pull requests that close the issue may merge.
 * <li>Propose a change that restores the files of the previous release. It is tested, merged, and released like
 * any other change, and a healthy deploy ends the hold.
 * </ol>
 */
@Component
class DeployRecovery {

    private static final Logger log = LoggerFactory.getLogger(DeployRecovery.class);
    private static final Duration DEPLOY_START = Duration.ofHours(1);
    private final DeployApi deploys;
    private final PullRequestApi pullRequests;
    private final ForgeApi forge;
    private final GitWorkspace git;
    private final GatekeeperProperties properties;
    private final CloudProperties cloud;

    DeployRecovery(DeployApi deploys, PullRequestApi pullRequests, ForgeApi forge, GitWorkspace git,
            GatekeeperProperties properties, CloudProperties cloud) {
        this.deploys = deploys;
        this.pullRequests = pullRequests;
        this.forge = forge;
        this.git = git;
        this.properties = properties;
        this.cloud = cloud;
    }

    /**
     * Whether the newest release is still on its way to production. Nothing else merges until then, because a failed
     * deploy is only restored automatically while the release is the newest commit.
     */
    boolean deploying(Workspace workspace) {
        var repo = workspace.repository();
        if (repo.forge() != Repository.Forge.GITHUB) {
            return false;
        }
        Deploy deploy = deploys.latest(repo);
        if (deploy == null) {
            return false;
        }
        if (deploy.outcome() == Outcome.RUNNING) {
            return true;
        }
        String tag = forge.latestRelease(repo);
        if (tag == null) {
            return false;
        }
        // A failed release build never starts a deploy, so the wait ends.
        Instant published = deploys.publishedAt(repo, tag);
        return deploy.createdAt().isBefore(published) && published.plus(DEPLOY_START).isAfter(Instant.now());
    }

    void check(Workspace workspace) {
        var repo = workspace.repository();
        if (!properties.enabled() || !cloud.merge() || repo.forge() != Repository.Forge.GITHUB) {
            return;
        }
        Deploy deploy = deploys.latest(repo);
        if (deploy == null || deploy.outcome() == Outcome.RUNNING) {
            return;
        }
        var known = FailedDeploy.read(workspace);
        if (deploy.outcome() == Outcome.HEALTHY) {
            if (known != null && known.active()) {
                recovered(workspace, known);
            }
            return;
        }
        if (known != null && known.run() == deploy.id() && (known.issue() != null || !known.active())) {
            return;
        }

        // GitHub can still report the first attempt right after a retry was requested.
        String run = String.valueOf(deploy.id());
        if (deploy.attempt() == 1 && Attempt.recent(workspace, "deploy-retry", run, cloud.retryAfter())) {
            return;
        }
        String tag = forge.latestRelease(repo);
        if (deploy.attempt() == 1 && (known == null || known.run() != deploy.id())) {
            boolean retried = deploys.retry(repo, deploy);
            log.info("Deploy of {} {} failed. Retry {}", repo.slug(), tag, retried ? "requested" : "declined");
            if (retried) {
                Attempt.save(workspace, "deploy-retry", run);
                // Keep the issue of a failure that never recovered, so a second one does not restore again.
                if (known == null || !known.active()) {
                    new FailedDeploy(deploy.id(), tag, null, true).save(workspace);
                }
                return;
            }
        }
        if (known != null && known.active() && known.issue() != null) {
            forge.comment(repo, known.issue(), null, "@" + properties.reviewer() + " The deploy of " + tag
                    + " failed too: " + deploys.url(repo, deploy.id()) + ". Advisor Promote does not restore another "
                    + "release on its own, because the cause is probably outside the code.");
            new FailedDeploy(deploy.id(), tag, known.issue(), true).save(workspace);
            return;
        }
        open(workspace, deploy, tag);
    }

    private void open(Workspace workspace, Deploy deploy, String tag) {
        var repo = workspace.repository();
        git.fetch(workspace);
        Restore restore = plan(workspace, deploy, tag);
        int issue = pullRequests.openIssue(repo, "Deploy of " + tag + " failed", """
                The deploy of %s failed twice: %s

                The deploy workflow keeps or restores the previous version, so the running app should be unchanged.

                - **Merges:** on hold. Only a pull request that says `Fixes #<this issue>` can merge until a deploy succeeds.
                - **Upgrades:** Advisor Cloud proposes none for this repository until this issue is closed.
                - **Code:** %s

                To finish: find the cause, fix it in a pull request, and close this issue.
                """.formatted(tag, deploys.url(repo, deploy.id()), restore.explanation()),
                List.of(properties.escalationLabel()));
        new FailedDeploy(deploy.id(), tag, issue, true).save(workspace);
        if (restore.source() == null) {
            return;
        }
        String head = git.restore(workspace, restore.source(), restore.main(),
                "Restore " + restore.tag() + " after the failed deploy of " + tag);
        String branch = "advisor-cloud/restore-" + head;
        git.pushProposal(workspace, branch, head);
        StateFiles.write(TrackedChange.restoreFile(workspace),
                new TrackedChange(branch, head, repo.defaultBranch(), restore.main(), true));
        forge.propose(repo, branch, "Restore " + restore.tag() + " after a failed deploy", "The deploy of " + tag
                + " failed (#" + issue + "). This change has exactly the files of " + restore.tag()
                + ". Advisor Verify tests it and Advisor Promote merges and releases it.");
    }

    /** @param source the commit to take the files from, null when an automatic restore is not safe */
    private record Restore(String source, String main, String tag, String explanation) {
    }

    private Restore plan(Workspace workspace, Deploy deploy, String tag) {
        var repo = workspace.repository();
        String main = git.branch(workspace, repo.defaultBranch());
        String released = tag == null ? null : git.tagCommit(workspace, tag);
        if (released == null || !released.equals(main)) {
            return manual(main, "`" + repo.defaultBranch() + "` has commits after " + tag
                    + ", so it is not restored automatically. The next release may already contain the fix.");
        }
        if (!deploy.release() || deploy.createdAt().isBefore(deploys.publishedAt(repo, tag))) {
            return manual(main, "The failed run did not come from the newest release, so nothing is restored.");
        }
        if (!deploys.reachedPlatform(repo, deploy)) {
            return manual(main, "A check before the deploy stopped the release (provenance, Dependency-Track, or the "
                    + "connection). Nothing is restored, because the app was never replaced.");
        }
        String previous = git.previousTag(workspace, released);
        if (previous == null) {
            return manual(main, "There is no earlier release to restore.");
        }
        String source = git.tagCommit(workspace, previous);
        if (git.changedFiles(workspace, source, main).stream()
                .anyMatch(path -> path.contains("db/migration/") || path.contains("db/changelog/"))) {
            return manual(main, tag + " changes the database schema. The files of " + previous
                    + " may not work with the new schema, so nothing is restored. Fix forward instead.");
        }
        return new Restore(source, main, previous, "A pull request that restores " + previous + " follows. It is "
                + "tested, merged, and released automatically.");
    }

    private static Restore manual(String main, String explanation) {
        return new Restore(null, main, null, explanation);
    }

    private void recovered(Workspace workspace, FailedDeploy known) {
        new FailedDeploy(known.run(), known.tag(), known.issue(), false).save(workspace);
        if (known.issue() != null && pullRequests.issueOpen(workspace.repository(), known.issue())) {
            forge.comment(workspace.repository(), known.issue(), null, "A newer deploy succeeded, so merges continue. "
                    + "Close this issue when the cause of the failure of " + known.tag()
                    + " is fixed. Until then Advisor Cloud proposes no upgrades here.");
        }
    }

}
