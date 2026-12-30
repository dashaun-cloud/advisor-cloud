package cloud.dashaun.advisor.handoff;

import java.time.Instant;
import java.util.List;

import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.ReleaseOwner;
import cloud.dashaun.advisor.verification.Verdict;

public record ExternalVerificationReceipt(
        String schemaVersion,
        String jobId,
        String repository,
        int pullRequestNumber,
        String baseSha,
        String headSha,
        String verifier,
        ReleaseOwner releaseOwner,
        boolean passed,
        Instant verifiedAt,
        Instant recordedAt,
        List<Verdict.Stage> stages) {

    public boolean matchesRevision(ExternalVerificationResult candidate) {
        return jobId.equals(candidate.jobId())
                && repository.equalsIgnoreCase(candidate.repository())
                && pullRequestNumber == candidate.pullRequestNumber()
                && baseSha.equalsIgnoreCase(candidate.baseSha())
                && headSha.equalsIgnoreCase(candidate.headSha())
                && releaseOwner == candidate.releaseOwner();
    }
}
