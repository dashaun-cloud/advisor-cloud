package cloud.dashaun.advisor.repository;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;

import cloud.dashaun.advisor.repository.Fleet.Workspace;

/**
 * The last time a job did expensive work on a repository. The jobs run continuously, so without this they would
 * repeat a failed build, an Advisor run, or a model review of the same commits every minute.
 */
public record Attempt(String subject, Instant at) {

    /** Whether the same subject, usually a commit, was attempted less than {@code pause} ago. */
    public static boolean recent(Workspace workspace, String name, String subject, Duration pause) {
        var last = StateFiles.read(file(workspace, name), Attempt.class);
        return last != null && last.subject().equals(subject) && last.at().plus(pause).isAfter(Instant.now());
    }

    public static void save(Workspace workspace, String name, String subject) {
        StateFiles.write(file(workspace, name), new Attempt(subject, Instant.now()));
    }

    private static Path file(Workspace workspace, String name) {
        return workspace.state().resolve("attempt-" + name + ".json");
    }

}
