package cloud.dashaun.advisor;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.scheduling.annotation.Scheduled;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(60)
class ShutdownTest {

    @Test
    void finishesARunningJobAndStartsNoOther() throws Exception {
        var context = new SpringApplicationBuilder(AdvisorCloud.class, SlowJob.class).run(
                "--advisor-cloud.enabled=false", "--server.port=0",
                "--spring.lifecycle.timeout-per-shutdown-phase=1s");
        var job = context.getBean(SlowJob.class);
        assertThat(job.started.await(10, TimeUnit.SECONDS)).isTrue();
        context.close();
        assertThat(job.finished).hasValue(1);
        assertThat(job.runs).hasValue(1);
    }

    static class SlowJob {

        final CountDownLatch started = new CountDownLatch(1);
        final AtomicInteger runs = new AtomicInteger();
        final AtomicInteger finished = new AtomicInteger();

        @Scheduled(fixedRate = 500)
        void run() throws InterruptedException {
            runs.incrementAndGet();
            started.countDown();
            // Longer than the shutdown phase, like a job that is testing a repository.
            Thread.sleep(4000);
            finished.incrementAndGet();
        }

    }

}
