package cloud.dashaun.advisor.advisorpromote;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.Reply;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.advisorpromote.GatekeeperJudges.Triage;
import cloud.dashaun.advisor.advisorpromote.GatekeeperVerdict.Decision;
import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.Evidence;
import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.FinalDecision;
import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.Testing;
import cloud.dashaun.advisor.advisorpromote.PrEvaluationState.TriageDecision;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.agent.Agent;
import org.springframework.ai.agent.ExecutionContext;
import org.springframework.ai.agent.ExecutionContextPropagation;
import org.springframework.ai.agent.RunIdentification;
import org.springframework.ai.agent.graph.GraphAgent;
import org.springframework.ai.agent.graph.NodeListener;
import org.springframework.ai.agent.graph.builtins.AgentNodes;
import org.springframework.ai.graph.Graph;
import org.springframework.ai.graph.Node;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;

/**
 * Evaluates one pull request:
 *
 * <pre>
 * collectContext -> hardStopCheck -> triage -> primaryJudge -> [coJudge] -> deterministicGate
 * deterministicGate -> merge | requestChanges | humanInTheLoop
 * </pre>
 *
 * Any node that records an escalation reason sends the run to {@code humanInTheLoopNode}, which opens an issue.
 */
@Component
class PrGatekeeperGraph {

    private static final Logger log = LoggerFactory.getLogger(PrGatekeeperGraph.class);
    private static final Pattern CLOSES = Pattern.compile("(?i)\\b(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?):?\\s+#(\\d{1,9})\\b");
    private final PullRequestApi pullRequests;
    private final ForgeApi forge;
    private final GatekeeperRules rules;
    private final GatekeeperJudges judges;
    private final ArtifactOrigins origins;
    private final SecretScan secrets;
    private final GatekeeperProperties properties;
    private final CloudProperties cloud;
    private final GraphAgent<PrEvaluationState, PrEvaluationState> agent;

    PrGatekeeperGraph(PullRequestApi pullRequests, ForgeApi forge, GatekeeperRules rules, GatekeeperJudges judges,
            ArtifactOrigins origins, SecretScan secrets, GatekeeperProperties properties, CloudProperties cloud,
            List<NodeListener> listeners) {
        this.pullRequests = pullRequests;
        this.forge = forge;
        this.rules = rules;
        this.judges = judges;
        this.origins = origins;
        this.secrets = secrets;
        this.properties = properties;
        this.cloud = cloud;
        var builder = GraphAgent.builder(graph()).name("pr-gatekeeper");
        listeners.forEach(builder::listener);
        this.agent = builder.build();
    }

