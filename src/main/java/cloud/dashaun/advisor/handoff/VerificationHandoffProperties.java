package cloud.dashaun.advisor.handoff;

import java.util.List;
import java.util.Optional;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Explicit allowlist configuration for external verification handoffs.
 * No personal or unregistered repositories are enabled by default.
 */
@ConfigurationProperties("advisor-cloud.handoff")
public record VerificationHandoffProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("") String apiToken,
        List<RegisteredProject> projects) {

    public VerificationHandoffProperties {
        apiToken = apiToken == null ? "" : apiToken;
        projects = projects == null ? List.of() : List.copyOf(projects);
    }

    public Optional<RegisteredProject> findRegistered(String repository) {
        if (repository == null || repository.isBlank()) {
            return Optional.empty();
        }
        String target = repository.trim();
        return projects.stream()
                .filter(project -> project.repository().equalsIgnoreCase(target))
                .findFirst();
    }

    public enum ReleaseOwner {
        ADVISOR_PROMOTE,
        EXTERNAL
    }

    public record RegisteredProject(
            String repository,
            @DefaultValue("main") String defaultBranch,
            @DefaultValue("EXTERNAL") ReleaseOwner releaseOwner,
            List<String> requiredChecks,
            @DefaultValue("true") boolean enabled) {

        public RegisteredProject {
            if (repository == null || repository.isBlank()) {
                throw new IllegalArgumentException("Registered project repository must not be blank");
            }
            repository = repository.trim();
            defaultBranch = defaultBranch == null || defaultBranch.isBlank() ? "main" : defaultBranch.trim();
            releaseOwner = releaseOwner == null ? ReleaseOwner.EXTERNAL : releaseOwner;
            requiredChecks = requiredChecks == null ? List.of() : List.copyOf(requiredChecks);
        }
    }
}
