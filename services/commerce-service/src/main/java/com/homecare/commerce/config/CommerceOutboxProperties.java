package com.homecare.commerce.config;

import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.outbox")
public class CommerceOutboxProperties {

    @Positive
    private long relayIntervalMs = 10_000L;
}
