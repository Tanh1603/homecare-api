package com.homecare.booking.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.bookings")
public class BookingEvidenceProperties {
    @NotBlank
    private String evidenceBucket = "booking-work-evidence";

    @Positive
    private long recoveryPollMs = 5000L;
}
