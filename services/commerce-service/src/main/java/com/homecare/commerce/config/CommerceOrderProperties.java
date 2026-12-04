package com.homecare.commerce.config;

import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.orders")
public class CommerceOrderProperties {

    @Positive
    private long expiryPollMs = 60_000L;
}
