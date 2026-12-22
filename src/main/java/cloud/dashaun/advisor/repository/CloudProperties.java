package cloud.dashaun.advisor.repository;

import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param verifyPullRequests whether to build, deploy, and test pull requests that Advisor Cloud did not create
 */
@ConfigurationProperties("advisor-cloud")
public record CloudProperties(boolean enabled, boolean merge, boolean release, Path data, Path mavenHome,
        String githubToken, String gitlabToken, List<String> githubOrgs, List<String> gitlabGroups,
        String cfOrg, String cfApi, Path cfConfig, String cfUsername, String cfPassword, boolean cfSkipSslValidation,
        boolean verifyPullRequests, List<String> run) {

    public boolean cfLogin() {
        return cfUsername != null && !cfUsername.isBlank();
    }

}
