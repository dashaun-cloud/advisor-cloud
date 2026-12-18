package cloud.dashaun.advisor.advisorverify;

import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.verification.Verdict;

public record VerificationRecord(int number, String head, String base, Verdict verdict, long commentId) {

    public static VerificationRecord read(Workspace workspace) {
        return StateFiles.read(workspace.state().resolve("verification.json"), VerificationRecord.class);
    }

    void save(Workspace workspace) {
        StateFiles.write(workspace.state().resolve("verification.json"), this);
    }

    public boolean matches(int number, String head, String base) {
        return this.number == number && this.head.equals(head) && this.base.equals(base);
    }

}
