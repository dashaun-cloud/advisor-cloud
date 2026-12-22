package cloud.dashaun.advisor.repository;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ForgeApiTest {

    @Test
    void reusesAnAnswerThatGitHubReportsAsUnchanged() throws Exception {
        var statuses = new ArrayList<Integer>();
        var version = new String[] {"one"};
        var server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/", exchange -> {
            String etag = "\"" + version[0] + "\"";
            exchange.getResponseHeaders().add("ETag", etag);
            boolean same = etag.equals(exchange.getRequestHeaders().getFirst("If-None-Match"));
            byte[] body = ("[{\"value\":\"" + version[0] + "\"}]").getBytes();
            statuses.add(same ? 304 : 200);
            exchange.sendResponseHeaders(same ? 304 : 200, same ? -1 : body.length);
            if (!same) {
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            var properties = mock(CloudProperties.class);
            when(properties.githubToken()).thenReturn("token");
            var forge = new ForgeApi(properties, "http://localhost:" + server.getAddress().getPort());
            assertThat(read(forge)).isEqualTo("one");
            assertThat(read(forge)).isEqualTo("one");
            version[0] = "two";
            assertThat(read(forge)).isEqualTo("two");
            assertThat(statuses).isEqualTo(List.of(200, 304, 200));
        }
        finally {
            server.stop(0);
        }
    }

    private static String read(ForgeApi forge) {
        return forge.list(Repository.Forge.GITHUB, "/things").getFirst().path("value").asString();
    }

}
