package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import cloud.dashaun.advisor.repository.Fleet.Workspace;
import org.springframework.stereotype.Component;

@Component
public class GitWorkspace {

    private final Commands commands;
    private final CloudProperties properties;

    GitWorkspace(Commands commands, CloudProperties properties) {
        this.commands = commands;
        this.properties = properties;
    }

    public void fetch(Workspace workspace) {
        try {
            Files.createDirectories(workspace.checkout());
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        local(workspace, "init", "--quiet");
        local(workspace, "config", "remote.origin.url", workspace.repository().cloneUrl());
        remote(workspace, "fetch", "--quiet", "--prune", "--tags", workspace.repository().cloneUrl(),
                "+refs/heads/*:refs/remotes/origin/*").require("Fetch repository");
    }

    public String branch(Workspace workspace, String branch) {
        var result = raw(workspace, Map.of(), "rev-parse", "--verify", "refs/remotes/origin/" + branch + "^{commit}");
        return result.passed() ? result.output().strip() : null;
    }

    public String tagCommit(Workspace workspace, String tag) {
        var result = raw(workspace, Map.of(), "rev-parse", "--verify", "refs/tags/" + tag + "^{commit}");
        return result.passed() ? result.output().strip() : null;
    }

    public void checkout(Workspace workspace, String sha) {
        local(workspace, "checkout", "--force", "--detach", sha);
        local(workspace, "reset", "--hard", sha);
        local(workspace, "clean", "-ffdx");
    }

    public boolean ancestor(Workspace workspace, String from, String to) {
        var result = raw(workspace, Map.of(), "merge-base", "--is-ancestor", from, to);
        if (result.exitCode() > 1) {
            result.require("Check Git ancestry");
        }
        return result.passed();
    }

    public boolean mergeForTest(Workspace workspace, String base) {
        return raw(workspace, Map.of(), "merge", "--no-commit", "--no-ff", base).passed();
    }

    public boolean conflicts(Workspace workspace, String base, String head) {
        var result = raw(workspace, Map.of(), "merge-tree", "--write-tree", base, head);
        if (result.exitCode() > 1) {
            result.require("Check for conflicts");
        }
        return !result.passed();
    }

    public List<String> changedFiles(Workspace workspace, String from, String to) {
        return local(workspace, "diff", "--name-only", "--no-renames", from, to).lines().toList();
    }

    /** Text of a file at a commit, or null when it does not exist. */
    public String file(Workspace workspace, String commit, String path) {
        var result = raw(workspace, Map.of(), "show", commit + ":" + path);
        return result.passed() ? result.output() : null;
    }

    /** The release tag before a commit, or null when there is none. */
    public String previousTag(Workspace workspace, String sha) {
        var result = raw(workspace, Map.of(), "describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", sha + "^");
        return result.passed() ? result.output().strip() : null;
    }

    /** Creates a commit on top of {@code parent} with the files of {@code source}, without changing the checkout. */
    public String restore(Workspace workspace, String source, String parent, String message) {
        return local(workspace, "commit-tree", "--no-gpg-sign", source + "^{tree}", "-p", parent, "-m", message);
    }

    public String head(Workspace workspace) {
        return local(workspace, "rev-parse", "HEAD");
    }

    public void commitChanges(Workspace workspace) {
        local(workspace, "add", "-u", "--", ".");
        var diff = raw(workspace, Map.of(), "diff", "--cached", "--quiet");
        if (diff.exitCode() == 1) {
            local(workspace, "commit", "--no-gpg-sign", "-m", "Apply Spring Application Advisor changes");
        }
        else {
            diff.require("Inspect Advisor changes");
        }
    }

    public void pushProposal(Workspace workspace, String branch, String sha) {
        remote(workspace, "push", workspace.repository().cloneUrl(), sha + ":refs/heads/" + branch).require("Push proposal");
    }

    public void pushTag(Workspace workspace, String tag, String sha) {
        remote(workspace, "push", workspace.repository().cloneUrl(), sha + ":refs/tags/" + tag).require("Push release tag");
    }

    private String local(Workspace workspace, String... args) {
        return raw(workspace, Map.of(), args).require("git " + args[0]);
    }

    private Commands.Result remote(Workspace workspace, String... args) {
        boolean github = workspace.repository().forge() == Repository.Forge.GITHUB;
        String token = github ? properties.githubToken() : properties.gitlabToken();
        if (token.isBlank()) {
            throw new IllegalStateException("Forge credentials are missing");
        }
        String user = github ? "x-access-token" : "oauth2";
        String authorization = Base64.getEncoder().encodeToString((user + ":" + token).getBytes(StandardCharsets.UTF_8));
        return raw(workspace, Map.of("GIT_CONFIG_COUNT", "1", "GIT_CONFIG_KEY_0", "http.extraHeader",
                "GIT_CONFIG_VALUE_0", "Authorization: Basic " + authorization, "GIT_TERMINAL_PROMPT", "0"), args);
    }

    private Commands.Result raw(Workspace workspace, Map<String, String> environment, String... args) {
        var command = new ArrayList<>(List.of("git", "-c", "core.hooksPath=/dev/null", "-c",
                "user.name=Advisor Cloud", "-c", "user.email=advisor-cloud@users.noreply.github.com",
                "-c", "http.followRedirects=false"));
        command.addAll(List.of(args));
        return commands.run(workspace.checkout(), environment, Duration.ofMinutes(5), command);
    }

}
