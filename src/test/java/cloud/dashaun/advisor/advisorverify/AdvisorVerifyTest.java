package cloud.dashaun.advisor.advisorverify;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.ForgeApi.Proposal;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import cloud.dashaun.advisor.verification.Verdict;
import cloud.dashaun.advisor.verification.Verdict.Stage;
import cloud.dashaun.advisor.verification.Verification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdvisorVerifyTest {

    private static final Verdict PASSED = new Verdict(List.of(new Stage("Deploy", "passed", ""),
            new Stage("Smoke", "passed", "")));
    private static final Verdict FAILED = new Verdict(List.of(new Stage("Deploy", "failed", "")));

    @TempDir
    Path temp;

    private final Fleet fleet = mock(Fleet.class);
    private final ForgeApi forge = mock(ForgeApi.class);
    private final PullRequestApi pullRequests = mock(PullRequestApi.class);
    private final GitWorkspace git = mock(GitWorkspace.class);
    private final Verification verification = mock(Verification.class);
    private final CloudProperties properties = mock(CloudProperties.class);
    private final AdvisorVerify verify = new AdvisorVerify(fleet, forge, pullRequests, git, verification, properties);
    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");
    private Workspace workspace;

    @BeforeEach
    void setup() {
        workspace = new Workspace(repository, temp.resolve("checkout"), temp);
        doAnswer(call -> {
            call.<Consumer<Workspace>>getArgument(1).accept(workspace);
            return null;
        }).when(fleet).forEach(eq("advisor-verify"), any());
        StateFiles.write(TrackedChange.file(workspace), new TrackedChange("upgrade", "head", "main", "base", true));
        when(forge.proposals(repository, "upgrade")).thenReturn(List.of(new Proposal(1, "upgrade", "head", "main")));
        when(git.branch(workspace, "main")).thenReturn("base");
        when(git.branch(workspace, "upgrade")).thenReturn("head");
        when(git.ancestor(any(), any(), any())).thenReturn(true);
        when(verification.run(workspace, "head", false)).thenReturn(PASSED);
    }

    @Test
    void spacesOutTheAttemptsForTheSameCommits() {
        when(properties.retryAfter()).thenReturn(java.time.Duration.ofHours(1));
        when(verification.run(workspace, "head", false)).thenReturn(FAILED);
        verify.run();
        verify.run();
        verify(verification, times(1)).run(workspace, "head", false);

        when(git.branch(workspace, "main")).thenReturn("moved");
        verify.run();
        verify(verification, times(2)).run(workspace, "head", false);
    }

    @Test
    void withdrawsTheResultAndTestsAgainWhenTheTargetMoves() {
        verify.run();
        verify.run();
        verify(verification, times(1)).run(workspace, "head", false);

        when(git.branch(workspace, "main")).thenReturn("moved");
        verify.run();
        var order = inOrder(forge, verification);
        order.verify(forge).pending(repository, "head", "moved");
        order.verify(verification).run(workspace, "head", false);
        order.verify(forge).status(repository, "head", true);
        assertThat(VerificationRecord.read(workspace, 1).matches(1, "head", "moved")).isTrue();
    }

    @Test
    void stopsRepeatingAFailureUntilACommitChanges() {
        when(verification.run(workspace, "head", false)).thenReturn(FAILED);
        for (int i = 0; i < 5; i++) {
            verify.run();
        }
        verify(verification, times(3)).run(workspace, "head", false);

        when(git.branch(workspace, "main")).thenReturn("moved");
        verify.run();
        verify(verification, times(4)).run(workspace, "head", false);
    }

    @Test
    void readsARecordFromBeforeRetriesWereLimited() throws Exception {
        java.nio.file.Files.writeString(temp.resolve("verification.json"),
                "{\"number\":1,\"head\":\"head\",\"base\":\"base\",\"commentId\":9,\"verdict\":{\"stages\":[]}}");
        verify.run();
        verify(forge).comment(eq(repository), eq(1), eq(9L), any());
        verify(verification).run(workspace, "head", false);
    }

    @Test
    void countsNoAttemptWhenTheVerificationHasNoResultYet() {
        when(verification.run(workspace, "head", false)).thenThrow(new IllegalStateException("no result"));
        verify.run();
        verify(forge).pending(repository, "head", "base");
        verify(forge, never()).status(any(), any(), org.mockito.ArgumentMatchers.anyBoolean());
        assertThat(VerificationRecord.read(workspace, 1)).isNull();
    }

    @Test
    void testsOtherPullRequestsOnlyWhenEnabledAndNeverForks() {
        when(git.branch(workspace, "feature")).thenReturn("other");
        when(verification.run(workspace, "other", false)).thenReturn(PASSED);
        when(pullRequests.open(repository)).thenReturn(List.of(pr(2, "org/project"), pr(3, "fork/project")));
        verify.run();
        verify(forge, never()).status(repository, "other", true);

        when(properties.verifyPullRequests()).thenReturn(true);
        verify.run();
        verify(forge, times(1)).status(repository, "other", true);
        assertThat(VerificationRecord.read(workspace, 2)).isNotNull();
        assertThat(VerificationRecord.read(workspace, 3)).isNull();
    }

    private static PullRequest pr(int number, String from) {
        return new PullRequest(number, "Feature", "", "dev", "feature", from, "other", "main", "base", true, false,
                List.of());
    }

}
