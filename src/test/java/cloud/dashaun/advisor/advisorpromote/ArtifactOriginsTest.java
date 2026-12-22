package cloud.dashaun.advisor.advisorpromote;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ArtifactOriginsTest {

    private static final String DIFF = """
            diff --git a/pom.xml b/pom.xml
            --- a/pom.xml
            +++ b/pom.xml
            @@ -1 +1,2 @@
            -<spring-framework.version>7.0.8.1</spring-framework.version>
            +<spring-framework.version>7.1.1.1</spring-framework.version>
            +<other.version>1.2.3.4</other.version>
            +<logback.version>1.6.10</logback.version>
            diff --git a/application.yml b/application.yml
            --- a/application.yml
            +++ b/application.yml
            @@ -1 +1 @@
            +host: 127.0.0.1
            """;

    private final GatekeeperProperties properties = mock(GatekeeperProperties.class);
    private final List<String> requests = new ArrayList<>();
    private HttpServer server;
    private int status = 200;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/service/rest/v1/", exchange -> {
            String request = exchange.getRequestURI().toString();
            requests.add(request);
            byte[] body = answer(request).getBytes();
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        when(properties.advisorPaths()).thenReturn(List.of("**/pom.xml"));
        when(properties.nexusUrl()).thenReturn("http://localhost:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static String answer(String request) {
        if (request.endsWith("/repositories")) {
            return """
                    [{"name":"spring-enterprise","attributes":{"proxy":{"remoteUrl":"https://packages.broadcom.com/x"}}}]""";
        }
        if (request.contains("continuationToken=50")) {
            return """
                    {"items":[{"repository":"spring-enterprise","group":"org.springframework","name":"spring-web"}],
                    "continuationToken":null}""";
        }
        return request.contains("version=7.1.1.1") ? """
                {"items":[{"repository":"spring-enterprise","group":"org.springframework","name":"spring-core"}],
                "continuationToken":"50"}""" : "{\"items\":[],\"continuationToken\":null}";
    }

    private String describe(String diff) {
        return new ArtifactOrigins(properties, new GatekeeperRules(properties)).describe(diff);
    }

    @Test
    void namesTheRepositoryOfAddedVersionsInBuildFiles() {
        assertThat(describe(DIFF)).isEqualTo("""
                1.2.3.4: not found in Nexus
                7.1.1.1 from spring-enterprise (https://packages.broadcom.com/x): org.springframework:spring-core, \
                org.springframework:spring-web
                """);
        assertThat(requests).noneMatch(request -> request.contains("127.0.0.1") || request.contains("7.0.8.1"));
    }

    @Test
    void asksNothingWithoutAFourPartVersion() {
        assertThat(describe("+1.6.10")).isEqualTo("No four-part versions added");
        assertThat(describe(null)).isEqualTo("No four-part versions added");
        assertThat(requests).isEmpty();
    }

    @Test
    void reportsNexusAsUnavailableInsteadOfFailing() {
        status = 503;
        assertThat(describe(DIFF)).startsWith("UNAVAILABLE");
        when(properties.nexusUrl()).thenReturn("");
        assertThat(describe(DIFF)).startsWith("UNAVAILABLE");
    }

}
