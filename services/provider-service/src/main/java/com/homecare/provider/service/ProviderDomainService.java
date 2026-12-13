package com.homecare.provider.service;

import java.time.Clock;
import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.config.ProviderScheduleProperties;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.CreateScheduleWindowRequest;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckRequest;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckResponse;
import com.homecare.provider.dto.ProviderDtos.OfferingAttributeDetailDto;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.OfferingMediaItemDto;
import com.homecare.provider.dto.ProviderDtos.OfferingPublishReadinessResponse;
import com.homecare.provider.dto.ProviderDtos.ProviderInput;
import com.homecare.provider.dto.ProviderDtos.ProviderManageProfileResponse;
import com.homecare.provider.dto.ProviderDtos.ProviderResponse;
import com.homecare.provider.dto.ProviderDtos.ScheduleWindowResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.TechnicianInput;
import com.homecare.provider.dto.ProviderDtos.TechnicianResponse;
import com.homecare.provider.dto.ProviderDtos.UpdateScheduleWindowRequest;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.dto.ProviderDtos.VerifiedCategoryBadge;
import com.homecare.provider.dto.RecurringScheduleDtos.ScheduleConflictItem;
import com.homecare.provider.entity.CompatibilityEvaluationStatus;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.OfferingMediaItem;
import com.homecare.provider.entity.ProviderAllocationOperation;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ScheduleException;
import com.homecare.provider.entity.ScheduleExceptionType;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ScheduleWindowStatus;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.entity.TechnicianAllocation;
import com.homecare.provider.entity.TechnicianScheduleAudit;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.entity.MerchantInstallAffiliationEntity;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.MerchantInstallAffiliationRepository;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.repository.ProviderAllocationOperationRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleExceptionRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceCoverageAreaRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianAllocationRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.repository.TechnicianScheduleAuditRepository;
import com.homecare.provider.repository.WeeklyScheduleRuleRepository;
import com.homecare.provider.security.ProviderAccessPolicy;
import com.homecare.provider.service.AllocationPlanner.BufferPolicy;
import com.homecare.provider.service.AllocationPlanner.CandidateMove;
import com.homecare.provider.service.AllocationPlanner.SolverResult;
import com.homecare.provider.service.AllocationPlanner.SolverStatus;
import com.homecare.provider.service.QualificationEligibilityService.ProviderCategoryKey;

