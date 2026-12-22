package cloud.dashaun.advisor.advisorverify;

import java.nio.file.Path;

import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.verification.Verdict;

/**
 * The result of testing one change request. It counts only for the exact head and target commits.
 *
 * @param attempts how often these commits were tested, null in records from before retries were limited
 */
public record VerificationRecord(int number, String head, String base, Verdict verdict, long commentId,
        Integer attempts) {

    static final int MAX_ATTEMPTS = 3;

    public static VerificationRecord read(Workspace workspace, int number) {
        var result = StateFiles.read(file(workspace, number), VerificationRecord.class);
        if (result == null) {
            // Until v0.1.x every repository had one record.
            var old = StateFiles.read(workspace.state().resolve("verification.json"), VerificationRecord.class);
            return old != null && old.number() == number ? old : null;
        }
        return result;
    }

    void save(Workspace workspace) {
        StateFiles.write(file(workspace, number), this);
    }

    public boolean matches(int number, String head, String base) {
        return this.number == number && this.head.equals(head) && this.base.equals(base);
    }

    /** A failure can come from the environment, so it gets a few attempts. */
    boolean settled() {
        return verdict.passed() || attempts != null && attempts >= MAX_ATTEMPTS;
    }

    private static Path file(Workspace workspace, int number) {
        return workspace.state().resolve("verification-" + number + ".json");
    }

}
