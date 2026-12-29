package cloud.dashaun.advisor.repository;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import cloud.dashaun.advisor.repository.PullRequestApi.Check;
import cloud.dashaun.advisor.repository.PullRequestApi.CheckState;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.PullRequestApi.Reply;
import cloud.dashaun.advisor.repository.PullRequestApi.ScanStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

class PullRequestApiTest {

    private final ForgeApi forge = mock(ForgeApi.class,
            org.mockito.Mockito.withSettings().useConstructor(mock(CloudProperties.class)).defaultAnswer(CALLS_REAL_METHODS));
    private final PullRequestApi api = new PullRequestApi(forge);
    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");
    private final PullRequest pr = new PullRequest(7, "", "", "dev", "feature", "org/project", "head", "main", "base",
            true, false, List.of());

    @BeforeEach
    void setup() {
        respond("", 404, "{}");
        respond("/status?", 200, "{\"statuses\":[]}");
        respond("/check-runs", 200, """
                {"check_runs":[{"name":"build","status":"completed","conclusion":"success"},
                {"name":"lint","status":"completed","conclusion":"skipped"},
                {"name":"slow","status":"in_progress","conclusion":null}]}""");
        respond("/branches/main", 200, "{}");
    }

    @Test
    void readsTheResultsOfTheDefaultSetupForTheCurrentHead() {
        respond("/code-scanning/analyses?per_page=1&ref=refs/pull/7/merge", 200, "[]");
        respond("ref=refs%2Fheads%2Fmain", 200, "[]");
        respond("alerts?state=open&ref=refs/pull/7/head", 200,
                "[{\"number\":2,\"rule\":{\"id\":\"new\",\"security_severity_level\":\"high\"}}]");
        respond("/code-scanning/analyses?per_page=100&ref=refs/pull/7/head", 200, "[{\"commit_sha\":\"older\"}]");
        assertThat(api.staticAnalysis(repository, pr).status()).isEqualTo(ScanStatus.UNAVAILABLE);

        respond("/code-scanning/analyses?per_page=100&ref=refs/pull/7/head", 200, "[{\"commit_sha\":\"older\"},{\"commit_sha\":\"head\"}]");
        assertThat(api.staticAnalysis(repository, pr).status()).isEqualTo(ScanStatus.FLAGGED);
    }

