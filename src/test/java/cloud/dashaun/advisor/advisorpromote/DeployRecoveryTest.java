package cloud.dashaun.advisor.advisorpromote;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DeployRecoveryTest {

    private static final Instant RELEASED = Instant.parse("2026-12-21T10:00:00Z");

    @TempDir
    Path temp;

    private final DeployApi deploys = mock(DeployApi.class);
    private final PullRequestApi pullRequests = mock(PullRequestApi.class);
    private final ForgeApi forge = mock(ForgeApi.class);
    private final GitWorkspace git = mock(GitWorkspace.class);
    private final GatekeeperProperties properties = mock(GatekeeperProperties.class);
    private final CloudProperties cloud = mock(CloudProperties.class);
    private final DeployRecovery recovery = new DeployRecovery(deploys, pullRequests, forge, git, properties, cloud);
    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");
    private Workspace workspace;

    @BeforeEach
    void setup() {
        workspace = new Workspace(repository, temp.resolve("checkout"), temp);
        when(properties.enabled()).thenReturn(true);
        when(properties.reviewer()).thenReturn("dashaun");
        when(properties.escalationLabel()).thenReturn("needs-human-review");
        when(cloud.merge()).thenReturn(true);
        when(forge.latestRelease(repository)).thenReturn("v0.1.1");
        when(deploys.publishedAt(repository, "v0.1.1")).thenReturn(RELEASED);
        when(deploys.reachedPlatform(any(), any())).thenReturn(true);
        when(git.branch(workspace, "main")).thenReturn("bad");
        when(git.tagCommit(workspace, "v0.1.1")).thenReturn("bad");
        when(git.previousTag(workspace, "bad")).thenReturn("v0.1.0");
        when(git.tagCommit(workspace, "v0.1.0")).thenReturn("good");
        when(git.restore(eq(workspace), eq("good"), eq("bad"), any())).thenReturn("restored");
        when(pullRequests.openIssue(any(), any(), any(), any())).thenReturn(5);
    }

    @Test
    void waitsForARequestedRetryToShowUp() {
        when(cloud.retryAfter()).thenReturn(java.time.Duration.ofHours(1));
        when(deploys.retry(any(), any())).thenReturn(true);
        run(1, 1, Outcome.FAILED);
        run(1, 1, Outcome.FAILED);
        verify(deploys, times(1)).retry(any(), any());
        verifyNothingOpened();

        run(1, 2, Outcome.FAILED);
        verify(pullRequests, times(1)).openIssue(any(), any(), any(), any());
    }

    @Test
    void knowsWhenTheNewestReleaseIsNotDeployedYet() {
        Instant now = Instant.now();
        when(deploys.publishedAt(repository, "v0.1.1")).thenReturn(now.minusSeconds(600));
        assertThat(recovery.deploying(workspace)).as("no deploy workflow").isFalse();
        assertThat(deploying(Outcome.RUNNING, now)).isTrue();
        assertThat(deploying(Outcome.HEALTHY, now.minusSeconds(3600))).as("the release is still being built").isTrue();
        assertThat(deploying(Outcome.HEALTHY, now.minusSeconds(60))).isFalse();
        assertThat(deploying(Outcome.FAILED, now.minusSeconds(60))).isFalse();

        when(deploys.publishedAt(repository, "v0.1.1")).thenReturn(now.minusSeconds(4000));
        assertThat(deploying(Outcome.HEALTHY, now.minusSeconds(9000))).as("the release build failed").isFalse();
    }

    private boolean deploying(Outcome outcome, Instant createdAt) {
        when(deploys.latest(repository)).thenReturn(new Deploy(1, 1, outcome, true, createdAt));
        return recovery.deploying(workspace);
    }

    @Test
    void retriesOnceBeforeDoingAnythingElse() {
        when(deploys.retry(any(), any())).thenReturn(true);
        run(1, 1, Outcome.FAILED);
        assertThat(FailedDeploy.read(workspace)).isEqualTo(new FailedDeploy(1, "v0.1.1", null, true));
        verifyNothingOpened();
    }

    @Test
    void restoresThePreviousReleaseAfterTheRetryFails() {
        new FailedDeploy(1, "v0.1.1", null, true).save(workspace);
        run(1, 2, Outcome.FAILED);
        run(1, 2, Outcome.FAILED);

        verify(pullRequests, times(1)).openIssue(eq(repository), eq("Deploy of v0.1.1 failed"), any(), any());
        verify(git).pushProposal(workspace, "advisor-cloud/restore-restored", "restored");
        assertThat(StateFiles.read(TrackedChange.restoreFile(workspace), TrackedChange.class))
                .isEqualTo(new TrackedChange("advisor-cloud/restore-restored", "restored", "main", "bad", true));
        assertThat(FailedDeploy.read(workspace)).isEqualTo(new FailedDeploy(1, "v0.1.1", 5, true));
    }

    @Test
    void restoresOnlyOnceUntilADeploySucceeds() {
        new FailedDeploy(1, "v0.1.1", 5, true).save(workspace);
        run(2, 2, Outcome.FAILED);
        verify(forge).comment(eq(repository), eq(5), isNull(), contains("@dashaun "));
        verifyNothingOpened();
        assertThat(FailedDeploy.read(workspace)).isEqualTo(new FailedDeploy(2, "v0.1.1", 5, true));
    }

    @Test
    void keepsNewerCommitsOnMain() {
        when(git.branch(workspace, "main")).thenReturn("newer");
        run(1, 2, Outcome.FAILED);
        verifyIssueOnly("has commits after v0.1.1");
    }

    @Test
    void doesNotRestoreAcrossASchemaChange() {
        when(git.changedFiles(workspace, "good", "bad"))
                .thenReturn(List.of("src/main/resources/db/migration/V2__add.sql"));
        run(1, 2, Outcome.FAILED);
        verifyIssueOnly("changes the database schema");
    }

    @Test
    void doesNotRestoreWhenTheReleaseNeverReachedThePlatform() {
        when(deploys.reachedPlatform(any(), any())).thenReturn(false);
        run(1, 2, Outcome.FAILED);
        verifyIssueOnly("A check before the deploy");
    }

    @Test
    void endsTheHoldAfterAHealthyDeploy() {
        new FailedDeploy(1, "v0.1.1", 5, true).save(workspace);
        when(pullRequests.issueOpen(repository, 5)).thenReturn(true);
        run(2, 1, Outcome.HEALTHY);
        run(2, 1, Outcome.HEALTHY);
        assertThat(FailedDeploy.read(workspace).active()).isFalse();
        verify(forge, times(1)).comment(eq(repository), eq(5), isNull(), contains("merges continue"));
    }

    private void run(long id, int attempt, Outcome outcome) {
        when(deploys.latest(repository)).thenReturn(new Deploy(id, attempt, outcome, true, RELEASED.plusSeconds(900)));
        recovery.check(workspace);
    }

    private void verifyNothingOpened() {
        verify(pullRequests, never()).openIssue(any(), any(), any(), any());
        verify(git, never()).pushProposal(any(), any(), any());
    }

    private void verifyIssueOnly(String reason) {
        verify(pullRequests).openIssue(eq(repository), any(), contains(reason), any());
        verify(git, never()).pushProposal(any(), any(), any());
    }

}
