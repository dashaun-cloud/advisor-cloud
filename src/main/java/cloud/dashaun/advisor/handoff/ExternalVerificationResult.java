package cloud.dashaun.advisor.handoff;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.ReleaseOwner;
import cloud.dashaun.advisor.verification.Verdict;

/**
 * Versioned external verification result submitted for an explicitly registered repository and pull request revision.
 */
public record ExternalVerificationResult(
        String schemaVersion,
        String jobId,
        String repository,
        int pullRequestNumber,
        String baseSha,
        String headSha,
        String verifier,
        ReleaseOwner releaseOwner,
        Instant verifiedAt,
        List<Verdict.Stage> stages) {

    public static final String CURRENT_SCHEMA = "v1";
    private static final Pattern SHA = Pattern.compile("^[0-9a-f]{40}$");
    private static final Pattern REPO = Pattern.compile("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$");

    public ExternalVerificationResult {
        if (!CURRENT_SCHEMA.equals(schemaVersion)) {
            throw new IllegalArgumentException("Unsupported schemaVersion: " + schemaVersion);
        }
        if (jobId == null || jobId.isBlank() || jobId.trim().length() > 128) {
            throw new IllegalArgumentException("jobId must be non-blank and at most 128 characters");
        }
        jobId = jobId.trim();
        if (repository == null || !REPO.matcher(repository.trim()).matches()) {
            throw new IllegalArgumentException("repository must use owner/name format");
        }
        repository = repository.trim();
        if (pullRequestNumber < 1) {
            throw new IllegalArgumentException("pullRequestNumber must be positive");
        }
        baseSha = normalizeSha("baseSha", baseSha);
        headSha = normalizeSha("headSha", headSha);
        if (verifier == null || verifier.isBlank() || verifier.trim().length() > 128) {
            throw new IllegalArgumentException("verifier must be non-blank and at most 128 characters");
        }
        verifier = verifier.trim();
        if (releaseOwner == null) {
            throw new IllegalArgumentException("releaseOwner must not be null");
        }
        if (verifiedAt == null) {
            throw new IllegalArgumentException("verifiedAt must not be null");
        }
        if (stages == null || stages.isEmpty()) {
            throw new IllegalArgumentException("stages must contain at least one stage");
        }
        stages = List.copyOf(stages);
    }

    public boolean passed(List<String> requiredChecks) {
        boolean anyFailed = stages.stream().anyMatch(s -> "failed".equalsIgnoreCase(s.outcome()));
        if (anyFailed) {
            return false;
        }
        if (requiredChecks != null && !requiredChecks.isEmpty()) {
            for (String required : requiredChecks) {
                boolean matched = stages.stream().anyMatch(
                        s -> required.equalsIgnoreCase(s.name()) && "passed".equalsIgnoreCase(s.outcome()));
                if (!matched) {
                    return false;
                }
            }
            return true;
        }
        return stages.stream().anyMatch(s -> "passed".equalsIgnoreCase(s.outcome()));
    }

    private static String normalizeSha(String field, String sha) {
        if (sha == null || !SHA.matcher(sha.trim().toLowerCase(Locale.ROOT)).matches()) {
            throw new IllegalArgumentException(field + " must be a 40-character hexadecimal Git SHA");
        }
        return sha.trim().toLowerCase(Locale.ROOT);
    }
}
