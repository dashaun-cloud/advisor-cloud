package cloud.dashaun.advisor.advisorpromote;

import java.util.List;
import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonProperty;

record GatekeeperVerdict(@JsonProperty(value = "evaluated_head_sha", required = true) String evaluatedHeadSha,
        @JsonProperty(value = "decision", required = true) Decision decision,
        @JsonProperty(value = "risk_tier", required = true) RiskTier riskTier,
        @JsonProperty(value = "confidence", required = true) double confidence,
        @JsonProperty(value = "gates", required = true) Gates gates,
        @JsonProperty(value = "findings", required = true) List<Finding> findings,
        @JsonProperty(value = "missing_evidence", required = true) List<String> missingEvidence,
        @JsonProperty(value = "pr_comment_markdown", required = true) String prCommentMarkdown) {

    enum Decision {
        MERGE, REQUEST_CHANGES, ESCALATE_TO_HUMAN
    }

    enum RiskTier {
        LOW, MEDIUM, HIGH
    }

    enum Severity {
        BLOCKER, MAJOR, MINOR, NIT
    }

    enum Category {
        CORRECTNESS, SECURITY, SCOPE, TESTS, ARCHITECTURE, SUPPLY_CHAIN
    }

    record Gates(@JsonProperty(value = "ci_tests_passed", required = true) boolean ciTestsPassed,
            @JsonProperty(value = "quality_gate_passed", required = true) boolean qualityGatePassed,
            @JsonProperty(value = "sbom_and_cve_clean", required = true) boolean sbomAndCveClean,
            @JsonProperty(value = "no_high_risk_paths", required = true) boolean noHighRiskPaths,
            @JsonProperty(value = "within_blast_radius", required = true) boolean withinBlastRadius,
            @JsonProperty(value = "tests_not_weakened", required = true) boolean testsNotWeakened,
            @JsonProperty(value = "acceptance_criteria_met", required = true) boolean acceptanceCriteriaMet) {

        List<String> failed() {
            var failed = new java.util.ArrayList<String>();
            add(failed, ciTestsPassed, "ci_tests_passed");
            add(failed, qualityGatePassed, "quality_gate_passed");
            add(failed, sbomAndCveClean, "sbom_and_cve_clean");
            add(failed, noHighRiskPaths, "no_high_risk_paths");
            add(failed, withinBlastRadius, "within_blast_radius");
            add(failed, testsNotWeakened, "tests_not_weakened");
            add(failed, acceptanceCriteriaMet, "acceptance_criteria_met");
            return failed;
        }

        private static void add(List<String> failed, boolean passed, String name) {
            if (!passed) {
                failed.add(name);
            }
        }

    }

    record Finding(@JsonProperty(value = "severity", required = true) Severity severity,
            @JsonProperty(value = "category", required = true) Category category,
            @JsonProperty("file") String file, @JsonProperty("line") Integer line,
            @JsonProperty(value = "evidence", required = true) String evidence,
            @JsonProperty(value = "required_action", required = true) String requiredAction) {

        Finding {
            Objects.requireNonNull(severity, "severity");
        }

        boolean blocking() {
            return severity == Severity.BLOCKER || severity == Severity.MAJOR;
        }

    }

    // An incomplete verdict fails to parse, and the graph escalates.
    GatekeeperVerdict {
        Objects.requireNonNull(evaluatedHeadSha, "evaluated_head_sha");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(riskTier, "risk_tier");
        Objects.requireNonNull(gates, "gates");
        findings = List.copyOf(findings);
        missingEvidence = List.copyOf(missingEvidence);
        if (!(confidence >= 0 && confidence <= 1)) {
            throw new IllegalArgumentException("confidence must be between 0 and 1");
        }
    }

}
