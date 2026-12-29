package cloud.dashaun.advisor.advisorpromote;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("advisor-cloud.gatekeeper")
record GatekeeperProperties(boolean enabled, Models models, Duration modelTimeout, double minConfidence, int maxFiles,
        int maxNetLines, int maxDiffChars, String overrideLabel, String escalationLabel, String reviewer, String nexusUrl,
        boolean deleteBranch, List<String> selfRepositories, List<String> advisorPaths, List<String> highRiskPaths,
        List<String> docsPaths, List<String> consensusPaths, List<String> generatedPaths) {

    record Models(String triage, String primaryJudge, String coJudge) {
    }

}
