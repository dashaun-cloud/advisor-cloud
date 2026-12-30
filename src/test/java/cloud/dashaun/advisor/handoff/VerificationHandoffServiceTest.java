package cloud.dashaun.advisor.handoff;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import cloud.dashaun.advisor.handoff.HandoffRevisionChecker.LivePullRequest;
import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.RegisteredProject;
import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.ReleaseOwner;
import cloud.dashaun.advisor.handoff.VerificationHandoffService.HandoffConflictException;
import cloud.dashaun.advisor.handoff.VerificationHandoffService.HandoffOutcome;
import cloud.dashaun.advisor.handoff.VerificationHandoffService.UnregisteredRepositoryException;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.verification.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VerificationHandoffServiceTest {

    private static final String BASE_SHA = "1111111111111111111111111111111111111111";
    private static final String HEAD_SHA = "2222222222222222222222222222222222222222";
    private static final String MOVED_SHA = "3333333333333333333333333333333333333333";
    private static final Instant FIXED = Instant.parse("2026-12-30T18:00:00Z");

    @TempDir Path temp;

    @Test
    void acceptsValidRegisteredResultPersistsReceiptAndDeduplicatesRepeat() {
        var project = new RegisteredProject(
                "dashaun/jbake-src", "main", ReleaseOwner.EXTERNAL, List.of("jbake-build", "smoke-http"), true);
        var service = service(List.of(project), (p, pr) -> new LivePullRequest(pr, "dashaun/jbake-src", BASE_SHA, HEAD_SHA, true));

        var payload = validResult("dashaun/jbake-src", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL);
        HandoffOutcome first = service.accept(payload);
        HandoffOutcome repeat = service.accept(payload);

        assertThat(first.created()).isTrue();
        assertThat(first.receipt().passed()).isTrue();
        assertThat(first.receipt().releaseOwner()).isEqualTo(ReleaseOwner.EXTERNAL);
        assertThat(repeat.created()).isFalse();
        assertThat(repeat.receipt()).isEqualTo(first.receipt());
        assertThat(service.findReceipt("DASHAUN/JBAKE-SRC", 7)).contains(first.receipt());
    }

    @Test
    void rejectsUnknownPersonalRepositoriesAndDisabledProjects() {
        var disabled = new RegisteredProject(
                "dashaun/disabled-site", "main", ReleaseOwner.EXTERNAL, List.of("jbake-build"), false);
        var service = service(List.of(disabled), (p, pr) -> new LivePullRequest(pr, p.repository(), BASE_SHA, HEAD_SHA, true));

        assertThatThrownBy(() -> service.accept(validResult("dashaun/unregistered-repo", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(UnregisteredRepositoryException.class)
                .hasMessageContaining("not explicitly registered");

        assertThatThrownBy(() -> service.accept(validResult("dashaun/disabled-site", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(UnregisteredRepositoryException.class)
                .hasMessageContaining("disabled");
    }

    @Test
    void rejectsStaleBaseHeadClosedAndForkPullRequests() {
        var project = new RegisteredProject(
                "dashaun/jbake-src", "main", ReleaseOwner.EXTERNAL, List.of("jbake-build"), true);

        // Target base moved
        var movedBase = service(List.of(project), (p, pr) -> new LivePullRequest(pr, "dashaun/jbake-src", MOVED_SHA, HEAD_SHA, true));
        assertThatThrownBy(() -> movedBase.accept(validResult("dashaun/jbake-src", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(HandoffConflictException.class)
                .hasMessageContaining("Stale verification revision");

        // PR head moved
        var movedHead = service(List.of(project), (p, pr) -> new LivePullRequest(pr, "dashaun/jbake-src", BASE_SHA, MOVED_SHA, true));
        assertThatThrownBy(() -> movedHead.accept(validResult("dashaun/jbake-src", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(HandoffConflictException.class)
                .hasMessageContaining("Stale verification revision");

        // Closed PR
        var closedPr = service(List.of(project), (p, pr) -> new LivePullRequest(pr, "dashaun/jbake-src", BASE_SHA, HEAD_SHA, false));
        assertThatThrownBy(() -> closedPr.accept(validResult("dashaun/jbake-src", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(HandoffConflictException.class)
                .hasMessageContaining("not open");

        // Fork PR
        var forkPr = service(List.of(project), (p, pr) -> new LivePullRequest(pr, "attacker/jbake-src", BASE_SHA, HEAD_SHA, true));
        assertThatThrownBy(() -> forkPr.accept(validResult("dashaun/jbake-src", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(HandoffConflictException.class)
                .hasMessageContaining("Fork");
    }

    @Test
    void preservesExistingReleaseOwnershipAndRequiresConfiguredChecks() {
        var managedSpring = new RegisteredProject(
                "dashaun-cloud/dashaun-cloud-core", "main", ReleaseOwner.ADVISOR_PROMOTE, List.of("maven-verify", "smoke-http"), true);
        var service = service(List.of(managedSpring), (p, pr) -> new LivePullRequest(pr, p.repository(), BASE_SHA, HEAD_SHA, true));

        // Attempt to change release ownership from ADVISOR_PROMOTE to EXTERNAL is rejected
        assertThatThrownBy(() -> service.accept(validResult("dashaun-cloud/dashaun-cloud-core", BASE_SHA, HEAD_SHA, ReleaseOwner.EXTERNAL)))
                .isInstanceOf(HandoffConflictException.class)
                .hasMessageContaining("Release ownership mismatch");

        // Missing a required check marks receipt passed=false
        var partial = new ExternalVerificationResult(
                "v1", "job-partial", "dashaun-cloud/dashaun-cloud-core", 7, BASE_SHA, HEAD_SHA,
                "factory-worker", ReleaseOwner.ADVISOR_PROMOTE, FIXED,
                List.of(new Verdict.Stage("maven-verify", "passed", "76 tests green")));
        HandoffOutcome partialOutcome = service.accept(partial);
        assertThat(partialOutcome.receipt().passed()).isFalse();
    }

    private VerificationHandoffService service(List<RegisteredProject> projects, HandoffRevisionChecker checker) {
        var handoffProps = new VerificationHandoffProperties(true, "secret-token", projects);
        var cloudProps = new CloudProperties(
                false, true, true, temp, temp, "", "", List.of("dashaun-cloud"), List.of(),
                "", "", temp, "", "", false, false, List.of(), List.of(), Duration.ofHours(1), List.of());
        return new VerificationHandoffService(handoffProps, cloudProps, checker, Clock.fixed(FIXED, ZoneOffset.UTC));
    }

    private static ExternalVerificationResult validResult(
            String repo, String baseSha, String headSha, ReleaseOwner owner) {
        return new ExternalVerificationResult(
                "v1", "job-f11-1", repo, 7, baseSha, headSha, "factory-clean-worker", owner, FIXED,
                List.of(
                        new Verdict.Stage("jbake-build", "passed", "Built static site cleanly"),
                        new Verdict.Stage("smoke-http", "passed", "Verified navigation and HTTP 200")));
    }
}
