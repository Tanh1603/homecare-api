package com.homecare.provider.config;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.schedule")
public class ProviderScheduleProperties {

    @Min(1)
    private int horizonDays = 30;

    @Min(0)
    private int immediateBookingThresholdMinutes = 120;

    @NotBlank
    private String materializationCron = "0 15 * * * *";

    private boolean startupRecoveryEnabled = true;
}
