package com.homecare.media.worker;

import com.homecare.media.config.MediaProperties;
import com.homecare.media.service.MediaLifecycleService;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class MediaCleanupWorker {

    private static final Logger log = LoggerFactory.getLogger(MediaCleanupWorker.class);

    private final MediaLifecycleService lifecycleService;
    private final MediaProperties properties;

    @Scheduled(fixedDelayString = "${homecare.media.cleanup-poll-ms:900000}")
    public void runCleanup() {
        if (!properties.isCleanupEnabled()) {
            return;
        }
        try {
            var result = lifecycleService.reconcileOrphans(false);
            if (result.deletedSucceeded() > 0 || result.deleteFailedRetryScheduled() > 0
                    || result.staleReservationsMarked() > 0) {
                log.info("Media cleanup batch: expiredPending={}, expiredVerified={}, staleHeld={}, queued={}, deleted={}, retry={}",
                        result.expiredPendingTransitioned(),
                        result.expiredVerifiedTransitioned(),
                        result.staleReservationsMarked(),
                        result.deleteQueued(),
                        result.deletedSucceeded(),
                        result.deleteFailedRetryScheduled());
            }
        } catch (Exception ex) {
            log.warn("Media cleanup worker failed: {}", ex.getMessage());
        }
    }
}
