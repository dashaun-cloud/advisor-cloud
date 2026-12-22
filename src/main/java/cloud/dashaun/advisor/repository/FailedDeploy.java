package cloud.dashaun.advisor.repository;

import java.nio.file.Path;

import cloud.dashaun.advisor.repository.Fleet.Workspace;

/**
 * The last deploy of a repository that failed.
 *
 * @param run the GitHub Actions run
 * @param tag the release it deployed
 * @param issue the issue tracking the failure, null while the deploy is being retried
 * @param active false once a later deploy succeeded
 */
public record FailedDeploy(long run, String tag, Integer issue, boolean active) {

    public static FailedDeploy read(Workspace workspace) {
        return StateFiles.read(file(workspace), FailedDeploy.class);
    }

    public void save(Workspace workspace) {
        StateFiles.write(file(workspace), this);
    }

    private static Path file(Workspace workspace) {
        return workspace.state().resolve("failed-deploy.json");
    }

}
