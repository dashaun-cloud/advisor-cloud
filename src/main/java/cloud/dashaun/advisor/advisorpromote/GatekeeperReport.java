package cloud.dashaun.advisor.advisorpromote;

import java.util.List;

import cloud.dashaun.advisor.advisorpromote.GatekeeperVerdict.Finding;

/**
 * Markdown for pull request comments and escalation issues. Model and pull request text cannot mention people.
 */
final class GatekeeperReport {

    private static final int LIMIT = 60_000;

    private GatekeeperReport() {
    }

    static String merge(PrEvaluationState state, GatekeeperProperties properties, boolean merging) {
        return limit("### Advisor Promote: approved\n\nCommit `" + state.evidence().headSha() + "` passed every gate. "
                + (merging ? "Requesting the merge." : "Automatic merging is disabled.") + "\n\n"
                + verdicts(state, properties) + findings(state, false));
    }

    static String requestChanges(PrEvaluationState state, GatekeeperProperties properties) {
        return limit("### Advisor Promote: changes requested\n\nCommit `" + state.evidence().headSha()
                + "` was not merged.\n\n" + verdicts(state, properties) + comments(state) + findings(state, false));
    }

    static String escalationTitle(PrEvaluationState state) {
        String title = "Review needed for PR #" + state.prNumber() + ": "
                + inline(state.evidence().pullRequest().title());
        return title.length() > 200 ? title.substring(0, 200) : title;
    }

    static String escalation(PrEvaluationState state, GatekeeperProperties properties) {
        var body = new StringBuilder("@").append(properties.reviewer()).append(" Advisor Promote stopped before merging #")
                .append(state.prNumber()).append(" at commit `").append(state.evidence().headSha())
                .append("`. The pull request itself is unchanged.\n\n**Risk tier:** ").append(riskTier(state))
                .append("\n\n**Why it stopped**\n\n");
        state.escalationReasons().forEach(reason -> body.append("- ").append(inline(reason)).append('\n'));
        body.append('\n').append(verdicts(state, properties)).append(findings(state, true));
        body.append("**Ways forward**\n\n");
        // Rules in code stopped the change before triage, and no reply lifts those.
        if (state.triageDecision() != null) {
            body.append("- Reply on this issue. The judges read the replies of @\u200b").append(properties.reviewer())
                    .append(" and review the pull request again.\n");
        }
        body.append("- Reduce the risk: split the work into smaller pull requests, or move the high-risk part into its own.\n")
                .append("- Take another approach: describe it here, then close the pull request.\n")
                .append("- Push a fix to the pull request. New commits are evaluated on the next run.\n")
                .append("- Review the pull request and merge it manually.\n");
        if (state.escalationReasons().stream().anyMatch(reason -> reason.startsWith("Blast radius"))) {
            body.append("- Accept the size: add the `").append(properties.overrideLabel())
                    .append("` label to the pull request. Only @\u200b").append(properties.reviewer())
                    .append(" can apply it, and it does not lift any other stop.\n");
        }
        return limit(body.toString());
    }

    private static String riskTier(PrEvaluationState state) {
        return state.verdicts().stream().map(GatekeeperVerdict::riskTier).max(Enum::compareTo).map(Enum::name)
                .orElse("not rated, no judge completed a review");
    }

    private static String verdicts(PrEvaluationState state, GatekeeperProperties properties) {
        if (state.verdicts().isEmpty()) {
            return "";
        }
        var table = new StringBuilder("| Judge | Decision | Risk | Confidence | Failed gates |\n| --- | --- | --- | --- | --- |\n");
        row(table, properties.models().primaryJudge(), state.primaryVerdict());
        row(table, properties.models().coJudge(), state.coJudgeVerdict());
        return table.append('\n').toString();
    }

    private static void row(StringBuilder table, String model, GatekeeperVerdict verdict) {
        if (verdict != null) {
            var failed = verdict.gates().failed();
            table.append("| ").append(model).append(" | ").append(verdict.decision()).append(" | ")
                    .append(verdict.riskTier()).append(" | ").append(verdict.confidence()).append(" | ")
                    .append(failed.isEmpty() ? "none" : String.join(", ", failed)).append(" |\n");
        }
    }

    private static String comments(PrEvaluationState state) {
        var result = new StringBuilder();
        for (var verdict : state.verdicts()) {
            if (verdict.prCommentMarkdown() != null && !verdict.prCommentMarkdown().isBlank()) {
                result.append(quiet(verdict.prCommentMarkdown())).append("\n\n");
            }
        }
        return result.toString();
    }

    private static String findings(PrEvaluationState state, boolean blockingOnly) {
        List<Finding> findings = state.verdicts().stream().flatMap(verdict -> verdict.findings().stream())
                .filter(finding -> !blockingOnly || finding.blocking()).toList();
        if (findings.isEmpty()) {
            return "";
        }
        var result = new StringBuilder("**Findings**\n\n");
        for (Finding finding : findings) {
            result.append("- **").append(finding.severity()).append("** ").append(finding.category());
            if (finding.file() != null) {
                result.append(" `").append(inline(finding.file()).replace("`", ""))
                        .append(finding.line() == null ? "" : ":" + finding.line()).append('`');
            }
            result.append(": ").append(inline(finding.evidence())).append(" **Required:** ")
                    .append(inline(finding.requiredAction())).append('\n');
        }
        return result.append('\n').toString();
    }

    private static String inline(String text) {
        return text == null ? "" : quiet(text).replaceAll("\\s+", " ").strip();
    }

    private static String quiet(String text) {
        return text.replace("@", "@\u200b");
    }

    private static String limit(String text) {
        return text.length() > LIMIT ? text.substring(0, LIMIT) + "\n\n(truncated)" : text;
    }

}
