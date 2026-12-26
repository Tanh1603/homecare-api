package com.homecare.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ComposeConfigValidationTest {
    @Test
    void infraComposeAppComposeAndEnvExamplesMatchDiscoveryTopology() throws Exception {
        String infra = Files.readString(Path.of("../../compose.infra.yml"));
        String script = Files.readString(Path.of("../../docker/postgres/init-multiple-dbs.sh"));
        String app = Files.readString(Path.of("../../compose.app.yml"));
        assertThat(infra).contains("rabbitmq:").contains("init-multiple-dbs.sh").doesNotContain("env_file:");
        assertThat(script).contains("household_db", "provider_db",
                "booking_db", "commerce_db", "review_db", "notification_db", "media_db");

        assertThat(app)
                .doesNotContain("9083:9083")
                .contains("- \"9083\"")
                .doesNotContain("8761:8761")
                .contains("discovery-service:")
                .doesNotContain("env_file:")
                .doesNotContain("container_name:")
                .contains("environment:")
                .contains("HOMECARE_ENV:")
                .contains("BOOKING_URL: lb://booking-service")
                .contains("REVIEW_URL: lb://review-service")
                .contains("MEDIA_URL: lb://media-service");

        assertThat(Files.readString(Path.of("../../.env.dev.example"))).contains("HOMECARE_ENV=dev");
        assertThat(Files.readString(Path.of("../../.env.test.example"))).contains("HOMECARE_ENV=test");
        assertThat(Files.readString(Path.of("../../.env.prod.example"))).contains("HOMECARE_ENV=prod");

        String review = app.substring(app.indexOf("\n  review-service:"), app.indexOf("\n  notification-service:"));
        assertThat(review).doesNotContain("commerce-service:\n").doesNotContain("container_name:");

        String discoveryEnv = Files.readString(Path.of("../discovery-service/.env.example"));
        assertThat(discoveryEnv)
                .contains("EUREKA_USERNAME=eureka")
                .contains("EUREKA_PASSWORD=change_me_local_eureka_password")
                .doesNotContain("123456");

        String gatewayEnv = Files.readString(Path.of("../gateway-service/.env.example"));
        assertThat(gatewayEnv)
                .contains("EUREKA_ENABLED=true")
                .contains("BOOKING_URL=lb://booking-service")
                .contains("REVIEW_URL=lb://review-service")
                .contains("MEDIA_URL=lb://media-service");

        String householdEnv = Files.readString(Path.of("../household-service/.env.example"));
        assertThat(householdEnv)
                .contains("EUREKA_ENABLED=true")
                .contains("PROVIDER_GRPC_ADDRESS=discovery:///provider-service")
                .contains("EUREKA_HEALTHCHECK_ENABLED=true");

        String commerceEnv = Files.readString(Path.of("../commerce-service/.env.example"));
        assertThat(commerceEnv)
                .contains("EUREKA_ENABLED=true")
                .contains("PROVIDER_GRPC_ADDRESS=discovery:///provider-service");

        String reviewEnv = Files.readString(Path.of("../review-service/.env.example"));
        assertThat(reviewEnv)
                .contains("EUREKA_ENABLED=true")
                .contains("BOOKING_GRPC_ADDRESS=discovery:///booking-service")
                .contains("COMMERCE_GRPC_ADDRESS=discovery:///commerce-service");
    }
}
