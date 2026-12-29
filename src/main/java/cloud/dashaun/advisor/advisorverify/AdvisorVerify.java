package cloud.dashaun.advisor.advisorverify;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import cloud.dashaun.advisor.repository.Attempt;
import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Fleet;
import cloud.dashaun.advisor.repository.Fleet.Workspace;
import cloud.dashaun.advisor.repository.ForgeApi;
import cloud.dashaun.advisor.repository.ForgeApi.Proposal;
import cloud.dashaun.advisor.repository.GitWorkspace;
import cloud.dashaun.advisor.repository.Job;
import cloud.dashaun.advisor.repository.PullRequestApi;
import cloud.dashaun.advisor.repository.Repository;
import cloud.dashaun.advisor.repository.StateFiles;
import cloud.dashaun.advisor.repository.TrackedChange;
import cloud.dashaun.advisor.verification.Verdict;
import cloud.dashaun.advisor.verification.Verification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;

@Component
@ConditionalOnProperty(prefix = "advisor-cloud", name = "enabled", havingValue = "true")
class AdvisorVerify implements Job {

    private static final Logger log = LoggerFactory.getLogger(AdvisorVerify.class);
    private static final List<String> UNTRUSTED_BUILD_SCRIPTS = List.of(
            "**/mvnw", "**/mvnw.*", "**/.mvn/**",
            "**/gradlew", "**/gradlew.*", "**/gradle/wrapper/**",
            "ci/**", "**/.advisor-cloud.properties");
    private final Fleet fleet;
    private final ForgeApi forge;
    private final PullRequestApi pullRequests;
    private final GitWorkspace git;
    private final Verification verification;
    private final CloudProperties properties;
    private final AntPathMatcher paths = caseInsensitiveMatcher();

    AdvisorVerify(Fleet fleet, ForgeApi forge, PullRequestApi pullRequests, GitWorkspace git,
            Verification verification, CloudProperties properties) {
        this.fleet = fleet;
        this.forge = forge;
        this.pullRequests = pullRequests;
        this.git = git;
        this.verification = verification;
        this.properties = properties;
    }

    private record Candidate(Proposal proposal, boolean trusted) {
    }

    @Override
    public String name() {
        return "verify";
    }

    @Override
    @Scheduled(cron = "${advisor-cloud.verify-cron}", zone = "UTC")
    public void run() {
        fleet.forEach("advisor-verify", this::verify);
    }

    private void verify(Workspace workspace) {
        verification.cleanUpInterruptedDeployment(workspace);
        for (var candidate : candidates(workspace)) {
            try {
                verify(workspace, candidate);
            }
            catch (RuntimeException e) {
                log.warn("Could not verify {}#{}: {}", workspace.repository().slug(), candidate.proposal().number(),
                        e.getMessage());
            }
        }
    }

    /**
     * The changes Advisor Cloud pushed itself and, when enabled, other pull requests. Verification runs the
     * build code of a change, so forks never qualify.
     */
    private List<Candidate> candidates(Workspace workspace) {
        var repo = workspace.repository();
        var result = new ArrayList<Candidate>();
        var seen = new ArrayList<Proposal>();
        for (var file : List.of(TrackedChange.restoreFile(workspace), TrackedChange.file(workspace))) {
            var change = StateFiles.read(file, TrackedChange.class);
            if (change != null) {
                forge.proposals(repo, change.branch()).stream().filter(change::matches).forEach(proposal -> {
                    if (!seen.contains(proposal)) {
                        seen.add(proposal);
                        result.add(new Candidate(proposal, true));
                    }
                });
            }
        }
        if (properties.verifyPullRequests() && repo.forge() == Repository.Forge.GITHUB && allowedRepo(repo)) {
            pullRequests.open(repo).stream()
                    .filter(pr -> !pr.draft() && repo.slug().equalsIgnoreCase(pr.headRepository())
                            && allowedAuthor(pr.author()))
                    .map(pr -> new Proposal(pr.number(), pr.branch(), pr.head(), pr.base()))
                    .filter(proposal -> !seen.contains(proposal))
                    .forEach(proposal -> {
                        seen.add(proposal);
                        result.add(new Candidate(proposal, false));
                    });
        }
        return result;
    }

