package com.homecare.discovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.discovery.config.DiscoverySecurityConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class DiscoveryServiceSecurityTest {

    @LocalServerPort
    private int port;

    @Autowired
    private WebApplicationContext context;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void healthIsPublicWhileDashboardAndRegistryRequireBasicAuth() throws Exception {
        var health = http.send(
                HttpRequest.newBuilder(URI.create(url("/actuator/health"))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"UP\"");

        for (String protectedPath : new String[] {"/", "/eureka/apps", "/actuator/info"}) {
            var unauth = http.send(
                    HttpRequest.newBuilder(URI.create(url(protectedPath))).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(unauth.statusCode()).isEqualTo(401);

            var badAuth = http.send(
                    HttpRequest.newBuilder(URI.create(url(protectedPath)))
                            .header("Authorization", basic("eureka-test", "wrong-pass"))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(badAuth.statusCode()).isEqualTo(401);
        }

        var dashboard = http.send(
                HttpRequest.newBuilder(URI.create(url("/")))
                        .header("Authorization", basic("eureka-test", "eureka-test-password"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(dashboard.statusCode()).isEqualTo(200);
    }

    @Test
    void authorizedEurekaClientRegistersAndCsrfRemainsEnabledOutsideEurekaPath() throws Exception {
        String registrationPayload = """
                {
                  "instance": {
                    "instanceId": "review-service:test-1",
                    "hostName": "127.0.0.1",
                    "app": "REVIEW-SERVICE",
                    "ipAddr": "127.0.0.1",
                    "status": "UP",
                    "port": {"$": 8086, "@enabled": "true"},
                    "dataCenterInfo": {
                      "@class": "com.netflix.appinfo.InstanceInfo$DefaultDataCenterInfo",
                      "name": "MyOwn"
                    }
                  }
                }
                """;

        var unauthRegister = http.send(
                HttpRequest.newBuilder(URI.create(url("/eureka/apps/REVIEW-SERVICE")))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(registrationPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauthRegister.statusCode()).isEqualTo(401);

        var register = http.send(
                HttpRequest.newBuilder(URI.create(url("/eureka/apps/REVIEW-SERVICE")))
                        .header("Authorization", basic("eureka-test", "eureka-test-password"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(registrationPayload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(register.statusCode()).isEqualTo(204);

        var lookup = http.send(
                HttpRequest.newBuilder(URI.create(url("/eureka/apps/REVIEW-SERVICE")))
                        .header("Authorization", basic("eureka-test", "eureka-test-password"))
                        .header("Accept", "application/json")
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(lookup.statusCode()).isEqualTo(200);
        assertThat(lookup.body()).contains("review-service:test-1");

        // Verify CSRF stays enabled for non-/eureka/** paths while /eureka/** accepts CSRF-less client requests.
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        mvc.perform(post("/").with(user("eureka-test").roles("EUREKA_ADMIN")))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectsBlankCredentialsAndWeakDefaultPasswordInProdProfile() {
        var config = new DiscoverySecurityConfig();
        var encoder = new BCryptPasswordEncoder();
        var prodEnv = new MockEnvironment().withProperty("spring.profiles.active", "prod");
        prodEnv.setActiveProfiles("prod");

        assertThatThrownBy(() -> config.eurekaUserDetailsService("eureka", " ", encoder, new MockEnvironment()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> config.eurekaUserDetailsService(
                        "eureka", "change_me_local_eureka_password", encoder, prodEnv))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> config.eurekaUserDetailsService("homecare", "123456", encoder, prodEnv))
                .isInstanceOf(IllegalStateException.class);
    }

    private String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    private static String basic(String username, String password) {
        String encoded = Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        return "Basic " + encoded;
    }
}
