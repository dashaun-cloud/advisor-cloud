package cloud.dashaun.advisor.handoff;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import cloud.dashaun.advisor.handoff.HandoffRevisionChecker.LivePullRequest;
import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.RegisteredProject;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.StateFiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class VerificationHandoffService {

    private final VerificationHandoffProperties properties;
    private final CloudProperties cloudProperties;
    private final HandoffRevisionChecker revisionChecker;
    private final Clock clock;

    @Autowired
    public VerificationHandoffService(
            VerificationHandoffProperties properties,
            CloudProperties cloudProperties,
            HandoffRevisionChecker revisionChecker) {
        this(properties, cloudProperties, revisionChecker, Clock.systemUTC());
    }

    VerificationHandoffService(
            VerificationHandoffProperties properties,
            CloudProperties cloudProperties,
            HandoffRevisionChecker revisionChecker,
            Clock clock) {
        this.properties = properties;
        this.cloudProperties = cloudProperties;
        this.revisionChecker = revisionChecker;
        this.clock = clock;
    }

    public List<RegisteredProject> registeredProjects() {
        return properties.projects();
    }

    public HandoffOutcome accept(ExternalVerificationResult result) {
        RegisteredProject project = requireEnabledProject(result.repository());
        if (result.releaseOwner() != project.releaseOwner()) {
            throw new HandoffConflictException(
                    "Release ownership mismatch for " + project.repository()
                            + ": registered owner is " + project.releaseOwner()
                            + ", submitted " + result.releaseOwner());
        }

        LivePullRequest live = revisionChecker.fetchLive(project, result.pullRequestNumber());
        if (live == null || !live.open()) {
            throw new HandoffConflictException(
                    "Pull request #" + result.pullRequestNumber() + " in " + project.repository() + " is not open");
        }
        if (!project.repository().equalsIgnoreCase(live.headRepository())) {
            throw new HandoffConflictException(
                    "Fork pull requests are not accepted for handoff in " + project.repository());
        }
        if (!result.baseSha().equalsIgnoreCase(live.baseSha()) || !result.headSha().equalsIgnoreCase(live.headSha())) {
            throw new HandoffConflictException(
                    "Stale verification revision for " + project.repository() + "#" + result.pullRequestNumber()
                            + ": expected base=" + live.baseSha() + " head=" + live.headSha()
                            + ", got base=" + result.baseSha() + " head=" + result.headSha());
        }

        Path path = receiptPath(project.repository(), result.pullRequestNumber());
        ExternalVerificationReceipt existing = StateFiles.read(path, ExternalVerificationReceipt.class);
        if (existing != null && existing.matchesRevision(result)) {
            return new HandoffOutcome(existing, false);
        }

        boolean passed = result.passed(project.requiredChecks());
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        ExternalVerificationReceipt receipt = new ExternalVerificationReceipt(
                result.schemaVersion(),
                result.jobId(),
                project.repository(),
                result.pullRequestNumber(),
                result.baseSha(),
                result.headSha(),
                result.verifier(),
                project.releaseOwner(),
                passed,
                result.verifiedAt().truncatedTo(ChronoUnit.MICROS),
                now,
                result.stages());
        try {
            Files.createDirectories(path.getParent());
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        StateFiles.write(path, receipt);
        return new HandoffOutcome(receipt, true);
    }

    public Optional<ExternalVerificationReceipt> findReceipt(String repository, int pullRequestNumber) {
        RegisteredProject project = requireEnabledProject(repository);
        Path path = receiptPath(project.repository(), pullRequestNumber);
        return Optional.ofNullable(StateFiles.read(path, ExternalVerificationReceipt.class));
    }

    private RegisteredProject requireEnabledProject(String repository) {
        RegisteredProject project = properties.findRegistered(repository)
                .orElseThrow(() -> new UnregisteredRepositoryException(
                        "Repository is not explicitly registered for verification handoff: " + repository));
        if (!project.enabled()) {
            throw new UnregisteredRepositoryException(
                    "Verification handoff is disabled for repository: " + project.repository());
        }
        return project;
    }

    private Path receiptPath(String repository, int pullRequestNumber) {
        String normalized = repository.toLowerCase(Locale.ROOT);
        int slash = normalized.indexOf('/');
        String owner = normalized.substring(0, slash);
        String name = normalized.substring(slash + 1);
        return cloudProperties.data()
                .resolve("state")
                .resolve("handoff")
                .resolve(owner)
                .resolve(name)
                .resolve("pr-" + pullRequestNumber + ".json");
    }

    public record HandoffOutcome(ExternalVerificationReceipt receipt, boolean created) {
    }

    public static class UnregisteredRepositoryException extends RuntimeException {
        public UnregisteredRepositoryException(String message) {
            super(message);
        }
    }

    public static class HandoffConflictException extends RuntimeException {
        public HandoffConflictException(String message) {
            super(message);
        }
    }
}
