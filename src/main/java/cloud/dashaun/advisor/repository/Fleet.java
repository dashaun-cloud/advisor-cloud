package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import static cloud.dashaun.advisor.repository.Repository.Forge.GITHUB;
import static cloud.dashaun.advisor.repository.Repository.Forge.GITLAB;

@Component
public class Fleet {

    private static final Logger log = LoggerFactory.getLogger(Fleet.class);
    private static final Duration POLL = Duration.ofSeconds(5);
    private final CloudProperties properties;
    private final ForgeApi forge;
    // Closing any channel of a lock file drops this process's lock on it, so jobs in this service check here first.
    private final Set<Path> active = ConcurrentHashMap.newKeySet();
    private volatile boolean stopping;

    Fleet(CloudProperties properties, ForgeApi forge) {
        this.properties = properties;
        this.forge = forge;
    }

    public record Workspace(Repository repository, Path checkout, Path state) {
    }

    /** Jobs finish the repository they are working on. The next start begins a new pass. */
    @EventListener(ContextClosedEvent.class)
    void stop() {
        stopping = true;
    }

    public void forEach(String job, Consumer<Workspace> work) {
        forEach(job, Duration.ZERO, work);
    }

    /**
     * @param patience how long to wait, after all other repositories, for those that another job is working on
     */
    public void forEach(String job, Duration patience, Consumer<Workspace> work) {
        long start = System.nanoTime();
        var seen = new HashSet<Repository>();
        var busy = new ArrayList<Repository>();
        for (var provider : Repository.Forge.values()) {
            var namespaces = provider == GITHUB ? properties.githubOrgs() : properties.gitlabGroups();
            for (String namespace : namespaces) {
                try {
                    for (Repository repository : forge.repositories(provider, namespace)) {
                        if (stopping) {
                            log.info("{} stops before {}", job, repository.slug());
                            return;
                        }
                        if (seen.add(repository) && !visit(job, repository, work)) {
                            busy.add(repository);
                        }
                    }
                }
                catch (RuntimeException e) {
                    log.warn("{} could not enumerate {} {}: {}", job, provider, namespace, e.getMessage());
                }
            }
        }
        if (patience.isPositive()) {
            waitFor(job, busy, patience, work);
        }
        busy.forEach(repository -> log.info("{} skipped busy repository {}", job, repository.slug()));
        log.info("{} finished a pass over {} repositories in {} s", job, seen.size(),
                Duration.ofNanos(System.nanoTime() - start).toSeconds());
    }

    private void waitFor(String job, List<Repository> busy, Duration patience, Consumer<Workspace> work) {
        busy.forEach(repository -> log.info("{} waiting for busy repository {}", job, repository.slug()));
        long start = System.nanoTime();
        while (!stopping && !busy.isEmpty() && System.nanoTime() - start < patience.toNanos()) {
            try {
                Thread.sleep(POLL);
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            busy.removeIf(repository -> visit(job, repository, work));
        }
    }

    /** Returns false when another job is working on the repository. */
    private boolean visit(String job, Repository repository, Consumer<Workspace> work) {
        String namespace = repository.forge() == GITLAB ? "gitlab" : "github";
        Path relative = Path.of(namespace, repository.slug());
        Path state = properties.data().resolve("state").resolve(relative);
        if (!active.add(state)) {
            return false;
        }
        try {
            Files.createDirectories(state);
            try (var channel = FileChannel.open(state.resolve("lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE); var lock = channel.tryLock()) {
                if (lock == null) {
                    return false;
                }
                log.debug("{} checking {}", job, repository.slug());
                work.accept(new Workspace(repository, properties.data().resolve("checkouts").resolve(relative), state));
            }
        }
        catch (IOException | RuntimeException e) {
            log.warn("{} failed for {}: {}", job, repository.slug(), e.getMessage());
        }
        finally {
            active.remove(state);
        }
        return true;
    }

}
