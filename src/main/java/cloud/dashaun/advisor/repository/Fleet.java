package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import static cloud.dashaun.advisor.repository.Repository.Forge.GITHUB;
import static cloud.dashaun.advisor.repository.Repository.Forge.GITLAB;

@Component
public class Fleet {

    private static final Logger log = LoggerFactory.getLogger(Fleet.class);
    private final CloudProperties properties;
    private final ForgeApi forge;

    Fleet(CloudProperties properties, ForgeApi forge) {
        this.properties = properties;
        this.forge = forge;
    }

    public record Workspace(Repository repository, Path checkout, Path state) {
    }

    public void forEach(String job, Consumer<Workspace> work) {
        var seen = new HashSet<Repository>();
        for (var provider : Repository.Forge.values()) {
            var namespaces = provider == GITHUB ? properties.githubOrgs() : properties.gitlabGroups();
            for (String namespace : namespaces) {
                try {
                    for (Repository repository : forge.repositories(provider, namespace)) {
                        if (seen.add(repository)) {
                            visit(job, repository, work);
                        }
                    }
                }
                catch (RuntimeException e) {
                    log.warn("{} could not enumerate {} {}: {}", job, provider, namespace, e.getMessage());
                }
            }
        }
    }

    private void visit(String job, Repository repository, Consumer<Workspace> work) {
        String namespace = repository.forge() == GITLAB ? "gitlab" : "github";
        Path relative = Path.of(namespace, repository.slug());
        Path state = properties.data().resolve("state").resolve(relative);
        try {
            Files.createDirectories(state);
            try (var channel = FileChannel.open(state.resolve("lock"), StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE); var lock = channel.tryLock()) {
                if (lock == null) {
                    log.info("{} skipped busy repository {}", job, repository.slug());
                }
                else {
                    log.info("{} checking {}", job, repository.slug());
                    work.accept(new Workspace(repository, properties.data().resolve("checkouts").resolve(relative),
                            state));
                }
            }
        }
        catch (OverlappingFileLockException ignored) {
            log.info("{} skipped busy repository {}", job, repository.slug());
        }
        catch (IOException | RuntimeException e) {
            log.warn("{} failed for {}: {}", job, repository.slug(), e.getMessage());
        }
    }

}