    PrEvaluationState evaluate(Repository repository, int number, Testing testing, Integer escalationIssue) {
        // Stream model responses: the gateway's proxy drops requests that stay silent for 100 seconds.
        try (var run = agent.run(PrEvaluationState.start(repository, number, testing, escalationIssue),
                RunIdentification.random(), true)) {
            return run.output();
        }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Pull request evaluation interrupted", e);
        }
    }

    private Graph<PrEvaluationState, PrEvaluationState> graph() {
        var collectContext = node("collectContextNode", this::collectContext);
        var hardStopCheck = node("hardStopCheckNode", state -> state.escalate(rules.hardStops(state)));
        var triage = node("triageNode", this::triage);
        var primaryJudge = node("primaryJudgeNode", this::primaryJudge);
        var coJudge = node("coJudgeNode", this::coJudge);
        var deterministicGate = node("deterministicGateNode", this::deterministicGate);
        var merge = node("mergeNode", this::merge);
        var requestChanges = node("requestChangesNode", this::requestChanges);
        var humanInTheLoop = node("humanInTheLoopNode", this::humanInTheLoop);

        // Edges are tested in the order they are declared.
        return Graph.builder().inputType(PrEvaluationState.class).outputType(PrEvaluationState.class).build(g -> g
                .edge(g.start, collectContext)
                .edge(collectContext, hardStopCheck)
                .conditionalEdge(hardStopCheck, humanInTheLoop, PrEvaluationState::escalated)
                .edge(hardStopCheck, triage)
                .conditionalEdge(triage, humanInTheLoop, PrEvaluationState::escalated)
                .edge(triage, primaryJudge)
                .conditionalEdge(primaryJudge, humanInTheLoop, PrEvaluationState::escalated)
                .conditionalEdge(primaryJudge, g.end, PrEvaluationState::waiting)
                .conditionalEdge(primaryJudge, coJudge, rules::needsCoJudge)
                .edge(primaryJudge, deterministicGate)
                .conditionalEdge(coJudge, humanInTheLoop, PrEvaluationState::escalated)
                .conditionalEdge(coJudge, g.end, PrEvaluationState::waiting)
                .edge(coJudge, deterministicGate)
                .conditionalEdge(deterministicGate, merge, state -> state.finalDecision() == FinalDecision.MERGE)
                .conditionalEdge(deterministicGate, g.end, PrEvaluationState::waiting)
                .conditionalEdge(deterministicGate, requestChanges,
                        state -> state.finalDecision() == FinalDecision.REQUEST_CHANGES)
                .edge(deterministicGate, humanInTheLoop)
                .conditionalEdge(merge, humanInTheLoop, PrEvaluationState::escalated)
                .edge(merge, g.end)
                .edge(requestChanges, g.end)
                .edge(humanInTheLoop, g.end));
    }

    private static Node<PrEvaluationState, PrEvaluationState> node(String name, UnaryOperator<PrEvaluationState> action) {
        return node(name, (state, context) -> action.apply(state));
    }

    private static Node<PrEvaluationState, PrEvaluationState> node(String name,
            BiFunction<PrEvaluationState, ExecutionContext, PrEvaluationState> action) {
        return AgentNodes.builder(name).inputType(PrEvaluationState.class).outputType(PrEvaluationState.class)
                .action(action).build();
    }

    private PrEvaluationState collectContext(PrEvaluationState state) {
        var repo = state.repository();
        var pr = pullRequests.get(repo, state.prNumber());
        var files = pullRequests.files(repo, pr.number());
        var counted = files.stream().filter(file -> !rules.generated(file.path())).toList();
        var issue = CLOSES.matcher(pr.body());
        // Standards come from the base commit, so a pull request cannot rewrite the rules it is judged by.
        var standards = new StringBuilder();
        for (String name : List.of("AGENTS.md", "CONTRIBUTING.md")) {
            String text = pullRequests.file(repo, name, pr.baseSha());
            if (text != null) {
                standards.append("# ").append(name).append("\n\n").append(text).append("\n\n");
            }
        }
        String diff = pullRequests.diff(repo, pr.number());
        boolean override = pr.labels().contains(properties.overrideLabel()) && properties.reviewer()
                .equalsIgnoreCase(pullRequests.labeledBy(repo, pr.number(), properties.overrideLabel()));
        return state.withEvidence(new Evidence(pr, files, counted.size(),
                counted.stream().mapToInt(PullRequestApi.ChangedFile::added).sum(),
                counted.stream().mapToInt(PullRequestApi.ChangedFile::deleted).sum(),
                issue.find() ? pullRequests.issue(repo, Integer.parseInt(issue.group(1))) : null,
                standards.isEmpty() ? "None" : standards.toString(), diff,
                pullRequests.checks(repo, pr), pullRequests.staticAnalysis(repo, pr),
                pullRequests.dependencies(repo, pr), secrets.scan(diff), override,
                replies(repo, state.escalationIssue()), origins.describe(diff)));
    }

    /** What the reviewer answered. An escalation mentions the reviewer first, so it never counts as an answer. */
    List<Reply> replies(Repository repo, Integer issue) {
        return issue == null ? List.of() : pullRequests.replies(repo, issue, properties.reviewer()).stream()
                .filter(reply -> !reply.body().startsWith("@" + properties.reviewer())).toList();
    }

    private PrEvaluationState triage(PrEvaluationState state, ExecutionContext context) {
        if (rules.expectedUpgrade(state)) {
            return state.withTriage(TriageDecision.STANDARD_REVIEW);
        }
        // Triage could only send the change back to the person who just answered.
        if (!state.evidence().replies().isEmpty()) {
            return state.withTriage(TriageDecision.MEDIUM_RISK_CONSENSUS);
        }
        Triage triage;
        try {
            triage = ask(judges.triage(), GatekeeperJudges.triagePrompt(state), context, "triage");
        }
        catch (RuntimeException e) {
            // Without triage, use the stricter review.
            log.warn("Triage failed for {}#{}: {}", state.repository().slug(), state.prNumber(), e.getMessage());
            return state.withTriage(TriageDecision.MEDIUM_RISK_CONSENSUS);
        }
        if (triage.decision() == TriageDecision.FAST_ESCALATE) {
            return state.withTriage(TriageDecision.FAST_ESCALATE).escalate(List.of("Triage: " + triage.reason()));
        }
        boolean standard = triage.decision() == TriageDecision.STANDARD_REVIEW && !rules.needsConsensus(state);
        return state.withTriage(standard ? TriageDecision.STANDARD_REVIEW : TriageDecision.MEDIUM_RISK_CONSENSUS);
    }

    private PrEvaluationState primaryJudge(PrEvaluationState state, ExecutionContext context) {
        try {
            return state.withPrimary(ask(judges.primary(state), GatekeeperJudges.judgePrompt(state), context, "primary"));
        }
        catch (RuntimeException e) {
            return judgeFailed(state, properties.models().primaryJudge(), e);
        }
    }

    private PrEvaluationState coJudge(PrEvaluationState state, ExecutionContext context) {
        GatekeeperVerdict verdict;
        try {
            verdict = ask(judges.coJudge(state), GatekeeperJudges.judgePrompt(state), context, "co-judge");
        }
        catch (RuntimeException e) {
            return judgeFailed(state, properties.models().coJudge(), e);
        }
        var judged = state.withCoJudge(verdict);
        Decision primary = state.primaryVerdict().decision();
        return verdict.decision() == primary ? judged
                : judged.escalate(List.of("The judges disagree: " + properties.models().primaryJudge() + " decided "
                        + primary + " and " + properties.models().coJudge() + " decided " + verdict.decision()));
    }

    /** Each agent starts with an empty conversation, so the co-judge never sees the first verdict. */
    private static <O> O ask(Agent<String, O> agent, String prompt, ExecutionContext context, String name) {
        return agent.nestedResult(prompt, context, name, ExecutionContextPropagation.ISOLATED).output();
    }

    /** An unreadable verdict is a reason to escalate. An unreachable model says nothing about the change. */
    private static PrEvaluationState judgeFailed(PrEvaluationState state, String model, RuntimeException e) {
        log.warn("{} gave no usable verdict for {}#{}", model, state.repository().slug(), state.prNumber(), e);
        if (Stream.iterate((Throwable) e, java.util.Objects::nonNull, Throwable::getCause).limit(20)
                .noneMatch(JacksonException.class::isInstance)) {
            return state.decide(FinalDecision.WAIT);
        }
        return state.escalate(List.of(model + " did not return a usable verdict"));
    }

    private PrEvaluationState deterministicGate(PrEvaluationState state) {
        if (state.verdicts().stream().anyMatch(verdict -> verdict.decision() == Decision.REQUEST_CHANGES)) {
            return state.decide(FinalDecision.REQUEST_CHANGES);
        }
        var live = pullRequests.get(state.repository(), state.prNumber());
        var checks = pullRequests.checks(state.repository(), live);
        if (GatekeeperRules.stale(state, live, pullRequests.branchHead(state.repository(), live.base()), checks)) {
            log.info("{}#{} or its target moved. It is tested again", state.repository().slug(), state.prNumber());
            return state.decide(FinalDecision.WAIT);
        }
        var blockers = rules.mergeBlockers(state, live, checks);
        return blockers.isEmpty() ? state.decide(FinalDecision.MERGE) : state.escalate(blockers);
    }

    private PrEvaluationState merge(PrEvaluationState state) {
        var pr = state.evidence().pullRequest();
        forge.comment(state.repository(), pr.number(), null, GatekeeperReport.merge(state, properties, cloud.merge()));
        if (!cloud.merge()) {
            return state;
        }
        // GitHub compares this SHA with the head again, atomically with the merge.
        if (!forge.merge(state.repository(), new ForgeApi.Proposal(pr.number(), pr.branch(), pr.head(), pr.base()))) {
            return state.escalate(List.of("GitHub declined the merge. Check conflicts, branch protection, and approvals"));
        }
        closeEscalation(state);
        if (properties.deleteBranch()) {
            try {
                pullRequests.deleteBranch(state.repository(), pr.branch());
            }
            catch (RuntimeException e) {
                log.warn("Merged {}#{} but kept its branch: {}", state.repository().slug(), pr.number(), e.getMessage());
            }
        }
        return state;
    }

    private void closeEscalation(PrEvaluationState state) {
        Integer issue = state.escalationIssue();
        try {
            if (issue != null && pullRequests.issueOpen(state.repository(), issue)) {
                pullRequests.closeIssue(state.repository(), issue);
            }
        }
        catch (RuntimeException e) {
            log.warn("Merged {}#{} but kept issue {} open: {}", state.repository().slug(), state.prNumber(), issue,
                    e.getMessage());
        }
    }

    private PrEvaluationState requestChanges(PrEvaluationState state) {
        forge.comment(state.repository(), state.prNumber(), null, GatekeeperReport.requestChanges(state, properties));
        return state;
    }

    /** Escalations go to an issue, so the risk can be worked on apart from the pull request. */
    private PrEvaluationState humanInTheLoop(PrEvaluationState state) {
        String body = GatekeeperReport.escalation(state, properties);
        Integer issue = state.escalationIssue();
        if (issue != null && pullRequests.issueOpen(state.repository(), issue)) {
            forge.comment(state.repository(), issue, null, body);
            return state;
        }
        return state.withIssue(pullRequests.openIssue(state.repository(), GatekeeperReport.escalationTitle(state), body,
                List.of(properties.escalationLabel())));
    }

}
