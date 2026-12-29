package cloud.dashaun.advisor.advisorpromote;

import java.nio.file.Path;
import java.util.List;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.verification.Verdict;
import cloud.dashaun.advisor.verification.Verification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdvisorPromoteTest {

    @TempDir
    Path temp;

    private final Fleet fleet = mock(Fleet.class);
    private final ForgeApi forge = mock(ForgeApi.class);
    private final GitWorkspace git = mock(GitWorkspace.class);
    private final Verification verification = mock(Verification.class);
    private final CloudProperties properties = mock(CloudProperties.class);
    private final PrGatekeeper gatekeeper = mock(PrGatekeeper.class);
    private final DeployRecovery recovery = mock(DeployRecovery.class);
    private final AdvisorPromote advisorPromote = new AdvisorPromote(fleet, forge, git, verification, properties, gatekeeper,
            recovery);
    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");

    private Workspace workspace;

    @BeforeEach
    void setup() {
        workspace = new Workspace(repository, temp.resolve("checkout"), temp);
        doAnswer(call -> {
            call.<java.util.function.Consumer<Workspace>>getArgument(2).accept(workspace);
            return null;
        }).when(fleet).forEach(eq("advisor-promote"), any(), any());
        when(properties.release()).thenReturn(true);
        when(verification.run(eq(workspace), any(), eq(true))).thenReturn(new Verdict(List.of(
                new Verdict.Stage("Deploy", "passed", ""), new Verdict.Stage("Smoke", "passed", ""))));
    }

    @Test
    void testsAFailedMainAgainOnlyAfterThePauseOrANewCommit() {
        when(properties.retryAfter()).thenReturn(java.time.Duration.ofHours(1));
        when(git.branch(workspace, "main")).thenReturn("candidate");
        when(verification.run(eq(workspace), any(), eq(true))).thenReturn(new Verdict(List.of(new Verdict.Stage("Smoke", "failed", ""))));
        advisorPromote.run();
        advisorPromote.run();
        verify(verification, org.mockito.Mockito.times(1)).run(workspace, "candidate", true);

        when(git.branch(workspace, "main")).thenReturn("fixed");
        advisorPromote.run();
        verify(verification).run(workspace, "fixed", true);
    }

    @Test
    void mergesAndReleasesNothingWhileTheNewestReleaseIsDeployed() {
        when(git.branch(workspace, "main")).thenReturn("candidate");
        when(recovery.deploying(workspace)).thenReturn(true);
        advisorPromote.run();
        verify(gatekeeper, never()).review(any());
        verify(git, never()).pushTag(any(), any(), any());
    }

    @Test
    void publishesTheCommitThatPassed() {
        when(git.branch(workspace, "main")).thenReturn("candidate");
        advisorPromote.run();
        verify(git).pushTag(workspace, "v0.1.0", "candidate");
        verify(forge).release(repository, "v0.1.0", "candidate");
    }

    @Test
    void leavesMainUntaggedWhenItMovesDuringVerification() {
        when(git.branch(workspace, "main")).thenReturn("candidate", "new-head");
        advisorPromote.run();
        verify(git, never()).pushTag(any(), any(), any());
    }

    @Test
    void leavesMainUntaggedWhenVerificationFails() {
        when(git.branch(workspace, "main")).thenReturn("candidate");
        when(verification.run(eq(workspace), any(), eq(true))).thenReturn(new Verdict(List.of(new Verdict.Stage("Smoke", "failed", ""))));
        advisorPromote.run();
        verify(git, never()).pushTag(any(), any(), any());
    }

    @Test
    void releasesWhenTheGatekeeperFails() {
        when(git.branch(workspace, "main")).thenReturn("candidate");
        doThrow(new IllegalStateException("GitHub is down")).when(gatekeeper).review(workspace);
        advisorPromote.run();
        verify(git).pushTag(workspace, "v0.1.0", "candidate");
    }

    @Test
    void mergesNothingWhenTheDeployStateIsUnknown() {
        doThrow(new IllegalStateException("GitHub is down")).when(recovery).check(workspace);
        advisorPromote.run();
        verify(gatekeeper, never()).review(any());
    }

    @Test
    void advancesTheExistingPatchVersion() {
        assertThat(AdvisorPromote.nextTag("v1.2.3")).isEqualTo("v1.2.4");
        assertThat(AdvisorPromote.nextTag("1.2.3")).isEqualTo("1.2.4");
    }

    @Test
    void skipsReleaseVerificationForRepositoriesWithoutABuild() {
        when(git.branch(workspace, "main")).thenReturn("candidate");
        when(verification.skipsRelease(workspace)).thenReturn(true);
        advisorPromote.run();
        verify(verification, never()).run(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        verify(git, never()).pushTag(any(), any(), any());
    }

}
