package com.homecare.provider.service;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.config.ProviderCredentialProperties;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Scheduled credential lifecycle worker (MVP-03.2):
 * 1) Processes newly expired VERIFIED credentials idempotently, appends EXPIRED history,
 *    reconciles affected offerings, and emits credential.expired.v1 notifications.
 * 2) Sends stage-based configurable renewal reminder outbox events using a single
 *    parameterized SKIP LOCKED query, coalescing missed less-urgent thresholds cleanly.
 */
@Component
@RequiredArgsConstructor
public class CredentialExpiryWorker {

    public record ExpirySweepSummary(
            int expiredProcessed,
            int remindersSent,
            Map<Integer, Integer> remindersByThresholdDays,
            int offeringsDeactivated) {
        public int countForThreshold(int thresholdDays) {
            return remindersByThresholdDays.getOrDefault(thresholdDays, 0);
        }
    }

    private final CredentialRepository credentialRepository;
    private final CredentialDocumentRepository documentRepository;
    private final CredentialHistoryRepository historyRepository;
    private final OfferingEligibilityReconciliationService reconciliationService;
    private final ProviderOutboxPublisher outboxPublisher;
    private final ProviderCredentialProperties credentialProperties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    @Scheduled(cron = "${homecare.credential.expiry-cron}", zone = "Asia/Ho_Chi_Minh")
    public void scheduledRun() {
        processCredentialExpirationsAndReminders(clock.instant());
    }

    @Transactional
    public ExpirySweepSummary processCredentialExpirationsAndReminders(Instant now) {
        int batchSize = credentialProperties.getBatchSize();

        int expiredProcessed = 0;
        int offeringsDeactivated = 0;
        for (CredentialEntity cred : credentialRepository.lockExpiredVerifiedCredentials(now, batchSize)) {
            cred.setExpiredNotifiedAt(now);
            cred.setUpdatedAt(now);
            credentialRepository.save(cred);

            List<CredentialDocumentEntity> docs = documentRepository.findByCredentialIdOrderByCreatedAtAsc(cred.getId());
            CredentialHistorySupport.appendHistory(
                    historyRepository,
                    objectMapper,
                    cred,
                    "EXPIRED",
                    "Chứng chỉ đã hết hạn hiệu lực.",
                    "SYSTEM",
                    docs,
                    now);
            int deact = reconciliationService.reconcileProviderOfferings(
                    cred.getOwnerId(), "CREDENTIAL_EXPIRED", now);
            offeringsDeactivated += deact;

            enqueueCredentialLifecycleEvent(
                    cred, DomainEventContracts.CREDENTIAL_EXPIRED, "EXPIRED", deact, now);
            expiredProcessed++;
        }

        List<Integer> thresholdsDesc = credentialProperties.getSortedThresholdsDescending();
        Map<Integer, Integer> remindersByThreshold = new LinkedHashMap<>();
        thresholdsDesc.forEach(threshold -> remindersByThreshold.put(threshold, 0));
        int totalReminders = 0;

        if (!thresholdsDesc.isEmpty()) {
            int maxThresholdDays = thresholdsDesc.getFirst();
            int minThresholdDays = thresholdsDesc.getLast();
            Instant maxCutoff = now.plus(maxThresholdDays, ChronoUnit.DAYS);

            for (CredentialEntity cred : credentialRepository.lockDueRenewalReminderCandidates(
                    now, maxCutoff, minThresholdDays, batchSize)) {
                Integer dueThreshold = resolveMostUrgentDueThreshold(cred, thresholdsDesc, now);
                if (dueThreshold == null) {
                    continue;
                }
                cred.setRenewalReminderStage(dueThreshold);
                cred.setUpdatedAt(now);
                credentialRepository.save(cred);

                enqueueCredentialLifecycleEvent(
                        cred, DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER, dueThreshold + "_DAYS", 0, now);
                remindersByThreshold.merge(dueThreshold, 1, Integer::sum);
                totalReminders++;
            }
        }

        return new ExpirySweepSummary(
                expiredProcessed,
                totalReminders,
                Map.copyOf(remindersByThreshold),
                offeringsDeactivated);
    }

    /**
     * Picks the smallest (most urgent) configured threshold whose window now covers expiresAt
     * and that has not yet been satisfied by the stored renewalReminderStage.
     * Because renewalReminderStage stores days remaining (e.g. 30, 14, 7), adding new earlier
     * thresholds never re-triggers notifications for credentials already past a smaller stage.
     */
    private static Integer resolveMostUrgentDueThreshold(
            CredentialEntity cred, List<Integer> thresholdsDesc, Instant now) {
        if (cred.getExpiresAt() == null) {
            return null;
        }
        int currentStage = cred.getRenewalReminderStage();
        for (int i = thresholdsDesc.size() - 1; i >= 0; i--) {
            int thresholdDays = thresholdsDesc.get(i);
            Instant cutoff = now.plus(thresholdDays, ChronoUnit.DAYS);
            if (!cred.getExpiresAt().isAfter(cutoff)
                    && (currentStage == 0 || thresholdDays < currentStage)) {
                return thresholdDays;
            }
        }
        return null;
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
        List<String> recipients = outboxPublisher.resolveServiceManagerRecipients(cred.getOwnerId());
        if (!recipients.isEmpty()) {
            data.put("recipientProfileIds", recipients);
        }
        outboxPublisher.enqueueProviderEvent("Credential", cred.getId(), eventType, data, now);
    }
}
