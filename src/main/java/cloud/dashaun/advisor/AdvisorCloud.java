package cloud.dashaun.advisor;

import cloud.dashaun.advisor.repository.CloudProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class AdvisorCloud {

    public static void main(String[] args) {
        var context = SpringApplication.run(AdvisorCloud.class, args);
        if (!context.getBean(CloudProperties.class).run().isEmpty()) {
            System.exit(SpringApplication.exit(context));
        }
    }

}
