package com.homecare.provider.config;

import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.media")
public class ProviderMediaClientProperties {

    @Positive
    private long reconcilePollMs = 300_000L;
}
