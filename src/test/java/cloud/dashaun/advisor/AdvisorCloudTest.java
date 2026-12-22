package cloud.dashaun.advisor;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.modulith.core.ApplicationModules;

@SpringBootTest(properties = {
        "advisor-cloud.enabled=true", "advisor-cloud.advisor-cron=-", "advisor-cloud.verify-cron=-",
        "advisor-cloud.promote-cron=-"
})
class AdvisorCloudTest {

    @Test
    void verifiesModuleDependencies() {
        ApplicationModules.of(AdvisorCloud.class).verify();
    }

}
