package cloud.dashaun.advisor.advisorpromote;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import cloud.dashaun.advisor.repository.PullRequestApi.Check;
import cloud.dashaun.advisor.repository.PullRequestApi.CheckState;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.PullRequestApi.ScanStatus;
import cloud.dashaun.advisor.advisorpromote.GatekeeperVerdict.Decision;
import cloud.dashaun.advisor.advisorpromote.GatekeeperVerdict.RiskTier;
import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.TriageDecision;
import cloud.dashaun.advisor.repository.Repository;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

/**
 * The gates that no model can talk its way through.
 */
@Component
class GatekeeperRules {

    private static final Pattern JAVA_VERSION_LINE = Pattern.compile(
            "[+-]\\s*(?:-\\s*)?[\"']?(?:JBP_CONFIG_OPEN_JDK_JRE|BP_JVM_VERSION|BP_JAVA_VERSION)[\"']?\\s*:.*");
    private static final Pattern MANIFEST = Pattern.compile("(?:.*/)?manifest[^/]*\\.ya?ml");
    private final GatekeeperProperties properties;
    private final AntPathMatcher paths = new AntPathMatcher();

    GatekeeperRules(GatekeeperProperties properties) {
        this.properties = properties;
        this.paths.setCaseSensitive(false);
    }

    boolean buildFile(String path) {
        return matches(properties.advisorPaths(), path);
    }

    boolean generated(String path) {
        return matches(properties.generatedPaths(), path);
    }

    /**
     * An upgrade that Advisor Cloud pushed itself and that only touches what upgrades touch. It gets a lighter
     * review. Its tests, checks, and scans stay required.
     */
    boolean expectedUpgrade(PrEvaluationState state) {
        return state.testing().advisorChange() && state.evidence().paths().stream()
                .allMatch(path -> MANIFEST.matcher(path).matches() ? onlyJavaVersion(state.evidence().unifiedDiff(), path)
                        : matches(properties.advisorPaths(), path));
    }

    /** Whether the repository is part of this pipeline. Its risky changes need two judges and no person. */
    boolean self(Repository repository) {
        return properties.selfRepositories().stream().anyMatch(repository.slug()::equalsIgnoreCase);
    }

    List<String> highRiskPaths(PrEvaluationState state) {
        return state.evidence().paths().stream()
                .filter(path -> !matches(properties.docsPaths(), path))
                .filter(path -> matches(properties.highRiskPaths(), path))
                .toList();
    }

    private static boolean onlyJavaVersion(String diff, String path) {
        if (diff == null) {
            return false;
        }
        boolean inFile = false;
        boolean inHunk = false;
        boolean found = false;
        for (String line : diff.split("\n")) {
            if (line.startsWith("diff --git ")) {
                inFile = line.equals("diff --git a/" + path + " b/" + path);
                inHunk = false;
            }
            else if (inFile && line.startsWith("@@")) {
                inHunk = true;
            }
            else if (inHunk && (line.startsWith("+") || line.startsWith("-"))) {
                if (!JAVA_VERSION_LINE.matcher(line.stripTrailing()).matches()) {
                    return false;
                }
                found = true;
            }
        }
        return found;
    }

    boolean needsConsensus(PrEvaluationState state) {
        if (expectedUpgrade(state)) {
            return false;
        }
        return self(state.repository()) && !highRiskPaths(state).isEmpty() || state.evidence().paths().stream().anyMatch(path -> matches(properties.consensusPaths(), path));
    }

    boolean needsCoJudge(PrEvaluationState state) {
        var verdict = state.primaryVerdict();
        if (expectedUpgrade(state)) {
            return verdict.decision() == Decision.MERGE && verdict.confidence() < properties.minConfidence();
        }
        return state.triageDecision() == TriageDecision.MEDIUM_RISK_CONSENSUS
                || verdict.decision() == Decision.MERGE
                && (verdict.confidence() < properties.minConfidence() || verdict.riskTier() == RiskTier.MEDIUM);
    }

