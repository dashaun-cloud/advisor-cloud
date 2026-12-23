package cloud.dashaun.advisor.advisorpromote;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import cloud.dashaun.advisor.repository.Commands;
import cloud.dashaun.advisor.repository.PullRequestApi.Scan;
import cloud.dashaun.advisor.repository.PullRequestApi.ScanStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.FileSystemUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * Looks for credentials in the lines a pull request adds. It works for private repositories, and it needs no access
 * to GitHub's secret scanning alerts, which only repository administrators and security managers can read.
 */
@Component
class SecretScan {

    private static final Logger log = LoggerFactory.getLogger(SecretScan.class);
    private static final int FOUND = 3;
    private final Commands commands;
    private final JsonMapper json = JsonMapper.builder().build();

    SecretScan(Commands commands) {
        this.commands = commands;
    }

    private record Line(String path, String text) {
    }

    Scan scan(String diff) {
        if (diff == null) {
            return unavailable("The diff is not available");
        }
        var added = added(diff);
        Path dir = null;
        try {
            // An empty directory of its own: gitleaks reads its configuration and ignore file from the scanned directory.
            dir = Files.createTempDirectory("secret-scan-");
            Path source = Files.createDirectory(dir.resolve("source"));
            Path report = dir.resolve("report.json");
            Files.write(source.resolve("added-lines.txt"), added.stream().map(Line::text).toList());
            var result = commands.run(source, Map.of(), Duration.ofMinutes(2), List.of("gitleaks", "dir", "--no-banner",
                    "--redact", "--ignore-gitleaks-allow", "--exit-code", String.valueOf(FOUND), "--report-format", "json",
                    "--report-path", report.toString(), source.toString()));
            if (result.passed()) {
                return new Scan(ScanStatus.CLEAN, "gitleaks found no credentials in the added lines");
            }
            if (result.exitCode() != FOUND) {
                log.warn("gitleaks failed (exit {})", result.exitCode());
                return unavailable("The secret scanner failed");
            }
            var findings = new ArrayList<String>();
            for (var finding : json.readTree(Files.readString(report))) {
                // A credential counts even when its line cannot be mapped to a file.
                int line = finding.path("StartLine").asInt(0) - 1;
                findings.add(finding.path("RuleID").asString() + " in "
                        + (line >= 0 && line < added.size() ? added.get(line).path() : "an unknown file"));
            }
            return new Scan(ScanStatus.FLAGGED, findings.stream().distinct().collect(Collectors.joining("\n")));
        }
        catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        catch (RuntimeException e) {
            log.warn("Secret scan failed: {}", e.getMessage());
            return unavailable("The secret scanner could not run");
        }
        finally {
            delete(dir);
        }
    }

    private static List<Line> added(String diff) {
        var lines = new ArrayList<Line>();
        String path = "";
        boolean inHunk = false;
        for (String line : diff.split("\r?\n|\r")) {
            if (line.startsWith("diff --git ")) {
                inHunk = false;
            }
            else if (!inHunk && line.startsWith("+++ ")) {
                path = line.substring(4).replaceFirst("^\"?b/", "").replaceFirst("\"$", "");
            }
            else if (line.startsWith("@@")) {
                inHunk = true;
            }
            else if (inHunk && line.startsWith("+")) {
                lines.add(new Line(path, line.substring(1)));
            }
        }
        return lines;
    }

    private static Scan unavailable(String detail) {
        return new Scan(ScanStatus.UNAVAILABLE, detail);
    }

    private static void delete(Path dir) {
        try {
            FileSystemUtils.deleteRecursively(dir);
        }
        catch (IOException e) {
            log.warn("Could not delete {}", dir);
        }
    }

}