    @Test
    void comparesWithEveryPageOfAlertsOnTheTargetBranch() {
        String known = java.util.stream.IntStream.rangeClosed(1, 100).mapToObj(number -> "{\"number\":" + number + "}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        String last = "[{\"number\":101,\"rule\":{\"id\":\"sql\",\"security_severity_level\":\"high\"}}]";
        respond("/code-scanning/analyses?per_page=1&ref=refs/pull/7/merge", 200, "[{}]");
        respond("ref=refs/pull/7/merge&per_page=100&page=1", 200, last);
        respond("heads%2Fmain&per_page=100&page=1", 200, known);
        respond("heads%2Fmain&per_page=100&page=2", 200, last);
        assertThat(api.staticAnalysis(repository, pr).status()).isEqualTo(ScanStatus.CLEAN);
    }

    @Test
    void treatsEveryCheckAsRequiredWhenTheBranchRequiresNone() {
        assertThat(api.checks(repository, pr)).containsExactly(new Check("build", CheckState.SUCCESS, true),
                new Check("lint", CheckState.SKIPPED, true), new Check("slow", CheckState.PENDING, true));
    }

    @Test
    void readsOnlyChecksThatGitHubActionsReported() {
        respond("/check-runs", 200, """
                {"check_runs":[{"name":"test","status":"completed","conclusion":"success","app":{"slug":"other"}}]}""");
        assertThat(api.actionsCheck(repository, "head", "test")).isNull();
        respond("/check-runs", 200, """
                {"check_runs":[{"name":"test","status":"completed","conclusion":"success","app":{"slug":"github-actions"}},
                {"name":"test","status":"queued","conclusion":null,"app":{"slug":"github-actions"}}]}""");
        assertThat(api.actionsCheck(repository, "head", "test")).isEqualTo(CheckState.PENDING);
    }

    @Test
    void reportsAMissingRequiredCheckAsPending() {
        respond("/branches/main", 200, """
                {"protection":{"required_status_checks":{"contexts":["advisor-cloud/verify"]}}}""");
        respond("/rules/branches/main", 200, """
                [{"type":"required_status_checks","parameters":{"required_status_checks":[{"context":"build"}]}}]""");
        assertThat(api.checks(repository, pr)).contains(new Check("advisor-cloud/verify", CheckState.PENDING, true),
                new Check("build", CheckState.SUCCESS, true), new Check("lint", CheckState.SKIPPED, false));
    }

    @Test
    void flagsAnAddedVulnerabilityUnlessTheBaseBranchMitigatesIt() {
        respond("/dependency-graph/compare/base...head", 200, """
                [{"change_type":"added","name":"lib","version":"1","license":"MIT",
                "vulnerabilities":[{"severity":"high","advisory_ghsa_id":"GHSA-1"}]}]""");
        assertThat(api.dependencies(repository, pr).status()).isEqualTo(ScanStatus.FLAGGED);

        String vex = """
                {"statements":[{"vulnerability":{"name":"CVE-1","aliases":["GHSA-1"]},"status":"not_affected"}]}""";
        respond("/contents/vex?ref=base", 200, "[{\"name\":\"a.vex.json\",\"path\":\"vex/a.vex.json\"}]");
        respond("/contents/vex/a.vex.json?ref=base", 200, "{\"content\":\""
                + Base64.getEncoder().encodeToString(vex.getBytes(StandardCharsets.UTF_8)) + "\"}");
        assertThat(api.dependencies(repository, pr).status()).isEqualTo(ScanStatus.CLEAN);
    }

    @Test
    void readsOnlyTheRepliesOfOneAuthor() {
        respond("/issues/4/comments", 200, """
                [{"id":1,"updated_at":"t1","body":"Mine","user":{"login":"DaShaun"}},
                {"id":2,"updated_at":"t2","body":"Pretending to be dashaun","user":{"login":"dashaun-fan"}}]""");
        assertThat(api.replies(repository, 4, "dashaun")).containsExactly(new Reply(1, "t1", "Mine"));
    }

    @Test
    void reportsDisabledScansAsUnavailable() {
        assertThat(api.dependencies(repository, pr).status()).isEqualTo(ScanStatus.UNAVAILABLE);
        assertThat(api.staticAnalysis(repository, pr).status()).isEqualTo(ScanStatus.UNAVAILABLE);
    }
    @Test
    void countsOnlyTheAlertsThatThePullRequestAdds() {
        String existing = "{\"number\":1,\"rule\":{\"id\":\"old\",\"security_severity_level\":\"high\"}}";
        respond("/code-scanning/analyses?per_page=1&ref=refs/pull/7/merge", 200, "[{}]");
        respond("ref=refs%2Fheads%2Fmain", 200, "[" + existing + "]");
        respond("alerts?state=open&ref=refs/pull/7/merge", 200, "[" + existing + "]");
        assertThat(api.staticAnalysis(repository, pr).status()).isEqualTo(ScanStatus.CLEAN);

        respond("alerts?state=open&ref=refs/pull/7/merge", 200, "[" + existing
                + ",{\"number\":2,\"rule\":{\"id\":\"new\",\"security_severity_level\":\"high\"}}]");
        assertThat(api.staticAnalysis(repository, pr))
                .satisfies(scan -> assertThat(scan.status()).isEqualTo(ScanStatus.FLAGGED))
                .satisfies(scan -> assertThat(scan.detail()).contains("high new").doesNotContain("old"));
    }

    private void respond(String path, int code, String body) {
        doReturn(new ForgeApi.Response(code, body)).when(forge).request(any(), eq("GET"), contains(path), any());
    }

}
