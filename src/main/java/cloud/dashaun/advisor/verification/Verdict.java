package cloud.dashaun.advisor.verification;

import java.util.List;

public record Verdict(List<Stage> stages) {

    public record Stage(String name, String outcome, String detail) {
    }

    public boolean passed() {
        return stages.stream().noneMatch(stage -> "failed".equals(stage.outcome()))
                && passedStage("Deploy") && passedStage("Smoke");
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
