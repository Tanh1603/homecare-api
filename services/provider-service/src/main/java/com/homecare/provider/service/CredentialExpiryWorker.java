package com.homecare.provider.service;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.repository.CredentialRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scheduled credential lifecycle worker (MVP-03.2):
 * 1) Processes newly expired VERIFIED credentials idempotently, appends EXPIRED history,
 *    deactivates affected offerings, and emits credential.expired.v1 notifications.
 * 2) Sends idempotent 7-day and 30-day renewal reminder outbox events to org service managers.
 */
@Component
public class CredentialExpiryWorker {

    static final int BATCH_SIZE = 50;

    public record ExpirySweepSummary(
            int expiredProcessed,
            int reminders7dSent,
            int reminders30dSent,
            int offeringsDeactivated) {}

    private final CredentialRepository credentialRepository;
    private final CredentialService credentialService;
    private final Clock clock;

    @Autowired
    public CredentialExpiryWorker(
            CredentialRepository credentialRepository,
            CredentialService credentialService) {
        this(credentialRepository, credentialService, Clock.systemUTC());
    }

    CredentialExpiryWorker(
            CredentialRepository credentialRepository,
            CredentialService credentialService,
            Clock clock) {
        this.credentialRepository = credentialRepository;
        this.credentialService = credentialService;
        this.clock = clock;
    }

    @Scheduled(cron = "${homecare.credential.expiry-cron:0 0 * * * *}", zone = "Asia/Ho_Chi_Minh")
    public void scheduledRun() {
        processCredentialExpirationsAndReminders(clock.instant());
    }

    @Transactional
    public ExpirySweepSummary processCredentialExpirationsAndReminders(Instant now) {
        Instant cutoff7d = now.plus(7, ChronoUnit.DAYS);
        Instant cutoff30d = now.plus(30, ChronoUnit.DAYS);

        int expiredProcessed = 0;
        int offeringsDeactivated = 0;
        for (CredentialEntity cred : credentialRepository.lockExpiredVerifiedCredentials(now, BATCH_SIZE)) {
            cred.setExpiredNotifiedAt(now);
            cred.setUpdatedAt(now);
            credentialRepository.save(cred);

            credentialService.recordSystemExpiryHistory(cred, now);
            int deact = credentialService.deactivateIneligibleOfferingsForExpiry(
                    cred.getOwnerId(), "CREDENTIAL_EXPIRED", now);
            offeringsDeactivated += deact;

            enqueueCredentialLifecycleEvent(
                    cred, DomainEventContracts.CREDENTIAL_EXPIRED, "EXPIRED", deact, now);
            expiredProcessed++;
        }

        int reminders7d = 0;
        for (CredentialEntity cred : credentialRepository.lockDue7DayRenewalReminders(now, cutoff7d, BATCH_SIZE)) {
            cred.setRenewalReminder7dSentAt(now);
            if (cred.getRenewalReminder30dSentAt() == null) {
                cred.setRenewalReminder30dSentAt(now);
            }
            cred.setUpdatedAt(now);
            credentialRepository.save(cred);

            enqueueCredentialLifecycleEvent(
                    cred, DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER, "7_DAYS", 0, now);
            reminders7d++;
        }

        int reminders30d = 0;
        for (CredentialEntity cred : credentialRepository.lockDue30DayRenewalReminders(cutoff7d, cutoff30d, BATCH_SIZE)) {
            cred.setRenewalReminder30dSentAt(now);
            cred.setUpdatedAt(now);
            credentialRepository.save(cred);

            enqueueCredentialLifecycleEvent(
                    cred, DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER, "30_DAYS", 0, now);
            reminders30d++;
        }

        return new ExpirySweepSummary(expiredProcessed, reminders7d, reminders30d, offeringsDeactivated);
    }

    private void enqueueCredentialLifecycleEvent(
            CredentialEntity cred,
            String eventType,
            String milestone,
            int deactivatedOfferings,
            Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("credentialId", cred.getId().toString());
        data.put("providerId", cred.getOwnerId().toString());
        data.put("credentialTypeId", cred.getCredentialType().getId().toString());
        data.put("credentialTypeCode", cred.getCredentialType().getCode());
        data.put("credentialTypeName", cred.getCredentialType().getName());
        data.put("milestone", milestone);
        if (cred.getExpiresAt() != null) {
            data.put("expiresAt", cred.getExpiresAt().toString());
            long daysRemaining = Math.max(0L, ChronoUnit.DAYS.between(now, cred.getExpiresAt()));
            data.put("daysRemaining", daysRemaining);
        }
        if (deactivatedOfferings > 0) {
            data.put("deactivatedOfferings", deactivatedOfferings);
        }
        List<String> recipients = credentialService.resolveServiceManagerRecipients(cred.getOwnerId());
        if (!recipients.isEmpty()) {
            data.put("recipientProfileIds", recipients);
        }
        credentialService.enqueueProviderEvent("Credential", cred.getId(), eventType, data, now);
    }
}
