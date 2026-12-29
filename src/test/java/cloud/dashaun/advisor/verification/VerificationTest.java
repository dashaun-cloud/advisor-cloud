package cloud.dashaun.advisor.verification;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.CheckState;
import cloud.dashaun.advisor.repository.Repository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VerificationTest {

    @TempDir
    Path root;

    private final BuildTools tools = mock(BuildTools.class);
    private final CloudFoundry cf = mock(CloudFoundry.class);
    private final CloudFoundry.Deployment deployment = mock(CloudFoundry.Deployment.class);
    private final JarInspector jars = mock(JarInspector.class);
    private final PullRequestApi github = mock(PullRequestApi.class);
    private final Verification verification = new Verification(tools, cf, jars,
            new ActionsCheck(github, Duration.ZERO));
    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");
    private Workspace workspace;

    @BeforeEach
    void setup() throws Exception {
        workspace = new Workspace(repository, root, root);
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        Files.createDirectories(root.resolve("target"));
        Files.writeString(root.resolve("target/app.jar"), "");
        Files.writeString(root.resolve(".advisor-cloud.properties"),
                "tests-check=test\nservices=postgresql:dev:db\nweb=false\n");
        when(jars.isExecutableBootJar(any())).thenReturn(true);
        when(jars.requiredJavaVersion(any())).thenReturn(java.util.Optional.empty());
        when(tools.maven(any(), any(), any(String[].class))).thenReturn(new Commands.Result(0, ""));
        when(cf.open(workspace)).thenReturn(deployment);
    }

    @Test
    void reliesOnTheCheckOfTheCommitAndPassesServicesOn() {
        when(github.actionsCheck(repository, "abc", "test")).thenReturn(null, CheckState.PENDING, CheckState.SUCCESS);
        var verdict = verification.run(workspace, "abc", true);

        assertThat(verdict.passed()).isTrue();
        assertThat(verdict.stages().getFirst()).isEqualTo(
                new Verdict.Stage("Tests", "passed", "GitHub Actions check test"));
        verify(tools).maven(any(), any(), eq("package"), eq("-DskipTests"));
        verify(tools, never()).maven(any(), any(), eq("package"));
        verify(deployment).push(any(), any(), any(), eq(false),
                eq(List.of(new CloudFoundry.Service("postgresql", "dev", "db"))));
    }

    @Test
    void deploysNothingWhenTheCheckFailedOrWasSkipped() {
        for (var state : List.of(CheckState.FAILED, CheckState.SKIPPED, CheckState.CANCELLED)) {
            when(github.actionsCheck(repository, "abc", "test")).thenReturn(state);
            assertThat(verification.run(workspace, "abc", false).passed()).isFalse();
        }
        verify(cf, never()).open(any());
    }

    @Test
    void reportsNoVerdictWhileTheCheckHasNoResult() {
        when(github.actionsCheck(repository, "abc", "test")).thenReturn(CheckState.PENDING);
        assertThatThrownBy(() -> verification.run(workspace, "abc", false)).isInstanceOf(ActionsCheck.NoResult.class);
        when(github.actionsCheck(repository, "abc", "test")).thenReturn(null);
        assertThatThrownBy(() -> verification.run(workspace, "abc", false)).isInstanceOf(ActionsCheck.NoResult.class);
        verify(cf, never()).open(any());
    }

    @Test
    void runsTheTestsItselfWithoutACheck() throws Exception {
        Files.writeString(root.resolve(".advisor-cloud.properties"), "web=false\n");
        assertThat(verification.run(workspace, "abc", false).passed()).isTrue();
        verify(tools).maven(any(), any(), eq("package"));
        verify(tools).maven(any(), any(), eq("verify"));
        verify(github, never()).actionsCheck(any(), any(), any());
    }

    @Test
    void rejectsMalformedServices() {
        assertThat(Verification.services(" ")).isEmpty();
        for (String value : List.of("postgresql", "postgresql:dev:-f", "a:b:c d", "a:b:c,a:b:d,a:b:e,a:b:f")) {
            assertThatThrownBy(() -> Verification.services(value)).hasMessage("Invalid services");
        }
    }

    @Test
    void readsConfigurationFromBaseSpecInsteadOfCheckout() throws Exception {
        Files.writeString(root.resolve(".advisor-cloud.properties"), "deploy=false\n");
        when(github.actionsCheck(repository, "abc", "test")).thenReturn(CheckState.SUCCESS);

        var verdict = verification.run(workspace, "abc", "tests-check=test\nweb=false\n", false);

        assertThat(verdict.passed()).isTrue();
        verify(github).actionsCheck(repository, "abc", "test");
        verify(deployment).push(any(), any(), any(), eq(false), eq(List.of()));
    }

    @Test
    void skipsDeploymentWhenDeployIsFalseAndChecksPass() throws Exception {
        Files.delete(root.resolve("pom.xml"));
        Files.delete(root.resolve("target/app.jar"));
        Files.writeString(root.resolve(".advisor-cloud.properties"), "deploy=false\ntests-check=validate\n");
        when(github.actionsCheck(repository, "abc", "validate")).thenReturn(CheckState.SUCCESS);

        var verdict = verification.run(workspace, "abc", false);

        assertThat(verdict.passed()).isTrue();
        assertThat(verdict.stages()).contains(new Verdict.Stage("Tests", "passed", "GitHub Actions check validate"));
        verify(cf, never()).open(any());
        assertThat(verification.skipsRelease(workspace)).isTrue();
    }

    @Test
    void skipsDeploymentForLibrariesWithABuildAndStillAllowsReleases() throws Exception {
        Files.delete(root.resolve("target/app.jar"));
        Files.writeString(root.resolve(".advisor-cloud.properties"), "deploy=false\n");

        var verdict = verification.run(workspace, "abc", false);

        assertThat(verdict.passed()).isTrue();
        verify(tools).maven(any(), any(), eq("package"));
        verify(tools).maven(any(), any(), eq("verify"));
        verify(cf, never()).open(any());
        assertThat(verification.skipsRelease(workspace)).isFalse();
    }

    @Test
    void failsDeployFalseWithoutAnyCheckOrBuild() throws Exception {
        Files.delete(root.resolve("pom.xml"));
        Files.delete(root.resolve("target/app.jar"));
        Files.writeString(root.resolve(".advisor-cloud.properties"), "deploy=false\n");

        var verdict = verification.run(workspace, "abc", false);

        assertThat(verdict.passed()).isFalse();
        assertThat(verdict.stages()).anyMatch(stage -> "failed".equals(stage.outcome())
                && stage.detail().contains("deploy=false requires"));
        verify(cf, never()).open(any());
    }

}
