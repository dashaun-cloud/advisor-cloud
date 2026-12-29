package cloud.dashaun.advisor.advisorpromote;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.repository.PullRequestApi.Scan;
import cloud.dashaun.advisor.repository.PullRequestApi.ScanStatus;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

class SecretScanTest {

    private static final String DIFF = """
            diff --git a/src/A.java b/src/A.java
            --- a/src/A.java
            +++ b/src/A.java
            @@ -1,2 +1,2 @@
             kept
            -removed
            +first
            diff --git a/config.yml b/config.yml
            --- /dev/null
            +++ b/config.yml
            @@ -0,0 +1,2 @@
            +second
            +++ third
            """;

    private final Commands commands = mock(Commands.class);
    private final SecretScan scan = new SecretScan(commands);
    private Path source;

    @Test
    void scansOnlyAddedLinesAndNamesTheFileOfAFinding() {
        gitleaks(3, "[{\"RuleID\":\"github-pat\",\"StartLine\":2,\"Secret\":\"REDACTED\"}]", List.of("first", "second", "++ third"));
        assertThat(scan.scan(DIFF)).isEqualTo(new Scan(ScanStatus.FLAGGED, "github-pat in config.yml"));
        assertThat(source.getParent()).doesNotExist();
    }

    @Test
    void flagsAFindingWhoseLineIsNotInTheDiff() {
        for (int line : new int[] { 0, 4 }) {
            gitleaks(3, "[{\"RuleID\":\"github-pat\",\"StartLine\":" + line + "}]",
                    List.of("first", "second", "++ third"));
            assertThat(scan.scan(DIFF)).isEqualTo(new Scan(ScanStatus.FLAGGED, "github-pat in an unknown file"));
        }
    }

    @Test
    void neverReportsAnUnreadableReportAsClean() {
        gitleaks(3, "not json", List.of("first", "second", "++ third"));
        assertThat(scan.scan(DIFF).status()).isEqualTo(ScanStatus.UNAVAILABLE);
    }

    @Test
    void isCleanWithoutFindings() {
        gitleaks(0, "[]", List.of("first", "second", "++ third"));
        assertThat(scan.scan(DIFF).status()).isEqualTo(ScanStatus.CLEAN);
    }

    @Test
    void neverReportsAFailedScanAsClean() {
        gitleaks(1, "", List.of("first", "second", "++ third"));
        assertThat(scan.scan(DIFF).status()).isEqualTo(ScanStatus.UNAVAILABLE);

        doThrow(new IllegalStateException("Could not run gitleaks")).when(commands).run(any(), any(), any(), any());
        assertThat(scan.scan(DIFF).status()).isEqualTo(ScanStatus.UNAVAILABLE);
        assertThat(scan.scan(null).status()).isEqualTo(ScanStatus.UNAVAILABLE);
    }

    private void gitleaks(int exitCode, String report, List<String> lines) {
        doAnswer(call -> {
            source = call.getArgument(0);
            assertThat(source.resolve("added-lines.txt")).content().isEqualTo(String.join("\n", lines) + "\n");
            List<String> args = call.getArgument(3);
            assertThat(args).contains("--redact", "--ignore-gitleaks-allow");
            Files.writeString(Path.of(args.get(args.indexOf("--report-path") + 1)), report);
            return new Commands.Result(exitCode, "");
        }).when(commands).run(any(), any(), any(), any());
    }

}
