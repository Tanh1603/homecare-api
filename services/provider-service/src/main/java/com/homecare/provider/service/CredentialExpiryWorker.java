package com.homecare.provider.service;

import com.homecare.common.event.DomainEventContracts;
import com.homecare.persistence.audit.SystemAuditScope;
import com.homecare.provider.config.ProviderCredentialProperties;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Scheduled credential lifecycle worker (MVP-03.2):
 * 1) Processes newly expired VERIFIED credentials idempotently, appends EXPIRED history,
 *    reconciles affected offerings, and emits credential.expired.v1 notifications.
 * 2) Sends stage-based configurable renewal reminder outbox events using prioritized
 *    SKIP LOCKED passes per configured threshold, preventing starvation and coalescing missed windows.
 */
@Component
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
    private final TechnicianRepository technicianRepository;
    private final OfferingEligibilityReconciliationService reconciliationService;
    private final ProviderOutboxPublisher outboxPublisher;
    private final ProviderCredentialProperties credentialProperties;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    public CredentialExpiryWorker(
            CredentialRepository credentialRepository,
            CredentialDocumentRepository documentRepository,
            CredentialHistoryRepository historyRepository,
            TechnicianRepository technicianRepository,
            OfferingEligibilityReconciliationService reconciliationService,
            ProviderOutboxPublisher outboxPublisher,
            ProviderCredentialProperties credentialProperties,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.credentialRepository = Objects.requireNonNull(credentialRepository, "credentialRepository must not be null");
        this.documentRepository = Objects.requireNonNull(documentRepository, "documentRepository must not be null");
        this.historyRepository = Objects.requireNonNull(historyRepository, "historyRepository must not be null");
        this.technicianRepository = Objects.requireNonNull(technicianRepository, "technicianRepository must not be null");
        this.reconciliationService = Objects.requireNonNull(reconciliationService, "reconciliationService must not be null");
        this.outboxPublisher = Objects.requireNonNull(outboxPublisher, "outboxPublisher must not be null");
        this.credentialProperties = Objects.requireNonNull(credentialProperties, "credentialProperties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        TransactionTemplate template = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        // REQUIRED owns a fresh atomic tx for @Scheduled/non-tx callers and avoids lock self-blocking in nested tx tests.
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        this.transactionTemplate = template;
    }

    @Scheduled(cron = "${homecare.credential.expiry-cron}", zone = "Asia/Ho_Chi_Minh")
    public void scheduledRun() {
        processCredentialExpirationsAndReminders(clock.instant());
    }

    public ExpirySweepSummary processCredentialExpirationsAndReminders(Instant now) {
        // Flush prior caller changes under the caller's own audit context before joining an outer tx as SYSTEM.
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            credentialRepository.flush();
        }
        // Scope wraps TransactionTemplate so "SYSTEM" remains active through Hibernate flush & tx commit.
        return SystemAuditScope.runAs("SYSTEM", () -> transactionTemplate.execute(status -> {
            ExpirySweepSummary summary = executeSweep(now);
            credentialRepository.flush();
            return summary;
        }));
    }

    private ExpirySweepSummary executeSweep(Instant now) {
        int batchSize = credentialProperties.getBatchSize();

        Map<UUID, List<String>> serviceManagerCache = new HashMap<>();
        Set<UUID> reconciledProviders = new HashSet<>();
        int expiredProcessed = 0;
        int offeringsDeactivated = 0;
        for (CredentialEntity cred : credentialRepository.lockExpiredVerifiedCredentials(now, batchSize)) {
            cred.setExpiredNotifiedAt(now);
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
            CredentialOwnerContext ownerCtx = resolveOwnerContext(cred, serviceManagerCache);
            String reason = ownerCtx.technicianScoped()
                    ? "TECHNICIAN_CREDENTIAL_EXPIRED"
                    : "CREDENTIAL_EXPIRED";
            int deact = 0;
            if (ownerCtx.providerId() != null && reconciledProviders.add(ownerCtx.providerId())) {
                deact = reconciliationService.reconcileProviderOfferings(ownerCtx.providerId(), reason, now);
            }
            offeringsDeactivated += deact;

            enqueueCredentialLifecycleEvent(
                    cred, ownerCtx, DomainEventContracts.CREDENTIAL_EXPIRED, "EXPIRED", deact, now);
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
                    credentialRepository.saveAndFlush(cred);

                    enqueueCredentialLifecycleEvent(
                            cred, resolveOwnerContext(cred, serviceManagerCache),
                            DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER,
                            thresholdDays + "_DAYS", 0, now);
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

    private record CredentialOwnerContext(
            boolean technicianScoped,
            UUID providerId,
            UUID technicianId,
            String technicianName,
            List<String> recipients) {}

    private CredentialOwnerContext resolveOwnerContext(
            CredentialEntity cred, Map<UUID, List<String>> serviceManagerCache) {
        if (cred.getOwnerType() == CredentialTargetScope.TECHNICIAN) {
            Technician tech = technicianRepository.findById(cred.getOwnerId()).orElse(null);
            if (tech == null) {
                return new CredentialOwnerContext(true, null, cred.getOwnerId(), null, List.of());
            }
            Set<String> recipients = new LinkedHashSet<>();
            if (tech.getProfileId() != null && !tech.getProfileId().isBlank()) {
                recipients.add(tech.getProfileId());
            }
            if (tech.getProviderId() != null) {
                recipients.addAll(serviceManagerCache.computeIfAbsent(
                        tech.getProviderId(), outboxPublisher::resolveServiceManagerRecipients));
            }
            return new CredentialOwnerContext(
                    true, tech.getProviderId(), tech.getId(), tech.getFullName(), List.copyOf(recipients));
        }
        UUID ownerOrgId = cred.getOwnerId();
        List<String> managers = ownerOrgId == null
                ? List.of()
                : serviceManagerCache.computeIfAbsent(ownerOrgId, outboxPublisher::resolveServiceManagerRecipients);
        return new CredentialOwnerContext(false, ownerOrgId, null, null, managers);
    }

    private void enqueueCredentialLifecycleEvent(
            CredentialEntity cred,
            CredentialOwnerContext ownerCtx,
            String eventType,
            String milestone,
            int deactivatedOfferings,
            Instant now) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("credentialId", cred.getId().toString());
        data.put("ownerType", cred.getOwnerType().name());
        if (ownerCtx.providerId() != null) {
            data.put("providerId", ownerCtx.providerId().toString());
        }
        if (ownerCtx.technicianScoped() && ownerCtx.technicianId() != null) {
            data.put("technicianId", ownerCtx.technicianId().toString());
            if (ownerCtx.technicianName() != null && !ownerCtx.technicianName().isBlank()) {
                data.put("technicianName", ownerCtx.technicianName());
            }
        }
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
        if (!ownerCtx.recipients().isEmpty()) {
            data.put("recipientProfileIds", ownerCtx.recipients());
        }
        outboxPublisher.enqueueProviderEvent("Credential", cred.getId(), eventType, data, now);
    }
}
