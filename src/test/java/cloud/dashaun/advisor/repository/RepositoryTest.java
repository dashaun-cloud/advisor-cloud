package cloud.dashaun.advisor.repository;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static cloud.dashaun.advisor.repository.Repository.Forge.GITHUB;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RepositoryTest {

    @ParameterizedTest
    @ValueSource(strings = { "org/project", "org/.github", "org/org.github.io", "group/subgroup/project", "org/..name" })
    void acceptsForgePaths(String slug) {
        assertThat(new Repository(GITHUB, slug, "main").slug()).isEqualTo(slug);
    }

    @ParameterizedTest
    @ValueSource(strings = { "org", "org/", "/project", "org/.", "org/..", "../project", "org/../project", "org/-project",
            "org/a b" })
    void rejectsUnsafePaths(String slug) {
        assertThatThrownBy(() -> new Repository(GITHUB, slug, "main")).isInstanceOf(IllegalArgumentException.class);
    }

}
