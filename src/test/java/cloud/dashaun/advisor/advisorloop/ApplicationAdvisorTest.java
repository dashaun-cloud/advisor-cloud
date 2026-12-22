package cloud.dashaun.advisor.advisorloop;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.verification.BuildTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApplicationAdvisorTest {

    private static final String UPGRADE = "-Dcommand=upgrade-plan apply";
    private static final String PATCH = "-Dcommand=patch apply";

    @TempDir
    Path checkout;

    private final BuildTools tools = mock(BuildTools.class);
    private final ApplicationAdvisor advisor = new ApplicationAdvisor(tools);

    @BeforeEach
    void setup() throws Exception {
        Files.writeString(checkout.resolve("pom.xml"), "<project/>");
        when(tools.systemMaven(eq(checkout), any(), anyString(), anyString())).thenReturn(new Commands.Result(0, ""));
    }

    @Test
    void appliesPatchesWhenThereIsNoUpgradePlan() {
        when(tools.systemMaven(eq(checkout), any(), anyString(), eq(UPGRADE))).thenReturn(new Commands.Result(1,
                "[INFO] There are no upgrade plans for the provided build configuration\n[INFO] BUILD FAILURE"));
        advisor.apply(checkout, () -> false);
        verify(tools).systemMaven(eq(checkout), any(), anyString(), eq(PATCH));
    }

    @Test
    void leavesPatchesForLaterWhenAnUpgradeStepChangesTheProject() {
        advisor.apply(checkout, () -> true);
        verify(tools).systemMaven(eq(checkout), any(), anyString(), eq(UPGRADE));
        verify(tools, never()).systemMaven(eq(checkout), any(), anyString(), eq(PATCH));
    }

    @Test
    void appliesPatchesWhenTheUpgradeStepChangesNothing() {
        advisor.apply(checkout, () -> false);
        verify(tools).systemMaven(eq(checkout), any(), anyString(), eq(PATCH));
    }

    @ParameterizedTest
    @ValueSource(ints = { 10, 50, 60 })
    void keepsAnUpgradeStepReportedWithAnInformationalExitCode(int code) {
        when(tools.systemMaven(eq(checkout), any(), anyString(), eq(UPGRADE))).thenReturn(exited(code));
        advisor.apply(checkout, () -> true);
        verify(tools, never()).systemMaven(eq(checkout), any(), anyString(), eq(PATCH));
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 30, 70, 100 })
    void stopsOnOtherExitCodes(int code) {
        when(tools.systemMaven(eq(checkout), any(), anyString(), eq(UPGRADE))).thenReturn(exited(code));
        assertThatThrownBy(() -> advisor.apply(checkout, () -> true)).hasMessageContaining("upgrade-plan apply");
    }

    @Test
    void removesTheGradleBridgeBeforeCommitting() throws Exception {
        Files.delete(checkout.resolve("pom.xml"));
        Files.writeString(checkout.resolve("build.gradle"), "");
        when(tools.systemMaven(eq(checkout), any(), any(String[].class))).thenReturn(new Commands.Result(0, ""));
        var committed = new ArrayList<String>();
        advisor.apply(checkout, () -> {
            committed.addAll(List.of(checkout.toFile().list()));
            return false;
        });
        assertThat(committed).containsExactly("build.gradle", "build.gradle");
    }

    @Test
    void stopsWhenTheUpgradeFails() {
        when(tools.systemMaven(eq(checkout), any(), anyString(), eq(UPGRADE)))
                .thenReturn(new Commands.Result(1, "[ERROR] Could not apply the upgrade plan"));
        assertThatThrownBy(() -> advisor.apply(checkout, () -> false)).hasMessageContaining("upgrade-plan apply");
    }

    private static Commands.Result exited(int code) {
        return new Commands.Result(1, "[ERROR] tanzu-spring:advisor: App Advisor exited with code " + code + " -> [Help 1]");
    }

}
