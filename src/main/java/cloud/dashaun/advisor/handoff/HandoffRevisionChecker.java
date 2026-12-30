package cloud.dashaun.advisor.handoff;

import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.RegisteredProject;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.Repository;
import org.springframework.stereotype.Component;

public interface HandoffRevisionChecker {

    LivePullRequest fetchLive(RegisteredProject project, int pullRequestNumber);

    record LivePullRequest(int number, String headRepository, String baseSha, String headSha, boolean open) {
    }

    @Component
    class GitHubHandoffRevisionChecker implements HandoffRevisionChecker {

        private final PullRequestApi pullRequests;

        GitHubHandoffRevisionChecker(PullRequestApi pullRequests) {
            this.pullRequests = pullRequests;
        }

        @Override
        public LivePullRequest fetchLive(RegisteredProject project, int pullRequestNumber) {
            Repository repo = new Repository(Repository.Forge.GITHUB, project.repository(), project.defaultBranch());
            PullRequestApi.PullRequest pr = pullRequests.get(repo, pullRequestNumber);
            return new LivePullRequest(pr.number(), pr.headRepository(), pr.baseSha(), pr.head(), pr.open());
        }
    }
}
