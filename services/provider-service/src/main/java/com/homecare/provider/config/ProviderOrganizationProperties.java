package com.homecare.provider.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.organization")
public class ProviderOrganizationProperties {

    @Positive
    private long outboxPollMs = 5000L;

    @NotBlank
    private String evidenceBucket = "organization-evidence";
}
