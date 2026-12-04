package com.homecare.provider.service;

import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.service.QualificationEligibilityService.ProviderCategoryKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Single authoritative coordinator for re-evaluating active service offerings when category
 * policies change or organization credentials expire/change, using batch preloading to avoid
 * per-offering N+1 eligibility queries.
 */
@Service
@RequiredArgsConstructor
public class OfferingEligibilityReconciliationService {

    private final QualificationEligibilityService eligibilityService;
    private final ServiceOfferingRepository offeringRepository;
    private final ProviderOutboxPublisher outboxPublisher;

    @Transactional
    public int reconcileProviderOfferings(UUID providerId, String reason, Instant now) {
        if (providerId == null) {
            return 0;
        }
        return deactivateOfferingsIfIneligible(
                offeringRepository.findByProviderIdAndActiveTrue(providerId),
                reason,
                null,
                now);
    }

    @Transactional
    public int reconcileCategoryOfferings(
            String categoryCode, String reason, int policyVersion, Instant now) {
        if (categoryCode == null || categoryCode.isBlank()) {
            return 0;
        }
        return deactivateOfferingsIfIneligible(
                offeringRepository.findByCategoryIgnoreCaseAndActiveTrue(categoryCode),
                reason,
                policyVersion,
                now);
    }

    private int deactivateOfferingsIfIneligible(
            List<ServiceOffering> candidates, String reason, Integer policyVersion, Instant now) {
        if (candidates == null || candidates.isEmpty()) {
            return 0;
        }
        Set<ProviderCategoryKey> distinctPairs = candidates.stream()
                .filter(o -> o.getProviderId() != null && o.getCategory() != null)
                .map(o -> new ProviderCategoryKey(
                        o.getProviderId(),
                        ServiceCategoryEntity.normalizeCode(o.getCategory())))
                .collect(Collectors.toSet());
        Map<ProviderCategoryKey, Boolean> eligibilityByPair =
                eligibilityService.batchEvaluateEligibility(distinctPairs, now);

        List<ServiceOffering> toDeactivate = new ArrayList<>();
        for (ServiceOffering offering : candidates) {
            ProviderCategoryKey key = new ProviderCategoryKey(
                    offering.getProviderId(),
                    ServiceCategoryEntity.normalizeCode(offering.getCategory()));
            boolean eligible = eligibilityByPair.getOrDefault(key, false);
            if (!eligible) {
                offering.transitionTo(PublicationStatus.INACTIVE);
                toDeactivate.add(offering);
            }
        }
        if (toDeactivate.isEmpty()) {
            return 0;
        }

        offeringRepository.saveAll(toDeactivate);
        Map<UUID, List<String>> recipientsByProvider = new HashMap<>();
        for (ServiceOffering offering : toDeactivate) {
            List<String> recipients = recipientsByProvider.computeIfAbsent(
                    offering.getProviderId(),
                    outboxPublisher::resolveServiceManagerRecipients);
            outboxPublisher.enqueueOfferingDeactivatedEvent(
                    offering, reason, policyVersion, recipients, now);
        }
        return toDeactivate.size();
    }
}
