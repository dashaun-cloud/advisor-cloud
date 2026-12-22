package cloud.dashaun.advisor.verification;

import java.time.Duration;

import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.CheckState;
import cloud.dashaun.advisor.repository.Repository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Relies on a GitHub Actions check for tests that cannot run next to the service, such as Testcontainers suites
 * that need Docker.
 */
@Component
class ActionsCheck {

    /** The check has no result yet. Not a failed verification: the next run asks again. */
    static class NoResult extends RuntimeException {

        NoResult(String message) {
            super(message);
        }

    }

    private final PullRequestApi github;
    private final Duration pause;

    @Autowired
    ActionsCheck(PullRequestApi github) {
        this(github, Duration.ofSeconds(15));
    }

    ActionsCheck(PullRequestApi github, Duration pause) {
        this.github = github;
        this.pause = pause;
    }

    /** Waits up to 10 minutes for a running check, and 2 for one that has not appeared yet. */
    void require(Repository repo, String commit, String name) {
        if (repo.forge() != Repository.Forge.GITHUB) {
            throw new IllegalStateException("tests-check needs a GitHub repository");
        }
        for (int attempt = 1; ; attempt++) {
            CheckState state = github.actionsCheck(repo, commit, name);
            if (state == CheckState.SUCCESS) {
                return;
            }
            if (state != null && state != CheckState.PENDING) {
                throw new IllegalStateException("GitHub Actions check " + name + " did not pass");
            }
            if (attempt >= (state == null ? 8 : 40)) {
                throw new NoResult("GitHub Actions check " + name + " has no result for " + commit);
            }
            try {
                Thread.sleep(pause);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NoResult("Interrupted while waiting for GitHub Actions check " + name);
            }
        }
    }

}
