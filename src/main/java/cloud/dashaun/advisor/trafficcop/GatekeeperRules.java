package cloud.dashaun.advisor.trafficcop;

import java.util.ArrayList;
import java.util.List;

import cloud.dashaun.advisor.repository.PullRequestApi.Check;
import cloud.dashaun.advisor.repository.PullRequestApi.CheckState;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.PullRequestApi.ScanStatus;
import cloud.dashaun.advisor.trafficcop.GatekeeperVerdict.Decision;
import cloud.dashaun.advisor.trafficcop.GatekeeperVerdict.RiskTier;
import cloud.dashaun.advisor.trafficcop.PrEvaluationState.TriageDecision;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

/**
 * The gates that no model can talk its way through.
 */
@Component
class GatekeeperRules {

    private final GatekeeperProperties properties;
    private final AntPathMatcher paths = new AntPathMatcher();

    GatekeeperRules(GatekeeperProperties properties) {
        this.properties = properties;
        this.paths.setCaseSensitive(false);
    }

    boolean generated(String path) {
        return matches(properties.generatedPaths(), path);
    }

    boolean needsConsensus(PrEvaluationState state) {
        return state.evidence().paths().stream().anyMatch(path -> matches(properties.consensusPaths(), path));
    }

    boolean needsCoJudge(PrEvaluationState state) {
        var verdict = state.primaryVerdict();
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
        var risky = evidence.paths().stream().filter(path -> matches(properties.highRiskPaths(), path)).toList();
        if (!risky.isEmpty()) {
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
            reasons.add("The secret scan needs a human look (see the repository Security tab)");
        }
        if (evidence.sbomAndVexStatus().status() == ScanStatus.FLAGGED) {
            reasons.add("The change adds a dependency with an unmitigated CRITICAL or HIGH vulnerability");
        }
        return reasons;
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
        if (!live.head().equals(state.evidence().headSha())) {
            reasons.add("The pull request received new commits during the evaluation");
        }
        if (!live.open() || live.draft() || !live.base().equals(state.evidence().pullRequest().base())) {
            reasons.add("The pull request was closed, converted to a draft, or retargeted during the evaluation");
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
        return patterns.stream().anyMatch(pattern -> paths.match(pattern, path));
    }

}
