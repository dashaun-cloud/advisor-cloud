package cloud.dashaun.advisor.repository;

import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("advisor-cloud")
public record CloudProperties(boolean enabled, boolean merge, boolean release, Path data, Path mavenHome,
        String githubToken, String gitlabToken, List<String> githubOrgs, List<String> gitlabGroups,
        String cfOrg, String cfApi, Path cfConfig, List<String> run) {
}