    List<String> hardStops(PrEvaluationState state) {
        var evidence = state.evidence();
        var pr = evidence.pullRequest();
        var reasons = new ArrayList<String>();
        if (!state.repository().slug().equalsIgnoreCase(pr.headRepository())) {
            reasons.add("The change comes from a fork");
        }
        if (!state.testing().verdict().passed()) {
            reasons.add("The Cloud Foundry tests did not pass");
        }
        var risky = highRiskPaths(state);
        if (!risky.isEmpty() && !expectedUpgrade(state) && !self(state.repository())) {
            reasons.add("High-risk paths touched: " + String.join(", ", risky));
        }
        int lines = evidence.linesAdded() + evidence.linesDeleted();
        if (!evidence.blastRadiusOverride()
                && (evidence.filesCounted() > properties.maxFiles() || lines > properties.maxNetLines())) {
            reasons.add("Blast radius exceeded: %d files and %d lines changed (limits: %d files, %d lines)"
                    .formatted(evidence.filesCounted(), lines, properties.maxFiles(), properties.maxNetLines()));
        }
        String diff = evidence.unifiedDiff();
        if (diff == null || diff.length() > properties.maxDiffChars()) {
            reasons.add("The diff is too large for the judges to read in full");
        }
        reasons.addAll(checkProblems(evidence.ciChecks()));
        if (evidence.secretScanStatus().status() == ScanStatus.FLAGGED) {
            reasons.add("The change adds what looks like a credential: "
                    + evidence.secretScanStatus().detail().replace("\n", ", "));
        }
        if (evidence.sbomAndVexStatus().status() == ScanStatus.FLAGGED) {
            reasons.add("The change adds a dependency with an unmitigated CRITICAL or HIGH vulnerability");
        }
        return reasons;
    }

    /** Whether the evidence is out of date, so the change has to be tested and evaluated again. */
    static boolean stale(PrEvaluationState state, PullRequest live, String liveBase, List<Check> liveChecks) {
        return !live.head().equals(state.evidence().headSha()) || !liveBase.equals(state.testing().base())
                || !live.open() || live.draft() || !live.base().equals(state.evidence().pullRequest().base())
                || pending(liveChecks);
    }

    /** Optional checks count too: a code scan that still runs is evidence the judges would miss. */
    static boolean pending(List<Check> checks) {
        return checks.stream().anyMatch(check -> check.state() == CheckState.PENDING);
    }

    /** Reasons not to merge, given the pull request and checks as they are on GitHub now. */
    List<String> mergeBlockers(PrEvaluationState state, PullRequest live, List<Check> liveChecks) {
        var reasons = new ArrayList<String>();
        for (var verdict : state.verdicts()) {
            if (verdict.decision() != Decision.MERGE) {
                reasons.add("A judge decided " + verdict.decision());
            }
            if (verdict.riskTier() == RiskTier.HIGH) {
                reasons.add("A judge rated the change HIGH risk");
            }
            if (!verdict.gates().failed().isEmpty()) {
                reasons.add("Failed gates: " + String.join(", ", verdict.gates().failed()));
            }
            if (!verdict.missingEvidence().isEmpty()) {
                reasons.add("Missing evidence: " + String.join("; ", verdict.missingEvidence()));
            }
            if (verdict.findings().stream().anyMatch(GatekeeperVerdict.Finding::blocking)) {
                reasons.add("A judge reported BLOCKER or MAJOR findings");
            }
            if (!live.head().equals(verdict.evaluatedHeadSha())) {
                reasons.add("SHA drift: the judge evaluated " + verdict.evaluatedHeadSha() + " and the live head is "
                        + live.head());
            }
        }
        reasons.addAll(checkProblems(liveChecks));
        return reasons.stream().distinct().toList();
    }

    private static List<String> checkProblems(List<Check> checks) {
        if (checks.isEmpty()) {
            return List.of("No CI checks reported for the head commit");
        }
        return checks.stream().filter(Check::required).filter(check -> check.state() != CheckState.SUCCESS)
                .map(check -> "Required check " + check.name() + " is " + check.state()).toList();
    }

    private boolean matches(List<String> patterns, String path) {
        return patterns != null && patterns.stream().anyMatch(pattern -> paths.match(pattern, path));
    }

}
