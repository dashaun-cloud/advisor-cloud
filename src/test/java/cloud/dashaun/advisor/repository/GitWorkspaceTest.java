package cloud.dashaun.advisor.repository;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import cloud.dashaun.advisor.repository.Fleet.Workspace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class GitWorkspaceTest {

    @TempDir
    Path temp;

    private final Commands commands = new Commands();
    private final GitWorkspace git = new GitWorkspace(commands, mock(CloudProperties.class));
    private Workspace workspace;

    @BeforeEach
    void setup() {
        workspace = new Workspace(mock(Repository.class), temp, temp);
        git("init", "--quiet", "-b", "main");
    }

    @Test
    void restoresTheFilesOfTheReleaseBeforeTheBadOne() throws Exception {
        String good = commit("app.txt", "good");
        git("tag", "v0.1.0");
        commit("app.txt", "bad");
        String bad = commit("extra.txt", "bad");
        git("tag", "v0.1.1");

        assertThat(git.previousTag(workspace, bad)).isEqualTo("v0.1.0");
        assertThat(git.previousTag(workspace, good)).isNull();
        assertThat(git.changedFiles(workspace, good, bad)).containsExactly("app.txt", "extra.txt");

        String restored = git.restore(workspace, good, bad, "Restore v0.1.0");
        assertThat(git.changedFiles(workspace, good, restored)).isEmpty();
        assertThat(git.ancestor(workspace, bad, restored)).isTrue();
        assertThat(git.head(workspace)).isEqualTo(bad);
    }

    @Test
    void findsConflictsWithoutTouchingTheCheckout() throws Exception {
        String base = commit("app.txt", "base");
        String main = commit("app.txt", "main");
        git("checkout", "--quiet", base);
        String conflicting = commit("app.txt", "change");
        git("checkout", "--quiet", base);
        String compatible = commit("other.txt", "change");

        assertThat(git.conflicts(workspace, main, conflicting)).isTrue();
        assertThat(git.conflicts(workspace, main, compatible)).isFalse();
        assertThat(git.head(workspace)).isEqualTo(compatible);
    }

    @Test
    void readsAFileAtAGivenCommit() throws Exception {
        String first = commit(".advisor-cloud.properties", "tests-check=test\n");
        String second = commit(".advisor-cloud.properties", "deploy=false\n");

        assertThat(git.file(workspace, first, ".advisor-cloud.properties")).isEqualTo("tests-check=test\n");
        assertThat(git.file(workspace, second, ".advisor-cloud.properties")).isEqualTo("deploy=false\n");
        assertThat(git.file(workspace, first, "missing.properties")).isNull();
    }

    private String commit(String file, String content) throws IOException {
        Files.writeString(temp.resolve(file), content);
        git("add", file);
        git("commit", "--quiet", "--no-gpg-sign", "-m", content);
        return git.head(workspace);
    }

    private void git(String... args) {
        var command = new ArrayList<>(List.of("git", "-c", "user.name=Test", "-c", "user.email=test@example.com"));
        command.addAll(List.of(args));
        commands.run(temp, Map.of(), Duration.ofMinutes(1), command).require(args[0]);
    }

}
