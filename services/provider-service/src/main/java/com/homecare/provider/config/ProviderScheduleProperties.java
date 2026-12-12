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

    @Min(0)
    private int defaultBufferPrepMinutes = 10;

    @Min(0)
    private int defaultBufferTravelMinutes = 15;

    @Min(0)
    private int defaultBufferCleanupMinutes = 5;

    @Min(1)
    private int offerResponseTimeoutMinutes = 15;

    @Min(1)
    private int urgentOfferResponseTimeoutMinutes = 5;

    @Min(0)
    private int offerDispatchLeadMinutes = 1440;

    @Min(0)
    private int freezeBeforeStartMinutes = 120;

    @Min(0)
    private int reassignCutoffMinutes = 30;

    @Min(100)
    private long solverTimeoutMillis = 1500L;

    @Min(100)
    private long advisoryLockTimeoutMillis = 5000L;

    private boolean requireExplicitOfferAcceptance = true;

    @NotBlank
    private String materializationCron = "0 15 * * * *";

    private boolean startupRecoveryEnabled = true;
}
