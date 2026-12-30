package cloud.dashaun.advisor.handoff;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import cloud.dashaun.advisor.handoff.HandoffRevisionChecker.LivePullRequest;
import cloud.dashaun.advisor.handoff.VerificationHandoffProperties.ReleaseOwner;
import cloud.dashaun.advisor.verification.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "advisor-cloud.enabled=false",
        "advisor-cloud.handoff.enabled=true",
        "advisor-cloud.handoff.api-token=test-handoff-secret",
        "advisor-cloud.handoff.projects[0].repository=dashaun-cloud/dashaun-cloud-core",
        "advisor-cloud.handoff.projects[0].default-branch=main",
        "advisor-cloud.handoff.projects[0].release-owner=ADVISOR_PROMOTE",
        "advisor-cloud.handoff.projects[0].required-checks[0]=maven-verify",
        "advisor-cloud.handoff.projects[0].enabled=true"
})
@Import(VerificationHandoffHttpTest.StubRevisionConfiguration.class)
class VerificationHandoffHttpTest {

    private static final String BASE_SHA = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String HEAD_SHA = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    @TempDir
    static java.nio.file.Path dataDir;

    @DynamicPropertySource
    static void dataProperties(DynamicPropertyRegistry registry) {
        registry.add("advisor-cloud.data", () -> dataDir.toString());
    }

    @LocalServerPort int port;
    @Autowired StubRevisionChecker revisionChecker;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = new JsonMapper();

    @Test
    void authenticatesEnforcesAllowlistStaleRevisionAndReleaseOwnershipOverHttp() throws Exception {
        revisionChecker.current.set(new LivePullRequest(12, "dashaun-cloud/dashaun-cloud-core", BASE_SHA, HEAD_SHA, true));

        // 1. Unauthenticated and invalid token rejected with 401
        assertThat(get("/api/v1/handoff/projects", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/v1/handoff/projects", "Bearer wrong").statusCode()).isEqualTo(401);

        // 2. Registered project listing shows only explicitly registered project
        var projects = get("/api/v1/handoff/projects", "Bearer test-handoff-secret");
        assertThat(projects.statusCode()).isEqualTo(200);
        assertThat(projects.body()).contains("dashaun-cloud/dashaun-cloud-core").contains("ADVISOR_PROMOTE");

        // 3. Valid handoff persists receipt (201), repeat is idempotent (200), GET reads it back
        var valid = new ExternalVerificationResult(
                "v1", "job-http-1", "dashaun-cloud/dashaun-cloud-core", 12, BASE_SHA, HEAD_SHA,
                "factory-worker", ReleaseOwner.ADVISOR_PROMOTE, Instant.parse("2026-12-30T18:00:00Z"),
                List.of(new Verdict.Stage("maven-verify", "passed", "76 tests passing")));

        var created = post("/api/v1/handoff/verifications", valid, "Bearer test-handoff-secret");
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.body()).contains("\"created\":true").contains("\"passed\":true");

        var duplicate = post("/api/v1/handoff/verifications", valid, "Bearer test-handoff-secret");
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(duplicate.body()).contains("\"created\":false");

        var fetched = get("/api/v1/handoff/verifications/dashaun-cloud/dashaun-cloud-core/12", "Bearer test-handoff-secret");
        assertThat(fetched.statusCode()).isEqualTo(200);
        assertThat(fetched.body()).contains("\"jobId\":\"job-http-1\"");

        // 4. Unregistered personal repository rejected with 403
        var unregistered = new ExternalVerificationResult(
                "v1", "job-http-2", "dashaun/jbake-src", 1, BASE_SHA, HEAD_SHA,
                "factory-worker", ReleaseOwner.EXTERNAL, Instant.parse("2026-12-30T18:00:00Z"),
                List.of(new Verdict.Stage("jbake-build", "passed", "ok")));
        assertThat(post("/api/v1/handoff/verifications", unregistered, "Bearer test-handoff-secret").statusCode())
                .isEqualTo(403);

        // 5. Release ownership mismatch rejected with 409
        var wrongOwner = new ExternalVerificationResult(
                "v1", "job-http-3", "dashaun-cloud/dashaun-cloud-core", 12, BASE_SHA, HEAD_SHA,
                "factory-worker", ReleaseOwner.EXTERNAL, Instant.parse("2026-12-30T18:00:00Z"),
                List.of(new Verdict.Stage("maven-verify", "passed", "ok")));
        assertThat(post("/api/v1/handoff/verifications", wrongOwner, "Bearer test-handoff-secret").statusCode())
                .isEqualTo(409);

        // 6. Stale revision after head moves rejected with 409
        revisionChecker.current.set(new LivePullRequest(12, "dashaun-cloud/dashaun-cloud-core", BASE_SHA,
                "cccccccccccccccccccccccccccccccccccccccc", true));
        assertThat(post("/api/v1/handoff/verifications", valid, "Bearer test-handoff-secret").statusCode())
                .isEqualTo(409);
    }

    private HttpResponse<String> get(String path, String auth) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).GET();
        if (auth != null) {
            builder.header("Authorization", auth);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, Object body, String auth) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (auth != null) {
            builder.header("Authorization", auth);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    static class StubRevisionChecker implements HandoffRevisionChecker {
        final AtomicReference<LivePullRequest> current = new AtomicReference<>();

        @Override
        public LivePullRequest fetchLive(VerificationHandoffProperties.RegisteredProject project, int pullRequestNumber) {
            return current.get();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class StubRevisionConfiguration {

        @Bean
        @Primary
        StubRevisionChecker stubRevisionChecker() {
            return new StubRevisionChecker();
        }
    }
}
