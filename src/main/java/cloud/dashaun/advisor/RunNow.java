package cloud.dashaun.advisor;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

import cloud.dashaun.advisor.repository.CloudProperties;
import cloud.dashaun.advisor.repository.Job;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
class RunNow implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(RunNow.class);
    private final List<String> requested;
    private final Map<String, Job> jobs;

    RunNow(CloudProperties properties, List<Job> jobs) {
        this.requested = properties.run();
        this.jobs = jobs.stream().collect(Collectors.toMap(Job::name, Function.identity(), (a, b) -> a, TreeMap::new));
    }

    @Override
    public void run(ApplicationArguments args) {
        for (String name : requested) {
            if (!jobs.containsKey(name)) {
                throw new IllegalArgumentException("Unknown job '" + name + "'. Available jobs: " + jobs.keySet());
            }
        }
        for (String name : requested) {
            log.info("Running {} now", name);
            jobs.get(name).run();
            log.info("Finished {}", name);
        }
    }

}
