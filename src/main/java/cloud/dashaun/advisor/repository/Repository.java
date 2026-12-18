package cloud.dashaun.advisor.repository;

public record Repository(Forge forge, String slug, String defaultBranch) {

    public enum Forge {
        GITHUB, GITLAB
    }

    public Repository {
        if (!slug.matches("[A-Za-z0-9_][A-Za-z0-9_.-]*(/[A-Za-z0-9_][A-Za-z0-9_.-]*)+")) {
            throw new IllegalArgumentException("Invalid repository path");
        }
    }

    public String cloneUrl() {
        return "https://" + (forge == Forge.GITHUB ? "github.com" : "gitlab.com") + "/" + slug + ".git";
    }

}
