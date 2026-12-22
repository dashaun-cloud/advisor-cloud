package cloud.dashaun.advisor.advisorloop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

import cloud.dashaun.advisor.repository.FailedDeploy;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.ForgeApi.Proposal;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdvisorLoopTest {

    private static final Proposal OPEN = new Proposal(1, "upgrade", "head", "main");

    @TempDir
    Path temp;

    private final Fleet fleet = mock(Fleet.class);
    private final ForgeApi forge = mock(ForgeApi.class);
    private final PullRequestApi pullRequests = mock(PullRequestApi.class);
    private final GitWorkspace git = mock(GitWorkspace.class);
    private final ApplicationAdvisor advisor = mock(ApplicationAdvisor.class);
    private final CloudProperties properties = mock(CloudProperties.class);
    private final AdvisorLoop loop = new AdvisorLoop(fleet, forge, pullRequests, git, advisor, properties);
    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");
    private Workspace workspace;

    @BeforeEach
    void setup() throws Exception {
        workspace = new Workspace(repository, Files.createDirectory(temp.resolve("checkout")), temp);
        Files.writeString(workspace.checkout().resolve("pom.xml"), "<project/>");
        doAnswer(call -> {
            call.<Consumer<Workspace>>getArgument(1).accept(workspace);
            return null;
        }).when(fleet).forEach(eq("advisor-loop"), any());
        StateFiles.write(TrackedChange.file(workspace), new TrackedChange("upgrade", "head", "main", "base", true));
        when(forge.proposals(repository, "upgrade")).thenReturn(List.of(OPEN));
        when(git.branch(workspace, "main")).thenReturn("moved");
        when(git.branch(workspace, "upgrade")).thenReturn("head");
        when(git.head(workspace)).thenReturn("rebuilt");
    }

    @Test
    void runsAdvisorOnceForACommitUntilThePauseEnds() {
        StateFiles.write(TrackedChange.file(workspace), null);
        when(git.head(workspace)).thenReturn("moved");
        when(properties.retryAfter()).thenReturn(java.time.Duration.ofHours(1));
        loop.run();
        loop.run();
        verify(advisor, org.mockito.Mockito.times(1)).apply(any(), any());

        when(git.branch(workspace, "main")).thenReturn("newer");
        when(git.head(workspace)).thenReturn("newer");
        loop.run();
        verify(advisor, org.mockito.Mockito.times(2)).apply(any(), any());

        when(properties.retryAfter()).thenReturn(java.time.Duration.ZERO);
        loop.run();
        verify(advisor, org.mockito.Mockito.times(3)).apply(any(), any());
    }

    @Test
    void leavesAnOpenProposalToAdvisorPromote() {
        loop.run();
        verify(forge, never()).merge(any(), any());
        verify(forge, never()).close(any(), any());
        verify(advisor, never()).apply(any(), any());
    }

    @Test
    void rebuildsAProposalThatConflictsWithTheTarget() {
        when(git.conflicts(workspace, "moved", "head")).thenReturn(true);
        loop.run();
        verify(forge).close(repository, OPEN);
        verify(git).pushProposal(workspace, "advisor-cloud/rebuilt", "rebuilt");
    }

    @Test
    void keepsAConflictingProposalWithCommitsByOthers() {
        when(git.conflicts(any(), any(), any())).thenReturn(true);
        when(forge.proposals(repository, "upgrade")).thenReturn(List.of(new Proposal(1, "upgrade", "edited", "main")));
        loop.run();
        verify(forge, never()).close(any(), any());
    }

    @Test
    void proposesNothingWhileAFailedDeployIsOpen() {
        when(forge.proposals(repository, "upgrade")).thenReturn(List.of());
        new FailedDeploy(1, "v0.1.1", 5, false).save(workspace);
        when(pullRequests.issueOpen(repository, 5)).thenReturn(true);
        loop.run();
        verify(advisor, never()).apply(any(), any());

        when(pullRequests.issueOpen(repository, 5)).thenReturn(false);
        loop.run();
        verify(advisor).apply(any(), any());
    }

}
