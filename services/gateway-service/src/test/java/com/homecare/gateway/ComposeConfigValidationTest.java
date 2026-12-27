package com.homecare.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ComposeConfigValidationTest {
    @Test
    void infraComposeAppComposeAndEnvExamplesMatchNativeDnsTopology() throws Exception {
        String infra = Files.readString(Path.of("../../compose.infra.yml"));
        String script = Files.readString(Path.of("../../docker/postgres/init-multiple-dbs.sh"));
        String app = Files.readString(Path.of("../../compose.app.yml"));
        assertThat(infra).contains("rabbitmq:").contains("init-multiple-dbs.sh").doesNotContain("env_file:");
        assertThat(script).contains("household_db", "provider_db",
                "booking_db", "commerce_db", "review_db", "notification_db", "media_db");

        assertThat(app)
                .doesNotContain("9083:9083")
                .contains("- \"9083\"")
                .doesNotContain("8761")
                .doesNotContain("discovery-service")
                .doesNotContain("EUREKA_")
                .doesNotContain("lb://")
                .doesNotContain("discovery:///")
                .doesNotContain("env_file:")
                .doesNotContain("container_name:")
                .contains("environment:")
                .contains("HOMECARE_ENV:")
                .contains("HOUSEHOLD_URL: http://household-service:8082")
                .contains("PROVIDER_URL: http://provider-service:8083")
                .contains("BOOKING_URL: http://booking-service:8084")
                .contains("COMMERCE_URL: http://commerce-service:8085")
                .contains("REVIEW_URL: http://review-service:8086")
                .contains("NOTIFICATION_URL: http://notification-service:8087")
                .contains("MEDIA_URL: http://media-service:8088");

        assertThat(Files.readString(Path.of("../../.env.dev.example")))
                .contains("HOMECARE_ENV=dev")
                .doesNotContain("EUREKA_");
        assertThat(Files.readString(Path.of("../../.env.test.example")))
                .contains("HOMECARE_ENV=test")
                .doesNotContain("EUREKA_");
        assertThat(Files.readString(Path.of("../../.env.prod.example")))
                .contains("HOMECARE_ENV=prod")
                .doesNotContain("EUREKA_");

        String review = app.substring(app.indexOf("\n  review-service:"), app.indexOf("\n  notification-service:"));
        assertThat(review).doesNotContain("commerce-service:\n").doesNotContain("container_name:");

        assertThat(Files.exists(Path.of("../discovery-service"))).isFalse();

        String gatewayEnv = Files.readString(Path.of("../gateway-service/.env.example"));
        assertThat(gatewayEnv)
                .doesNotContain("EUREKA_")
                .doesNotContain("lb://")
                .contains("BOOKING_URL=http://booking-service:8084")
                .contains("REVIEW_URL=http://review-service:8086")
                .contains("MEDIA_URL=http://media-service:8088");

        String householdEnv = Files.readString(Path.of("../household-service/.env.example"));
        assertThat(householdEnv)
                .doesNotContain("EUREKA_")
                .doesNotContain("discovery:///")
                .contains("PROVIDER_GRPC_ADDRESS=static://provider-service:9083");

        String commerceEnv = Files.readString(Path.of("../commerce-service/.env.example"));
        assertThat(commerceEnv)
                .doesNotContain("EUREKA_")
                .doesNotContain("discovery:///")
                .contains("PROVIDER_GRPC_ADDRESS=static://provider-service:9083");

        String reviewEnv = Files.readString(Path.of("../review-service/.env.example"));
        assertThat(reviewEnv)
                .doesNotContain("EUREKA_")
                .doesNotContain("discovery:///")
                .contains("BOOKING_GRPC_ADDRESS=static://booking-service:9084")
                .contains("COMMERCE_GRPC_ADDRESS=static://commerce-service:9085");
    }
}