    private void verify(Workspace workspace, Candidate candidate) {
        var proposal = candidate.proposal();
        var repo = workspace.repository();
        // Fetch for each change: testing the previous one took minutes.
        git.fetch(workspace);
        String base = git.branch(workspace, proposal.base());
        if (base == null || !proposal.head().equals(git.branch(workspace, proposal.branch()))) {
            return;
        }
        var last = VerificationRecord.read(workspace, proposal.number());
        boolean sameCommits = last != null && last.matches(proposal.number(), proposal.head(), base);
        String attempt = "verify-" + proposal.number();
        String subject = proposal.head() + " " + base;
        if (sameCommits && last.settled() || Attempt.recent(workspace, attempt, subject, properties.retryAfter())) {
            return;
        }

        if (!candidate.trusted() && repo.forge() == Repository.Forge.GITHUB) {
            List<String> blocked = modifiedBuildScripts(repo, proposal.number());
            if (!blocked.isEmpty()) {
                log.warn("Skipping unisolated verification of {}#{}: pull request modifies {}", repo.slug(),
                        proposal.number(), String.join(", ", blocked));
                Verdict result = new Verdict(List.of(new Verdict.Stage("Build scripts", "failed",
                        "Skipped unisolated verification: pull request modifies " + String.join(", ", blocked))));
                Attempt.save(workspace, attempt, subject);
                String report = "### Advisor Verify\n\nHead `" + proposal.head() + "` against target `" + base
                        + "`.\n\n" + result.markdown()
                        + "\nBuilds are not isolated yet. Push a commit without build script changes or verify manually.\n";
                long comment = forge.comment(repo, proposal.number(), last == null ? null : last.commentId(), report);
                forge.status(repo, proposal.head(), false);
                new VerificationRecord(proposal.number(), proposal.head(), base, result, comment,
                        VerificationRecord.MAX_ATTEMPTS).save(workspace);
                return;
            }
        }

        forge.pending(repo, proposal.head(), base);
        String baseSpec = git.file(workspace, base, ".advisor-cloud.properties");
        git.checkout(workspace, proposal.head());
        Verdict result = git.ancestor(workspace, base, proposal.head()) || git.mergeForTest(workspace, base)
                ? verification.run(workspace, proposal.head(), baseSpec == null ? "" : baseSpec, false)
                : new Verdict(List.of(new Verdict.Stage("Merge candidate", "failed", "The target branch has conflicts")));
        Attempt.save(workspace, attempt, subject);
        int attempts = sameCommits && last.attempts() != null ? last.attempts() + 1 : 1;
        String report = "### Advisor Verify\n\nHead `" + proposal.head() + "` tested against target `"
                + base + "`.\n\n" + result.markdown();
        if (!result.passed()) {
            report += "\nAttempt " + attempts + " of " + VerificationRecord.MAX_ATTEMPTS
                    + ". A new commit here or on the target branch starts over.\n";
        }
        long comment = forge.comment(repo, proposal.number(), last == null ? null : last.commentId(), report);
        forge.status(repo, proposal.head(), result.passed());
        new VerificationRecord(proposal.number(), proposal.head(), base, result, comment, attempts).save(workspace);
    }

    private boolean allowedRepo(Repository repo) {
        List<String> allowed = properties.verifyPullRequestRepos();
        return allowed == null || allowed.isEmpty()
                || allowed.stream().anyMatch(entry -> entry.equalsIgnoreCase(repo.slug()));
    }

    private boolean allowedAuthor(String author) {
        List<String> allowed = properties.verifyPullRequestAuthors();
        return allowed == null || allowed.isEmpty()
                || author != null && allowed.stream().anyMatch(entry -> entry.equalsIgnoreCase(author));
    }

    private List<String> modifiedBuildScripts(Repository repo, int number) {
        return pullRequests.files(repo, number).stream()
                .flatMap(file -> Stream.of(file.path(), file.previousPath()))
                .filter(path -> path != null && !path.isBlank())
                .filter(path -> UNTRUSTED_BUILD_SCRIPTS.stream().anyMatch(pattern -> paths.match(pattern, path)))
                .distinct()
                .toList();
    }

    private static AntPathMatcher caseInsensitiveMatcher() {
        var matcher = new AntPathMatcher();
        matcher.setCaseSensitive(false);
        return matcher;
    }

}
