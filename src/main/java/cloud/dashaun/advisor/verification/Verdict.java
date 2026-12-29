package cloud.dashaun.advisor.verification;

import java.util.List;

public record Verdict(List<Stage> stages) {

    public record Stage(String name, String outcome, String detail) {
    }

    public boolean passed() {
        if (stages.stream().anyMatch(stage -> "failed".equals(stage.outcome()))) {
            return false;
        }
        if (passedStage("Deploy") && passedStage("Smoke")) {
            return true;
        }
        return stages.stream().anyMatch(stage -> "Deploy".equalsIgnoreCase(stage.name())
                && "skipped".equals(stage.outcome()))
                && stages.stream().anyMatch(stage -> "passed".equals(stage.outcome()));
    }

    private boolean passedStage(String name) {
        return stages.stream().anyMatch(stage -> name.equalsIgnoreCase(stage.name()) && "passed".equals(stage.outcome()));
    }

    public String markdown() {
        var result = new StringBuilder("| Stage | Result | Detail |\n| --- | --- | --- |\n");
        for (Stage stage : stages) {
            result.append("| ").append(stage.name()).append(" | ").append(stage.outcome()).append(" | ")
                    .append(stage.detail()).append(" |\n");
        }
        return result.toString();
    }

}
