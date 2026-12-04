package com.homecare.booking.config;

import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.booking")
public class BookingWorkerProperties {

    @Positive
    private long acceptanceTimerPollMs = 60_000L;

    @Positive
    private long warrantyClaimSlaPollMs = 60_000L;
}
