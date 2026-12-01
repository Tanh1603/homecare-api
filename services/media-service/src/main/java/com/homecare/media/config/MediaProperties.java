package com.homecare.media.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "homecare.media")
public class MediaProperties {
    private String stagingBucket = "media-staging";
    private String publicBucket = "public-catalog";
    private long sessionTtlHours = 24;
    private long reservationSoftTtlMinutes = 15;
    private long cleanupPollMs = 900_000L;
    private int cleanupBatchSize = 100;
    private boolean cleanupEnabled = true;
    private int signedReadUrlTtlSeconds = 900;
    private int maxPendingUploadsPerUser = 50;
}
