package com.homecare.household.config;

import jakarta.validation.constraints.Positive;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.maintenance")
public class HouseholdMaintenanceProperties {

    @Positive
    private long pollMs = 60_000L;
}
