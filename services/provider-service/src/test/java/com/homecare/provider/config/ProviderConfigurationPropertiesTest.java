package com.homecare.provider.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class ProviderConfigurationPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
            .withUserConfiguration(PropertiesTestConfig.class);

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({
            ProviderCredentialProperties.class,
            ProviderScheduleProperties.class,
            ProviderOrganizationProperties.class,
            ProviderMediaClientProperties.class
    })
    static class PropertiesTestConfig {}

    @Test
    void bindsDefaultsAndCustomThresholds() {
        contextRunner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            ProviderCredentialProperties cred = ctx.getBean(ProviderCredentialProperties.class);
            assertThat(cred.getExpiryCron()).isEqualTo("0 0 * * * *");
            assertThat(cred.getReminderThresholdsDays()).containsExactly(30, 7);
            assertThat(cred.getSortedThresholdsDescending()).containsExactly(30, 7);
            assertThat(cred.getBatchSize()).isEqualTo(50);

            ProviderScheduleProperties schedule = ctx.getBean(ProviderScheduleProperties.class);
            assertThat(schedule.getHorizonDays()).isEqualTo(30);
            assertThat(schedule.getImmediateBookingThresholdMinutes()).isEqualTo(120);
        });

        contextRunner
                .withPropertyValues(
                        "homecare.credential.reminder-thresholds-days=7,30,14",
                        "homecare.credential.batch-size=100",
                        "homecare.credential.expiry-cron=0 30 * * * *")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ProviderCredentialProperties cred = ctx.getBean(ProviderCredentialProperties.class);
                    assertThat(cred.getSortedThresholdsDescending()).containsExactly(30, 14, 7);
                    assertThat(cred.getBatchSize()).isEqualTo(100);
                    assertThat(cred.getExpiryCron()).isEqualTo("0 30 * * * *");
                });
    }

    @Test
    void rejectsNonPositiveOrDuplicateReminderThresholdsAndInvalidBatchSize() {
        contextRunner
                .withPropertyValues("homecare.credential.reminder-thresholds-days=30,0,-7")
                .run(ctx -> assertThat(ctx).hasFailed());

        contextRunner
                .withPropertyValues("homecare.credential.reminder-thresholds-days=30,30")
                .run(ctx -> assertThat(ctx).hasFailed());

        contextRunner
                .withPropertyValues("homecare.credential.batch-size=0")
                .run(ctx -> assertThat(ctx).hasFailed());

        contextRunner
                .withPropertyValues("homecare.credential.expiry-cron=   ")
                .run(ctx -> assertThat(ctx).hasFailed());
    }
}
