package cloud.dashaun.advisor;

import java.util.ArrayList;
import java.util.List;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Job;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RunNowTest {

    private final List<String> ran = new ArrayList<>();

    @Test
    void runsRequestedJobsInOrder() {
        runNow("loop", "verify", "loop").run(null);
        assertThat(ran).containsExactly("loop", "verify", "loop");
    }

    @Test
    void runsNothingWhenNoJobIsRequested() {
        runNow().run(null);
        assertThat(ran).isEmpty();
    }

    @Test
    void rejectsUnknownJobsBeforeRunningAny() {
        assertThatThrownBy(() -> runNow("loop", "typo").run(null)).hasMessageContaining("[loop, traffic, verify]");
        assertThat(ran).isEmpty();
    }

    private RunNow runNow(String... requested) {
        var properties = mock(CloudProperties.class);
        when(properties.run()).thenReturn(List.of(requested));
        return new RunNow(properties, List.of(job("loop"), job("verify"), job("traffic")));
    }

    private Job job(String name) {
        return new Job() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public void run() {
                ran.add(name);
            }
        };
    }

}
