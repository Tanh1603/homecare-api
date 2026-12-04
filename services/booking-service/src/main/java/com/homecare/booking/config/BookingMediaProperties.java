package com.homecare.booking.config;

import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.media")
public class BookingMediaProperties {

    private boolean localFallbackEnabled = false;

    @Positive
    private long reconcilePollMs = 300_000L;
}