import lombok.RequiredArgsConstructor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class ProviderDomainService {

    @Transactional(readOnly = true)
    public PageResponse<ServiceOfferingResponse> offeringsPage(String category, UUID providerId, String q, int page,
            int size) {
        return offeringsPage(category, providerId, q, false, page, size);
    }

    @Transactional(readOnly = true)
    public PageResponse<ServiceOfferingResponse> offeringsPage(
            String category, UUID providerId, String q, boolean includeInactive, int page, int size) {
        var result = includeInactive
                ? offeringRepository.searchIncludingInactive(blankToNull(category), providerId, blankToNull(q),
                        pageRequest(page, size))
                : offeringRepository.search(blankToNull(category), providerId, blankToNull(q), Instant.now(),
                        pageRequest(page, size));
        Set<UUID> providerIds = result.getContent().stream().map(ServiceOffering::getProviderId)
                .collect(Collectors.toSet());
        Map<UUID, String> providerNames = providerIds.isEmpty() ? Map.of()
                : providerRepository.findAllById(providerIds).stream()
                        .collect(Collectors.toMap(ProviderEntity::getId, ProviderEntity::getName));
        List<ServiceOfferingResponse> items = toOfferingResponses(result.getContent(), providerNames);
        return PageResponse.of(items, page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PageResponse<ProviderResponse> providersPage(String city, String q, int page, int size) {
        var result = providerRepository.search(blankToNull(city), blankToNull(q), pageRequest(page, size));
        return PageResponse.of(toPublicProviderResponses(result.getContent()), page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PageResponse<TechnicianResponse> techniciansPage(UUID providerId, String q, int page, int size) {
        return techniciansPage(providerId, q, false, page, size);
    }

    @Transactional(readOnly = true)
    public PageResponse<TechnicianResponse> techniciansPage(
            UUID providerId, String q, boolean includeInactive, int page, int size) {
        var result = includeInactive
                ? technicianRepository.searchIncludingInactive(providerId, blankToNull(q), pageRequest(page, size))
                : technicianRepository.search(providerId, blankToNull(q), pageRequest(page, size));
        return PageResponse.of(result.map(this::toTechnicianResponse).getContent(), page, size,
                result.getTotalElements());
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private Pageable pageRequest(int page, int size) {
        PageResponse.validate(page, size);
        return PageRequest.of(page - 1, size, Sort.by("createdAt").descending().and(Sort.by("id")));
    }

    public void requireProviderManager(UUID providerId, ActorContext actor) {
        ProviderEntity provider = providerRepository.findById(providerId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        accessPolicy.assertCanManageProvider(actor, provider);
    }

    @Transactional
    public ProviderResponse updateProvider(UUID id, ProviderInput input, ActorContext actor) {
        return updateProvider(id, input, actor, null);
    }

    @Transactional
    public ProviderResponse updateProvider(UUID id, ProviderInput input, ActorContext actor, String ifMatch) {
        scheduleReconciliationService.lockScheduleMutation();
        requireProviderManager(id, actor);
        if (input == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        ProviderEntity p = providerRepository.findById(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        if (ifMatch != null && !ifMatch.isBlank()) {
            EtagSupport.verifyIfMatch(ifMatch, p.getVersion());
        }
        // Legal name, city and internal contact stay owned by OrganizationEntity; only
        // global admin or explicit marketplace fields update here.
        if (actor.isGlobalAdmin() && actor.mode() == AccessMode.PERSONAL) {
            if (input.name() != null)
                p.setName(input.name().trim());
            if (input.city() != null)
                p.setCity(input.city().trim());
            if (input.phone() != null)
                p.setPhone(input.phone().trim());
        }
        if (input.description() != null) {
            p.setDescription(blankToNull(input.description()));
        }
        if (input.shortIntro() != null) {
            String intro = blankToNull(input.shortIntro());
            if (intro != null && intro.length() > 300) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "shortIntro must be <= 300 characters.");
            }
            p.setShortIntro(intro);
        }
        if (input.detailedDescription() != null) {
            String detail = blankToNull(input.detailedDescription());
            if (detail != null && detail.length() > 4000) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "detailedDescription must be <= 4000 characters.");
            }
            p.setDetailedDescription(detail);
        }
        if (input.publicPhone() != null) {
            String pubPhone = normalizeOptionalPublicPhone(input.publicPhone());
            p.setPublicPhone(pubPhone);
        }
        if (input.publicEmail() != null) {
            String pubEmail = normalizeOptionalPublicEmail(input.publicEmail());
            p.setPublicEmail(pubEmail);
        }
        if (input.bufferPrepMinutes() != null) {
            p.setBufferPrepMinutes(clampBufferMinutes("bufferPrepMinutes", input.bufferPrepMinutes()));
        }
        if (input.bufferTravelMinutes() != null) {
            p.setBufferTravelMinutes(clampBufferMinutes("bufferTravelMinutes", input.bufferTravelMinutes()));
        }
        if (input.bufferCleanupMinutes() != null) {
            p.setBufferCleanupMinutes(clampBufferMinutes("bufferCleanupMinutes", input.bufferCleanupMinutes()));
        }

        Instant now = clock.instant();
        MediaSlotResult logoResult = updateProviderMedia(
                actor.userId(), p.getOrganizationId(), p.getId(), MediaPurpose.PUBLIC_AVATAR,
                "PROVIDER_LOGO", p.getLogoMediaId(), p.getLogoUrl(), input.logoMediaId(),
                Boolean.TRUE.equals(input.clearLogo()), now);
        p.setLogoMediaId(logoResult.mediaId());
        p.setLogoUrl(logoResult.url());

        MediaSlotResult coverResult = updateProviderMedia(
                actor.userId(), p.getOrganizationId(), p.getId(), MediaPurpose.PUBLIC_IMAGE,
                "PROVIDER_COVER", p.getCoverMediaId(), p.getCoverUrl(), input.coverMediaId(),
                Boolean.TRUE.equals(input.clearCover()), now);
        p.setCoverMediaId(coverResult.mediaId());
        p.setCoverUrl(coverResult.url());

        ProviderEntity saved = providerRepository.saveAndFlush(p);
        return toPublicProviderResponses(List.of(saved)).getFirst();
    }

    @Transactional(readOnly = true)
    public ProviderManageProfileResponse getCurrentProviderManageProfile(ActorContext actor) {
        if (actor == null || actor.organizationId() == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Organization context is required.");
        }
        ProviderEntity p = providerRepository.findByOrganizationId(actor.organizationId())
                .or(() -> providerRepository.findById(actor.organizationId()))
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        accessPolicy.assertCanManageProvider(actor, p);
        return toManageProfileResponse(p);
    }

    @Transactional(readOnly = true)
    public ProviderManageProfileResponse getProviderManageProfile(UUID providerId, ActorContext actor) {
        requireProviderManager(providerId, actor);
        ProviderEntity p = providerRepository.findById(providerId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        return toManageProfileResponse(p);
    }

    private record MediaSlotResult(UUID mediaId, String url) {
    }

    private MediaSlotResult updateProviderMedia(
            String actorUserId,
            UUID orgId,
            UUID providerId,
            MediaPurpose purpose,
            String ownerEntityType,
            UUID currentMediaId,
            String currentUrl,
            UUID nextMediaId,
            boolean clear,
            Instant now) {
        if (clear) {
            if (currentMediaId != null) {
                mediaAdapter.enqueueDetached(ownerEntityType, providerId, List.of(currentMediaId), now);
            }
            return new MediaSlotResult(null, null);
        }
        if (nextMediaId == null) {
            return new MediaSlotResult(currentMediaId, currentUrl);
        }
        if (nextMediaId.equals(currentMediaId) && currentUrl != null && !currentUrl.isBlank()) {
            return new MediaSlotResult(currentMediaId, currentUrl);
        }
        List<UUID> replaced = (currentMediaId != null && !currentMediaId.equals(nextMediaId))
                ? List.of(currentMediaId)
                : List.of();
        List<AuthoritativeMediaItem> reserved = mediaAdapter.reserveMediaIdsWithMetadata(
                actorUserId, orgId, purpose, ownerEntityType, providerId, List.of(nextMediaId), replaced, now);
        String resolvedUrl = reserved.isEmpty() ? currentUrl : reserved.getFirst().publicUrl();
        return new MediaSlotResult(nextMediaId, resolvedUrl);
    }

    private String normalizeOptionalPublicPhone(String raw) {
        String trimmed = blankToNull(raw);
        if (trimmed == null) {
            return null;
        }
        String digitsOnly = trimmed.replaceAll("[\\s.-]", "");
        if (!digitsOnly.matches("^(\\+?84|0)\\d{8,10}$")) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "publicPhone is not a valid Vietnam phone number.");
        }
        return trimmed;
    }

    private String normalizeOptionalPublicEmail(String raw) {
        String trimmed = blankToNull(raw);
        if (trimmed == null) {
            return null;
        }
        if (trimmed.length() > 255 || !trimmed.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "publicEmail must be a valid email address.");
        }
        return trimmed;
    }

    private static final int MAX_OFFERING_GALLERY_ITEMS = 6;

    @Transactional
    public ServiceOfferingResponse saveOffering(UUID id, OfferingInput input, ActorContext actor) {
        var item = id == null ? new ServiceOffering()
                : offeringRepository.findByIdAndDeletedAtIsNull(id)
                        .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        UUID provider = id == null ? input.providerId() : item.getProviderId();
        if (provider == null)
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        requireProviderManager(provider, actor);
        ProviderEntity providerEntity = providerRepository.findById(provider)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        if (input.providerId() != null && !provider.equals(input.providerId()))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        if (input.inspectionFee() != null && input.inspectionFee() < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "inspectionFee must be >= 0.");
        }
        boolean wasActive = id != null && item.isActive();
        boolean priceChanged = false;
        Instant now = clock.instant();
        if (id == null) {
            if (input.name() == null || input.category() == null || input.basePrice() == null
                    || input.estimatedDurationMinutes() == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
            }
            item.setId(UUID.randomUUID());
            item.setProviderId(provider);
            item.setCreatedAt(now);
            item.setPriceType(ServicePriceType.FIXED);
            item.setInspectionFeePolicy(InspectionFeePolicy.NO_FEE);
            item.setPriceVersion(1);
            item.transitionTo(PublicationStatus.DRAFT);
        }
        if (input.name() != null)
            item.setName(input.name().trim());
        String effectiveCategoryCode = ServiceCategoryEntity.normalizeCode(
                input.category() != null ? input.category() : item.getCategory());
        boolean categoryChanged = id != null
                && input.category() != null
                && !effectiveCategoryCode.equalsIgnoreCase(item.getCategory());
        PublicationStatus targetStatus = resolveTargetPublicationStatus(id == null, item, input);
        boolean activating = targetStatus == PublicationStatus.PUBLISHED && !wasActive;
        ServiceCategoryEntity category = (id == null || categoryChanged || activating)
                ? categoryService.requireActiveCategory(effectiveCategoryCode)
                : categoryService.requireCategory(effectiveCategoryCode);
        item.setCategory(category.getCode());

        if (input.description() != null)
            item.setDescription(blankToNull(input.description()));
        if (input.shortDescription() != null) {
            String shortDesc = blankToNull(input.shortDescription());
            if (shortDesc != null && shortDesc.length() > 300) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "shortDescription must be <= 300 characters.");
            }
            item.setShortDescription(shortDesc);
        }
        if (input.includedWork() != null) {
            String inc = blankToNull(input.includedWork());
            if (inc != null && inc.length() > 4000) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "includedWork must be <= 4000 characters.");
            }
            item.setIncludedWork(inc);
        }
        if (input.excludedWork() != null) {
            String exc = blankToNull(input.excludedWork());
            if (exc != null && exc.length() > 4000) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "excludedWork must be <= 4000 characters.");
            }
            item.setExcludedWork(exc);
        }
        if (input.preparationNotes() != null) {
            String prep = blankToNull(input.preparationNotes());
            if (prep != null && prep.length() > 2000) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "preparationNotes must be <= 2000 characters.");
            }
            item.setPreparationNotes(prep);
        }

        if (input.basePrice() != null) {
            if (id != null && input.basePrice() != item.getBasePrice())
                priceChanged = true;
            item.setBasePrice(input.basePrice());
        }
        if (input.priceType() != null) {
            if (id != null && input.priceType() != item.getPriceType())
                priceChanged = true;
            item.setPriceType(input.priceType());
        }
        if (input.inspectionFee() != null) {
            if (id != null && !input.inspectionFee().equals(item.getInspectionFee()))
                priceChanged = true;
            item.setInspectionFee(input.inspectionFee());
        }
        if (input.inspectionFeePolicy() != null) {
            if (id != null && input.inspectionFeePolicy() != item.getInspectionFeePolicy())
                priceChanged = true;
            item.setInspectionFeePolicy(input.inspectionFeePolicy());
        }
        long softThreshold = governanceService.getInspectionFeeSoftWarningVnd();
        item.setInspectionFeeAuditFlag(item.getInspectionFee() != null && item.getInspectionFee() > softThreshold);

        if (id == null || input.workmanshipDurationDays() != null || categoryChanged) {
            int workmanshipDays = input.workmanshipDurationDays() != null
                    ? input.workmanshipDurationDays()
                    : category.getDefaultWorkmanshipDays();
            if (!category.isValidWorkmanshipDays(workmanshipDays)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "workmanshipDurationDays for " + category.getCode() + " must be within ["
                                + category.getMinWorkmanshipDays() + ", " + category.getMaxWorkmanshipDays() + "].");
            }
            item.setWorkmanshipDurationDays(workmanshipDays);
        }

        if (priceChanged) {
            item.setPriceVersion(Math.max(1, item.getPriceVersion()) + 1);
        }
        if (input.estimatedDurationMinutes() != null)
            item.setEstimatedDurationMinutes(input.estimatedDurationMinutes());

        MediaSlotResult thumb = updateProviderMedia(
                actor.userId(), providerEntity.getOrganizationId(), item.getId(),
                MediaPurpose.PUBLIC_IMAGE, "SERVICE_OFFERING_THUMBNAIL",
                item.getThumbnailMediaId(), item.getThumbnailUrl(),
                input.thumbnailMediaId(), Boolean.TRUE.equals(input.clearThumbnail()), now);
        item.setThumbnailMediaId(thumb.mediaId());
        item.setThumbnailUrl(thumb.url());

        if (input.galleryMediaIds() != null) {
            item.setGalleryMedia(syncOfferingGallery(
                    actor.userId(), providerEntity.getOrganizationId(), item, input.galleryMediaIds(), now));
        }

        if (id == null || input.attributes() != null || categoryChanged) {
            item.setAttributes(attributeValidator.normalizeAndValidateForSave(
                    category.getId(),
                    item.getAttributes(),
                    input.attributes(),
                    categoryChanged));
        }

        if (id == null || input.compatibilityMode() != null || input.deviceCompatibility() != null || categoryChanged) {
            CompatibilityMode nextMode = input.compatibilityMode() != null
                    ? input.compatibilityMode()
                    : (categoryChanged ? CompatibilityMode.NOT_APPLICABLE : item.getCompatibilityMode());
            DeviceCompatibilitySpec rawSpec = input.deviceCompatibility() != null
                    ? input.deviceCompatibility()
                    : (categoryChanged ? DeviceCompatibilitySpec.empty() : item.getDeviceCompatibility());
            item.setCompatibilityMode(nextMode != null ? nextMode : CompatibilityMode.NOT_APPLICABLE);
            item.setDeviceCompatibility(compatibilityEvaluator.validateAndNormalize(
                    category.getId(), item.getCompatibilityMode(), rawSpec));
        }

        item.transitionTo(targetStatus);
        if (item.getPublicationStatus() == PublicationStatus.PUBLISHED) {
            assertOfferingPublishable(item, providerEntity, category);
        }

        ServiceOffering saved = offeringRepository.save(item);
        if (wasActive && !saved.isActive()) {
            enqueueOfferingDeactivatedEvent(saved, "PROVIDER_DEACTIVATED");
        }
        return toOfferingResponse(saved);
    }

    @Transactional
    public ServiceOfferingResponse publishOffering(UUID id, ActorContext actor) {
        ServiceOffering item = offeringRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        requireProviderManager(item.getProviderId(), actor);
        ProviderEntity providerEntity = providerRepository.findById(item.getProviderId())
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        ServiceCategoryEntity category = categoryService.requireActiveCategory(item.getCategory());
        assertOfferingPublishable(item, providerEntity, category);
        item.transitionTo(PublicationStatus.PUBLISHED);
        return toOfferingResponse(offeringRepository.saveAndFlush(item));
    }

    @Transactional
    public ServiceOfferingResponse deactivateOffering(UUID id, ActorContext actor) {
        ServiceOffering item = offeringRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        requireProviderManager(item.getProviderId(), actor);
        boolean wasActive = item.isActive();
        item.transitionTo(PublicationStatus.INACTIVE);
        ServiceOffering saved = offeringRepository.saveAndFlush(item);
        if (wasActive) {
            enqueueOfferingDeactivatedEvent(saved, "PROVIDER_DEACTIVATED");
        }
        return toOfferingResponse(saved);
    }

    @Transactional(readOnly = true)
    public OfferingPublishReadinessResponse getOfferingPublishReadiness(UUID id, ActorContext actor) {
        ServiceOffering item = offeringRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        requireProviderManager(item.getProviderId(), actor);
        ProviderEntity providerEntity = providerRepository.findById(item.getProviderId())
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        ServiceCategoryEntity category = categoryService.findByCode(item.getCategory()).orElse(null);
        List<String> reasons = evaluatePublishReadiness(item, providerEntity, category);
        return new OfferingPublishReadinessResponse(
                item.getId(),
                item.getPublicationStatus() != null ? item.getPublicationStatus()
                        : (item.isActive() ? PublicationStatus.PUBLISHED : PublicationStatus.DRAFT),
                reasons.isEmpty(),
                reasons);
    }

    private PublicationStatus resolveTargetPublicationStatus(
            boolean creating, ServiceOffering item, OfferingInput input) {
        if (input.publicationStatus() != null) {
            return input.publicationStatus();
        }
        if (input.active() != null) {
            if (Boolean.TRUE.equals(input.active())) {
                return PublicationStatus.PUBLISHED;
            }
            if (creating) {
                return PublicationStatus.DRAFT;
            }
            return item.getPublicationStatus() == PublicationStatus.DRAFT
                    ? PublicationStatus.DRAFT
                    : PublicationStatus.INACTIVE;
        }
        if (creating) {
            return PublicationStatus.DRAFT;
        }
        return item.getPublicationStatus() != null
                ? item.getPublicationStatus()
                : (item.isActive() ? PublicationStatus.PUBLISHED : PublicationStatus.DRAFT);
    }

    private void assertOfferingPublishable(
            ServiceOffering item, ProviderEntity providerEntity, ServiceCategoryEntity category) {
        if (!"ACTIVE".equalsIgnoreCase(providerEntity.getStatus())) {
            throw new DomainException(ProviderErrorCode.ORGANIZATION_NOT_APPROVED,
                    "Tổ chức/Nhà cung cấp chưa ở trạng thái hoạt động để mở bán dịch vụ.");
        }
        qualificationEligibilityService.assertEligible(providerEntity.getId(), category.getCode());
        if (coverageAreaRepository.countByServiceOfferingIdAndActiveTrue(item.getId()) == 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "At least 1 active ServiceCoverageArea is required before activating a ServiceOffering.");
        }
        List<String> readinessIssues = evaluateOfferingPayloadReadiness(item, category);
        if (!readinessIssues.isEmpty()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, String.join(" ", readinessIssues));
        }
    }

    private List<String> evaluatePublishReadiness(
            ServiceOffering item, ProviderEntity providerEntity, ServiceCategoryEntity category) {
        List<String> reasons = new java.util.ArrayList<>();
        if (!"ACTIVE".equalsIgnoreCase(providerEntity.getStatus())) {
            reasons.add("Đơn vị cung cấp hiện không ở trạng thái ACTIVE.");
        }
        if (category == null || !category.isActive()) {
            reasons.add("Danh mục dịch vụ không tồn tại hoặc đang ngừng hoạt động.");
        } else {
            var eligibility = qualificationEligibilityService.evaluateCategory(providerEntity.getId(), category);
            if (!eligibility.eligible()) {
                reasons.add(eligibility.blockingReason() != null
                        ? eligibility.blockingReason()
                        : "Chưa đáp ứng đầy đủ chứng chỉ bắt buộc của danh mục " + category.getName() + ".");
            }
            reasons.addAll(evaluateOfferingPayloadReadiness(item, category));
        }
        if (coverageAreaRepository.countByServiceOfferingIdAndActiveTrue(item.getId()) == 0) {
            reasons.add("Cần cấu hình ít nhất 1 khu vực phục vụ trước khi mở bán.");
        }
        return List.copyOf(reasons);
    }

    private List<String> evaluateOfferingPayloadReadiness(ServiceOffering item, ServiceCategoryEntity category) {
        List<String> reasons = new java.util.ArrayList<>();
        if (item.getName() == null || item.getName().isBlank()) {
            reasons.add("Thiếu tên dịch vụ.");
        }
        if (item.getEstimatedDurationMinutes() <= 0) {
            reasons.add("Thời lượng ước tính phải lớn hơn 0 phút.");
        }
        if (category != null && !category.isValidWorkmanshipDays(item.getWorkmanshipDurationDays())) {
            reasons.add("Thời hạn bảo hành tay nghề nằm ngoài giới hạn danh mục.");
        }
        if (item.getPriceType() == ServicePriceType.FIXED && item.getBasePrice() <= 0) {
            reasons.add("Dịch vụ giá cố định cần giá cơ bản lớn hơn 0.");
        }
        if ((item.getShortDescription() == null || item.getShortDescription().isBlank())
                && (item.getDescription() == null || item.getDescription().isBlank())) {
            reasons.add("Cần mô tả ngắn hoặc mô tả chi tiết cho dịch vụ.");
        }
        List<ServiceCategoryFieldEntity> activeFields = category != null
                ? categoryFieldRepository.findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(category.getId())
                : null;
        if (activeFields != null) {
            reasons.addAll(attributeValidator.evaluateRequiredForPublish(activeFields, item.getAttributes()));
        }
        reasons.addAll(compatibilityEvaluator.evaluatePublishReadiness(activeFields, item));
        return reasons;
    }

    private List<OfferingMediaItem> syncOfferingGallery(
            String actorUserId, UUID orgId, ServiceOffering item, List<UUID> nextIds, Instant now) {
        if (nextIds.size() > MAX_OFFERING_GALLERY_ITEMS) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Thư viện ảnh dịch vụ tối đa " + MAX_OFFERING_GALLERY_ITEMS + " ảnh.");
        }
        Set<UUID> seen = new LinkedHashSet<>();
        for (UUID mediaId : nextIds) {
            if (mediaId == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "galleryMediaIds cannot contain null.");
            }
            if (!seen.add(mediaId)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Duplicate mediaId in galleryMediaIds: " + mediaId);
            }
        }

        List<OfferingMediaItem> existing = item.getGalleryMedia() != null ? item.getGalleryMedia() : List.of();
        Map<UUID, String> existingUrls = existing.stream()
                .filter(g -> g.mediaId() != null)
                .collect(
                        Collectors.toMap(OfferingMediaItem::mediaId, g -> g.url() != null ? g.url() : "", (a, b) -> a));

        List<UUID> removed = existing.stream()
                .map(OfferingMediaItem::mediaId)
                .filter(Objects::nonNull)
                .filter(id -> !seen.contains(id))
                .toList();
        if (!removed.isEmpty()) {
            mediaAdapter.enqueueDetached("SERVICE_OFFERING_GALLERY", item.getId(), removed, now);
        }

        List<UUID> added = nextIds.stream()
                .filter(id -> !existingUrls.containsKey(id))
                .toList();
        Map<UUID, String> addedUrls = new LinkedHashMap<>();
        if (!added.isEmpty()) {
            List<AuthoritativeMediaItem> reserved = mediaAdapter.reserveMediaIdsWithMetadata(
                    actorUserId, orgId, MediaPurpose.PUBLIC_IMAGE,
                    "SERVICE_OFFERING_GALLERY", item.getId(), added, List.of(), now);
            for (AuthoritativeMediaItem m : reserved) {
                if (m.mediaId() != null && m.publicUrl() != null) {
                    addedUrls.put(m.mediaId(), m.publicUrl());
                }
            }
        }

        List<OfferingMediaItem> ordered = new java.util.ArrayList<>(nextIds.size());
        for (int i = 0; i < nextIds.size(); i++) {
            UUID mid = nextIds.get(i);
            String url = addedUrls.containsKey(mid) ? addedUrls.get(mid) : existingUrls.get(mid);
            ordered.add(new OfferingMediaItem(mid, url, i));
        }
        return ordered;
    }

    @Transactional
    public List<CoverageAreaItem> replaceOfferingCoverage(UUID offeringId, UpsertServiceCoverageRequest request,
            ActorContext actor) {
        ServiceOffering offering = offeringRepository.findByIdAndDeletedAtIsNull(offeringId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        requireProviderManager(offering.getProviderId(), actor);
        List<CoverageAreaItem> areas = request != null && request.areas() != null ? request.areas() : List.of();
        long activeCount = 0;
        for (CoverageAreaItem a : areas) {
            if (a == null || a.locationCode() == null || a.locationCode().isBlank()
                    || a.level() == null
                    || (!"PROVINCE".equalsIgnoreCase(a.level()) && !"WARD".equalsIgnoreCase(a.level()))) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Coverage area must have valid PROVINCE or WARD level and locationCode.");
            }
            if (a.active() == null || a.active()) {
                activeCount++;
            }
        }
        if (offering.isActive() && activeCount == 0) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Cannot remove the last active ServiceCoverageArea while the ServiceOffering is ACTIVE.");
        }
        coverageAreaRepository.deleteByServiceOfferingId(offeringId);
        coverageAreaRepository.flush();
        Instant now = Instant.now();
        for (CoverageAreaItem a : areas) {
            boolean isActive = a.active() == null || a.active();
            if (!isActive)
                continue;
            coverageAreaRepository.save(ServiceCoverageAreaEntity.builder()
                    .id(UUID.randomUUID())
                    .serviceOfferingId(offeringId)
                    .providerId(offering.getProviderId())
                    .locationCode(a.locationCode().trim())
                    .level(a.level().trim().toUpperCase())
                    .active(true)
                    .createdAt(now)
                    .build());
        }
        return getOfferingCoverage(offeringId);
    }

    private void enqueueOfferingDeactivatedEvent(ServiceOffering offering, String reason) {
        Instant now = Instant.now();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("providerId", offering.getProviderId().toString());
        data.put("serviceOfferingId", offering.getId().toString());
        data.put("category", offering.getCategory());
        data.put("reason", reason);
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.OFFERING_DEACTIVATED);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        try {
            outboxRepository.save(ProviderOutboxEventEntity.builder()
                    .id(UUID.randomUUID())
                    .aggregateType("ServiceOffering")
                    .aggregateId(offering.getId())
                    .eventType(DomainEventContracts.OFFERING_DEACTIVATED)
                    .routingKey(DomainEventContracts.OFFERING_DEACTIVATED)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize offering deactivated event.", ex);
        }
    }

    @Transactional(readOnly = true)
    public List<CoverageAreaItem> getOfferingCoverage(UUID offeringId) {
        return coverageAreaRepository.findByServiceOfferingIdAndActiveTrueOrderByLevelAscLocationCodeAsc(offeringId)
                .stream()
                .map(c -> new CoverageAreaItem(c.getLocationCode(), c.getLevel(), c.isActive()))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ServiceOfferingResponse> listEligibleOfferings(String category, String provinceCode, String wardCode) {
        String normCategory = blankToNull(category);
        String normProvince = blankToNull(provinceCode);
        String normWard = blankToNull(wardCode);
        List<ServiceOffering> activeOfferings = offeringRepository.findAll().stream()
                .filter(ServiceOffering::isActive)
                .filter(o -> normCategory == null || normCategory.equalsIgnoreCase(o.getCategory()))
                .toList();
        if (activeOfferings.isEmpty()) {
            return List.of();
        }
        Set<UUID> providerIds = activeOfferings.stream().map(ServiceOffering::getProviderId)
                .collect(Collectors.toSet());
        List<ProviderEntity> rawProviders = providerRepository.findAllById(providerIds).stream()
                .filter(p -> "ACTIVE".equalsIgnoreCase(p.getStatus()))
                .toList();
        Set<UUID> orgIds = rawProviders.stream()
                .map(ProviderEntity::getOrganizationId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, OrganizationStatus> orgStatusById = orgIds.isEmpty()
                ? Map.of()
                : organizationRepository.findAllById(orgIds).stream()
                        .collect(Collectors.toMap(OrganizationEntity::getId, OrganizationEntity::getStatus,
                                (a, b) -> a));
        Map<UUID, ProviderEntity> activeProviders = rawProviders.stream()
                .filter(p -> p.getOrganizationId() == null
                        || !orgStatusById.containsKey(p.getOrganizationId())
                        || orgStatusById.get(p.getOrganizationId()) == OrganizationStatus.APPROVED)
                .collect(Collectors.toMap(ProviderEntity::getId, p -> p));

        Map<String, ServiceCategoryEntity> categoriesByCode = categoryRepository.findAll().stream()
                .collect(Collectors.toMap(c -> ServiceCategoryEntity.normalizeCode(c.getCode()), c -> c, (a, b) -> a));

        List<ServiceOffering> candidateOfferings = activeOfferings.stream()
                .filter(o -> activeProviders.containsKey(o.getProviderId()))
                .filter(o -> {
                    ServiceCategoryEntity cat = categoriesByCode
                            .get(ServiceCategoryEntity.normalizeCode(o.getCategory()));
                    return cat != null && cat.isActive();
                })
                .toList();
        if (candidateOfferings.isEmpty()) {
            return List.of();
        }

        Set<ProviderCategoryKey> distinctPairs = candidateOfferings.stream()
                .map(o -> new ProviderCategoryKey(
                        o.getProviderId(),
                        categoriesByCode.get(ServiceCategoryEntity.normalizeCode(o.getCategory())).getCode()))
                .collect(Collectors.toSet());
        Map<ProviderCategoryKey, Boolean> eligibilityByPair = qualificationEligibilityService
                .batchEvaluateEligibility(distinctPairs, clock.instant());

        List<ServiceOffering> eligibleOfferings = candidateOfferings.stream()
                .filter(o -> {
                    String catCode = categoriesByCode.get(ServiceCategoryEntity.normalizeCode(o.getCategory()))
                            .getCode();
                    return eligibilityByPair.getOrDefault(new ProviderCategoryKey(o.getProviderId(), catCode), false);
                })
                .toList();
        if (eligibleOfferings.isEmpty()) {
            return List.of();
        }

        Map<UUID, List<ServiceCoverageAreaEntity>> coverageByOffering = coverageAreaRepository
                .findByServiceOfferingIdInAndActiveTrue(
                        eligibleOfferings.stream().map(ServiceOffering::getId).collect(Collectors.toSet()))
                .stream()
                .collect(Collectors.groupingBy(ServiceCoverageAreaEntity::getServiceOfferingId));

        List<ServiceOffering> filtered = eligibleOfferings.stream()
                .filter(o -> matchesCoverage(coverageByOffering.getOrDefault(o.getId(), List.of()), normProvince,
                        normWard))
                .sorted(Comparator
                        .comparingInt((ServiceOffering o) -> coverageRank(
                                coverageByOffering.getOrDefault(o.getId(), List.of()), normProvince, normWard))
                        .thenComparing(Comparator
                                .comparingDouble(
                                        (ServiceOffering o) -> activeProviders.get(o.getProviderId()).getRatingAvg())
                                .reversed())
                        .thenComparing(ServiceOffering::getId))
                .toList();
        Map<UUID, String> names = activeProviders.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getName()));
        return toOfferingResponses(filtered, names);
    }

    @Transactional(readOnly = true)
    public List<ServiceOfferingResponse> listAffiliatedInstallationOfferings(UUID merchantOrgId) {
        if (merchantOrgId == null) {
            return List.of();
        }
        Optional<OrganizationEntity> merchantOpt = organizationRepository.findById(merchantOrgId);
        if (merchantOpt.isEmpty() || merchantOpt.get().getStatus() != OrganizationStatus.APPROVED) {
            return List.of();
        }
        OrganizationType type = merchantOpt.get().getType();
        if (type != OrganizationType.COMMERCE && type != OrganizationType.BOTH) {
            return List.of();
        }
        Set<UUID> allowedOrgIds = new java.util.LinkedHashSet<>();
        if (type == OrganizationType.BOTH) {
            allowedOrgIds.add(merchantOrgId);
        }
        if (merchantInstallAffiliationRepository != null) {
            merchantInstallAffiliationRepository
                    .findByMerchantOrgIdAndStatusOrderByCreatedAtDesc(merchantOrgId, EntityStatus.ACTIVE.name())
                    .stream()
                    .map(MerchantInstallAffiliationEntity::getServiceOrgId)
                    .filter(orgId -> organizationRepository.findById(orgId)
                            .map(o -> o.getStatus() == OrganizationStatus.APPROVED
                                    && (o.getType() == OrganizationType.SERVICE || o.getType() == OrganizationType.BOTH))
                            .orElse(false))
                    .forEach(allowedOrgIds::add);
        }
        if (allowedOrgIds.isEmpty()) {
            return List.of();
        }
        Set<UUID> allowedProviderIds = providerRepository.findAll().stream()
                .filter(p -> "ACTIVE".equalsIgnoreCase(p.getStatus()))
                .filter(p -> allowedOrgIds.contains(p.getId())
                        || (p.getOrganizationId() != null && allowedOrgIds.contains(p.getOrganizationId())))
                .map(ProviderEntity::getId)
                .collect(Collectors.toSet());
        if (allowedProviderIds.isEmpty()) {
            return List.of();
        }
        return listEligibleOfferings(null, null, null).stream()
                .filter(o -> allowedProviderIds.contains(o.providerId()))
                .toList();
    }

    @Transactional(readOnly = true)
    public boolean isOfferingQualificationSatisfied(ServiceOffering o) {
        return qualificationEligibilityService.isEligible(o.getProviderId(), o.getCategory());
    }

    @Transactional(readOnly = true)
    public boolean isCategoryQualificationVerified(UUID providerId, String categoryCode) {
        return qualificationEligibilityService.isEligible(providerId, categoryCode);
    }

    @Transactional(readOnly = true)
    public boolean isProviderIdentityVerified(UUID providerId) {
        return providerRepository.findById(providerId)
                .flatMap(p -> organizationRepository.findById(p.getOrganizationId()))
                .map(o -> o.isIdentityVerified() && o.getStatus() == OrganizationStatus.APPROVED)
                .orElse(false);
    }

    private boolean matchesCoverage(List<ServiceCoverageAreaEntity> areas, String provinceCode, String wardCode) {
        if (provinceCode == null && wardCode == null) {
            return true;
        }
        if (areas == null || areas.isEmpty()) {
            return false;
        }
        for (ServiceCoverageAreaEntity a : areas) {
            if (!a.isActive())
                continue;
            if (wardCode != null && "WARD".equalsIgnoreCase(a.getLevel())
                    && wardCode.equalsIgnoreCase(a.getLocationCode())) {
                return true;
            }
            if (provinceCode != null && "PROVINCE".equalsIgnoreCase(a.getLevel())
                    && provinceCode.equalsIgnoreCase(a.getLocationCode())) {
                return true;
            }
        }
        return false;
    }

    private int coverageRank(List<ServiceCoverageAreaEntity> areas, String provinceCode, String wardCode) {
        if (areas != null && wardCode != null) {
            boolean wardMatch = areas.stream()
                    .anyMatch(a -> a.isActive() && "WARD".equalsIgnoreCase(a.getLevel())
                            && wardCode.equalsIgnoreCase(a.getLocationCode()));
            if (wardMatch)
                return 0;
        }
        if (areas != null && provinceCode != null) {
            boolean provinceMatch = areas.stream()
                    .anyMatch(a -> a.isActive() && "PROVINCE".equalsIgnoreCase(a.getLevel())
                            && provinceCode.equalsIgnoreCase(a.getLocationCode()));
            if (provinceMatch)
                return 1;
        }
        return 2;
    }

    @Transactional
    public void deleteOffering(UUID id, ActorContext actor) {
        var item = offeringRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        requireProviderManager(item.getProviderId(), actor);
        Instant now = clock.instant();
        if (item.getThumbnailMediaId() != null) {
            mediaAdapter.enqueueDetached("SERVICE_OFFERING_THUMBNAIL", item.getId(),
                    List.of(item.getThumbnailMediaId()), now);
        }
        List<UUID> galleryIds = item.getGalleryMedia() == null ? List.of()
                : item.getGalleryMedia().stream()
                        .map(OfferingMediaItem::mediaId)
                        .filter(Objects::nonNull)
                        .toList();
        if (!galleryIds.isEmpty()) {
            mediaAdapter.enqueueDetached("SERVICE_OFFERING_GALLERY", item.getId(), galleryIds, now);
        }
        if (item.getPublicationStatus() == PublicationStatus.DRAFT) {
            coverageAreaRepository.deleteByServiceOfferingId(item.getId());
            offeringRepository.delete(item);
            return;
        }
        boolean wasActive = item.isActive();
        item.transitionTo(PublicationStatus.INACTIVE);
        item.setDeletedAt(now);
        ServiceOffering saved = offeringRepository.save(item);
        if (wasActive) {
            enqueueOfferingDeactivatedEvent(saved, "PROVIDER_DEACTIVATED");
        }
    }

    @Transactional
    public TechnicianResponse saveTechnician(UUID id, TechnicianInput input, ActorContext actor) {
        scheduleReconciliationService.lockScheduleMutation();
        var item = id == null ? new Technician()
                : technicianRepository.lockById(id)
                        .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
        UUID provider = id == null ? input.providerId() : item.getProviderId();
        if (provider == null)
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        requireProviderManager(provider, actor);
        if (input.providerId() != null && !provider.equals(input.providerId()))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        String prevStatus = item.getStatus();
        String prevSpecialties = item.getSpecialties();
        var itemToSave = item;
        if (id == null) {
            if (input.profileId() == null || input.fullName() == null || input.specialties() == null)
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
            itemToSave.setId(UUID.randomUUID());
            itemToSave.setProviderId(provider);
            itemToSave.setStatus("ACTIVE");
            itemToSave.setCreatedAt(Instant.now());
        }
        if (input.profileId() != null && id != null && !input.profileId().equals(item.getProfileId()))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        if (input.profileId() != null)
            item.setProfileId(input.profileId());
        if (input.fullName() != null)
            item.setFullName(input.fullName());
        if (input.specialties() != null) {
            Set<String> existingSpecialties = item.getSpecialties() == null || item.getSpecialties().isBlank()
                    ? Set.of()
                    : Arrays.stream(item.getSpecialties().split(","))
                            .map(ServiceCategoryEntity::normalizeCode)
                            .filter(s -> !s.isEmpty())
                            .collect(Collectors.toSet());
            Set<String> normalized = new java.util.LinkedHashSet<>();
            for (String rawSpec : input.specialties()) {
                String code = ServiceCategoryEntity.normalizeCode(rawSpec);
                if (code.isEmpty()) {
                    continue;
                }
                if (!"ALL".equals(code) && !existingSpecialties.contains(code)) {
                    code = categoryService.requireActiveCategory(code).getCode();
                }
                normalized.add(code);
            }
            if (normalized.isEmpty()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "At least 1 specialty is required.");
            }
            item.setSpecialties(String.join(",", normalized));
        }
        if (input.experienceYears() != null)
            item.setExperienceYears(input.experienceYears());
        if (input.serviceAreaCodes() != null) {
            item.setServiceAreaCodes(AllocationPlanner.serializeAreaCodes(input.serviceAreaCodes()));
        }
        if (input.status() != null) {
            if ("INACTIVE".equals(input.status()) && item.getActiveAllocations() > 0)
                throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT);
            item.setStatus(input.status());
        }
        if (id != null && (input.specialties() != null || input.serviceAreaCodes() != null)) {
            for (TechnicianAllocation allocation : allocationRepository.findByTechnicianIdAndStatus(id, "ALLOCATED")) {
                if ((input.specialties() != null && (allocation.getServiceCategory() == null
                        || !SpecialtyMatcher.matchesCategory(item.getSpecialties(), allocation.getServiceCategory())))
                        || !AllocationPlanner.matchesServiceArea(item, allocation.getServiceAreaCode())) {
                    throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT,
                            "Thay đổi kỹ năng hoặc vùng phục vụ làm mất điều kiện thực hiện booking hiện tại.");
                }
            }
        }
        Technician saved = technicianRepository.save(item);
        enqueueTechnicianRoleSyncEvent(saved.getProviderId(), saved.getProfileId());
        if (id != null && (!Objects.equals(prevStatus, saved.getStatus())
                || !Objects.equals(prevSpecialties, saved.getSpecialties()))) {
            reconciliationService.reconcileProviderOfferings(
                    saved.getProviderId(), "TECHNICIAN_UPDATED", clock.instant());
        }
        return toTechnicianResponse(saved);
    }

    @Transactional
    public void deleteTechnician(UUID id, ActorContext actor) {
        scheduleReconciliationService.lockScheduleMutation();
        var item = technicianRepository.lockById(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
        requireProviderManager(item.getProviderId(), actor);
        if (item.getActiveAllocations() > 0)
            throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT);
        item.setStatus("INACTIVE");
        Technician saved = technicianRepository.save(item);
        enqueueTechnicianRoleSyncEvent(saved.getProviderId(), saved.getProfileId());
        reconciliationService.reconcileProviderOfferings(
                saved.getProviderId(), "TECHNICIAN_DEACTIVATED", clock.instant());
    }

    private void enqueueTechnicianRoleSyncEvent(UUID providerId, String profileId) {
        if (profileId == null || profileId.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        UUID eventId = UUID.randomUUID();
        Map<String, Object> data = Map.of(
                "providerId", providerId.toString(),
                "affectedUserIds", List.of(profileId));
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId.toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.ORG_MEMBER_CHANGED);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        try {
            outboxRepository.save(ProviderOutboxEventEntity.builder()
                    .id(eventId)
                    .aggregateType("Technician")
                    .aggregateId(providerId)
                    .eventType(DomainEventContracts.ORG_MEMBER_CHANGED)
                    .routingKey(DomainEventContracts.ORG_MEMBER_CHANGED)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize technician role sync event.", ex);
        }
    }

    @Transactional(readOnly = true)
    public TechnicianResponse me(String user) {
        return toTechnicianResponse(resolveTechnicianOrDemo("me", user));
    }

    @Transactional
    public TechnicianResponse updateMyOnlineStatus(String userId, boolean online) {
        scheduleReconciliationService.lockScheduleMutation();
        Technician tech = resolveTechnicianOrDemo("me", userId);
        tech = technicianRepository.lockById(tech.getId())
                .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
        if (!EntityStatus.ACTIVE.name().equalsIgnoreCase(tech.getStatus())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Tài khoản kỹ thuật viên hiện không hoạt động.");
        }
        tech.setOnline(online);
        return toTechnicianResponse(technicianRepository.save(tech));
    }

    @Transactional
    public void deleteSchedule(String technicianId, UUID windowId, ActorContext actor, String ifMatch) {
        scheduleReconciliationService.lockScheduleMutation();
        var tech = resolveTechnicianOrDemo(technicianId, actor.userId());
        accessPolicy.assertCanManageTechnicianSchedule(actor, tech);
        tech = technicianRepository.lockById(tech.getId())
                .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
        var window = scheduleWindowRepository.findById(windowId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SCHEDULE_WINDOW_NOT_FOUND));
        if (!window.getTechnicianId().equals(tech.getId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        EtagSupport.verifyIfMatch(ifMatch, window.getVersion());
        if (!window.getEndsAt().isAfter(scheduleReconciliationService.now())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Không thể xóa ca làm việc đã kết thúc.");
        }
        if (ScheduleReconciliationService.isBooked(window)) {
            boolean canViewBookingId = accessPolicy.canViewScheduleBookingIds(actor, tech);
            throw new ScheduleAllocationConflictException(
                    "Không thể xóa khung giờ đã được phân bổ cho booking.",
                    List.of(new ScheduleConflictItem(
                            window.getId(),
                            canViewBookingId ? window.getAllocatedBookingId() : null,
                            window.getStartsAt(),
                            window.getEndsAt())));
        }
        Instant startsAt = window.getStartsAt();
        Instant endsAt = window.getEndsAt();
        assertNoBufferedAllocation(tech.getId(), startsAt, endsAt);
        String source = window.getSource();
        scheduleWindowRepository.delete(window);
        scheduleWindowRepository.flush();

        Instant now = scheduleReconciliationService.now();
        if (ScheduleReconciliationService.SOURCE_RECURRING.equalsIgnoreCase(source) && endsAt.isAfter(now)) {
            ZoneId zone = scheduleReconciliationService.resolveZone(
                    weeklyScheduleRuleRepository.findByTechnicianIdOrderByEffectiveFromAsc(tech.getId()));
            ZonedDateTime zStart = startsAt.atZone(zone);
            ZonedDateTime zEnd = endsAt.atZone(zone);
            LocalDate localDate = zStart.toLocalDate();
            scheduleExceptionRepository.saveAndFlush(ScheduleException.builder()
                    .id(UUID.randomUUID())
                    .technicianId(tech.getId())
                    .localDate(localDate)
                    .exceptionType(ScheduleExceptionType.UNAVAILABLE)
                    .startTime(zStart.toLocalTime())
                    .endTime(zEnd.toLocalDate().equals(localDate) ? zEnd.toLocalTime()
                            : LocalTime.MAX.truncatedTo(ChronoUnit.SECONDS))
                    .reason("Xóa khung giờ")
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
        }
        technicianScheduleAuditRepository.save(TechnicianScheduleAudit.builder()
                .id(UUID.randomUUID())
                .technicianId(tech.getId())
                .organizationId(tech.getProviderId())
                .actorId(actor != null ? actor.userId() : "SYSTEM")
                .action(ScheduleReconciliationService.SOURCE_RECURRING.equalsIgnoreCase(source)
                        ? "RECURRING_SLOT_DELETED"
                        : "MANUAL_SLOT_DELETED")
                .scope("SINGLE_SLOT")
                .detailsJson("{\"windowId\":\"" + windowId + "\"}")
                .createdAt(now)
                .build());
        enqueueManualScheduleUpdatedEvent(
                tech,
                ScheduleReconciliationService.SOURCE_RECURRING.equalsIgnoreCase(source)
                        ? "RECURRING_SLOT_DELETED"
                        : "MANUAL_SLOT_DELETED",
                "Tổ chức vừa xóa một khung giờ làm việc của bạn.",
                now);
    }

    private final ProviderRepository providerRepository;
    private final ServiceOfferingRepository offeringRepository;
    private final ServiceCoverageAreaRepository coverageAreaRepository;
    private final TechnicianRepository technicianRepository;
    private final ScheduleWindowRepository scheduleWindowRepository;
    private final TechnicianAllocationRepository allocationRepository;
    private final ProviderAllocationOperationRepository operationRepository;
    private final OrganizationRepository organizationRepository;
    private final OrganizationMemberRepository organizationMemberRepository;
    private final ProviderAccessPolicy accessPolicy;
    private final PlatformTransactionManager transactionManager;
    private final QualificationEligibilityService qualificationEligibilityService;
    private final OfferingEligibilityReconciliationService reconciliationService;
    private final PlatformGovernanceService governanceService;
    private final ProviderOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;
    private final ScheduleReconciliationService scheduleReconciliationService;
    private final ScheduleExceptionRepository scheduleExceptionRepository;
    private final WeeklyScheduleRuleRepository weeklyScheduleRuleRepository;
    private final TechnicianScheduleAuditRepository technicianScheduleAuditRepository;
    private final ProviderMediaAdapter mediaAdapter;
    private final ServiceCategoryService categoryService;
    private final ServiceCategoryRepository categoryRepository;
    private final ServiceCategoryFieldRepository categoryFieldRepository;
    private final DynamicOfferingAttributeValidator attributeValidator;
    private final DeviceCompatibilityEvaluator compatibilityEvaluator;
    private final ProviderScheduleProperties scheduleProperties;
    private final Clock clock;

    private final MerchantInstallAffiliationRepository merchantInstallAffiliationRepository;

    public int getImmediateBookingThresholdMinutes() {
        return scheduleProperties.getImmediateBookingThresholdMinutes();
    }

    public boolean isImmediateBooking(Instant preferredStart, Instant referenceNow) {
        if (preferredStart == null || referenceNow == null) {
            return false;
        }
        return !preferredStart.isAfter(referenceNow.plus(getImmediateBookingThresholdMinutes(), ChronoUnit.MINUTES));
    }

    @Transactional(readOnly = true)
    public ServiceOfferingResponse getOffering(UUID serviceId) {
        ServiceOffering offering = offeringRepository.findById(serviceId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        return toOfferingResponse(offering);
    }

    @Transactional(readOnly = true)
    public ServiceOfferingResponse getPublicOrOwnedOffering(UUID serviceId, ActorContext optionalActor) {
        return toOfferingResponse(resolvePublicOrOwnedOfferingEntity(serviceId, optionalActor));
    }

    @Transactional(readOnly = true)
    public DeviceCompatibilityCheckResponse checkOfferingCompatibility(
            UUID serviceId, DeviceCompatibilityCheckRequest request, ActorContext optionalActor) {
        ServiceOffering offering = resolvePublicOrOwnedOfferingEntity(serviceId, optionalActor);
        return compatibilityEvaluator.evaluate(offering, request);
    }

    @Transactional(readOnly = true)
    public boolean isOfferingCoveredAt(UUID offeringId, String provinceCode, String wardCode) {
        String normProvince = provinceCode != null && !provinceCode.isBlank() ? provinceCode.trim() : null;
        String normWard = wardCode != null && !wardCode.isBlank() ? wardCode.trim() : null;
        if (normProvince == null && normWard == null) {
            return false;
        }
        List<ServiceCoverageAreaEntity> areas = coverageAreaRepository
                .findByServiceOfferingIdAndActiveTrueOrderByLevelAscLocationCodeAsc(offeringId);
        return areas.stream().anyMatch(area -> ("WARD".equalsIgnoreCase(area.getLevel()) && normWard != null
                && area.getLocationCode().equalsIgnoreCase(normWard))
                || ("PROVINCE".equalsIgnoreCase(area.getLevel()) && normProvince != null
                        && area.getLocationCode().equalsIgnoreCase(normProvince)));
    }

    @Transactional(readOnly = true)
    public DeviceCompatibilityCheckResponse checkOfferingCompatibilityInternal(
            UUID serviceId, String deviceType, String brand, String model, String specsJson) {
        ServiceOffering offering = offeringRepository.findById(serviceId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        return compatibilityEvaluator.evaluate(
                offering, new DeviceCompatibilityCheckRequest(deviceType, brand, model, parseDeviceSpecs(specsJson)));
    }

    private Map<String, Object> parseDeviceSpecs(String specsJson) {
        if (specsJson == null || specsJson.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(specsJson, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Malformed device specs JSON.");
        }
    }

    private ServiceOffering resolvePublicOrOwnedOfferingEntity(UUID serviceId, ActorContext optionalActor) {
        ServiceOffering offering = offeringRepository.findById(serviceId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND));
        if (isPubliclyDiscoverable(offering)) {
            return offering;
        }
        if (optionalActor != null) {
            try {
                requireProviderManager(offering.getProviderId(), optionalActor);
                return offering;
            } catch (DomainException ignored) {
                // Hide unpublished/ineligible offering details from non-owners
            }
        }
        throw new DomainException(ProviderErrorCode.SERVICE_NOT_FOUND);
    }

    private boolean isPubliclyDiscoverable(ServiceOffering offering) {
        if (!offering.isActive() || offering.getPublicationStatus() != PublicationStatus.PUBLISHED) {
            return false;
        }
        if (!isProviderActive(offering.getProviderId())) {
            return false;
        }
        boolean categoryActive = categoryService.findByCode(offering.getCategory())
                .map(ServiceCategoryEntity::isActive)
                .orElse(false);
        return categoryActive
                && qualificationEligibilityService.isEligible(offering.getProviderId(), offering.getCategory());
    }

    @Transactional(readOnly = true)
    public ProviderResponse getProvider(UUID providerId) {
        ProviderEntity p = providerRepository.findById(providerId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.PROVIDER_NOT_FOUND));
        return toPublicProviderResponses(List.of(p)).getFirst();
    }

    @Transactional(readOnly = true)
    public TechnicianResponse getTechnician(UUID technicianId) {
        Technician t = technicianRepository.findById(technicianId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
        return toTechnicianResponse(t);
    }

    @Transactional(readOnly = true)
    public Technician resolveTechnicianOrDemo(String technicianIdOrMe, String jwtSubject) {
        if ("me".equalsIgnoreCase(technicianIdOrMe)) {
            if (jwtSubject == null || jwtSubject.isBlank()) {
                throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
            }
            return technicianRepository.findByProfileId(jwtSubject)
                    .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
        }
        UUID id = UUID.fromString(technicianIdOrMe);
        return technicianRepository.findById(id)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.TECHNICIAN_NOT_FOUND));
    }

    @Transactional(readOnly = true)
    public boolean isProviderActive(UUID providerId) {
        return providerId != null && providerRepository.findById(providerId)
                .filter(p -> EntityStatus.ACTIVE.name().equalsIgnoreCase(p.getStatus()))
                .isPresent();
    }

    @Transactional(readOnly = true)
    public boolean verifyOrganizationMembership(UUID orgId, String userId) {
        return resolveMembershipRole(orgId, userId).isPresent();
    }

    @Transactional(readOnly = true)
    public Optional<String> resolveMembershipRole(UUID orgId, String userId) {
        if (orgId == null || userId == null || userId.isBlank()) {
            return Optional.empty();
        }
        Optional<OrganizationEntity> orgOpt = organizationRepository.findById(orgId);
        if (orgOpt.isPresent()) {
            OrganizationEntity org = orgOpt.get();
            if (org.getStatus() != OrganizationStatus.APPROVED) {
                return Optional.empty();
            }
            Optional<String> memberRole = organizationMemberRepository.findByOrganizationIdAndUserId(orgId, userId)
                    .filter(m -> EntityStatus.ACTIVE.name().equalsIgnoreCase(m.getStatus()))
                    .map(m -> m.getRole().name());
            if (memberRole.isPresent()) {
                return memberRole;
            }
        }
        boolean isProviderOwner = providerRepository.findById(orgId)
                .or(() -> providerRepository.findByOrganizationId(orgId))
                .filter(p -> EntityStatus.ACTIVE.name().equalsIgnoreCase(p.getStatus()))
                .map(p -> userId.equals(p.getOwnerProfileId()))
                .orElse(false);
        if (isProviderOwner) {
            return Optional.of(OrgRole.ORG_OWNER.name());
        }
        boolean isActiveTech = technicianRepository.findByProfileId(userId)
                .filter(t -> EntityStatus.ACTIVE.name().equalsIgnoreCase(t.getStatus()))
                .map(t -> orgId.equals(t.getProviderId()))
                .orElse(false)
                && isProviderActive(orgId);
        return isActiveTech ? Optional.of(OrgRole.ORG_TECHNICIAN.name()) : Optional.empty();
    }

    @Transactional(readOnly = true)
    public PageResponse<ScheduleWindowResponse> listScheduleWindowsPage(
            String technicianIdOrMe, ActorContext actor, int page, int size) {
        PageResponse.validate(page, size);
        List<ScheduleWindowResponse> all = listScheduleWindows(technicianIdOrMe, actor);
        int from = Math.min((page - 1) * size, all.size());
        int to = Math.min(from + size, all.size());
        return PageResponse.of(all.subList(from, to), page, size, all.size());
    }

    @Transactional(readOnly = true)
    public List<ScheduleWindowResponse> listScheduleWindows(String technicianIdOrMe, ActorContext actor) {
        Technician tech = resolveTechnicianOrDemo(technicianIdOrMe, actor != null ? actor.userId() : null);
        boolean includeBookingId = accessPolicy.canViewScheduleBookingIds(actor, tech);
        return scheduleWindowRepository.findByTechnicianIdOrderByStartsAtAsc(tech.getId())
                .stream()
                .map(w -> toScheduleResponse(w, includeBookingId))
                .toList();
    }

    @Transactional
    public ScheduleWindowResponse createScheduleWindow(
            String technicianIdOrMe,
            ActorContext actor,
            CreateScheduleWindowRequest request) {
        scheduleReconciliationService.lockScheduleMutation();
        Technician tech = resolveTechnicianOrDemo(technicianIdOrMe, actor.userId());
        accessPolicy.assertCanManageTechnicianSchedule(actor, tech);
        if (!request.endsAt().isAfter(request.startsAt())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "endsAt must be after startsAt.");
        }
        Instant now = scheduleReconciliationService.now();
        if (!request.endsAt().isAfter(now)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Không thể tạo ca làm việc đã kết thúc trong quá khứ.");
        }
        technicianRepository.lockById(tech.getId());
        if (scheduleReconciliationService.hasUnavailableExceptionOverlap(tech.getId(), request.startsAt(),
                request.endsAt())) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_OVERLAP,
                    "Khung giờ trùng với ngày/giờ nghỉ phép (UNAVAILABLE) đã cấu hình.");
        }
        List<ScheduleWindow> overlaps = scheduleWindowRepository.findOverlapping(
                tech.getId(), request.startsAt(), request.endsAt());
        if (!overlaps.isEmpty()) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_OVERLAP);
        }
        ScheduleWindow saved = scheduleWindowRepository.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID())
                .technicianId(tech.getId())
                .startsAt(request.startsAt())
                .endsAt(request.endsAt())
                .status(ScheduleWindowStatus.AVAILABLE.name())
                .source(ScheduleReconciliationService.SOURCE_MANUAL)
                .createdAt(now)
                .build());
        enqueueManualScheduleUpdatedEvent(
                tech,
                "MANUAL_SLOT_CREATED",
                "Tổ chức vừa thêm một khung giờ làm việc mới cho bạn.",
                now);
        scheduleReconciliationService.mergeAdjacentAvailableSameSource(tech.getId());
        return toScheduleResponse(saved);
    }

    @Transactional
    public ScheduleWindowResponse updateScheduleWindow(
            String technicianIdOrMe,
            ActorContext actor,
            UUID windowId,
            String ifMatchHeader,
            UpdateScheduleWindowRequest request) {
        scheduleReconciliationService.lockScheduleMutation();
        Technician tech = resolveTechnicianOrDemo(technicianIdOrMe, actor.userId());
        accessPolicy.assertCanManageTechnicianSchedule(actor, tech);
        technicianRepository.lockById(tech.getId());
        ScheduleWindow window = scheduleWindowRepository.findById(windowId)
                .orElseThrow(() -> new DomainException(ProviderErrorCode.SCHEDULE_WINDOW_NOT_FOUND));
        if (!window.getTechnicianId().equals(tech.getId())) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN, "Not the owner of this schedule window.");
        }
        EtagSupport.verifyIfMatch(ifMatchHeader, window.getVersion());
        if (!window.getEndsAt().isAfter(scheduleReconciliationService.now())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Không thể chỉnh sửa ca làm việc đã kết thúc.");
        }
        if (ScheduleReconciliationService.isBooked(window)) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT);
        }
        Instant oldStart = window.getStartsAt();
        Instant oldEnd = window.getEndsAt();
        boolean wasRecurring = ScheduleReconciliationService.SOURCE_RECURRING.equalsIgnoreCase(window.getSource());

        if (request.startsAt() != null) {
            window.setStartsAt(request.startsAt());
        }
        if (request.endsAt() != null) {
            window.setEndsAt(request.endsAt());
        }
        if (!window.getEndsAt().isAfter(window.getStartsAt())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "endsAt must be after startsAt.");
        }
        if (!window.getEndsAt().isAfter(scheduleReconciliationService.now())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Không thể dời ca làm việc về thời điểm đã kết thúc trong quá khứ.");
        }
        boolean overlaps = scheduleWindowRepository
                .findOverlapping(tech.getId(), window.getStartsAt(), window.getEndsAt())
                .stream()
                .anyMatch(w -> !w.getId().equals(windowId));
        if (overlaps) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_OVERLAP);
        }
        if (request.status() != null && !request.status().isBlank()) {
            String normalizedStatus = request.status().trim().toUpperCase();
            ScheduleWindowStatus parsedStatus;
            try {
                parsedStatus = ScheduleWindowStatus.valueOf(normalizedStatus);
            } catch (IllegalArgumentException ex) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid schedule status.");
            }
            if (parsedStatus == ScheduleWindowStatus.BOOKED) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Cannot set BOOKED status via schedule management API.");
            }
            window.setStatus(normalizedStatus);
        }
        if (ScheduleWindowStatus.AVAILABLE.name().equalsIgnoreCase(window.getStatus())
                && scheduleReconciliationService.hasUnavailableExceptionOverlap(
                        tech.getId(), window.getStartsAt(), window.getEndsAt())) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_OVERLAP,
                    "Khung giờ trùng với ngày/giờ nghỉ phép (UNAVAILABLE) đã cấu hình.");
        }
        List<IntervalMath.TimeRange> removedAvailability = IntervalMath.subtract(
                List.of(new IntervalMath.TimeRange(oldStart, oldEnd)),
                "AVAILABLE".equals(window.getStatus())
                        ? List.of(new IntervalMath.TimeRange(window.getStartsAt(), window.getEndsAt())) : List.of());
        for (IntervalMath.TimeRange removed : removedAvailability) {
            assertNoBufferedAllocation(tech.getId(), removed.start(), removed.end());
        }
        // Promote manually edited recurring slot to MANUAL and record UNAVAILABLE
        // exceptions for any
        // removed future portions so subsequent worker runs never regenerate removed
        // hours (BR-SCH-062).
        if (wasRecurring) {
            window.setSource(ScheduleReconciliationService.SOURCE_MANUAL);
            window.setOriginRuleId(null);
        }
        ScheduleWindow saved = scheduleWindowRepository.saveAndFlush(window);
        if (wasRecurring) {
            Instant now = scheduleReconciliationService.now();
            List<IntervalMath.TimeRange> removed = IntervalMath.clipAfter(
                    IntervalMath.subtract(
                            List.of(new IntervalMath.TimeRange(oldStart, oldEnd)),
                            List.of(new IntervalMath.TimeRange(saved.getStartsAt(), saved.getEndsAt()))),
                    now);
            if (!removed.isEmpty()) {
                ZoneId zone = scheduleReconciliationService.resolveZone(
                        weeklyScheduleRuleRepository.findByTechnicianIdOrderByEffectiveFromAsc(tech.getId()));
                for (IntervalMath.TimeRange seg : removed) {
                    ZonedDateTime zStart = seg.start().atZone(zone);
                    ZonedDateTime zEnd = seg.end().atZone(zone);
                    LocalDate localDate = zStart.toLocalDate();
                    scheduleExceptionRepository.saveAndFlush(ScheduleException.builder()
                            .id(UUID.randomUUID())
                            .technicianId(tech.getId())
                            .localDate(localDate)
                            .exceptionType(ScheduleExceptionType.UNAVAILABLE)
                            .startTime(zStart.toLocalTime())
                            .endTime(zEnd.toLocalDate().equals(localDate)
                                    ? zEnd.toLocalTime()
                                    : LocalTime.MAX.truncatedTo(ChronoUnit.SECONDS))
                            .reason("Điều chỉnh khung giờ")
                            .createdAt(now)
                            .updatedAt(now)
                            .build());
                }
            }
        }
        enqueueManualScheduleUpdatedEvent(
                tech,
                "MANUAL_SLOT_UPDATED",
                "Tổ chức vừa điều chỉnh khung giờ làm việc của bạn.",
                scheduleReconciliationService.now());
        return toScheduleResponse(saved);
    }

    private void enqueueManualScheduleUpdatedEvent(
            Technician tech,
            String action,
            String summary,
            Instant now) {
        if (tech.getProfileId() == null || tech.getProfileId().isBlank()) {
            return;
        }
        UUID eventId = UUID.randomUUID();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("technicianId", tech.getId().toString());
        data.put("technicianProfileId", tech.getProfileId());
        data.put("organizationId", tech.getProviderId().toString());
        data.put("action", action);
        data.put("summary", summary);

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId.toString());
        envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.PROVIDER_SCHEDULE_UPDATED);
        envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
        envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
        envelope.put(DomainEventContracts.FIELD_DATA, data);
        try {
            outboxRepository.save(ProviderOutboxEventEntity.builder()
                    .id(eventId)
                    .aggregateType("TechnicianSchedule")
                    .aggregateId(tech.getId())
                    .eventType(DomainEventContracts.PROVIDER_SCHEDULE_UPDATED)
                    .routingKey(DomainEventContracts.PROVIDER_SCHEDULE_UPDATED)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize manual schedule updated event.", ex);
        }
    }

    public AllocationOutcome allocateTechnicianForBooking(
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd) {
        return allocateTechnicianForBooking(
                intentId, bookingId, serviceId, deviceType, preferredStart, preferredEnd, null, false);
    }

    public AllocationOutcome allocateTechnicianForBooking(
            String intentId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID preferredProviderId,
            boolean strictProviderMatch) {
        return allocateTechnicianForBooking(intentId, bookingId, serviceId, deviceType, preferredStart, preferredEnd,
                preferredProviderId, strictProviderMatch, null);
    }

    public AllocationOutcome allocateTechnicianForBooking(String intentId, UUID bookingId, UUID serviceId,
            String deviceType, Instant preferredStart, Instant preferredEnd, UUID preferredProviderId,
            boolean strictProviderMatch, UUID technicianId) {
        return allocateTechnicianForBooking(null, intentId, bookingId, serviceId, deviceType,
                preferredStart, preferredEnd, preferredProviderId, strictProviderMatch, technicianId);
    }

    public AllocationOutcome allocateTechnicianForBooking(UUID operationId, String intentId, UUID bookingId,
            UUID serviceId, String deviceType, Instant preferredStart, Instant preferredEnd,
            UUID preferredProviderId, boolean strictProviderMatch, UUID technicianId) {
        return allocateTechnicianForBooking(
                operationId, intentId, bookingId, serviceId, deviceType,
                preferredStart, preferredEnd, preferredProviderId, strictProviderMatch, technicianId,
                null, Set.of(), null, false);
    }

    public AllocationOutcome allocateTechnicianForBooking(UUID operationId, String intentId, UUID bookingId,
            UUID serviceId, String deviceType, Instant preferredStart, Instant preferredEnd,
            UUID preferredProviderId, boolean strictProviderMatch, UUID technicianId,
            String serviceAreaCode, Set<UUID> excludedTechnicianIds, Instant offerExpiresAt, boolean forceCommit) {
        return allocateTechnicianForBooking(
                operationId, intentId, bookingId, serviceId, deviceType,
                preferredStart, preferredEnd, preferredProviderId, strictProviderMatch, technicianId,
                serviceAreaCode, excludedTechnicianIds, offerExpiresAt, forceCommit, 0L);
    }

    public AllocationOutcome allocateTechnicianForBooking(UUID operationId, String intentId, UUID bookingId,
            UUID serviceId, String deviceType, Instant preferredStart, Instant preferredEnd,
            UUID preferredProviderId, boolean strictProviderMatch, UUID technicianId,
            String serviceAreaCode, Set<UUID> excludedTechnicianIds, Instant offerExpiresAt, boolean forceCommit,
            long minAssignmentGeneration) {
        if (!preferredEnd.isAfter(preferredStart))
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);

        if (operationId != null) {
            AllocationOutcome precheck = prepareAllocationOperation(operationId, bookingId);
            if (precheck != null) {
                return precheck;
            }
        }

        Optional<TechnicianAllocation> existing = allocationRepository.findByIntentId(intentId);
        if (existing.isPresent()) {
            TechnicianAllocation alloc = existing.get();
            if (!"ALLOCATED".equals(alloc.getStatus()) || !bookingId.equals(alloc.getBookingId())
                    || (technicianId != null && !technicianId.equals(alloc.getTechnicianId()))) {
                return finishOperationFailure(operationId, null, "ALLOCATION_CONFLICT");
            }
            Technician tech = technicianRepository.findById(alloc.getTechnicianId()).orElseThrow();
            return new AllocationOutcome(
                    true,
                    tech.getId(),
                    tech.getProfileId(),
                    tech.getFullName(),
                    alloc.getProviderId(),
                    alloc.getId(),
                    "",
                    "FEASIBLE",
                    alloc.getAssignmentStatus(),
                    alloc.getGeneration(),
                    alloc.getOfferExpiresAt(),
                    List.of());
        }

        Optional<ServiceOffering> offeringOpt = offeringRepository.findById(serviceId);
        if (offeringOpt.isEmpty() || !offeringOpt.get().isActive()
                || !isProviderActive(offeringOpt.get().getProviderId())) {
            return finishOperationFailure(operationId, null, "SERVICE_NOT_AVAILABLE");
        }
        ServiceOffering offering = offeringOpt.get();
        UUID targetProviderId = preferredProviderId != null ? preferredProviderId : offering.getProviderId();

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            AllocationOutcome outcome = tx.execute(txStatus -> allocateSerializedInTransaction(
                    operationId,
                    intentId,
                    bookingId,
                    offering,
                    deviceType,
                    preferredStart,
                    preferredEnd,
                    targetProviderId,
                    strictProviderMatch,
                    technicianId,
                    serviceAreaCode,
                    excludedTechnicianIds != null ? excludedTechnicianIds : Set.of(),
                    offerExpiresAt,
                    forceCommit,
                    minAssignmentGeneration,
                    true));
            if (outcome != null && !outcome.allocated()) {
                if ("UNKNOWN".equals(outcome.outcomeStatus())) {
                    return outcome;
                }
                return finishOperationFailure(operationId, targetProviderId, outcome.failureReason());
            }
            return outcome;
        } catch (DataIntegrityViolationException conflictEx) {
            return finishOperationFailure(operationId, targetProviderId, "ALLOCATION_CONFLICT");
        }
    }

    private AllocationOutcome allocateSerializedInTransaction(
            UUID operationId,
            String intentId,
            UUID bookingId,
            ServiceOffering offering,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID targetProviderId,
            boolean strictProviderMatch,
            UUID requestedTechnicianId,
            String serviceAreaCode,
            Set<UUID> excludedTechnicianIds,
            Instant offerExpiresAt,
            boolean forceCommit,
            long minAssignmentGeneration,
            boolean allowPlanned) {
        scheduleReconciliationService.lockScheduleMutation();
        ProviderEntity targetProvider = providerRepository.findById(targetProviderId).orElse(null);
        BufferPolicy buffer = AllocationPlanner.resolveBuffer(targetProvider, scheduleProperties);
        Instant effectiveStart = buffer.effectiveStart(preferredStart);
        Instant effectiveEnd = buffer.effectiveEnd(preferredEnd);

        // Canonical lock order: (providerId, localDateVn) advisory lock first, then sorted technician IDs.
        acquireProviderDayLocks(targetProviderId, effectiveStart, effectiveEnd);

        Instant now = scheduleReconciliationService.now();
        boolean effectiveForceCommit = forceCommit || !scheduleProperties.isRequireExplicitOfferAcceptance();
        int dispatchLeadMins = scheduleProperties.getOfferDispatchLeadMinutes();
        boolean startAsPlanned = !effectiveForceCommit
                && allowPlanned
                && requestedTechnicianId == null
                && dispatchLeadMins > 0
                && preferredStart.isAfter(now.plus(dispatchLeadMins, ChronoUnit.MINUTES));
        Instant effectiveOfferExpiry = (effectiveForceCommit || startAsPlanned) ? null
                : (offerExpiresAt != null ? offerExpiresAt : defaultOfferExpiry(preferredStart, now));
        String targetAssignmentStatus = effectiveForceCommit ? "COMMITTED" : (startAsPlanned ? "PLANNED" : "OFFERED");
        String normalizedCategory = ServiceCategoryEntity.normalizeCode(offering.getCategory());
        String normalizedAreaCsv = AllocationPlanner.serializeAreaCodes(
                serviceAreaCode == null ? List.of() : Arrays.asList(serviceAreaCode.split(",")));

        List<Technician> candidates = strictProviderMatch
                ? technicianRepository.findByProviderIdAndStatus(targetProviderId, EntityStatus.ACTIVE.name())
                : technicianRepository.findByStatus(EntityStatus.ACTIVE.name());

        boolean immediateBooking = isImmediateBooking(preferredStart, now);
        Set<UUID> candidateProviderIds = candidates.stream()
                .map(Technician::getProviderId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<UUID> activeProviderIds = candidateProviderIds.isEmpty()
                ? Set.of()
                : providerRepository.findAllById(candidateProviderIds).stream()
                        .filter(p -> EntityStatus.ACTIVE.name().equalsIgnoreCase(p.getStatus()))
                        .map(ProviderEntity::getId)
                        .collect(Collectors.toSet());

        List<Technician> matchingCandidates = candidates.stream()
                .filter(t -> requestedTechnicianId == null || requestedTechnicianId.equals(t.getId()))
                .filter(t -> requestedTechnicianId != null || !excludedTechnicianIds.contains(t.getId()))
                .filter(t -> t.getProviderId() != null && activeProviderIds.contains(t.getProviderId()))
                .filter(t -> AllocationPlanner.matchesServiceArea(t, normalizedAreaCsv))
                .filter(t -> requestedTechnicianId != null
                        || ((!immediateBooking || t.isOnline())
                                && matchesSpecialty(
                                        t,
                                        deviceType == null || deviceType.isBlank() ? offering.getCategory() : deviceType,
                                        offering.getCategory())))
                .toList();

        Set<ProviderCategoryKey> orgKeys = new java.util.HashSet<>();
        orgKeys.add(new ProviderCategoryKey(offering.getProviderId(), normalizedCategory));
        matchingCandidates.stream()
                .map(Technician::getProviderId)
                .filter(Objects::nonNull)
                .map(pid -> new ProviderCategoryKey(pid, normalizedCategory))
                .forEach(orgKeys::add);
        Instant effectiveNow = clock.instant();
        Map<ProviderCategoryKey, Boolean> orgEligibility = qualificationEligibilityService
                .batchEvaluateEligibility(orgKeys, effectiveNow);
        if (!orgEligibility.getOrDefault(
                new ProviderCategoryKey(offering.getProviderId(), normalizedCategory), false)) {
            return new AllocationOutcome(false, null, "", "", targetProviderId, null, "SERVICE_NOT_AVAILABLE");
        }

        List<Technician> orgEligibleCandidates = matchingCandidates.stream()
                .filter(t -> orgEligibility.getOrDefault(
                        new ProviderCategoryKey(t.getProviderId(), normalizedCategory), false))
                .toList();
        Map<UUID, Boolean> techQualById = qualificationEligibilityService.evaluateTechniciansQualifiedForCategory(
                orgEligibleCandidates, offering.getCategory(), effectiveNow);

        List<Technician> qualifiedPool = orgEligibleCandidates.stream()
                .filter(t -> initialQualificationAndOnlineCheck(
                        t, offering, deviceType, immediateBooking,
                        techQualById.getOrDefault(t.getId(), false)).isEmpty())
                .sorted(Comparator
                        .comparingDouble((Technician t) -> aiRankScoreWithStoreAffinity(t, targetProviderId))
                        .reversed()
                        .thenComparingInt(AllocationPlanner::specialtyBreadth)
                        .thenComparing(Technician::getId))
                .toList();

        List<Technician> directlyFree = qualifiedPool.stream()
                .filter(t -> {
                    BufferPolicy candidateBuffer = AllocationPlanner.resolveBuffer(
                            providerRepository.findById(t.getProviderId()).orElseThrow(), scheduleProperties);
                    return scheduleEligibilityBuffered(t.getId(), preferredStart, preferredEnd,
                            candidateBuffer.effectiveStart(preferredStart), candidateBuffer.effectiveEnd(preferredEnd)).isEmpty();
                })
                .toList();

        for (Technician candidate : directlyFree) {
            BufferPolicy candidateBuffer = AllocationPlanner.resolveBuffer(
                    providerRepository.findById(candidate.getProviderId()).orElseThrow(), scheduleProperties);
            AllocationOutcome claimed = claimCandidateSlotSerialized(
                    operationId, intentId, bookingId, candidate.getId(), offering.getId(),
                    normalizedCategory, normalizedAreaCsv,
                    preferredStart, preferredEnd, candidateBuffer.effectiveStart(preferredStart), candidateBuffer.effectiveEnd(preferredEnd),
                    targetAssignmentStatus, effectiveOfferExpiry, effectiveForceCommit ? now : null,
                    minAssignmentGeneration, List.of());
            if (claimed != null) {
                return claimed;
            }
        }

        if (requestedTechnicianId != null) {
            if (orgEligibleCandidates.isEmpty() && !matchingCandidates.isEmpty()) {
                return new AllocationOutcome(false, null, "", "", targetProviderId, null, "SERVICE_NOT_AVAILABLE");
            }
            String manualFailure = orgEligibleCandidates.stream()
                    .findFirst()
                    .map(t -> initialEligibilityBuffered(
                            t, offering, deviceType, immediateBooking, preferredStart, preferredEnd,
                            effectiveStart, effectiveEnd, techQualById.getOrDefault(t.getId(), false)))
                    .filter(r -> "TECHNICIAN_QUALIFICATION_REQUIRED".equals(r) || "SPECIALTY_MISMATCH".equals(r))
                    .orElse(null);
            String reason = manualFailure != null
                    ? manualFailure
                    : (strictProviderMatch ? "NO_AVAILABLE_TECHNICIAN_IN_WARRANTY_ORGANIZATION" : "NO_AVAILABLE_TECHNICIAN");
            return new AllocationOutcome(false, null, "", "", targetProviderId, null, reason);
        }

        if (qualifiedPool.isEmpty()) {
            return new AllocationOutcome(
                    false, null, "", "", targetProviderId, null,
                    strictProviderMatch ? "NO_AVAILABLE_TECHNICIAN_IN_WARRANTY_ORGANIZATION" : "NO_AVAILABLE_TECHNICIAN");
        }

        SolverResult solverResult = solveReplanInMemory(
                targetProviderId, preferredStart, preferredEnd, effectiveStart, effectiveEnd,
                qualifiedPool.stream().filter(t -> targetProviderId.equals(t.getProviderId())).toList(),
                candidates.stream().filter(t -> targetProviderId.equals(t.getProviderId())).toList(), now, effectiveNow);
        if (solverResult.status() == SolverStatus.UNKNOWN) {
            String unknownReason = solverResult.reason() != null && !solverResult.reason().isBlank()
                    ? solverResult.reason()
                    : "ALLOCATION_SOLVER_TIMEOUT";
            return new AllocationOutcome(
                    false, null, "", "", targetProviderId, null,
                    unknownReason, "UNKNOWN", "UNASSIGNED", 0L, null, List.of());
        }
        if (solverResult.status() != SolverStatus.FEASIBLE || solverResult.chosenTechnician() == null) {
            if (!strictProviderMatch && qualifiedPool.stream().anyMatch(t -> !targetProviderId.equals(t.getProviderId()))) {
                return new AllocationOutcome(false, null, "", "", targetProviderId, null,
                        "ALLOCATION_SOLVER_SEARCH_LIMIT", "UNKNOWN", "UNASSIGNED", 0L, null, List.of());
            }
            return new AllocationOutcome(
                    false, null, "", "", targetProviderId, null,
                    strictProviderMatch ? "NO_AVAILABLE_TECHNICIAN_IN_WARRANTY_ORGANIZATION" : "NO_AVAILABLE_TECHNICIAN");
        }

        List<SwappedAllocationInfo> executedSwaps = new ArrayList<>();
        for (CandidateMove move : solverResult.replannedMoves()) {
            SwappedAllocationInfo swapped = executeReplanMoveSerialized(
                    move.movedAllocation(), move.targetTechnician(), buffer, now);
            executedSwaps.add(swapped);
        }

        AllocationOutcome claimed = claimCandidateSlotSerialized(
                operationId, intentId, bookingId, solverResult.chosenTechnician().getId(), offering.getId(),
                normalizedCategory, normalizedAreaCsv,
                preferredStart, preferredEnd, effectiveStart, effectiveEnd,
                targetAssignmentStatus, effectiveOfferExpiry, effectiveForceCommit ? now : null,
                minAssignmentGeneration, List.copyOf(executedSwaps));
        if (claimed != null && claimed.allocated()) {
            return claimed;
        }
        throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT,
                "Replan could not allocate the incoming booking; all moves rolled back.");
    }

    private SolverResult solveReplanInMemory(
            UUID providerId,
            Instant preferredStart,
            Instant preferredEnd,
            Instant effectiveStart,
            Instant effectiveEnd,
            List<Technician> qualifiedPool,
            List<Technician> allProviderTechnicians,
            Instant now,
            Instant effectiveNow) {
        if (allProviderTechnicians.isEmpty()) {
            return new SolverResult(SolverStatus.INFEASIBLE, null, List.of(), "NO_AVAILABLE_TECHNICIAN");
        }
        List<UUID> techIds = allProviderTechnicians.stream().map(Technician::getId).toList();
        Instant queryFloor = effectiveStart.minus(12, ChronoUnit.HOURS);
        Instant queryCeil = effectiveEnd.plus(12, ChronoUnit.HOURS);
        List<ScheduleWindow> windows = scheduleWindowRepository.findOverlappingForTechnicians(
                techIds, queryFloor, queryCeil);
        List<TechnicianAllocation> activeAllocs = allocationRepository.findActiveByProviderOverlapping(
                providerId, queryFloor, queryCeil);
        Map<UUID, List<ScheduleWindow>> windowsByTech = windows.stream()
                .collect(Collectors.groupingBy(ScheduleWindow::getTechnicianId));
        Map<UUID, List<TechnicianAllocation>> allocsByTech = activeAllocs.stream()
                .collect(Collectors.groupingBy(TechnicianAllocation::getTechnicianId));

        Set<String> activeCategories = activeAllocs.stream()
                .map(TechnicianAllocation::getServiceCategory)
                .filter(Objects::nonNull)
                .map(ServiceCategoryEntity::normalizeCode)
                .collect(Collectors.toSet());
        Map<String, Map<UUID, Boolean>> qualCache = new java.util.HashMap<>();
        for (String cat : activeCategories) {
            qualCache.put(cat, qualificationEligibilityService.evaluateTechniciansQualifiedForCategory(
                    allProviderTechnicians, cat, effectiveNow));
        }
        Instant freezeThreshold = now.plus(scheduleProperties.getFreezeBeforeStartMinutes(), ChronoUnit.MINUTES);
        long deadlineNano = System.nanoTime() + (scheduleProperties.getSolverTimeoutMillis() * 1_000_000L);
        return AllocationPlanner.planWithBoundedReplan(
                preferredStart,
                preferredEnd,
                effectiveStart,
                effectiveEnd,
                qualifiedPool,
                allProviderTechnicians,
                windowsByTech,
                allocsByTech,
                (existingAlloc, altTech) -> {
                    if (!EntityStatus.ACTIVE.name().equalsIgnoreCase(altTech.getStatus())) {
                        return false;
                    }
                    boolean immediateExisting = isImmediateBooking(existingAlloc.getStartsAt(), now);
                    if (immediateExisting && !altTech.isOnline()) {
                        return false;
                    }
                    String cat = ServiceCategoryEntity.normalizeCode(existingAlloc.getServiceCategory());
                    if (cat.isEmpty() || !SpecialtyMatcher.matches(altTech.getSpecialties(), cat, cat)) {
                        return false;
                    }
                    if (!AllocationPlanner.matchesServiceArea(altTech, existingAlloc.getServiceAreaCode())) {
                        return false;
                    }
                    return qualCache.getOrDefault(cat, Map.of()).getOrDefault(altTech.getId(), false);
                },
                freezeThreshold,
                deadlineNano);
    }

    private SwappedAllocationInfo executeReplanMoveSerialized(
            TechnicianAllocation oldAlloc,
            Technician newTechTarget,
            BufferPolicy buffer,
            Instant now) {
        UUID oldTechId = oldAlloc.getTechnicianId();
        UUID newTechId = newTechTarget.getId();
        Technician newTech;
        if (oldTechId.equals(newTechId)) {
            newTech = technicianRepository.lockById(newTechId).orElseThrow();
        } else if (oldTechId.compareTo(newTechId) < 0) {
            technicianRepository.lockById(oldTechId).orElseThrow();
            newTech = technicianRepository.lockById(newTechId).orElseThrow();
        } else {
            newTech = technicianRepository.lockById(newTechId).orElseThrow();
            technicianRepository.lockById(oldTechId).orElseThrow();
        }
        TechnicianAllocation lockedOldAlloc = allocationRepository.lockByBookingId(oldAlloc.getBookingId()).orElseThrow();
        if (!"PLANNED".equals(lockedOldAlloc.getAssignmentStatus())
                || lockedOldAlloc.getGeneration() != oldAlloc.getGeneration()) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT,
                    "Assignment is no longer eligible for automatic replanning.");
        }
        Instant startsAt = lockedOldAlloc.getStartsAt();
        Instant endsAt = lockedOldAlloc.getEndsAt();
        Instant effStart = lockedOldAlloc.getEffectiveStartsAt() != null
                ? lockedOldAlloc.getEffectiveStartsAt() : buffer.effectiveStart(startsAt);
        Instant effEnd = lockedOldAlloc.getEffectiveEndsAt() != null
                ? lockedOldAlloc.getEffectiveEndsAt() : buffer.effectiveEnd(endsAt);
        long nextGen = lockedOldAlloc.getGeneration() + 1L;
        String keptStatus = "PLANNED".equalsIgnoreCase(lockedOldAlloc.getAssignmentStatus()) ? "PLANNED" : "OFFERED";
        Instant newOfferExpiry = "OFFERED".equals(keptStatus) ? defaultOfferExpiry(startsAt, now) : null;

        releaseAllocationInternal(lockedOldAlloc);
        allocationRepository.flush();

        if (!scheduleEligibilityBuffered(newTech.getId(), startsAt, endsAt, effStart, effEnd).isEmpty()) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT);
        }
        var availableWindows = findContiguousCoveringWindows(newTech.getId(), startsAt, endsAt);
        if (availableWindows.isEmpty()) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT, "Replan target schedule became unavailable.");
        }
        bookScheduleWindowSpan(availableWindows, newTech.getId(), lockedOldAlloc.getBookingId(), startsAt, endsAt, now);

        newTech.setActiveAllocations(newTech.getActiveAllocations() + 1);
        technicianRepository.save(newTech);

        TechnicianAllocation newAlloc = allocationRepository.saveAndFlush(TechnicianAllocation.builder()
                .id(UUID.randomUUID())
                .intentId("replan:" + lockedOldAlloc.getBookingId() + ":" + nextGen)
                .operationId(lockedOldAlloc.getOperationId())
                .bookingId(lockedOldAlloc.getBookingId())
                .technicianId(newTech.getId())
                .providerId(newTech.getProviderId())
                .serviceId(lockedOldAlloc.getServiceId())
                .serviceCategory(lockedOldAlloc.getServiceCategory())
                .serviceAreaCode(lockedOldAlloc.getServiceAreaCode())
                .startsAt(startsAt)
                .endsAt(endsAt)
                .effectiveStartsAt(effStart)
                .effectiveEndsAt(effEnd)
                .status("ALLOCATED")
                .assignmentStatus(keptStatus)
                .generation(nextGen)
                .offerExpiresAt(newOfferExpiry)
                .updatedAt(now)
                .createdAt(now)
                .build());

        return new SwappedAllocationInfo(
                lockedOldAlloc.getBookingId(),
                newTech.getId(),
                newTech.getProfileId(),
                newTech.getFullName(),
                newAlloc.getId(),
                keptStatus,
                nextGen,
                newOfferExpiry);
    }

    private AllocationOutcome prepareAllocationOperation(UUID operationId, UUID bookingId) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            return tx.execute(status -> ensureOrReadAllocationOp(operationId, bookingId));
        } catch (DataIntegrityViolationException concurrentInsert) {
            return tx.execute(status -> ensureOrReadAllocationOp(operationId, bookingId));
        }
    }

    private AllocationOutcome ensureOrReadAllocationOp(UUID operationId, UUID bookingId) {
        Optional<ProviderAllocationOperation> existing = operationRepository.lockByOperationId(operationId);
        if (existing.isEmpty()) {
            Instant now = Instant.now();
            operationRepository.saveAndFlush(ProviderAllocationOperation.builder()
                    .operationId(operationId)
                    .bookingId(bookingId)
                    .status("ALLOCATING")
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            return null;
        }
        ProviderAllocationOperation op = existing.get();
        if (!bookingId.equals(op.getBookingId())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "operationId belongs to another booking.");
        }
        return outcomeFromOperation(op);
    }

    private AllocationOutcome outcomeFromOperation(ProviderAllocationOperation op) {
        return switch (op.getStatus()) {
            case "ALLOCATED" -> allocationRepository.findByBookingIdAndStatus(op.getBookingId(), "ALLOCATED")
                    .filter(a -> op.getOperationId().equals(a.getOperationId()))
                    .map(this::allocationOutcome)
                    .orElseGet(() -> new AllocationOutcome(false, null, "", "", op.getProviderId(), null,
                            "OPERATION_ALREADY_SUPERSEDED"));
            case "FAILED" -> new AllocationOutcome(
                    false, null, "", "", op.getProviderId(), null,
                    op.getFailureReason() != null ? op.getFailureReason() : "ALLOCATION_FAILED");
            case "RELEASED" -> new AllocationOutcome(
                    false, null, "", "", null, null, "OPERATION_ALREADY_RELEASED");
            default -> null;
        };
    }

    private AllocationOutcome finishOperationFailure(UUID operationId, UUID providerId, String reason) {
        if (operationId != null) {
            TransactionTemplate tx = new TransactionTemplate(transactionManager);
            tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            AllocationOutcome existingOutcome = tx.execute(status -> {
                ProviderAllocationOperation op = operationRepository.lockByOperationId(operationId).orElse(null);
                if (op == null) {
                    return null;
                }
                AllocationOutcome terminal = outcomeFromOperation(op);
                if (terminal != null) {
                    return terminal;
                }
                op.setStatus("FAILED");
                op.setProviderId(providerId);
                op.setFailureReason(reason);
                op.setUpdatedAt(Instant.now());
                operationRepository.save(op);
                return null;
            });
            if (existingOutcome != null) {
                return existingOutcome;
            }
        }
        return new AllocationOutcome(false, null, "", "", providerId, null, reason);
    }

    private AllocationOutcome claimCandidateSlotSerialized(
            UUID operationId,
            String intentId,
            UUID bookingId,
            UUID candidateId,
            UUID serviceId,
            String serviceCategory,
            String serviceAreaCode,
            Instant preferredStart,
            Instant preferredEnd,
            Instant effectiveStart,
            Instant effectiveEnd,
            String targetAssignmentStatus,
            Instant offerExpiresAt,
            Instant committedAt,
            long minAssignmentGeneration,
            List<SwappedAllocationInfo> swappedAllocations) {
        ProviderAllocationOperation op = null;
        if (operationId != null) {
            op = operationRepository.lockByOperationId(operationId).orElse(null);
            if (op != null) {
                if (!bookingId.equals(op.getBookingId())) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "operationId belongs to another booking.");
                }
                AllocationOutcome terminal = outcomeFromOperation(op);
                if (terminal != null) {
                    return terminal;
                }
            }
        }
        if (allocationRepository.lockByBookingId(bookingId).isPresent()) {
            if (op != null) {
                op.setStatus("FAILED");
                op.setFailureReason("ALLOCATION_CONFLICT");
                op.setUpdatedAt(Instant.now());
                operationRepository.save(op);
            }
            return new AllocationOutcome(false, null, "", "", null, null, "ALLOCATION_CONFLICT");
        }
        Technician chosen;
        try {
            chosen = technicianRepository.lockByIdNoWait(candidateId).orElse(null);
        } catch (PessimisticLockingFailureException ignored) {
            return null;
        }
        if (chosen == null || !EntityStatus.ACTIVE.name().equalsIgnoreCase(chosen.getStatus())
                || chosen.getProviderId() == null || !isProviderActive(chosen.getProviderId())) {
            return null;
        }
        ServiceOffering currentOffering = serviceId == null ? null
                : offeringRepository.findById(serviceId).orElse(null);
        if (currentOffering == null || !currentOffering.isActive()
                || !isProviderActive(currentOffering.getProviderId())) {
            return null;
        }
        Instant claimNow = clock.instant();
        if (!qualificationEligibilityService.isEligibleAt(
                currentOffering.getProviderId(), currentOffering.getCategory(), claimNow)
                || (!chosen.getProviderId().equals(currentOffering.getProviderId())
                        && !qualificationEligibilityService.isEligibleAt(
                                chosen.getProviderId(), currentOffering.getCategory(), claimNow))
                || !qualificationEligibilityService
                        .evaluateTechnicianForCategory(chosen, currentOffering.getCategory(), claimNow)
                        .qualified()) {
            return null;
        }
        if (isImmediateBooking(preferredStart, scheduleReconciliationService.now()) && !chosen.isOnline()) {
            return null;
        }
        if (!scheduleEligibilityBuffered(chosen.getId(), preferredStart, preferredEnd, effectiveStart, effectiveEnd).isEmpty()) {
            return null;
        }
        var available = findContiguousCoveringWindows(chosen.getId(), preferredStart, preferredEnd);
        if (available.isEmpty()) {
            return null;
        }
        Instant now = Instant.now();
        bookScheduleWindowSpan(available, chosen.getId(), bookingId, preferredStart, preferredEnd, now);
        chosen.setActiveAllocations(chosen.getActiveAllocations() + 1);
        technicianRepository.save(chosen);

        long nextGeneration = Math.max(allocationRepository.maxGenerationForBooking(bookingId) + 1L, minAssignmentGeneration);
        TechnicianAllocation savedAlloc = allocationRepository.saveAndFlush(TechnicianAllocation.builder()
                .id(UUID.randomUUID())
                .intentId(intentId)
                .operationId(operationId)
                .bookingId(bookingId)
                .technicianId(chosen.getId())
                .providerId(chosen.getProviderId())
                .serviceId(serviceId)
                .serviceCategory(serviceCategory)
                .serviceAreaCode(serviceAreaCode)
                .startsAt(preferredStart)
                .endsAt(preferredEnd)
                .effectiveStartsAt(effectiveStart)
                .effectiveEndsAt(effectiveEnd)
                .status("ALLOCATED")
                .assignmentStatus(targetAssignmentStatus)
                .generation(nextGeneration)
                .offerExpiresAt(offerExpiresAt)
                .committedAt(committedAt)
                .updatedAt(now)
                .createdAt(now)
                .build());

        if (op != null) {
            op.setStatus("ALLOCATED");
            op.setAllocationId(savedAlloc.getId());
            op.setTechnicianId(chosen.getId());
            op.setProviderId(chosen.getProviderId());
            op.setTechnicianProfileId(chosen.getProfileId());
            op.setTechnicianName(chosen.getFullName());
            op.setFailureReason(null);
            op.setUpdatedAt(now);
            operationRepository.save(op);
        }

        return new AllocationOutcome(
                true,
                chosen.getId(),
                chosen.getProfileId(),
                chosen.getFullName(),
                chosen.getProviderId(),
                savedAlloc.getId(),
                "",
                "FEASIBLE",
                targetAssignmentStatus,
                nextGeneration,
                offerExpiresAt,
                swappedAllocations);
    }

    private List<ScheduleWindow> findContiguousCoveringWindows(UUID technicianId, Instant startsAt, Instant endsAt) {
        if (technicianId == null || startsAt == null || endsAt == null || !endsAt.isAfter(startsAt)) {
            return List.of();
        }
        List<ScheduleWindow> single = scheduleWindowRepository.findAvailableCovering(technicianId, startsAt, endsAt);
        if (!single.isEmpty()) {
            return List.of(single.getFirst());
        }
        List<ScheduleWindow> candidates = scheduleWindowRepository.findOverlapping(technicianId, startsAt, endsAt)
                .stream()
                .filter(w -> "AVAILABLE".equalsIgnoreCase(w.getStatus()) && w.getAllocatedBookingId() == null)
                .sorted(Comparator.comparing(ScheduleWindow::getStartsAt))
                .toList();
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<IntervalMath.TimeRange> ranges = candidates.stream()
                .map(w -> new IntervalMath.TimeRange(w.getStartsAt(), w.getEndsAt()))
                .toList();
        if (!IntervalMath.isCoveredBy(new IntervalMath.TimeRange(startsAt, endsAt), IntervalMath.merge(ranges))) {
            return List.of();
        }
        return candidates;
    }

    private void bookScheduleWindowSpan(
            List<ScheduleWindow> coveringWindows,
            UUID technicianId,
            UUID bookingId,
            Instant preferredStart,
            Instant preferredEnd,
            Instant now) {
        if (coveringWindows.size() == 1) {
            bookScheduleWindowSlice(coveringWindows.getFirst(), technicianId, bookingId, preferredStart, preferredEnd, now);
            return;
        }
        ScheduleWindow first = coveringWindows.getFirst();
        ScheduleWindow last = coveringWindows.getLast();
        Instant originalStart = first.getStartsAt();
        Instant originalEnd = last.getEndsAt();
        String headSource = first.getSource() != null ? first.getSource() : ScheduleReconciliationService.SOURCE_MANUAL;
        UUID headRuleId = first.getOriginRuleId();
        String tailSource = last.getSource() != null ? last.getSource() : ScheduleReconciliationService.SOURCE_MANUAL;
        UUID tailRuleId = last.getOriginRuleId();

        // Remove secondary spanned windows and flush BEFORE expanding first into BOOKED so EXCLUDE USING gist never overlaps.
        scheduleWindowRepository.deleteAll(coveringWindows.subList(1, coveringWindows.size()));
        scheduleWindowRepository.flush();

        first.setStartsAt(preferredStart);
        first.setEndsAt(preferredEnd);
        first.setAllocatedBookingId(bookingId);
        first.setStatus("BOOKED");
        scheduleWindowRepository.saveAndFlush(first);

        if (originalStart.isBefore(preferredStart)) {
            scheduleWindowRepository.save(ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(technicianId)
                    .startsAt(originalStart).endsAt(preferredStart).status("AVAILABLE")
                    .source(headSource).originRuleId(headRuleId).createdAt(now).build());
        }
        if (originalEnd.isAfter(preferredEnd)) {
            scheduleWindowRepository.save(ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(technicianId)
                    .startsAt(preferredEnd).endsAt(originalEnd).status("AVAILABLE")
                    .source(tailSource).originRuleId(tailRuleId).createdAt(now).build());
        }
    }

    private void bookScheduleWindowSlice(
            ScheduleWindow window,
            UUID technicianId,
            UUID bookingId,
            Instant preferredStart,
            Instant preferredEnd,
            Instant now) {
        Instant originalStart = window.getStartsAt();
        Instant originalEnd = window.getEndsAt();
        String originalSource = window.getSource() != null ? window.getSource()
                : ScheduleReconciliationService.SOURCE_MANUAL;
        UUID originalRuleId = window.getOriginRuleId();

        // Shrink and flush booked window FIRST so PostgreSQL EXCLUDE USING gist never sees temporary overlap.
        window.setStartsAt(preferredStart);
        window.setEndsAt(preferredEnd);
        window.setAllocatedBookingId(bookingId);
        window.setStatus("BOOKED");
        scheduleWindowRepository.saveAndFlush(window);

        if (originalStart.isBefore(preferredStart)) {
            scheduleWindowRepository.save(ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(technicianId)
                    .startsAt(originalStart).endsAt(preferredStart).status("AVAILABLE")
                    .source(originalSource).originRuleId(originalRuleId).createdAt(now).build());
        }
        if (originalEnd.isAfter(preferredEnd)) {
            scheduleWindowRepository.save(ScheduleWindow.builder().id(UUID.randomUUID()).technicianId(technicianId)
                    .startsAt(preferredEnd).endsAt(originalEnd).status("AVAILABLE")
                    .source(originalSource).originRuleId(originalRuleId).createdAt(now).build());
        }
    }

    private boolean isPostgresDatabase() {
        return scheduleReconciliationService.lockScheduleMutation();
    }

    private void acquireProviderDayLocks(UUID providerId, Instant start, Instant end) {
        if (!isPostgresDatabase()) {
            return;
        }
        for (long key : AllocationPlanner.lockKeysForInterval(providerId, start, end)) {
            allocationRepository.acquireAdvisoryXactLock(key);
        }
    }

    private Instant defaultOfferExpiry(Instant preferredStart, Instant now) {
        long minutes = isImmediateBooking(preferredStart, now)
                ? scheduleProperties.getUrgentOfferResponseTimeoutMinutes()
                : scheduleProperties.getOfferResponseTimeoutMinutes();
        return now.plus(Math.max(1L, minutes), ChronoUnit.MINUTES);
    }

    private static int clampBufferMinutes(String fieldName, int value) {
        if (value < 0 || value > 240) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    fieldName + " must be between 0 and 240 minutes.");
        }
        return value;
    }

    public double aiRankScore(Technician t) {
        return (t.getRatingAvg() * 20.0) + (t.getExperienceYears() * 5.0) - (t.getActiveAllocations() * 10.0);
    }

    @Transactional
    public void completeBooking(UUID bookingId) {
        scheduleReconciliationService.lockScheduleMutation();
        var allocation = allocationRepository.lockByBookingId(bookingId).orElse(null);
        if (allocation == null || !"ALLOCATED".equals(allocation.getStatus()))
            return;
        var tech = technicianRepository.lockById(allocation.getTechnicianId()).orElseThrow();
        tech.setActiveAllocations(Math.max(0, tech.getActiveAllocations() - 1));
        technicianRepository.save(tech);
        // The worked time slot stays BOOKED so it cannot be sold again.
        allocation.setStatus("COMPLETED");
        allocationRepository.save(allocation);
    }

    public record ReleaseOutcome(boolean released, String status) {
    }

    public ReleaseOutcome releaseBookingByOperation(UUID bookingId, UUID operationId, String reason) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        if (operationId == null) {
            return tx.execute(status -> {
                releaseBooking(bookingId);
                return new ReleaseOutcome(true, "RELEASED");
            });
        }
        try {
            return tx.execute(status -> releaseOperationInternal(bookingId, operationId, reason));
        } catch (DataIntegrityViolationException concurrentInsert) {
            return tx.execute(status -> releaseOperationInternal(bookingId, operationId, reason));
        }
    }

    private ReleaseOutcome releaseOperationInternal(UUID bookingId, UUID operationId, String reason) {
        scheduleReconciliationService.lockScheduleMutation();
        Optional<ProviderAllocationOperation> existing = operationRepository.lockByOperationId(operationId);
        Instant now = Instant.now();
        if (existing.isEmpty()) {
            operationRepository.saveAndFlush(ProviderAllocationOperation.builder()
                    .operationId(operationId)
                    .bookingId(bookingId)
                    .status("RELEASED")
                    .failureReason(reason)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            return new ReleaseOutcome(true, "RELEASED");
        }
        ProviderAllocationOperation op = existing.get();
        if (!bookingId.equals(op.getBookingId())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "operationId belongs to another booking.");
        }
        if ("RELEASED".equals(op.getStatus())) {
            return new ReleaseOutcome(true, "RELEASED");
        }
        if ("FAILED".equals(op.getStatus())) {
            return new ReleaseOutcome(true, "FAILED");
        }
        allocationRepository.lockByOperationId(operationId).ifPresent(alloc -> {
            if ("ALLOCATED".equals(alloc.getStatus())) {
                releaseAllocationInternal(alloc);
            }
        });
        op.setStatus("RELEASED");
        op.setFailureReason(reason);
        op.setUpdatedAt(now);
        operationRepository.save(op);
        return new ReleaseOutcome(true, "RELEASED");
    }

    @Transactional
    public ReleaseOutcome releaseBookingThroughGeneration(UUID bookingId, long maxGeneration) {
        scheduleReconciliationService.lockScheduleMutation();
        var existingOpt = allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED");
        if (existingOpt.isEmpty()) {
            return new ReleaseOutcome(true, "RELEASED");
        }
        TechnicianAllocation existing = existingOpt.get();
        acquireProviderDayLocks(
                existing.getProviderId(),
                existing.getEffectiveStartsAt() != null ? existing.getEffectiveStartsAt() : existing.getStartsAt(),
                existing.getEffectiveEndsAt() != null ? existing.getEffectiveEndsAt() : existing.getEndsAt());
        var allocation = allocationRepository.lockByBookingId(bookingId).orElse(null);
        if (allocation == null) {
            return new ReleaseOutcome(true, "RELEASED");
        }
        if (allocation.getGeneration() > maxGeneration) {
            return new ReleaseOutcome(false, "STALE_ASSIGNMENT_GENERATION");
        }
        releaseAllocationInternal(allocation);
        if (allocation.getOperationId() != null) {
            operationRepository.lockByOperationId(allocation.getOperationId()).ifPresent(op -> {
                op.setStatus("RELEASED");
                op.setUpdatedAt(Instant.now());
                operationRepository.save(op);
            });
        }
        return new ReleaseOutcome(true, "RELEASED");
    }

    @Transactional
    public void releaseBooking(UUID bookingId) {
        scheduleReconciliationService.lockScheduleMutation();
        var existingOpt = allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED");
        if (existingOpt.isEmpty()) {
            return;
        }
        TechnicianAllocation existing = existingOpt.get();
        acquireProviderDayLocks(
                existing.getProviderId(),
                existing.getEffectiveStartsAt() != null ? existing.getEffectiveStartsAt() : existing.getStartsAt(),
                existing.getEffectiveEndsAt() != null ? existing.getEffectiveEndsAt() : existing.getEndsAt());
        var allocation = allocationRepository.lockByBookingId(bookingId).orElse(null);
        if (allocation == null || !"ALLOCATED".equals(allocation.getStatus()))
            return;
        releaseAllocationInternal(allocation);
        if (allocation.getOperationId() != null) {
            operationRepository.lockByOperationId(allocation.getOperationId()).ifPresent(op -> {
                op.setStatus("RELEASED");
                op.setUpdatedAt(Instant.now());
                operationRepository.save(op);
            });
        }
    }

    private void releaseAllocationInternal(TechnicianAllocation allocation) {
        var tech = technicianRepository.lockById(allocation.getTechnicianId()).orElseThrow();
        tech.setActiveAllocations(Math.max(0, tech.getActiveAllocations() - 1));
        technicianRepository.save(tech);
        List<ScheduleWindow> allocatedWindows = scheduleWindowRepository
                .findByAllocatedBookingId(allocation.getBookingId());
        record ReleasedSlice(Instant start, Instant end, String source, UUID originRuleId) {
        }
        List<ReleasedSlice> slices = allocatedWindows.stream()
                .map(w -> new ReleasedSlice(w.getStartsAt(), w.getEndsAt(), w.getSource(), w.getOriginRuleId()))
                .toList();
        if (!allocatedWindows.isEmpty()) {
            scheduleWindowRepository.deleteAll(allocatedWindows);
            scheduleWindowRepository.flush();
        }
        for (ReleasedSlice slice : slices) {
            scheduleReconciliationService.recalculateReleasedWindow(
                    tech, slice.start(), slice.end(), slice.source(), slice.originRuleId());
        }
        allocation.setStatus("RELEASED");
        allocation.setAssignmentStatus("RELEASED");
        allocation.setUpdatedAt(Instant.now());
        allocationRepository.save(allocation);
    }

    public record BookingAllocationSnapshot(
            boolean found,
            UUID bookingId,
            UUID technicianId,
            String technicianProfileId,
            String technicianName,
            UUID providerId,
            UUID allocationId,
            UUID operationId,
            String status,
            String assignmentStatus,
            long assignmentGeneration,
            Instant offerExpiresAt) {
    }

    @Transactional(readOnly = true)
    public BookingAllocationSnapshot getBookingAllocation(UUID bookingId) {
        return allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED")
                .map(alloc -> {
                    Technician tech = technicianRepository.findById(alloc.getTechnicianId()).orElse(null);
                    return new BookingAllocationSnapshot(
                            true,
                            alloc.getBookingId(),
                            alloc.getTechnicianId(),
                            tech != null ? tech.getProfileId() : "",
                            tech != null ? tech.getFullName() : "",
                            alloc.getProviderId(),
                            alloc.getId(),
                            alloc.getOperationId(),
                            alloc.getStatus(), alloc.getAssignmentStatus(), alloc.getGeneration(), alloc.getOfferExpiresAt());
                })
                .orElseGet(() -> new BookingAllocationSnapshot(
                        false, bookingId, null, "", "", null, null, null, "UNALLOCATED", "UNASSIGNED", 0L, null));
    }

    private AllocationOutcome allocationOutcome(TechnicianAllocation allocation) {
        Technician tech = technicianRepository.findById(allocation.getTechnicianId()).orElseThrow();
        return new AllocationOutcome(true, tech.getId(), tech.getProfileId(), tech.getFullName(),
                allocation.getProviderId(), allocation.getId(), "", "FEASIBLE", allocation.getAssignmentStatus(),
                allocation.getGeneration(), allocation.getOfferExpiresAt(), List.of());
    }

    public AllocationOutcome reassignTechnicianForBooking(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason) {
        return reassignTechnicianForBooking(operationId, bookingId, newTechnicianId, providerId, reason, null, null);
    }

    public AllocationOutcome reassignTechnicianForBooking(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason,
            UUID serviceId,
            String deviceType) {
        return reassignTechnicianForBooking(
                operationId, bookingId, newTechnicianId, providerId, reason,
                serviceId, deviceType, null, null, false);
    }

    public AllocationOutcome reassignTechnicianForBooking(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason,
            UUID serviceId,
            String deviceType,
            String serviceAreaCode,
            Instant offerExpiresAt,
            boolean forceCommit) {
        if (operationId != null) {
            AllocationOutcome precheck = prepareAllocationOperation(operationId, bookingId);
            if (precheck != null) {
                return precheck;
            }
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            AllocationOutcome outcome = tx.execute(status -> reassignInternal(operationId, bookingId, newTechnicianId,
                    providerId, reason, serviceId, deviceType, serviceAreaCode, offerExpiresAt, forceCommit));
            if (outcome != null && !outcome.allocated()) {
                return finishOperationFailure(operationId, providerId, outcome.failureReason());
            }
            return outcome;
        } catch (DataIntegrityViolationException conflictEx) {
            return finishOperationFailure(operationId, providerId, "REASSIGNMENT_CONFLICT");
        }
    }

    @Transactional
    public AllocationOutcome commitBookingAllocation(
            UUID bookingId,
            UUID technicianId,
            long expectedGeneration) {
        scheduleReconciliationService.lockScheduleMutation();
        var existingOpt = allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED");
        if (existingOpt.isEmpty()) {
            return new AllocationOutcome(false, null, "", "", null, null,
                    "NO_ACTIVE_ALLOCATION", "INFEASIBLE", "UNASSIGNED", 0L, null, List.of());
        }
        TechnicianAllocation existing = existingOpt.get();
        acquireProviderDayLocks(
                existing.getProviderId(),
                existing.getEffectiveStartsAt() != null ? existing.getEffectiveStartsAt() : existing.getStartsAt(),
                existing.getEffectiveEndsAt() != null ? existing.getEffectiveEndsAt() : existing.getEndsAt());
        TechnicianAllocation alloc = allocationRepository.lockByBookingId(bookingId).orElse(null);
        if (alloc == null || !"ALLOCATED".equals(alloc.getStatus())) {
            return new AllocationOutcome(false, null, "", "", null, null,
                    "NO_ACTIVE_ALLOCATION", "INFEASIBLE", "UNASSIGNED", 0L, null, List.of());
        }
        if (technicianId != null && !technicianId.equals(alloc.getTechnicianId())) {
            return new AllocationOutcome(false, null, "", "", alloc.getProviderId(), null,
                    "TECHNICIAN_MISMATCH", "INFEASIBLE", alloc.getAssignmentStatus(), alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        if (expectedGeneration > 0 && alloc.getGeneration() != expectedGeneration) {
            return new AllocationOutcome(false, null, "", "", alloc.getProviderId(), null,
                    "STALE_ASSIGNMENT_GENERATION", "INFEASIBLE", alloc.getAssignmentStatus(), alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        Technician tech = technicianRepository.findById(alloc.getTechnicianId()).orElseThrow();
        if ("COMMITTED".equalsIgnoreCase(alloc.getAssignmentStatus())) {
            return new AllocationOutcome(true, tech.getId(), tech.getProfileId(), tech.getFullName(),
                    alloc.getProviderId(), alloc.getId(), "", "FEASIBLE", "COMMITTED", alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        Instant now = scheduleReconciliationService.now();
        if (!"OFFERED".equalsIgnoreCase(alloc.getAssignmentStatus())
                || (alloc.getOfferExpiresAt() != null && !now.isBefore(alloc.getOfferExpiresAt()))) {
            return new AllocationOutcome(false, null, "", "", alloc.getProviderId(), null,
                    "STALE_ASSIGNMENT_GENERATION", "INFEASIBLE", alloc.getAssignmentStatus(),
                    alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        Instant checkStart = alloc.getEffectiveStartsAt() != null ? alloc.getEffectiveStartsAt() : alloc.getStartsAt();
        Instant checkEnd = alloc.getEffectiveEndsAt() != null ? alloc.getEffectiveEndsAt() : alloc.getEndsAt();
        if (!EntityStatus.ACTIVE.name().equalsIgnoreCase(tech.getStatus())
                || scheduleReconciliationService.hasUnavailableExceptionOverlap(tech.getId(), checkStart, checkEnd)) {
            return new AllocationOutcome(false, null, "", "", alloc.getProviderId(), null,
                    "TECHNICIAN_UNAVAILABLE_ON_EMERGENCY_LEAVE", "INFEASIBLE", alloc.getAssignmentStatus(),
                    alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        alloc.setAssignmentStatus("COMMITTED");
        alloc.setCommittedAt(now);
        alloc.setOfferExpiresAt(null);
        alloc.setUpdatedAt(now);
        TechnicianAllocation saved = allocationRepository.saveAndFlush(alloc);
        return new AllocationOutcome(true, tech.getId(), tech.getProfileId(), tech.getFullName(),
                saved.getProviderId(), saved.getId(), "", "FEASIBLE", "COMMITTED", saved.getGeneration(), null, List.of());
    }

    @Transactional
    public AllocationOutcome promotePlannedAllocation(
            UUID bookingId,
            long expectedGeneration,
            Instant offerExpiresAt) {
        scheduleReconciliationService.lockScheduleMutation();
        var existingOpt = allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED");
        if (existingOpt.isEmpty()) {
            return new AllocationOutcome(false, null, "", "", null, null,
                    "NO_ACTIVE_ALLOCATION", "INFEASIBLE", "UNASSIGNED", 0L, null, List.of());
        }
        TechnicianAllocation existing = existingOpt.get();
        acquireProviderDayLocks(
                existing.getProviderId(),
                existing.getEffectiveStartsAt() != null ? existing.getEffectiveStartsAt() : existing.getStartsAt(),
                existing.getEffectiveEndsAt() != null ? existing.getEffectiveEndsAt() : existing.getEndsAt());
        TechnicianAllocation alloc = allocationRepository.lockByBookingId(bookingId).orElse(null);
        if (alloc == null || !"ALLOCATED".equals(alloc.getStatus())) {
            return new AllocationOutcome(false, null, "", "", null, null,
                    "NO_ACTIVE_ALLOCATION", "INFEASIBLE", "UNASSIGNED", 0L, null, List.of());
        }
        if (expectedGeneration > 0 && alloc.getGeneration() != expectedGeneration) {
            return new AllocationOutcome(false, null, "", "", alloc.getProviderId(), null,
                    "STALE_ASSIGNMENT_GENERATION", "INFEASIBLE", alloc.getAssignmentStatus(),
                    alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        if (Set.of("OFFERED", "COMMITTED").contains(alloc.getAssignmentStatus())) {
            return allocationOutcome(alloc);
        }
        if (!"PLANNED".equalsIgnoreCase(alloc.getAssignmentStatus())) {
            return new AllocationOutcome(false, null, "", "", alloc.getProviderId(), null,
                    "STALE_ASSIGNMENT_GENERATION", "INFEASIBLE", alloc.getAssignmentStatus(),
                    alloc.getGeneration(), alloc.getOfferExpiresAt(), List.of());
        }
        Instant now = scheduleReconciliationService.now();
        Instant expiry = offerExpiresAt != null ? offerExpiresAt : defaultOfferExpiry(alloc.getStartsAt(), now);
        alloc.setAssignmentStatus("OFFERED");
        alloc.setOfferExpiresAt(expiry);
        alloc.setUpdatedAt(now);
        TechnicianAllocation saved = allocationRepository.saveAndFlush(alloc);
        return allocationOutcome(saved);
    }

    public AllocationOutcome reassignBookingAuto(
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            String serviceAreaCode,
            Set<UUID> excludedTechnicianIds,
            String reason,
            Instant offerExpiresAt) {
        return reassignBookingAuto(bookingId, serviceId, deviceType, preferredStart, preferredEnd,
                providerId, serviceAreaCode, excludedTechnicianIds, reason, offerExpiresAt, 0L);
    }

    public AllocationOutcome reassignBookingAuto(
            UUID bookingId, UUID serviceId, String deviceType, Instant preferredStart, Instant preferredEnd,
            UUID providerId, String serviceAreaCode, Set<UUID> excludedTechnicianIds, String reason,
            Instant offerExpiresAt, long targetGeneration) {
        if (targetGeneration > 0) {
            UUID operationId = UUID.nameUUIDFromBytes(("auto-reassign:" + bookingId + ":" + targetGeneration)
                    .getBytes(StandardCharsets.UTF_8));
            AllocationOutcome previous = prepareAllocationOperation(operationId, bookingId);
            if (previous != null) {
                return previous;
            }
        }
        if (bookingId == null || serviceId == null || !preferredEnd.isAfter(preferredStart)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED);
        }
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return tx.execute(txStatus -> {
            scheduleReconciliationService.lockScheduleMutation();
            ProviderAllocationOperation reservedOperation = null;
            if (targetGeneration > 0) {
                UUID operationId = UUID.nameUUIDFromBytes(("auto-reassign:" + bookingId + ":" + targetGeneration)
                        .getBytes(StandardCharsets.UTF_8));
                reservedOperation = operationRepository.lockByOperationId(operationId).orElseThrow();
                AllocationOutcome terminal = outcomeFromOperation(reservedOperation);
                if (terminal != null) {
                    return terminal;
                }
            }
            Optional<TechnicianAllocation> prevOpt = allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED");
            UUID resolvedProviderId = providerId != null ? providerId : prevOpt.map(TechnicianAllocation::getProviderId).orElse(null);
            long baseGen = prevOpt.map(TechnicianAllocation::getGeneration).orElse(0L);
            if (resolvedProviderId != null) {
                ProviderEntity p = providerRepository.findById(resolvedProviderId).orElse(null);
                BufferPolicy buffer = AllocationPlanner.resolveBuffer(p, scheduleProperties);
                acquireProviderDayLocks(resolvedProviderId, buffer.effectiveStart(preferredStart), buffer.effectiveEnd(preferredEnd));
            }
            Optional<TechnicianAllocation> lockedPrev = allocationRepository.lockByBookingId(bookingId);
            if (lockedPrev.isEmpty()) {
                return new AllocationOutcome(false, null, "", "", resolvedProviderId, null,
                        "NO_ACTIVE_ALLOCATION", "INFEASIBLE", "UNASSIGNED", 0L, null, List.of());
            }
            TechnicianAllocation current = lockedPrev.get();
            long reservedGeneration = targetGeneration > 0 ? targetGeneration : current.getGeneration() + 1;
            if (current.getGeneration() == reservedGeneration) {
                if (reservedOperation != null && reservedOperation.getOperationId().equals(current.getOperationId())) {
                    return allocationOutcome(current);
                }
                return new AllocationOutcome(false, null, "", "", current.getProviderId(), current.getId(),
                        "STALE_ASSIGNMENT_GENERATION", "UNKNOWN", current.getAssignmentStatus(),
                        current.getGeneration(), current.getOfferExpiresAt(), List.of());
            }
            if (current.getGeneration() != reservedGeneration - 1) {
                return new AllocationOutcome(false, null, "", "", current.getProviderId(), current.getId(),
                        "STALE_ASSIGNMENT_GENERATION", "UNKNOWN", current.getAssignmentStatus(),
                        current.getGeneration(), current.getOfferExpiresAt(), List.of());
            }
            if (lockedPrev.isPresent()) {
                baseGen = lockedPrev.get().getGeneration();
                releaseAllocationInternal(lockedPrev.get());
                allocationRepository.flush();
            }
            ServiceOffering offering = offeringRepository.findById(serviceId).orElse(null);
            if (offering == null || !offering.isActive() || !isProviderActive(offering.getProviderId())) {
                txStatus.setRollbackOnly();
                return new AllocationOutcome(false, null, "", "", resolvedProviderId, null,
                        "SERVICE_NOT_AVAILABLE", "INFEASIBLE", "UNFULFILLABLE", baseGen, null, List.of());
            }
            UUID targetProviderId = resolvedProviderId != null ? resolvedProviderId : offering.getProviderId();
            long nextGeneration = reservedGeneration;
            AllocationOutcome allocated = allocateSerializedInTransaction(
                    null,
                    "auto-reassign:" + bookingId + ":" + nextGeneration + ":" + UUID.randomUUID(),
                    bookingId,
                    offering,
                    deviceType,
                    preferredStart,
                    preferredEnd,
                    targetProviderId,
                    true,
                    null,
                    serviceAreaCode,
                    excludedTechnicianIds != null ? excludedTechnicianIds : Set.of(),
                    offerExpiresAt,
                    false,
                    nextGeneration,
                    false);
            if (allocated.allocated()) {
                var newAlloc = allocationRepository.lockByBookingId(bookingId).orElse(null);
                if (newAlloc != null && newAlloc.getGeneration() != nextGeneration) {
                    newAlloc.setGeneration(nextGeneration);
                    allocationRepository.saveAndFlush(newAlloc);
                }
                if (newAlloc != null) {
                    UUID operationId = UUID.nameUUIDFromBytes(("auto-reassign:" + bookingId + ":" + nextGeneration)
                            .getBytes(StandardCharsets.UTF_8));
                    newAlloc.setOperationId(operationId);
                    allocationRepository.saveAndFlush(newAlloc);
                    ProviderAllocationOperation operation = reservedOperation != null ? reservedOperation
                            : ProviderAllocationOperation.builder().operationId(operationId).bookingId(bookingId)
                                    .createdAt(Instant.now()).build();
                    operation.setStatus("ALLOCATED");
                    operation.setAllocationId(newAlloc.getId());
                    operation.setTechnicianId(newAlloc.getTechnicianId());
                    operation.setProviderId(newAlloc.getProviderId());
                    operation.setTechnicianProfileId(allocated.technicianProfileId());
                    operation.setTechnicianName(allocated.technicianName());
                    operation.setUpdatedAt(Instant.now());
                    operationRepository.save(operation);
                }
                return new AllocationOutcome(
                        true,
                        allocated.technicianId(),
                        allocated.technicianProfileId(),
                        allocated.technicianName(),
                        allocated.providerId(),
                        allocated.allocationId(),
                        "",
                        allocated.outcomeStatus(),
                        allocated.assignmentStatus(),
                        nextGeneration,
                        allocated.offerExpiresAt(),
                        allocated.swappedAllocations());
            }
            // A bounded/failed plan must not destroy the previously valid allocation.
            txStatus.setRollbackOnly();
            return new AllocationOutcome(
                    false, null, "", "", targetProviderId, null,
                    allocated.failureReason(), allocated.outcomeStatus(),
                    "UNKNOWN".equals(allocated.outcomeStatus()) ? "REASSIGNING" : "UNFULFILLABLE",
                    nextGeneration, null, List.of());
        });
    }

    private AllocationOutcome reassignInternal(
            UUID operationId,
            UUID bookingId,
            UUID newTechnicianId,
            UUID providerId,
            String reason,
            UUID serviceId,
            String deviceType,
            String serviceAreaCode,
            Instant offerExpiresAt,
            boolean forceCommit) {
        scheduleReconciliationService.lockScheduleMutation();
        if (operationId != null) {
            ProviderAllocationOperation reserved = operationRepository.lockByOperationId(operationId).orElse(null);
            if (reserved != null) {
                AllocationOutcome terminal = outcomeFromOperation(reserved);
                if (terminal != null) {
                    return terminal;
                }
            }
        }
        var oldPre = allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED").orElse(null);
        UUID lockProviderId = providerId != null ? providerId : (oldPre != null ? oldPre.getProviderId() : null);
        if (lockProviderId != null && oldPre != null) {
            ProviderEntity lockProvider = providerRepository.findById(lockProviderId).orElse(null);
            BufferPolicy buffer = AllocationPlanner.resolveBuffer(lockProvider, scheduleProperties);
            acquireProviderDayLocks(lockProviderId, buffer.effectiveStart(oldPre.getStartsAt()), buffer.effectiveEnd(oldPre.getEndsAt()));
        }
        var oldAllocOpt = allocationRepository.lockByBookingId(bookingId);
        if (oldAllocOpt.isEmpty()) {
            return new AllocationOutcome(false, null, "", "", providerId, null, "NO_ACTIVE_ALLOCATION");
        }
        TechnicianAllocation oldAlloc = oldAllocOpt.get();
        UUID oldTechId = oldAlloc.getTechnicianId();
        if (oldTechId.equals(newTechnicianId)) {
            return new AllocationOutcome(false, null, "", "", providerId, null, "SAME_TECHNICIAN");
        }

        // Deterministic lock ordering by UUID prevents deadlocks on concurrent reassignments.
        Technician newTech;
        if (oldTechId.compareTo(newTechnicianId) < 0) {
            technicianRepository.lockById(oldTechId);
            newTech = technicianRepository.lockById(newTechnicianId).orElse(null);
        } else {
            newTech = technicianRepository.lockById(newTechnicianId).orElse(null);
            technicianRepository.lockById(oldTechId);
        }

        if (newTech == null || !EntityStatus.ACTIVE.name().equals(newTech.getStatus())) {
            return new AllocationOutcome(false, null, "", "", providerId, null, "TECHNICIAN_NOT_AVAILABLE");
        }
        if (providerId != null && !providerId.equals(newTech.getProviderId())) {
            return new AllocationOutcome(false, null, "", "", providerId, null, "TECHNICIAN_PROVIDER_MISMATCH");
        }
        if (!isProviderActive(newTech.getProviderId())) {
            return new AllocationOutcome(false, null, "", "", newTech.getProviderId(), null, "PROVIDER_NOT_ACTIVE");
        }
        String effectiveAreaCsv = serviceAreaCode != null && !serviceAreaCode.isBlank()
                ? serviceAreaCode : oldAlloc.getServiceAreaCode();
        if (!AllocationPlanner.matchesServiceArea(newTech, effectiveAreaCsv)) {
            return new AllocationOutcome(false, null, "", "", newTech.getProviderId(), null, "OUTSIDE_SERVICE_AREA");
        }
        String resolvedCategory = oldAlloc.getServiceCategory();
        if (serviceId != null) {
            var offering = offeringRepository.findById(serviceId).orElse(null);
            if (offering != null) {
                resolvedCategory = ServiceCategoryEntity.normalizeCode(offering.getCategory());
                String required = deviceType == null || deviceType.isBlank() ? offering.getCategory() : deviceType;
                if (!matchesSpecialty(newTech, required, offering.getCategory())) {
                    return new AllocationOutcome(false, null, "", "", newTech.getProviderId(), null,
                            "SPECIALTY_MISMATCH");
                }
                if (!qualificationEligibilityService
                        .evaluateTechnicianForCategory(newTech, offering.getCategory(), clock.instant())
                        .qualified()) {
                    return new AllocationOutcome(
                            false, null, "", "", newTech.getProviderId(), null, "TECHNICIAN_QUALIFICATION_REQUIRED");
                }
            }
        }
        Instant startsAt = oldAlloc.getStartsAt();
        Instant endsAt = oldAlloc.getEndsAt();
        ProviderEntity techProvider = providerRepository.findById(newTech.getProviderId()).orElse(null);
        BufferPolicy buffer = AllocationPlanner.resolveBuffer(techProvider, scheduleProperties);
        Instant effectiveStart = buffer.effectiveStart(startsAt);
        Instant effectiveEnd = buffer.effectiveEnd(endsAt);
        String scheduleCheck = scheduleEligibilityBuffered(newTechnicianId, startsAt, endsAt, effectiveStart, effectiveEnd);
        if (!scheduleCheck.isEmpty()) {
            return new AllocationOutcome(false, null, "", "", newTech.getProviderId(), null, scheduleCheck);
        }
        var availableWindows = findContiguousCoveringWindows(newTechnicianId, startsAt, endsAt);
        if (availableWindows.isEmpty()) {
            return new AllocationOutcome(false, null, "", "", newTech.getProviderId(), null, "NO_AVAILABLE_SCHEDULE");
        }

        long nextGeneration = oldAlloc.getGeneration() + 1L;
        releaseAllocationInternal(oldAlloc);
        allocationRepository.flush();
        if (oldAlloc.getOperationId() != null) {
            operationRepository.lockByOperationId(oldAlloc.getOperationId()).ifPresent(oldOp -> {
                oldOp.setStatus("RELEASED");
                oldOp.setFailureReason(reason != null && !reason.isBlank() ? reason : "REASSIGNED");
                oldOp.setUpdatedAt(Instant.now());
                operationRepository.save(oldOp);
            });
        }

        Instant now = Instant.now();
        bookScheduleWindowSpan(availableWindows, newTech.getId(), bookingId, startsAt, endsAt, now);

        newTech.setActiveAllocations(newTech.getActiveAllocations() + 1);
        technicianRepository.save(newTech);

        boolean effectiveForceCommit = forceCommit || !scheduleProperties.isRequireExplicitOfferAcceptance();
        String targetAssignmentStatus = effectiveForceCommit ? "COMMITTED" : "OFFERED";
        Instant effectiveOfferExpiry = effectiveForceCommit ? null
                : (offerExpiresAt != null ? offerExpiresAt : defaultOfferExpiry(startsAt, now));
        String intentId = operationId != null ? "reassign:" + operationId : "reassign:" + UUID.randomUUID();
        TechnicianAllocation savedAlloc = allocationRepository.saveAndFlush(TechnicianAllocation.builder()
                .id(UUID.randomUUID())
                .intentId(intentId)
                .operationId(operationId)
                .bookingId(bookingId)
                .technicianId(newTech.getId())
                .providerId(newTech.getProviderId())
                .serviceId(serviceId != null ? serviceId : oldAlloc.getServiceId())
                .serviceCategory(resolvedCategory)
                .serviceAreaCode(effectiveAreaCsv)
                .startsAt(startsAt)
                .endsAt(endsAt)
                .effectiveStartsAt(effectiveStart)
                .effectiveEndsAt(effectiveEnd)
                .status("ALLOCATED")
                .assignmentStatus(targetAssignmentStatus)
                .generation(nextGeneration)
                .offerExpiresAt(effectiveOfferExpiry)
                .committedAt(effectiveForceCommit ? now : null)
                .updatedAt(now)
                .createdAt(now)
                .build());

        if (operationId != null) {
            operationRepository.lockByOperationId(operationId).ifPresent(op -> {
                op.setStatus("ALLOCATED");
                op.setTechnicianId(newTech.getId());
                op.setTechnicianProfileId(newTech.getProfileId());
                op.setTechnicianName(newTech.getFullName());
                op.setProviderId(newTech.getProviderId());
                op.setAllocationId(savedAlloc.getId());
                op.setFailureReason(null);
                op.setUpdatedAt(now);
                operationRepository.save(op);
            });
        }

        return new AllocationOutcome(
                true,
                newTech.getId(),
                newTech.getProfileId(),
                newTech.getFullName(),
                newTech.getProviderId(),
                savedAlloc.getId(),
                "",
                "FEASIBLE",
                targetAssignmentStatus,
                nextGeneration,
                effectiveOfferExpiry,
                List.of());
    }

    public double aiRankScoreWithStoreAffinity(Technician t, UUID targetProviderId) {
        double base = aiRankScore(t);
        if (targetProviderId != null && targetProviderId.equals(t.getProviderId())) {
            return base + 25.0;
        }
        return base;
    }

    public record TechnicianAvailability(UUID technicianId, String fullName, List<String> specialties,
            String unavailableReason) {
    }

    public record AvailabilityPreviewOutcome(
            String status,
            List<String> reasonCodes,
            List<String> messages,
            List<String> missingSpecKeys,
            int estimatedDurationMinutes,
            String priceType,
            long basePrice,
            long inspectionFee,
            String inspectionFeePolicy,
            String compatibilityStatus,
            String compatibilityMode,
            boolean feasibleViaReplan,
            String outcomeStatus,
            int bufferPrepMinutes,
            int bufferTravelMinutes,
            int bufferCleanupMinutes) {
        public AvailabilityPreviewOutcome(
                String status, List<String> reasonCodes, List<String> messages, List<String> missingSpecKeys,
                int estimatedDurationMinutes, String priceType, long basePrice, long inspectionFee,
                String inspectionFeePolicy, String compatibilityStatus, String compatibilityMode) {
            this(status, reasonCodes, messages, missingSpecKeys, estimatedDurationMinutes, priceType,
                    basePrice, inspectionFee, inspectionFeePolicy, compatibilityStatus, compatibilityMode,
                    false, "AVAILABLE".equals(status) ? "FEASIBLE" : "INFEASIBLE", 10, 15, 5);
        }
    }

    @Transactional(readOnly = true)
    public AvailabilityPreviewOutcome previewOfferingAvailability(
            UUID serviceId,
            String provinceCode,
            String wardCode,
            Instant preferredStart,
            Instant preferredEnd,
            String deviceType,
            String deviceBrand,
            String deviceModel,
            String specsJson,
            boolean hasDevice) {
        ServiceOffering offering = offeringRepository.findById(serviceId).orElse(null);
        if (offering == null
                || !offering.isActive()
                || offering.getPublicationStatus() != PublicationStatus.PUBLISHED) {
            return new AvailabilityPreviewOutcome(
                    "UNAVAILABLE",
                    List.of("OFFERING_INACTIVE"),
                    List.of("Dịch vụ hiện không còn mở bán."),
                    List.of(),
                    60,
                    "FIXED",
                    0L,
                    0L,
                    "NO_FEE",
                    "UNKNOWN",
                    "NOT_APPLICABLE");
        }

        int durationMins = offering.getEstimatedDurationMinutes() > 0 ? offering.getEstimatedDurationMinutes() : 60;
        String priceType = offering.getPriceType() != null ? offering.getPriceType().name()
                : ServicePriceType.FIXED.name();
        long basePrice = offering.getBasePrice();
        long inspectionFee = offering.getInspectionFee() != null ? offering.getInspectionFee() : 0L;
        String feePolicy = offering.getInspectionFeePolicy() != null
                ? offering.getInspectionFeePolicy().name()
                : InspectionFeePolicy.NO_FEE.name();
        CompatibilityMode compatMode = offering.getCompatibilityMode() != null
                ? offering.getCompatibilityMode()
                : CompatibilityMode.NOT_APPLICABLE;

        if (!isProviderActive(offering.getProviderId())) {
            return new AvailabilityPreviewOutcome(
                    "UNAVAILABLE",
                    List.of("PROVIDER_UNAVAILABLE"),
                    List.of("Đơn vị cung cấp dịch vụ hiện không hoạt động."),
                    List.of(),
                    durationMins,
                    priceType,
                    basePrice,
                    inspectionFee,
                    feePolicy,
                    "UNKNOWN",
                    compatMode.name());
        }

        Instant now = clock.instant();
        if (!qualificationEligibilityService.isEligibleAt(offering.getProviderId(), offering.getCategory(), now)) {
            return new AvailabilityPreviewOutcome(
                    "UNAVAILABLE",
                    List.of("NO_QUALIFIED_TECHNICIAN"),
                    List.of("Đơn vị chưa đáp ứng đầy đủ chứng chỉ hành nghề cho danh mục này."),
                    List.of(),
                    durationMins,
                    priceType,
                    basePrice,
                    inspectionFee,
                    feePolicy,
                    "UNKNOWN",
                    compatMode.name());
        }

        List<String> reasonCodes = new ArrayList<>();
        List<String> messages = new ArrayList<>();
        List<String> missingSpecKeys = new ArrayList<>();
        boolean unavailable = false;
        boolean missingRequired = false;

        String normProvince = provinceCode != null && !provinceCode.isBlank() ? provinceCode.trim() : null;
        String normWard = wardCode != null && !wardCode.isBlank() ? wardCode.trim() : null;
        if (normProvince == null && normWard == null) {
            missingRequired = true;
            reasonCodes.add("MISSING_ADDRESS");
            messages.add("Vui lòng chọn địa chỉ dịch vụ để kiểm tra khu vực phục vụ.");
        } else if (!isOfferingCoveredAt(offering.getId(), normProvince, normWard)) {
            unavailable = true;
            reasonCodes.add("OUTSIDE_COVERAGE");
            messages.add("Địa chỉ đã chọn nằm ngoài khu vực phục vụ của dịch vụ này.");
        }

        Instant effectiveEnd = null;
        if (preferredStart == null) {
            missingRequired = true;
            reasonCodes.add("INVALID_INTERVAL");
            messages.add("Vui lòng chọn thời gian hẹn mong muốn.");
        } else {
            effectiveEnd = ServicePriceType.QUOTE_REQUIRED.name().equalsIgnoreCase(priceType) && preferredEnd != null
                    ? preferredEnd
                    : preferredStart.plus(durationMins, ChronoUnit.MINUTES);
            if (!effectiveEnd.isAfter(preferredStart) || preferredStart.isBefore(now.minusSeconds(60))) {
                unavailable = true;
                reasonCodes.add("INVALID_INTERVAL");
                messages.add("Khung giờ hẹn không hợp lệ hoặc đã qua thời điểm hiện tại.");
            }
        }

        String compatStatus = CompatibilityEvaluationStatus.COMPATIBLE.name();
        if (compatMode == CompatibilityMode.RESTRICTED || compatMode == CompatibilityMode.ALL_OF_SUPPORTED_TYPES) {
            boolean hasType = deviceType != null && !deviceType.isBlank();
            if (!hasDevice && !hasType) {
                compatStatus = CompatibilityEvaluationStatus.UNKNOWN.name();
                if (!ServicePriceType.QUOTE_REQUIRED.name().equalsIgnoreCase(priceType)) {
                    missingRequired = true;
                }
                reasonCodes.add("MISSING_DEVICE_ATTRIBUTES");
                messages.add("Vui lòng chọn thiết bị gia đình để kiểm tra tương thích với gói dịch vụ.");
            } else {
                var compatResult = compatibilityEvaluator.evaluate(
                        offering, new DeviceCompatibilityCheckRequest(
                                deviceType, deviceBrand, deviceModel, parseDeviceSpecs(specsJson)));
                compatStatus = compatResult.status().name();
                if (compatResult.missingSpecKeys() != null) {
                    missingSpecKeys.addAll(compatResult.missingSpecKeys());
                }
                if (compatResult.status() == CompatibilityEvaluationStatus.INCOMPATIBLE) {
                    unavailable = true;
                    reasonCodes.add("DEVICE_INCOMPATIBLE");
                    if (compatResult.reasons() != null && !compatResult.reasons().isEmpty()) {
                        messages.addAll(compatResult.reasons());
                    } else {
                        messages.add("Thiết bị đã chọn không tương thích với dịch vụ này.");
                    }
                } else if (compatResult.status() == CompatibilityEvaluationStatus.UNKNOWN) {
                    if (!ServicePriceType.QUOTE_REQUIRED.name().equalsIgnoreCase(priceType)) {
                        missingRequired = true;
                    }
                    reasonCodes.add("MISSING_DEVICE_ATTRIBUTES");
                    if (compatResult.reasons() != null && !compatResult.reasons().isEmpty()) {
                        messages.addAll(compatResult.reasons());
                    } else {
                        messages.add("Thiết bị chưa có đủ thông số kỹ thuật để xác minh tương thích.");
                    }
                }
            }
        }

        ProviderEntity offeringProvider = providerRepository.findById(offering.getProviderId()).orElse(null);
        BufferPolicy previewBuffer = AllocationPlanner.resolveBuffer(offeringProvider, scheduleProperties);
        boolean feasibleViaReplan = false;
        String outcomeStatus = unavailable ? "INFEASIBLE" : (missingRequired ? "UNKNOWN" : "FEASIBLE");
        boolean solverTimedOut = false;

        if (preferredStart != null && effectiveEnd != null && effectiveEnd.isAfter(preferredStart)
                && !preferredStart.isBefore(now.minusSeconds(60))) {
            String areaCsv = AllocationPlanner.serializeAreaCodes(
                    Arrays.asList(normProvince != null ? normProvince : "", normWard != null ? normWard : ""));
            List<TechnicianAvailability> candidates = listBookingTechnicianAvailability(
                    null, offering.getId(), offering.getProviderId(), deviceType, preferredStart, effectiveEnd, false, areaCsv);
            boolean anyAvailable = candidates.stream()
                    .anyMatch(t -> t.unavailableReason() == null || t.unavailableReason().isBlank());
            if (!anyAvailable) {
                boolean anyQualified = candidates.stream()
                        .anyMatch(t -> !"SPECIALTY_MISMATCH".equals(t.unavailableReason())
                                && !"TECHNICIAN_QUALIFICATION_REQUIRED".equals(t.unavailableReason())
                                && !"OUTSIDE_SERVICE_AREA".equals(t.unavailableReason())
                                && !"PROVIDER_NOT_ACTIVE".equals(t.unavailableReason())
                                && !"SERVICE_NOT_AVAILABLE".equals(t.unavailableReason()));
                if (!anyQualified) {
                    unavailable = true;
                    outcomeStatus = "INFEASIBLE";
                    reasonCodes.add("NO_QUALIFIED_TECHNICIAN");
                    messages.add("Chưa có kỹ thuật viên đủ chuyên môn và chứng chỉ cho dịch vụ này.");
                } else {
                    Instant effStart = previewBuffer.effectiveStart(preferredStart);
                    Instant effEnd = previewBuffer.effectiveEnd(effectiveEnd);
                    List<Technician> allTechs = technicianRepository.findByProviderIdAndStatus(
                            offering.getProviderId(), EntityStatus.ACTIVE.name());
                    Set<UUID> qualifiedIds = candidates.stream()
                            .filter(c -> !"SPECIALTY_MISMATCH".equals(c.unavailableReason())
                                    && !"TECHNICIAN_QUALIFICATION_REQUIRED".equals(c.unavailableReason())
                                    && !"OUTSIDE_SERVICE_AREA".equals(c.unavailableReason())
                                    && !"TECHNICIAN_OFFLINE".equals(c.unavailableReason()))
                            .map(TechnicianAvailability::technicianId)
                            .collect(Collectors.toSet());
                    List<Technician> qualifiedPool = allTechs.stream()
                            .filter(t -> qualifiedIds.contains(t.getId()))
                            .toList();
                    SolverResult replanPreview = qualifiedPool.isEmpty()
                            ? new SolverResult(SolverStatus.INFEASIBLE, null, List.of(), "NO_AVAILABLE_TECHNICIAN")
                            : solveReplanInMemory(offering.getProviderId(), preferredStart, effectiveEnd,
                                    effStart, effEnd, qualifiedPool, allTechs, scheduleReconciliationService.now(), now);
                    if (replanPreview.status() == SolverStatus.FEASIBLE) {
                        feasibleViaReplan = true;
                        outcomeStatus = missingRequired ? "UNKNOWN" : "FEASIBLE";
                    } else if (replanPreview.status() == SolverStatus.UNKNOWN) {
                        solverTimedOut = true;
                        outcomeStatus = "UNKNOWN";
                        reasonCodes.add("ALLOCATION_SOLVER_TIMEOUT");
                        messages.add("Hệ thống đang bận kiểm tra năng lực lịch hẹn. Vui lòng thử lại.");
                    } else {
                        unavailable = true;
                        outcomeStatus = "INFEASIBLE";
                        reasonCodes.add("NO_AVAILABLE_TECHNICIAN");
                        messages.add("Không có kỹ thuật viên trống lịch trong khung giờ bạn chọn.");
                    }
                }
            }
        }

        String finalStatus = unavailable
                ? "UNAVAILABLE"
                : (solverTimedOut ? "UNKNOWN" : (missingRequired ? "MISSING_REQUIRED_INFO" : "AVAILABLE"));
        return new AvailabilityPreviewOutcome(
                finalStatus,
                List.copyOf(reasonCodes),
                List.copyOf(messages),
                List.copyOf(missingSpecKeys),
                durationMins,
                priceType,
                basePrice,
                inspectionFee,
                feePolicy,
                compatStatus,
                compatMode.name(),
                feasibleViaReplan,
                outcomeStatus,
                previewBuffer.prepMinutes(),
                previewBuffer.travelMinutes(),
                previewBuffer.cleanupMinutes());
    }

    @Transactional(readOnly = true)
    public List<TechnicianAvailability> listBookingTechnicianAvailability(UUID bookingId, UUID serviceId,
            UUID providerId, String deviceType, Instant startsAt, Instant endsAt, boolean reassign) {
        return listBookingTechnicianAvailability(bookingId, serviceId, providerId, deviceType, startsAt, endsAt, reassign, null);
    }

    @Transactional(readOnly = true)
    public List<TechnicianAvailability> listBookingTechnicianAvailability(UUID bookingId, UUID serviceId,
            UUID providerId, String deviceType, Instant startsAt, Instant endsAt, boolean reassign, String serviceAreaCode) {
        var offering = offeringRepository.findById(serviceId).orElse(null);
        var previous = reassign ? allocationRepository.findByBookingIdAndStatus(bookingId, "ALLOCATED").orElse(null)
                : null;
        Instant start = previous == null ? startsAt : previous.getStartsAt();
        Instant end = previous == null ? endsAt : previous.getEndsAt();
        boolean validInterval = start != null && end != null && end.isAfter(start);
        boolean providerActive = isProviderActive(providerId);
        ProviderEntity providerEntity = providerRepository.findById(providerId).orElse(null);
        BufferPolicy buffer = AllocationPlanner.resolveBuffer(providerEntity, scheduleProperties);
        Instant effectiveStart = validInterval ? buffer.effectiveStart(start) : null;
        Instant effectiveEnd = validInterval ? buffer.effectiveEnd(end) : null;
        Instant now = clock.instant();
        boolean serviceActive = offering != null && offering.isActive()
                && isProviderActive(offering.getProviderId())
                && (reassign
                        || (qualificationEligibilityService.isEligibleAt(
                                offering.getProviderId(), offering.getCategory(), now)
                                && (offering.getProviderId().equals(providerId)
                                        || qualificationEligibilityService.isEligibleAt(
                                                providerId, offering.getCategory(), now))));
        boolean immediate = validInterval && isImmediateBooking(start, scheduleReconciliationService.now());

        List<Technician> providerTechs = technicianRepository.findByProviderIdAndStatus(
                providerId, EntityStatus.ACTIVE.name());
        Map<UUID, Boolean> techQualById = offering != null
                ? qualificationEligibilityService.evaluateTechniciansQualifiedForCategory(
                        providerTechs, offering.getCategory(), clock.instant())
                : Map.of();

        return providerTechs.stream()
                .map(tech -> {
                    String reason;
                    boolean qualified = offering == null || techQualById.getOrDefault(tech.getId(), false);
                    if (!providerActive)
                        reason = "PROVIDER_NOT_ACTIVE";
                    else if (reassign && previous == null)
                        reason = "NO_ACTIVE_ALLOCATION";
                    else if (previous != null && tech.getId().equals(previous.getTechnicianId()))
                        reason = "SAME_TECHNICIAN";
                    else if (!validInterval)
                        reason = "INVALID_APPOINTMENT";
                    else if (!reassign && !serviceActive)
                        reason = "SERVICE_NOT_AVAILABLE";
                    else if (!reassign)
                        reason = initialEligibilityBuffered(tech, offering, deviceType, immediate, start, end,
                                effectiveStart, effectiveEnd, qualified, serviceAreaCode);
                    else
                        reason = reassignEligibilityBuffered(tech, offering, deviceType, qualified, start, end,
                                effectiveStart, effectiveEnd, serviceAreaCode);
                    return new TechnicianAvailability(tech.getId(), tech.getFullName(),
                            SpecialtyMatcher.parseSpecialties(tech.getSpecialties()), reason);
                })
                .toList();
    }

    private String reassignEligibilityBuffered(Technician technician, ServiceOffering offering, String deviceType,
            boolean technicianQualified, Instant start, Instant end,
            Instant effectiveStart, Instant effectiveEnd, String serviceAreaCode) {
        if (!AllocationPlanner.matchesServiceArea(technician, serviceAreaCode))
            return "OUTSIDE_SERVICE_AREA";
        if (offering != null) {
            String required = deviceType == null || deviceType.isBlank() ? offering.getCategory() : deviceType;
            if (!matchesSpecialty(technician, required, offering.getCategory()))
                return "SPECIALTY_MISMATCH";
            if (!technicianQualified)
                return "TECHNICIAN_QUALIFICATION_REQUIRED";
        }
        return scheduleEligibilityBuffered(technician.getId(), start, end, effectiveStart, effectiveEnd);
    }

    private String initialQualificationAndOnlineCheck(Technician technician, ServiceOffering offering,
            String deviceType, boolean immediate, boolean technicianQualified) {
        if (immediate && !technician.isOnline())
            return "TECHNICIAN_OFFLINE";
        String required = deviceType == null || deviceType.isBlank() ? offering.getCategory() : deviceType;
        if (!matchesSpecialty(technician, required, offering.getCategory()))
            return "SPECIALTY_MISMATCH";
        if (!technicianQualified)
            return "TECHNICIAN_QUALIFICATION_REQUIRED";
        return "";
    }

    private String initialEligibilityBuffered(Technician technician, ServiceOffering offering, String deviceType,
            boolean immediate, Instant start, Instant end, Instant effectiveStart, Instant effectiveEnd,
            boolean technicianQualified) {
        return initialEligibilityBuffered(technician, offering, deviceType, immediate, start, end,
                effectiveStart, effectiveEnd, technicianQualified, null);
    }

    private String initialEligibilityBuffered(Technician technician, ServiceOffering offering, String deviceType,
            boolean immediate, Instant start, Instant end, Instant effectiveStart, Instant effectiveEnd,
            boolean technicianQualified, String serviceAreaCode) {
        String preCheck = initialQualificationAndOnlineCheck(
                technician, offering, deviceType, immediate, technicianQualified);
        if (!preCheck.isEmpty())
            return preCheck;
        if (!AllocationPlanner.matchesServiceArea(technician, serviceAreaCode))
            return "OUTSIDE_SERVICE_AREA";
        return scheduleEligibilityBuffered(technician.getId(), start, end, effectiveStart, effectiveEnd);
    }

    private String scheduleEligibilityBuffered(UUID technicianId, Instant start, Instant end,
            Instant effectiveStart, Instant effectiveEnd) {
        if (!allocationRepository.findActiveOverlapping(technicianId, start, end).isEmpty()
                || !allocationRepository.findActiveOverlappingBuffered(technicianId, effectiveStart, effectiveEnd).isEmpty()) {
            return "TECHNICIAN_SCHEDULE_CONFLICT";
        }
        if (findContiguousCoveringWindows(technicianId, effectiveStart, effectiveEnd).isEmpty()) {
            return "NO_AVAILABLE_SCHEDULE";
        }
        return "";
    }

    private void assertNoBufferedAllocation(UUID technicianId, Instant start, Instant end) {
        if (!allocationRepository.findActiveOverlappingBuffered(technicianId, start, end).isEmpty()) {
            throw new DomainException(ProviderErrorCode.SCHEDULE_ALLOCATION_CONFLICT,
                    "Khung giờ đang bảo vệ thời gian chuẩn bị, di chuyển hoặc kết thúc của booking.");
        }
    }

    private boolean matchesSpecialty(Technician t, String requiredSpecialty, String offeringCategory) {
        return SpecialtyMatcher.matches(t.getSpecialties(), requiredSpecialty, offeringCategory);
    }

    public record SwappedAllocationInfo(
            UUID bookingId,
            UUID technicianId,
            String technicianProfileId,
            String technicianName,
            UUID allocationId,
            String assignmentStatus,
            long assignmentGeneration,
            Instant offerExpiresAt) {
    }

    public record AllocationOutcome(
            boolean allocated,
            UUID technicianId,
            String technicianProfileId,
            String technicianName,
            UUID providerId,
            UUID allocationId,
            String failureReason,
            String outcomeStatus,
            String assignmentStatus,
            long assignmentGeneration,
            Instant offerExpiresAt,
            List<SwappedAllocationInfo> swappedAllocations) {
        public AllocationOutcome(
                boolean allocated,
                UUID technicianId,
                String technicianProfileId,
                String technicianName,
                UUID providerId,
                UUID allocationId,
                String failureReason) {
            this(allocated, technicianId, technicianProfileId, technicianName, providerId, allocationId,
                    failureReason,
                    allocated ? "FEASIBLE" : ("ALLOCATION_SOLVER_TIMEOUT".equals(failureReason) ? "UNKNOWN" : "INFEASIBLE"),
                    allocated ? "OFFERED" : "UNASSIGNED",
                    allocated ? 1L : 0L,
                    null,
                    List.of());
        }
    }

    public List<ServiceOfferingResponse> toOfferingResponses(
            List<ServiceOffering> offerings, Map<UUID, String> providerNames) {
        if (offerings == null || offerings.isEmpty()) {
            return List.of();
        }
        Set<String> categoryCodes = offerings.stream()
                .map(ServiceOffering::getCategory)
                .filter(Objects::nonNull)
                .map(ServiceCategoryEntity::normalizeCode)
                .collect(Collectors.toSet());
        Map<String, UUID> categoryIdsByCode = categoryRepository.findAll().stream()
                .filter(c -> categoryCodes.contains(ServiceCategoryEntity.normalizeCode(c.getCode())))
                .collect(Collectors.toMap(
                        c -> ServiceCategoryEntity.normalizeCode(c.getCode()),
                        ServiceCategoryEntity::getId,
                        (a, b) -> a));
        Map<UUID, List<ServiceCategoryFieldEntity>> fieldsByCategoryId = categoryIdsByCode.isEmpty()
                ? Map.of()
                : categoryFieldRepository.findByCategoryIdInOrderByDisplayOrderAscCodeAsc(categoryIdsByCode.values())
                        .stream()
                        .collect(Collectors.groupingBy(ServiceCategoryFieldEntity::getCategoryId));
        return offerings.stream()
                .map(o -> {
                    UUID catId = categoryIdsByCode.get(ServiceCategoryEntity.normalizeCode(o.getCategory()));
                    List<ServiceCategoryFieldEntity> fields = catId != null
                            ? fieldsByCategoryId.getOrDefault(catId, List.of())
                            : List.of();
                    return toOfferingResponse(o, providerNames.getOrDefault(o.getProviderId(), "HomeCare Partner"),
                            fields);
                })
                .toList();
    }

    private ServiceOfferingResponse toOfferingResponse(ServiceOffering o) {
        String providerName = providerRepository.findById(o.getProviderId())
                .map(ProviderEntity::getName)
                .orElse("HomeCare Partner");
        List<ServiceCategoryFieldEntity> fields = categoryRepository
                .findByCodeIgnoreCase(ServiceCategoryEntity.normalizeCode(o.getCategory()))
                .map(cat -> categoryFieldRepository.findByCategoryIdOrderByDisplayOrderAscCodeAsc(cat.getId()))
                .orElse(List.of());
        return toOfferingResponse(o, providerName, fields);
    }

    private ServiceOfferingResponse toOfferingResponse(
            ServiceOffering o, String providerName, List<ServiceCategoryFieldEntity> fields) {
        List<CoverageAreaItem> areas = o.getId() != null ? getOfferingCoverage(o.getId()) : List.of();
        long threshold = governanceService.getInspectionFeeSoftWarningVnd();
        String warning = o.isInspectionFeeAuditFlag()
                ? "Inspection fee exceeds platform soft-warning threshold (" + threshold
                        + " VND) and is flagged for Admin post-audit."
                : null;
        List<OfferingMediaItemDto> galleryDtos = o.getGalleryMedia() == null ? List.of()
                : o.getGalleryMedia().stream()
                        .map(g -> new OfferingMediaItemDto(g.mediaId(), g.url(), g.displayOrder()))
                        .toList();
        PublicationStatus pubStatus = o.getPublicationStatus() != null
                ? o.getPublicationStatus()
                : (o.isActive() ? PublicationStatus.PUBLISHED : PublicationStatus.INACTIVE);
        Map<String, Object> rawAttrs = o.getAttributes() != null ? Map.copyOf(o.getAttributes()) : Map.of();
        List<OfferingAttributeDetailDto> attrDetails = attributeValidator.buildAttributeDetails(fields, rawAttrs);
        return ServiceOfferingResponse.builder()
                .id(o.getId())
                .providerId(o.getProviderId())
                .providerName(providerName)
                .name(o.getName())
                .category(o.getCategory())
                .description(o.getDescription())
                .basePrice(o.getBasePrice())
                .estimatedDurationMinutes(o.getEstimatedDurationMinutes())
                .active(o.isActive())
                .priceType(o.getPriceType() != null ? o.getPriceType() : ServicePriceType.FIXED)
                .inspectionFee(o.getInspectionFee())
                .inspectionFeePolicy(o.getInspectionFeePolicy() != null ? o.getInspectionFeePolicy() : InspectionFeePolicy.NO_FEE)
                .inspectionFeeAuditFlag(o.isInspectionFeeAuditFlag())
                .inspectionFeeWarning(warning)
                .workmanshipDurationDays(o.getWorkmanshipDurationDays())
                .priceVersion(o.getPriceVersion() > 0 ? o.getPriceVersion() : 1)
                .coverageAreas(areas)
                .publicationStatus(pubStatus)
                .shortDescription(o.getShortDescription())
                .includedWork(o.getIncludedWork())
                .excludedWork(o.getExcludedWork())
                .preparationNotes(o.getPreparationNotes())
                .thumbnailMediaId(o.getThumbnailMediaId())
                .thumbnailUrl(o.getThumbnailUrl())
                .galleryMedia(galleryDtos)
                .attributes(rawAttrs)
                .attributeDetails(attrDetails)
                .compatibilityMode(o.getCompatibilityMode() != null ? o.getCompatibilityMode() : CompatibilityMode.NOT_APPLICABLE)
                .deviceCompatibility(o.getDeviceCompatibility() != null ? o.getDeviceCompatibility() : DeviceCompatibilitySpec.empty())
                .build();
    }

    private ProviderManageProfileResponse toManageProfileResponse(ProviderEntity p) {
        ProviderResponse pub = toPublicProviderResponses(List.of(p)).getFirst();
        List<ServiceCoverageAreaEntity> coverage = coverageAreaRepository
                .findByProviderIdInAndActiveTrue(List.of(p.getId()));
        long publishedCount = offeringRepository.findByProviderIdInAndActiveTrue(List.of(p.getId())).size();
        List<String> missing = new java.util.ArrayList<>();
        if (p.getLogoUrl() == null || p.getLogoUrl().isBlank())
            missing.add("logo");
        if (p.getCoverUrl() == null || p.getCoverUrl().isBlank())
            missing.add("cover");
        if (p.getShortIntro() == null || p.getShortIntro().isBlank())
            missing.add("shortIntro");
        if ((p.getDetailedDescription() == null || p.getDetailedDescription().isBlank())
                && (p.getDescription() == null || p.getDescription().isBlank())) {
            missing.add("detailedDescription");
        }
        int completeness = (4 - missing.size()) * 25;
        BufferPolicy effectiveBuffer = AllocationPlanner.resolveBuffer(p, scheduleProperties);
        return new ProviderManageProfileResponse(
                p.getId(),
                p.getOrganizationId(),
                p.getName(),
                p.getCity(),
                p.getDescription(),
                p.getLogoMediaId(),
                p.getLogoUrl(),
                p.getCoverMediaId(),
                p.getCoverUrl(),
                p.getShortIntro(),
                p.getDetailedDescription(),
                p.getPublicPhone(),
                p.getPublicEmail(),
                pub.identityVerified(),
                pub.verifiedCategories(),
                (int) coverage.stream().map(c -> c.getLevel() + ":" + c.getLocationCode()).distinct().count(),
                (int) publishedCount,
                p.getRatingAvg(),
                p.getReviewCount(),
                p.getStatus(),
                completeness,
                List.copyOf(missing),
                p.getVersion(),
                p.getBufferPrepMinutes(),
                p.getBufferTravelMinutes(),
                p.getBufferCleanupMinutes(),
                effectiveBuffer.prepMinutes(),
                effectiveBuffer.travelMinutes(),
                effectiveBuffer.cleanupMinutes());
    }

    private List<ProviderResponse> toPublicProviderResponses(List<ProviderEntity> providers) {
        if (providers == null || providers.isEmpty()) {
            return List.of();
        }
        Set<UUID> providerIds = providers.stream().map(ProviderEntity::getId).collect(Collectors.toSet());
        Set<UUID> orgIds = providers.stream().map(ProviderEntity::getOrganizationId).filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<UUID, Boolean> identityByOrgId = orgIds.isEmpty() ? Map.of()
                : organizationRepository.findAllById(orgIds).stream()
                        .collect(Collectors.toMap(
                                OrganizationEntity::getId,
                                o -> o.isIdentityVerified() && o.getStatus() == OrganizationStatus.APPROVED));

        List<ServiceOffering> activeOfferings = offeringRepository.findByProviderIdInAndActiveTrue(providerIds);
        Set<UUID> activeOfferingIds = activeOfferings.stream().map(ServiceOffering::getId).collect(Collectors.toSet());
        Map<UUID, List<CoverageAreaItem>> coverageByProvider = new LinkedHashMap<>();
        if (!activeOfferingIds.isEmpty()) {
            Map<UUID, LinkedHashMap<String, CoverageAreaItem>> deduped = new LinkedHashMap<>();
            for (ServiceCoverageAreaEntity area : coverageAreaRepository
                    .findByServiceOfferingIdInAndActiveTrue(activeOfferingIds)) {
                deduped.computeIfAbsent(area.getProviderId(), ignored -> new LinkedHashMap<>())
                        .putIfAbsent(area.getLevel() + ":" + area.getLocationCode(),
                                new CoverageAreaItem(area.getLocationCode(), area.getLevel(), true));
            }
            deduped.forEach((pid, map) -> coverageByProvider.put(pid, List.copyOf(map.values())));
        }

        List<ServiceCategoryService.ServiceCategoryResponse> qualCategories = categoryService.listActiveCategories()
                .stream()
                .filter(ServiceCategoryService.ServiceCategoryResponse::requiresQualification)
                .toList();
        Map<UUID, List<VerifiedCategoryBadge>> verifiedByProvider = new LinkedHashMap<>();
        if (!qualCategories.isEmpty()) {
            Set<ProviderCategoryKey> pairs = new LinkedHashSet<>();
            for (UUID pid : providerIds) {
                for (var cat : qualCategories) {
                    pairs.add(new ProviderCategoryKey(pid, cat.code()));
                }
            }
            Map<ProviderCategoryKey, Boolean> eligibility = qualificationEligibilityService
                    .batchEvaluateEligibility(pairs, clock.instant());
            for (UUID pid : providerIds) {
                List<VerifiedCategoryBadge> badges = qualCategories.stream()
                        .filter(cat -> eligibility.getOrDefault(new ProviderCategoryKey(pid, cat.code()), false))
                        .map(cat -> new VerifiedCategoryBadge(cat.code(), cat.name()))
                        .toList();
                verifiedByProvider.put(pid, badges);
            }
        }

        return providers.stream()
                .map(p -> ProviderResponse.builder()
                        .id(p.getId())
                        .name(p.getName())
                        .description(p.getDescription())
                        .city(p.getCity())
                        .phone(null) // Never expose private legal phone in public marketplace DTOs
                        .ratingAvg(p.getRatingAvg())
                        .reviewCount(p.getReviewCount())
                        .status(p.getStatus())
                        .logoUrl(p.getLogoUrl())
                        .coverUrl(p.getCoverUrl())
                        .shortIntro(p.getShortIntro())
                        .detailedDescription(p.getDetailedDescription())
                        .publicPhone(p.getPublicPhone())
                        .publicEmail(p.getPublicEmail())
                        .identityVerified(identityByOrgId.getOrDefault(p.getOrganizationId(), false))
                        .verifiedCategories(verifiedByProvider.getOrDefault(p.getId(), List.of()))
                        .coverageAreas(coverageByProvider.getOrDefault(p.getId(), List.of()))
                        .bufferPrepMinutes(p.getBufferPrepMinutes())
                        .bufferTravelMinutes(p.getBufferTravelMinutes())
                        .bufferCleanupMinutes(p.getBufferCleanupMinutes())
                        .build())
                .toList();
    }

    private TechnicianResponse toTechnicianResponse(Technician t) {
        List<String> specs = Arrays.stream(t.getSpecialties().split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
        return new TechnicianResponse(
                t.getId(),
                t.getProfileId(),
                t.getProviderId(),
                t.getFullName(),
                specs,
                t.getExperienceYears(),
                t.getRatingAvg(),
                t.getActiveAllocations(),
                t.getStatus(),
                t.isOnline(),
                AllocationPlanner.parseAreaCodes(t.getServiceAreaCodes()));
    }

    private ScheduleWindowResponse toScheduleResponse(ScheduleWindow w) {
        return toScheduleResponse(w, true);
    }

    private ScheduleWindowResponse toScheduleResponse(ScheduleWindow w, boolean includeBookingId) {
        return new ScheduleWindowResponse(
                w.getId(),
                w.getTechnicianId(),
                w.getStartsAt(),
                w.getEndsAt(),
                w.getStatus(),
                includeBookingId ? w.getAllocatedBookingId() : null,
                w.getVersion(),
                w.getSource() != null ? w.getSource() : ScheduleReconciliationService.SOURCE_MANUAL);
    }
}
