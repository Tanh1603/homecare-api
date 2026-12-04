package com.homecare.household.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@ConfigurationProperties(prefix = "homecare.locations")
public class LocationProperties {

    private boolean autoSeedIfEmpty = true;
}
