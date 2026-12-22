package cloud.dashaun.advisor.verification;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.Repository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudFoundryTest {

    private static final String API = "https://tetsube.example:8443";

    @TempDir
    Path state;

    private final Commands commands = mock(Commands.class);
    private final List<List<String>> runs = new ArrayList<>();
    private final List<Map<String, String>> environments = new ArrayList<>();

    @Test
    void logsInWithThePasswordOutsideTheCommandLine() {
        answer(0);
        new CloudFoundry(properties("advisor-cloud", "secret", true), commands).open(workspace()).close();

        String space = runs.get(2).get(2);
        assertThat(runs.subList(0, 3)).containsExactly(List.of("cf", "api", API, "--skip-ssl-validation"),
                List.of("cf", "auth"), List.of("cf", "create-space", space, "-o", "advisor-cloud"));
        assertThat(runs).noneMatch(args -> args.contains("secret"));
        assertThat(environments.get(1)).containsEntry("CF_USERNAME", "advisor-cloud")
            .containsEntry("CF_PASSWORD", "secret");
        assertThat(environments.get(2)).doesNotContainKeys("CF_USERNAME", "CF_PASSWORD");
        assertThat(runs.getLast()).containsSequence("delete-space", space);
    }

    @Test
    void stopsWhenTheLoginFails() {
        answer(1);
        assertThatThrownBy(
                () -> new CloudFoundry(properties("advisor-cloud", "wrong", false), commands).open(workspace()))
            .hasMessageContaining("cf auth");
        assertThat(runs).noneMatch(args -> args.contains("create-space"));
    }

    @Test
    void requiresThePasswordWithAUsername() {
        assertThatThrownBy(() -> new CloudFoundry(properties("advisor-cloud", "", false), commands).open(workspace()))
            .hasMessageContaining("password");
    }

    @Test
    void keepsTheTestCopyOutOfTheEurekaRegistryAndExplainsAFailedStart() throws Exception {
        when(commands.run(any(), any(), any(Duration.class), any())).thenAnswer(call -> {
            List<String> args = call.getArgument(3);
            runs.add(args);
            return switch (args.get(1)) {
                case "start" -> new Commands.Result(1, "FAILED");
                case "logs" -> new Commands.Result(0, "x [APP/PROC/WEB/0] OUT Exit status 137");
                default -> new Commands.Result(0, "");
            };
        });
        var deployment = new CloudFoundry(properties("advisor-cloud", "secret", true), commands).open(workspace());
        assertThatThrownBy(() -> deployment.push(null, null, "11", true))
            .hasMessage("cf start failed: the application exited with status 137");

        assertThat(runs).contains(List.of("cf", "set-env", "verify", "EUREKA_CLIENT_REGISTERWITHEUREKA", "false"),
                List.of("cf", "set-env", "verify", "EUREKA_CLIENT_FETCHREGISTRY", "false"));
        assertThat(state.resolve("cf-failure.log")).content().contains("FAILED", "Exit status 137");
    }

    @Test
    void explainsWhyAnAppDidNotStart() {
        assertThat(CloudFoundry.reason("APPLICATION FAILED TO START")).isEqualTo("the application failed to start");
        assertThat(CloudFoundry.reason("[CELL/SSHD/0] OUT Exit status 0"))
            .isEqualTo("the application was not healthy within 180 seconds");
    }

    private void answer(int authExitCode) {
        when(commands.run(any(), any(), any(Duration.class), any())).thenAnswer(call -> {
            List<String> args = call.getArgument(3);
            runs.add(args);
            environments.add(call.getArgument(1));
            return new Commands.Result(args.equals(List.of("cf", "auth")) ? authExitCode : 0, "");
        });
    }

    private CloudProperties properties(String username, String password, boolean skipSsl) {
        return new CloudProperties(true, false, false, state, state, "", "", List.of(), List.of(), "advisor-cloud",
                API, state.resolve("missing.json"), username, password, skipSsl, false, List.of());
    }

    private Workspace workspace() {
        return new Workspace(mock(Repository.class), state.resolve("checkout"), state);
    }

}
