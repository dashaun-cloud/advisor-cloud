package cloud.dashaun.advisor.advisorpromote;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import cloud.dashaun.advisor.repository.PullRequestApi.ChangedFile;
import cloud.dashaun.advisor.repository.PullRequestApi.Check;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.PullRequestApi.Reply;
import cloud.dashaun.advisor.repository.PullRequestApi.Scan;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.verification.Verdict;

/**
 * State passed between graph nodes. Each node returns a new instance.
 *
 * @param testing the Cloud Foundry test result this evaluation relies on
 * @param evidence what {@code collectContextNode} fetched, null before it runs
 * @param escalationIssue the issue tracking an escalation of this pull request, if there is one
 */
record PrEvaluationState(Repository repository, int prNumber, Testing testing, Evidence evidence,
        TriageDecision triageDecision,
        GatekeeperVerdict primaryVerdict, GatekeeperVerdict coJudgeVerdict, FinalDecision finalDecision,
        List<String> escalationReasons, Integer escalationIssue) {

    enum TriageDecision {
        FAST_ESCALATE, STANDARD_REVIEW, MEDIUM_RISK_CONSENSUS
    }

    enum FinalDecision {
        MERGE, REQUEST_CHANGES, ESCALATE_TO_HUMAN,
        /** Nothing is wrong with the change, but the evaluation has to run again later. */
        WAIT
    }

    /**
     * @param base the target commit the change was tested against
     * @param advisorChange whether the head is the exact commit that Advisor Cloud pushed
     */
    record Testing(String base, Verdict verdict, boolean advisorChange) {
    }

    /**
     * @param linesAdded added lines, without lockfiles and generated SBOMs
     * @param linesDeleted deleted lines, without lockfiles and generated SBOMs
     * @param unifiedDiff the diff, null when GitHub does not serve it
     * @param blastRadiusOverride whether the reviewer applied the override label
     * @param versionOrigins the repositories that added four-part versions come from
     * @param replies what the reviewer wrote on the escalation issue
     */
    record Evidence(PullRequest pullRequest, List<ChangedFile> modifiedFiles, int filesCounted, int linesAdded,
            int linesDeleted, String linkedIssue, String repoStandards, String unifiedDiff, List<Check> ciChecks,
            Scan qualityGateStatus, Scan sbomAndVexStatus, Scan secretScanStatus, boolean blastRadiusOverride,
            List<Reply> replies, String versionOrigins) {

        String headSha() {
            return pullRequest.head();
        }

        /** Every path the change touches, including the old names of moved files. */
        List<String> paths() {
            return modifiedFiles.stream().flatMap(file -> Stream.of(file.path(), file.previousPath()))
                    .filter(path -> path != null).distinct().toList();
        }

    }

    static PrEvaluationState start(Repository repository, int prNumber, Testing testing, Integer escalationIssue) {
        return new PrEvaluationState(repository, prNumber, testing, null, null, null, null, null, List.of(),
                escalationIssue);
    }

    boolean waiting() {
        return finalDecision == FinalDecision.WAIT;
    }

    boolean escalated() {
        return !escalationReasons.isEmpty();
    }

    List<GatekeeperVerdict> verdicts() {
        return Stream.of(primaryVerdict, coJudgeVerdict).filter(verdict -> verdict != null).toList();
    }

    PrEvaluationState withEvidence(Evidence value) {
        return new PrEvaluationState(repository, prNumber, testing, value, triageDecision, primaryVerdict, coJudgeVerdict,
                finalDecision, escalationReasons, escalationIssue);
    }

    PrEvaluationState withTriage(TriageDecision value) {
        return new PrEvaluationState(repository, prNumber, testing, evidence, value, primaryVerdict, coJudgeVerdict,
                finalDecision, escalationReasons, escalationIssue);
    }

    PrEvaluationState withPrimary(GatekeeperVerdict value) {
        return new PrEvaluationState(repository, prNumber, testing, evidence, triageDecision, value, coJudgeVerdict,
                finalDecision, escalationReasons, escalationIssue);
    }

    PrEvaluationState withCoJudge(GatekeeperVerdict value) {
        return new PrEvaluationState(repository, prNumber, testing, evidence, triageDecision, primaryVerdict, value,
                finalDecision, escalationReasons, escalationIssue);
    }

    PrEvaluationState decide(FinalDecision value) {
        return new PrEvaluationState(repository, prNumber, testing, evidence, triageDecision, primaryVerdict, coJudgeVerdict,
                value, escalationReasons, escalationIssue);
    }

    PrEvaluationState escalate(List<String> reasons) {
        if (reasons.isEmpty()) {
            return this;
        }
        var all = new ArrayList<>(escalationReasons);
        all.addAll(reasons);
        return new PrEvaluationState(repository, prNumber, testing, evidence, triageDecision, primaryVerdict, coJudgeVerdict,
                FinalDecision.ESCALATE_TO_HUMAN, List.copyOf(all), escalationIssue);
    }

    PrEvaluationState withIssue(int value) {
        return new PrEvaluationState(repository, prNumber, testing, evidence, triageDecision, primaryVerdict, coJudgeVerdict,
                finalDecision, escalationReasons, value);
    }

}
