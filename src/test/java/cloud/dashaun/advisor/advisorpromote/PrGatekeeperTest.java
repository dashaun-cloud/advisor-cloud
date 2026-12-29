package cloud.dashaun.advisor.advisorpromote;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import cloud.dashaun.advisor.advisorverify.VerificationRecord;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.FailedDeploy;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.PullRequestApi.ChangedFile;
import cloud.dashaun.advisor.repository.PullRequestApi.Check;
import cloud.dashaun.advisor.repository.PullRequestApi.CheckState;
import cloud.dashaun.advisor.repository.PullRequestApi.PullRequest;
import cloud.dashaun.advisor.repository.PullRequestApi.Reply;
import cloud.dashaun.advisor.repository.PullRequestApi.Scan;
import cloud.dashaun.advisor.repository.PullRequestApi.ScanStatus;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import cloud.dashaun.advisor.verification.Verdict;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.agent.graph.NodeEvent.NodeStartedEvent;
import org.springframework.ai.agent.graph.NodeListener;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PrGatekeeperTest {

    private static final String HEAD = "a".repeat(40);
    private static final String MOVED = "b".repeat(40);
    private static final String BASE = "c".repeat(40);
    private static final String JAVA_UPGRADE = """
            diff --git a/pom.xml b/pom.xml
            --- a/pom.xml
            +++ b/pom.xml
            @@ -1 +1 @@
            -<java.version>1.8</java.version>
            +<java.version>11</java.version>
            diff --git a/manifest.yml b/manifest.yml
            --- a/manifest.yml
            +++ b/manifest.yml
            @@ -14 +14 @@
            -    JBP_CONFIG_OPEN_JDK_JRE: '{ jre: { version: 8.0.+ } }'
            +    JBP_CONFIG_OPEN_JDK_JRE: '{ jre: { version: 11.0.+ } }'
            """;
    private static final String TRIAGE = "inkling-2-mini-basalt";
    private static final String DEEPSEEK = "DeepSeek-V4.1-Flash-1214";
    private static final String QWEN = "Qwen4-35B-A3B";
    private static final Scan CLEAN = new Scan(ScanStatus.CLEAN, "Nothing found");

    @TempDir
    Path temp;

    private final Repository repository = new Repository(Repository.Forge.GITHUB, "org/project", "main");
    private final PullRequestApi pullRequests = mock(PullRequestApi.class);
    private final ForgeApi forge = mock(ForgeApi.class);
    private final SecretScan secrets = mock(SecretScan.class);
    private final CloudProperties cloud = mock(CloudProperties.class);
    private final Map<String, String> replies = new HashMap<>();
    private final List<Prompt> prompts = Collections.synchronizedList(new ArrayList<>());
    private final List<String> nodes = Collections.synchronizedList(new ArrayList<>());

    private Workspace workspace;
    private PrGatekeeper gatekeeper;

    @BeforeEach
    void setup() throws Exception {
        workspace = new Workspace(repository, temp.resolve("checkout"), temp);
        var environment = new StandardEnvironment();
        // The documents after the first one belong to profiles.
        environment.getPropertySources().addLast(
                new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).getFirst());
        var properties = Binder.get(environment).bind("advisor-cloud.gatekeeper", GatekeeperProperties.class).get();
        var rules = new GatekeeperRules(properties);
        var graph = new PrGatekeeperGraph(pullRequests, forge, rules,
                new GatekeeperJudges(ChatClient.builder(new FakeGateway()), properties, rules),
                new ArtifactOrigins(properties, rules), secrets, properties, cloud,
                List.of(new NodeListener() {
                    @Override
                    public void onNodeStarted(NodeStartedEvent event) {
                        nodes.add(event.node());
                    }
                }));
        gatekeeper = new PrGatekeeper(pullRequests, forge, graph, rules, properties, cloud);

        when(cloud.merge()).thenReturn(true);
        when(forge.merge(any(), any())).thenReturn(true);
        when(pullRequests.openIssue(any(), any(), any(), any())).thenReturn(99);
        when(pullRequests.diff(repository, 7)).thenReturn("+ return {value};");
        when(pullRequests.issue(repository, 3)).thenReturn("#3 Return the value");
        when(pullRequests.checks(eq(repository), any())).thenReturn(List.of(new Check("build", CheckState.SUCCESS, true)));
        when(pullRequests.staticAnalysis(eq(repository), any())).thenReturn(CLEAN);
        when(pullRequests.dependencies(eq(repository), any())).thenReturn(CLEAN);
        when(secrets.scan(any())).thenReturn(CLEAN);
        when(pullRequests.branchHead(any(), eq("main"))).thenReturn(BASE);
        tested(7, HEAD, BASE, "passed");
        pullRequest(HEAD);
        files(new ChangedFile("src/main/java/Value.java", null, 10, 2));
        replies.put(TRIAGE, triage("STANDARD_REVIEW"));
        replies.put(DEEPSEEK, verdict("MERGE", "LOW", 0.95));
        replies.put(QWEN, verdict("MERGE", "LOW", 0.95));
    }

    @Test
    void asksAnUnreachableJudgeAgainOnlyAfterThePause() {
        when(cloud.retryAfter()).thenReturn(java.time.Duration.ofHours(1));
        replies.remove(DEEPSEEK);
        gatekeeper.review(workspace);
        int asked = models().size();
        gatekeeper.review(workspace);
        assertThat(models()).hasSize(asked);

        when(cloud.retryAfter()).thenReturn(java.time.Duration.ZERO);
        gatekeeper.review(workspace);
        assertThat(models()).hasSizeGreaterThan(asked);
    }

    @Test
    void mergesALowRiskChangeAfterOneJudge() {
        gatekeeper.review(workspace);

        assertThat(nodes).containsExactly("collectContextNode", "hardStopCheckNode", "triageNode", "primaryJudgeNode",
                "deterministicGateNode", "mergeNode");
        assertThat(models()).containsExactly(TRIAGE, DEEPSEEK);
        verify(forge).merge(repository, new ForgeApi.Proposal(7, "feature", HEAD, "main"));
        verify(pullRequests, never()).deleteBranch(any(), any());
        verifyNoIssue();
    }

    @Test
    void opensAnIssueForAHighRiskPathWithoutCallingAModel() {
        files(new ChangedFile(".github/workflows/release.yml", null, 1, 1));
        gatekeeper.review(workspace);

        assertThat(nodes).containsExactly("collectContextNode", "hardStopCheckNode", "humanInTheLoopNode");
        assertThat(prompts).isEmpty();
        assertThat(issue()).contains("@dashaun ", ".github/workflows/release.yml", "#7");
        verifyPullRequestUntouched();
    }

    @Test
    void skipsHighRiskPathsUnderDocs() {
        files(new ChangedFile("docs/software-factory/security.md", null, 10, 0),
                new ChangedFile("docs/software-factory/workflows/security-remediation.md", null, 5, 0));
        gatekeeper.review(workspace);

        assertThat(nodes).containsExactly("collectContextNode", "hardStopCheckNode", "triageNode", "primaryJudgeNode",
                "deterministicGateNode", "mergeNode");
        verify(forge).merge(repository, new ForgeApi.Proposal(7, "feature", HEAD, "main"));
        verifyNoIssue();
    }

    @Test
    void stillFlagsHighRiskPathsOutsideDocs() {
        files(new ChangedFile("docs/security.md", null, 10, 0),
                new ChangedFile("src/main/java/cloud/dashaun/docs/SecurityConfig.java", null, 1, 1));
        gatekeeper.review(workspace);

        assertThat(prompts).isEmpty();
        assertThat(issue()).contains("src/main/java/cloud/dashaun/docs/SecurityConfig.java")
                .doesNotContain("docs/security.md");
        verifyPullRequestUntouched();
    }

    @Test
    void seesTheOldPathOfAMovedFile() {
        files(new ChangedFile("docs/old.txt", "src/main/resources/db/migration/V1__init.sql", 0, 0));
        gatekeeper.review(workspace);
        assertThat(issue()).contains("V1__init.sql");
        verifyPullRequestUntouched();
    }

    @Test
    void opensAnIssueWhenTheJudgesDisagree() {
        replies.put(TRIAGE, triage("MEDIUM_RISK_CONSENSUS"));
        replies.put(QWEN, verdict("REQUEST_CHANGES", "MEDIUM", 0.9));
        gatekeeper.review(workspace);

        assertThat(nodes).endsWith("primaryJudgeNode", "coJudgeNode", "humanInTheLoopNode");
        assertThat(issue()).contains("@dashaun ", "The judges disagree: DeepSeek-V4.1-Flash-1214 decided MERGE and Qwen4-35B-A3B "
                + "decided REQUEST_CHANGES");
        verifyPullRequestUntouched();
    }

    @Test
    void asksTheCoJudgeWithoutShowingItTheFirstVerdict() {
        replies.put(DEEPSEEK, verdict("MERGE", "LOW", 0.6));
        gatekeeper.review(workspace);

        assertThat(models()).containsExactly(TRIAGE, DEEPSEEK, QWEN);
        assertThat(prompts.getLast().getInstructions()).noneMatch(AssistantMessage.class::isInstance);
        assertThat(nodes).endsWith("coJudgeNode", "deterministicGateNode", "mergeNode");
    }

    @Test
    void requiresConsensusForADependencyChangeWhateverTriageSays() {
        files(new ChangedFile("pom.xml", null, 1, 1));
        gatekeeper.review(workspace);
        assertThat(models()).containsExactly(TRIAGE, DEEPSEEK, QWEN);
    }

    @Test
    void waitsWhenTheHeadMovesDuringTheEvaluation() {
        when(pullRequests.get(repository, 7)).thenReturn(pr(HEAD), pr(MOVED));
        gatekeeper.review(workspace);

        assertThat(nodes).endsWith("deterministicGateNode");
        verifyNoIssue();
        verifyPullRequestUntouched();
    }

    @Test
    void waitsWhenTheTargetMovesDuringTheEvaluationAndTriesAgain() {
        when(pullRequests.branchHead(repository, "main")).thenReturn(BASE, MOVED, BASE);
        gatekeeper.review(workspace);
        verifyNoIssue();
        verifyPullRequestUntouched();

        gatekeeper.review(workspace);
        verify(forge).merge(any(), any());
    }

    @Test
    void opensAnIssueWhenAJudgeEvaluatedAnotherCommit() {
        replies.put(DEEPSEEK, verdict("MERGE", "LOW", 0.95).replace(HEAD, MOVED));
        gatekeeper.review(workspace);
        assertThat(issue()).contains("SHA drift", MOVED);
        verifyPullRequestUntouched();
    }

    @Test
    void evaluatesNothingWithoutPassedTestsOfTheCurrentCommits() {
        tested(7, HEAD, MOVED, "passed");
        gatekeeper.review(workspace);
        tested(7, MOVED, BASE, "passed");
        gatekeeper.review(workspace);
        tested(7, HEAD, BASE, "failed");
        gatekeeper.review(workspace);

        assertThat(nodes).isEmpty();
        verifyNoIssue();
        verifyPullRequestUntouched();
    }

    @Test
    void mergesOnePullRequestInARun() {
        var other = new PullRequest(8, "Other", "Fixes #3", "dev", "other", "org/project", HEAD, "main", "base", true,
                false, List.of());
        when(pullRequests.open(repository)).thenReturn(List.of(pr(HEAD), other));
        tested(8, HEAD, BASE, "passed");
        gatekeeper.review(workspace);
        verify(forge, times(1)).merge(any(), any());
        verify(pullRequests, never()).get(repository, 8);
    }

    @Test
    void reviewsAnExpectedAdvisorUpgradeWithOneJudgeAndNoTriage() {
        advisorPushed(HEAD);
        files(new ChangedFile("pom.xml", null, 1, 1), new ChangedFile("manifest.yml", null, 1, 1));
        when(pullRequests.diff(repository, 7)).thenReturn(JAVA_UPGRADE);
        replies.put(DEEPSEEK, verdict("MERGE", "MEDIUM", 0.95));
        gatekeeper.review(workspace);

        assertThat(models()).containsExactly(DEEPSEEK);
        // In the user message a judge takes this for an injection attempt.
        assertThat(prompts.getFirst().getSystemMessage().getText()).contains("the owner's upgrade service");
        assertThat(prompts.getFirst().getUserMessage().getText()).doesNotContain("upgrade service");
        verify(forge).merge(any(), any());
    }

    @Test
    void neverMergesAnAdvisorUpgradeThatTheJudgeRejects() {
        advisorPushed(HEAD);
        files(new ChangedFile("pom.xml", null, 1, 1));
        replies.put(DEEPSEEK, verdict("MERGE", "HIGH", 0.95));
        gatekeeper.review(workspace);
        assertThat(issue()).contains("HIGH risk");
        verify(forge, never()).merge(any(), any());
    }

    @Test
    void escalatesAnAdvisorChangeToAnythingElseInTheManifest() {
        advisorPushed(HEAD);
        files(new ChangedFile("manifest.yml", null, 2, 1));
        when(pullRequests.diff(repository, 7)).thenReturn(JAVA_UPGRADE + "+  memory: 8G\n");
        gatekeeper.review(workspace);
        assertThat(issue()).contains("High-risk paths touched: manifest.yml");
    }

    @Test
    void reviewsAnAdvisorChangeToSourceCodeInFull() {
        advisorPushed(HEAD);
        files(new ChangedFile("pom.xml", null, 1, 1), new ChangedFile("src/main/java/Value.java", null, 1, 1));
        gatekeeper.review(workspace);
        assertThat(models()).containsExactly(TRIAGE, DEEPSEEK, QWEN);
    }

    @Test
    void doesNotTrustACommitAddedToAnAdvisorBranch() {
        advisorPushed(MOVED);
        files(new ChangedFile("manifest.yml", null, 1, 1));
        when(pullRequests.diff(repository, 7)).thenReturn(JAVA_UPGRADE);
        gatekeeper.review(workspace);
        assertThat(issue()).contains("High-risk paths touched: manifest.yml");
    }

    @Test
    void holdsMergesAfterAFailedDeployExceptForTheFix() {
        new FailedDeploy(1, "v0.1.1", 42, true).save(workspace);
        gatekeeper.review(workspace);
        assertThat(nodes).isEmpty();

        new FailedDeploy(1, "v0.1.1", 3, true).save(workspace);
        gatekeeper.review(workspace);
        verify(forge).merge(any(), any());
    }

    @Test
    void mergesATestedRestoreWithoutAJudge() {
        new FailedDeploy(1, "v0.1.1", 42, true).save(workspace);
        StateFiles.write(TrackedChange.restoreFile(workspace), new TrackedChange("feature", HEAD, "main", BASE, true));
        gatekeeper.review(workspace);
        assertThat(prompts).isEmpty();
        verify(forge).merge(repository, new ForgeApi.Proposal(7, "feature", HEAD, "main"));
    }

    @Test
    void informsTheReviewerOfAPipelineChangeAndAsksTwoJudgesInstead() {
        var self = new Repository(Repository.Forge.GITHUB, "dashaun-cloud/advisor-cloud", "main");
        workspace = new Workspace(self, temp.resolve("checkout"), temp);
        var pr = new PullRequest(7, "Pin actions", "Fixes #3", "dev", "feature", self.slug(), HEAD, "main", "base",
                true, false, List.of());
        when(pullRequests.open(self)).thenReturn(List.of(pr));
        when(pullRequests.get(self, 7)).thenReturn(pr);
        when(pullRequests.files(self, 7)).thenReturn(List.of(new ChangedFile(".github/workflows/ci.yml", null, 1, 1)));
        when(pullRequests.diff(self, 7)).thenReturn("+ x");
        when(pullRequests.checks(eq(self), any())).thenReturn(List.of(new Check("build", CheckState.SUCCESS, true)));
        when(pullRequests.staticAnalysis(eq(self), any())).thenReturn(CLEAN);
        when(pullRequests.dependencies(eq(self), any())).thenReturn(CLEAN);
        gatekeeper.review(workspace);

        verify(forge).comment(eq(self), eq(7), isNull(), startsWith("@dashaun For information"));
        assertThat(models()).containsExactly(TRIAGE, DEEPSEEK, QWEN);
        verify(forge).merge(eq(self), any());
        verifyNoIssue();
    }

    @Test
    void waitsWhenAJudgeIsUnreachable() {
        replies.remove(DEEPSEEK);
        gatekeeper.review(workspace);
        assertThat(nodes).endsWith("primaryJudgeNode");
        verifyNoIssue();
        verifyPullRequestUntouched();
    }

    @Test
    void postsFindingsAndNeverMergesWhenAJudgeRequestsChanges() {
        replies.put(DEEPSEEK, verdict("REQUEST_CHANGES", "LOW", 0.9));
        gatekeeper.review(workspace);

        assertThat(nodes).endsWith("deterministicGateNode", "requestChangesNode").doesNotContain("mergeNode");
        var comment = ArgumentCaptor.forClass(String.class);
        verify(forge).comment(eq(repository), eq(7), isNull(), comment.capture());
        assertThat(comment.getValue()).contains("Summary for @\u200bsomeone", "**MAJOR** CORRECTNESS `src/Value.java:4`",
                "Handle null");
        verify(forge, never()).merge(any(), any());
        verifyNoIssue();
    }

    @Test
    void opensAnIssueWhenARequiredCheckDidNotPass() {
        when(pullRequests.checks(eq(repository), any())).thenReturn(List.of(new Check("build", CheckState.PENDING, true)));
        gatekeeper.review(workspace);
        verifyNoIssue();

        when(pullRequests.checks(eq(repository), any())).thenReturn(List.of(new Check("build", CheckState.FAILED, true)));
        gatekeeper.review(workspace);
        assertThat(prompts).isEmpty();
        assertThat(issue()).contains("Required check build is FAILED");
    }

