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
 * 2) Sends stage-based configurable renewal reminder outbox events using prioritized
 *    SKIP LOCKED passes per configured threshold, preventing starvation and coalescing missed windows.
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

    @Transactional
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
            int remainingBudget = batchSize;
            // Query from most urgent threshold (smallest days remaining) upward so only genuinely due
            // credentials consume batch capacity, naturally coalescing missed earlier windows.
            for (int i = thresholdsDesc.size() - 1; i >= 0 && remainingBudget > 0; i--) {
                int thresholdDays = thresholdsDesc.get(i);
                Instant cutoff = now.plus(thresholdDays, ChronoUnit.DAYS);
                for (CredentialEntity cred : credentialRepository.lockDueRenewalReminderCandidates(
                        now, cutoff, thresholdDays, remainingBudget)) {
                    cred.setRenewalReminderStage(thresholdDays);
                    cred.setUpdatedAt(now);
                    credentialRepository.saveAndFlush(cred);

                    enqueueCredentialLifecycleEvent(
                            cred, DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER, thresholdDays + "_DAYS", 0, now);
                    remindersByThreshold.merge(thresholdDays, 1, Integer::sum);
                    totalReminders++;
                    remainingBudget--;
                }
            }
        }

        return new ExpirySweepSummary(
                expiredProcessed,
                totalReminders,
                Map.copyOf(remindersByThreshold),
                offeringsDeactivated);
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
