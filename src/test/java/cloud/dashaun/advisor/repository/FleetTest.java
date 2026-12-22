package cloud.dashaun.advisor.repository;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(60)
class FleetTest {

    @TempDir
    Path data;

    private final CloudProperties properties = mock(CloudProperties.class);
    private final ForgeApi forge = mock(ForgeApi.class);
    private final Fleet fleet = new Fleet(properties, forge);
    private final List<String> visited = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setup() {
        when(properties.data()).thenReturn(data);
        when(properties.githubOrgs()).thenReturn(List.of("org"));
        when(properties.gitlabGroups()).thenReturn(List.of());
        when(forge.repositories(Repository.Forge.GITHUB, "org")).thenReturn(List.of(repository("busy"), repository("free")));
    }

    @Test
    void finishesTheCurrentRepositoryAndStopsThePass() {
        fleet.forEach("promote", Duration.ofSeconds(40), workspace -> {
            fleet.stop();
            visited.add(workspace.repository().slug());
        });
        assertThat(visited).containsExactly("org/busy");
    }

    @Test
    void waitsForABusyRepositoryAfterTheOthers() throws Exception {
        try (var holder = new Holder()) {
            fleet.forEach("promote", Duration.ofSeconds(40), workspace -> {
                visited.add(workspace.repository().slug());
                holder.release();
            });
        }
        assertThat(visited).containsExactly("org/free", "org/busy");
    }

    @Test
    void skipsABusyRepositoryWithoutPatience() throws Exception {
        try (var holder = new Holder()) {
            fleet.forEach("verify", workspace -> visited.add(workspace.repository().slug()));
        }
        assertThat(visited).containsExactly("org/free");
    }

    @Test
    void givesUpWhenTheRepositoryStaysBusy() throws Exception {
        try (var holder = new Holder()) {
            fleet.forEach("promote", Duration.ofMillis(1), workspace -> visited.add(workspace.repository().slug()));
        }
        assertThat(visited).containsExactly("org/free");
    }

    @Test
    void aBusyCheckKeepsTheLockAgainstOtherProcesses() throws Exception {
        try (var holder = new Holder()) {
            fleet.forEach("verify", workspace -> {
            });
            assertThat(lockedForAnotherProcess()).isTrue();
        }
        assertThat(lockedForAnotherProcess()).isFalse();
    }

    private boolean lockedForAnotherProcess() throws Exception {
        Path lock = data.resolve("state/github/org/busy/lock");
        Path source = data.resolve("TryLock.java");
        java.nio.file.Files.writeString(source, """
                public class TryLock {
                    public static void main(String[] args) throws Exception {
                        try (var channel = java.nio.channels.FileChannel.open(java.nio.file.Path.of(args[0]),
                                java.nio.file.StandardOpenOption.WRITE)) {
                            System.exit(channel.tryLock() == null ? 3 : 0);
                        }
                    }
                }
                """);
        int exit = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin/java").toString(),
                source.toString(), lock.toString()).inheritIO().start().waitFor();
        assertThat(exit).isIn(0, 3);
        return exit == 3;
    }

    private static Repository repository(String name) {
        return new Repository(Repository.Forge.GITHUB, "org/" + name, "main");
    }

    /** Another job of this service that works on org/busy until it is released. */
    private class Holder implements AutoCloseable {

        private final CountDownLatch done = new CountDownLatch(1);
        private final Thread thread;

        Holder() throws InterruptedException {
            var started = new CountDownLatch(1);
            thread = Thread.ofVirtual().start(() -> fleet.forEach("holder", workspace -> {
                if (workspace.repository().slug().equals("org/busy")) {
                    started.countDown();
                    try {
                        done.await();
                    }
                    catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            }));
            started.await();
        }

        void release() {
            done.countDown();
        }

        @Override
        public void close() throws InterruptedException {
            release();
            thread.join();
        }

    }

}
