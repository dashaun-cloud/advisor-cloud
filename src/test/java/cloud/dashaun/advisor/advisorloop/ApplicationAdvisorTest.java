package cloud.dashaun.advisor.advisorloop;

import java.nio.file.Files;
import java.nio.file.Path;

import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.verification.BuildTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApplicationAdvisorTest {

    private static final String UPGRADE = "-Dcommand=upgrade-plan apply --squash-all";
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
        advisor.apply(checkout);
        verify(tools).systemMaven(eq(checkout), any(), anyString(), eq(PATCH));
    }

    @Test
    void stopsWhenTheUpgradeFails() {
        when(tools.systemMaven(eq(checkout), any(), anyString(), eq(UPGRADE)))
                .thenReturn(new Commands.Result(1, "[ERROR] Could not apply the upgrade plan"));
        assertThatThrownBy(() -> advisor.apply(checkout)).hasMessageContaining("upgrade-plan apply");
    }

}