@Test
void waitsForAnOptionalCheckThatStillRuns() {
    when(pullRequests.checks(eq(repository), any())).thenReturn(List.of(new Check("build", CheckState.SUCCESS, true),
            new Check("CodeQL", CheckState.PENDING, false)));
    gatekeeper.review(workspace);
    assertThat(nodes).isEmpty();
    verifyNoIssue();
}

@Test
void opensAnIssueForACredentialWithoutCallingAModel() {
    when(secrets.scan(any())).thenReturn(new Scan(ScanStatus.FLAGGED, "github-pat in src/Value.java"));
    gatekeeper.review(workspace);
    assertThat(prompts).isEmpty();
    assertThat(issue()).contains("looks like a credential: github-pat in src/Value.java");
    verifyPullRequestUntouched();
}

    @Test
    void onlyTheReviewerCanOverrideTheBlastRadius() {
        files(new ChangedFile("src/main/java/Big.java", null, 1000, 600));
        when(pullRequests.get(repository, 7)).thenReturn(pr(HEAD, "gatekeeper-size-override"));
        when(pullRequests.labeledBy(repository, 7, "gatekeeper-size-override")).thenReturn("some-agent");
        gatekeeper.review(workspace);
        assertThat(issue()).contains("Blast radius exceeded: 1 files and 1600 lines");

        when(pullRequests.open(repository)).thenReturn(List.of(pr(HEAD, "gatekeeper-size-override")));
        when(pullRequests.labeledBy(repository, 7, "gatekeeper-size-override")).thenReturn("dashaun");
        gatekeeper.review(workspace);
        verify(forge).merge(any(), any());
    }

    @Test
    void allowsUpToThirtyFilesAndFifteenHundredLinesWithoutOverride() {
        var thirty = new ChangedFile[30];
        for (int i = 0; i < 30; i++) {
            thirty[i] = new ChangedFile("docs/page-" + i + ".md", null, 50, 0);
        }
        files(thirty);
        gatekeeper.review(workspace);
        verify(forge).merge(any(), any());
    }

    @Test
    void ignoresGeneratedFilesInTheBlastRadius() {
        files(new ChangedFile("package-lock.json", null, 9000, 8000), new ChangedFile("src/a.ts", null, 1, 0));
        gatekeeper.review(workspace);
        verify(forge).merge(any(), any());
    }

    @Test
    void opensAnIssueWhenAJudgeReturnsAnIncompleteVerdict() {
        replies.put(DEEPSEEK, "{\"decision\":\"MERGE\",\"evaluated_head_sha\":\"" + HEAD + "\"}");
        gatekeeper.review(workspace);
        assertThat(issue()).contains("DeepSeek-V4.1-Flash-1214 did not return a usable verdict");
        verifyPullRequestUntouched();
    }

    @Test
    void usesTheCoJudgeWhenTriageIsDown() {
        replies.remove(TRIAGE);
        gatekeeper.review(workspace);
        assertThat(models()).containsExactly(TRIAGE, DEEPSEEK, QWEN);
        verify(forge).merge(any(), any());
    }

    @Test
    void opensAnIssueWhenGitHubDeclinesTheMerge() {
        when(forge.merge(any(), any())).thenReturn(false);
        gatekeeper.review(workspace);
        assertThat(nodes).endsWith("mergeNode", "humanInTheLoopNode");
        assertThat(issue()).contains("GitHub declined the merge");
    }

    @Test
    void followsTheMergeSwitch() {
        when(cloud.merge()).thenReturn(false);
        gatekeeper.review(workspace);
        verify(forge).comment(eq(repository), eq(7), isNull(), any());
        verify(forge, never()).merge(any(), any());
    }

    @Test
    void evaluatesAnUnchangedPullRequestOnceAndReusesTheOpenIssue() {
        files(new ChangedFile("Dockerfile", null, 1, 1));
        when(pullRequests.issueOpen(repository, 99)).thenReturn(true);
        gatekeeper.review(workspace);
        gatekeeper.review(workspace);
        verify(pullRequests, times(1)).openIssue(any(), any(), any(), any());
        verify(forge, never()).comment(any(), anyInt(), any(), any());

        pullRequest(MOVED);
        tested(7, MOVED, BASE, "passed");
        gatekeeper.review(workspace);
        verify(pullRequests, times(1)).openIssue(any(), any(), any(), any());
        verify(forge).comment(eq(repository), eq(99), isNull(), any());
    }

    @Test
    void tellsTheJudgeAboutVersionOrigins() {
        gatekeeper.review(workspace);
        assertThat(prompts.getLast().getUserMessage().getText()).contains("BEGIN VERSION ORIGINS", "No four-part versions");
    }

    @Test
    void evaluatesAgainWhenTheReviewerRepliesAndClosesTheIssueAfterTheMerge() {
        replies.put(TRIAGE, triage("MEDIUM_RISK_CONSENSUS"));
        replies.put(QWEN, verdict("REQUEST_CHANGES", "MEDIUM", 0.9));
        gatekeeper.review(workspace);
        assertThat(issue()).contains("Reply on this issue");
        int asked = prompts.size();
        gatekeeper.review(workspace);
        assertThat(prompts).hasSize(asked);

        when(pullRequests.issueOpen(repository, 99)).thenReturn(true);
        reviewerWrote("> quoted text\nThe versions are fine.");
        replies.put(TRIAGE, triage("FAST_ESCALATE"));
        replies.put(QWEN, verdict("MERGE", "LOW", 0.95));
        gatekeeper.review(workspace);

        // The reviewer already answered, so both judges decide and triage cannot send it back.
        assertThat(models().subList(asked, prompts.size())).containsExactly(DEEPSEEK, QWEN);
        assertThat(prompts.getLast().getSystemMessage().getText()).contains("The versions are fine.")
                .doesNotContain("quoted text");
        verify(forge).merge(any(), any());
        verify(pullRequests).closeIssue(repository, 99);
    }

    @Test
    void asksOnceForEachReply() {
        replies.put(DEEPSEEK, verdict("REQUEST_CHANGES", "LOW", 0.9));
        replies.put(QWEN, verdict("MERGE", "LOW", 0.9));
        replies.put(TRIAGE, triage("MEDIUM_RISK_CONSENSUS"));
        when(pullRequests.issueOpen(repository, 99)).thenReturn(true);
        gatekeeper.review(workspace);
        reviewerWrote("Look again.");
        gatekeeper.review(workspace);
        int asked = prompts.size();
        gatekeeper.review(workspace);
        assertThat(prompts).hasSize(asked);
        verify(pullRequests, never()).closeIssue(any(), anyInt());
    }

    @Test
    void doesNotTakeItsOwnEscalationForAReply() {
        files(new ChangedFile("Dockerfile", null, 1, 1));
        when(pullRequests.issueOpen(repository, 99)).thenReturn(true);
        gatekeeper.review(workspace);
        reviewerWrote("@dashaun Advisor Promote stopped before merging #7");
        gatekeeper.review(workspace);
        verify(forge, never()).comment(any(), anyInt(), any(), any());
    }

    @Test
    void aReplyDoesNotLiftAHardStop() {
        files(new ChangedFile("Dockerfile", null, 1, 1));
        when(pullRequests.issueOpen(repository, 99)).thenReturn(true);
        gatekeeper.review(workspace);
        assertThat(issue()).doesNotContain("Reply on this issue");
        reviewerWrote("Merge it.");
        gatekeeper.review(workspace);
        assertThat(prompts).isEmpty();
        verify(forge, never()).merge(any(), any());
    }

    @Test
    void leavesDraftsAlone() {
        var pr = pr(HEAD);
        when(pullRequests.open(repository)).thenReturn(List.of(
                new PullRequest(7, pr.title(), pr.body(), "dev", "feature", "org/project", HEAD, "main", "base", true,
                        true, List.of())));
        gatekeeper.review(workspace);
        assertThat(nodes).isEmpty();
    }

    @Test
    void doesNotMarkAMissingLinkedIssueAsUnavailable() {
        var pr = new PullRequest(7, "Run sweep every 5 minutes", "Changes the default sweep interval from 1h to 5m.",
                "dev", "feature", "org/project", HEAD, "main", "base", true, false, List.of());
        when(pullRequests.open(repository)).thenReturn(List.of(pr));
        when(pullRequests.get(repository, 7)).thenReturn(pr);
        gatekeeper.review(workspace);

        assertThat(prompts.getLast().getSystemMessage().getText()).contains("missing linked issue is not missing evidence");
        assertThat(prompts.getLast().getUserMessage().getText()).contains("BEGIN LINKED ISSUE")
                .doesNotContain("UNAVAILABLE: no linked issue");
        verify(forge).merge(repository, new ForgeApi.Proposal(7, "feature", HEAD, "main"));
    }

    @Test
    void reEvaluatesACachedEscalationWhenGatekeeperPolicyChanges() throws Exception {
        files(new ChangedFile("docs/software-factory/security.md", null, 10, 0));
        when(pullRequests.issueOpen(repository, 99)).thenReturn(true);
        var env = new StandardEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("override", Map.of("advisor-cloud.gatekeeper.docs-paths", "")));
        env.getPropertySources().addLast(
                new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).getFirst());
        var oldConfig = Binder.get(env).bind("advisor-cloud.gatekeeper", GatekeeperProperties.class).get();
        var oldRules = new GatekeeperRules(oldConfig);
        var oldGraph = new PrGatekeeperGraph(pullRequests, forge, oldRules,
                new GatekeeperJudges(ChatClient.builder(new FakeGateway()), oldConfig, oldRules),
                new ArtifactOrigins(oldConfig, oldRules), secrets, oldConfig, cloud, List.of());
        new PrGatekeeper(pullRequests, forge, oldGraph, oldRules, oldConfig, cloud).review(workspace);
        verify(pullRequests).openIssue(any(), any(), any(), any());
        gatekeeper.review(workspace);
        verify(forge).merge(repository, new ForgeApi.Proposal(7, "feature", HEAD, "main"));
        verify(pullRequests).closeIssue(repository, 99);
    }

    private void reviewerWrote(String body) {
        when(pullRequests.replies(repository, 99, "dashaun")).thenReturn(List.of(new Reply(1, "2026-12-22T20:00:00Z", body)));
    }

    private void tested(int number, String head, String base, String deploy) {
        StateFiles.write(temp.resolve("verification-" + number + ".json"), new VerificationRecord(number, head, base,
                new Verdict(List.of(new Verdict.Stage("Deploy", deploy, ""), new Verdict.Stage("Smoke", "passed", ""))),
                1, 1));
    }

    private void advisorPushed(String head) {
        StateFiles.write(TrackedChange.file(workspace), new TrackedChange("feature", head, "main", BASE, true));
    }

    private void pullRequest(String head) {
        when(pullRequests.open(repository)).thenReturn(List.of(pr(head)));
        when(pullRequests.get(repository, 7)).thenReturn(pr(head));
    }

    private void files(ChangedFile... files) {
        when(pullRequests.files(repository, 7)).thenReturn(List.of(files));
    }

    private static PullRequest pr(String head, String... labels) {
        return new PullRequest(7, "Return the value", "Fixes #3", "dev", "feature", "org/project", head, "main", "base",
                true, false, List.of(labels));
    }

    private String issue() {
        var body = ArgumentCaptor.forClass(String.class);
        verify(pullRequests).openIssue(eq(repository), eq("Review needed for PR #7: Return the value"), body.capture(),
                eq(List.of("needs-human-review")));
        return body.getValue();
    }

    private void verifyNoIssue() {
        verify(pullRequests, never()).openIssue(any(), any(), any(), any());
    }

    private void verifyPullRequestUntouched() {
        verify(forge, never()).comment(any(), anyInt(), any(), any());
        verify(forge, never()).comment(any(), anyInt(), anyLong(), any());
        verify(forge, never()).merge(any(), any());
    }

    private List<String> models() {
        return prompts.stream().map(prompt -> prompt.getOptions().getModel()).toList();
    }

    private static String triage(String decision) {
        return "{\"decision\":\"" + decision + "\",\"reason\":\"Small change\"}";
    }

    private static String verdict(String decision, String risk, double confidence) {
        boolean merge = decision.equals("MERGE");
        String finding = merge ? "" : """
                {"severity":"MAJOR","category":"CORRECTNESS","file":"src/Value.java","line":4,
                 "evidence":"value may be null","required_action":"Handle null"}""";
        return """
                {"evaluated_head_sha":"%s","decision":"%s","risk_tier":"%s","confidence":%s,
                 "gates":{"ci_tests_passed":true,"quality_gate_passed":true,"sbom_and_cve_clean":true,
                 "no_high_risk_paths":true,"within_blast_radius":true,"tests_not_weakened":true,
                 "acceptance_criteria_met":%s},
                 "findings":[%s],"missing_evidence":[],"pr_comment_markdown":"Summary for @someone"}
                """.formatted(HEAD, decision, risk, confidence, merge, finding);
    }

    /** Answers by model alias, the way the gateway routes. */
    private class FakeGateway implements ChatModel {

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            String reply = replies.get(prompt.getOptions().getModel());
            if (reply == null) {
                throw new IllegalStateException("Model is down");
            }
            return new ChatResponse(List.of(new Generation(new AssistantMessage(reply))));
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.defer(() -> Flux.just(call(prompt)));
        }

    }

}
