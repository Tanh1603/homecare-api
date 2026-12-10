package com.homecare.booking.config;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.booking.assignment")
public class BookingAssignmentPolicyProperties {

    @Min(1)
    private int offerResponseTimeoutMinutes = 15;

    @Min(1)
    private int urgentOfferResponseTimeoutMinutes = 5;

    @Min(0)
    private int urgentThresholdMinutes = 120;

    @Min(0)
    private int offerDispatchLeadMinutes = 1440;

    @Min(0)
    private int freezeBeforeStartMinutes = 120;

    @Min(0)
    private int reassignCutoffMinutes = 30;

    @Min(1000)
    private long offerSweepPollMs = 15000L;
}
