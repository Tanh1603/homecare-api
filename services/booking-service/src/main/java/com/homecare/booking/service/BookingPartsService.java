package com.homecare.booking.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.booking.client.CommerceGrpcClientAdapter;
import com.homecare.booking.client.CommerceGrpcClientAdapter.ClaimPartsRpcCommand;
import com.homecare.booking.client.CommerceGrpcClientAdapter.ReleasePartsRpcCommand;
import com.homecare.commerce.v1.ClaimPartsOrderLineResponse;
import com.homecare.booking.dto.PartsDtos.CreatePartsRequest;
import com.homecare.booking.dto.PartsDtos.PartsRequestResponse;
import com.homecare.booking.dto.PartsDtos.PartsUsageResponse;
import com.homecare.booking.dto.PartsDtos.RecordPartsUsageRequest;
import com.homecare.booking.dto.PartsDtos.RefuseCustomerPartRequest;
import com.homecare.booking.dto.PartsDtos.ReviewPartsRequest;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingOutboxEventEntity;
import com.homecare.booking.entity.BookingPartsRequestEntity;
import com.homecare.booking.entity.BookingPartsUsageEntity;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPartsRequestRepository;
import com.homecare.booking.repository.BookingPartsUsageRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.security.BookingAccessPolicy;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.web.EtagSupport;

import lombok.Builder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

/**
 * Lean v0.1 Parts Procurement Tracking service (D-19, BR-PART-01..04, BR-WARR-07).
 * Strictly zero commerce-service Order/Inventory coupling.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookingPartsService {

    public static final Set<String> VALID_PART_SOURCES = Set.of(
            "PROVIDER_INVENTORY", "PROVIDER_SUPPLIER", "EXTERNAL_SUPPLIER", "CUSTOMER_SUPPLIED");
    public static final Set<String> VALID_PARTS_WARRANTY_STATUS = Set.of("AVAILABLE", "NONE", "UNVERIFIED");
    public static final Set<String> VALID_PARTS_WARRANTY_ISSUERS = Set.of("PROVIDER", "SUPPLIER", "MANUFACTURER");
    // shortcut: monotonic per JVM (epoch-ms << 16 + seq); upgrade to DB sequence if multi-pod retries cross clock skew.
    private static final AtomicLong LAST_ATTEMPT_STAMP = new AtomicLong(0L);
    private static final Set<String> ACTIVE_EXECUTION_STATUSES = Set.of(
            BookingStatus.IN_PROGRESS.name(),
            BookingStatus.WAITING_FOR_PARTS.name(),
            BookingStatus.REVISION_REQUESTED.name());

    private final BookingRepository bookingRepository;
    private final BookingPartsRequestRepository partsRequestRepository;
    private final BookingPartsUsageRepository partsUsageRepository;
    private final BookingOutboxEventRepository outboxRepository;
    private final BookingAccessPolicy accessPolicy;
    private final BookingLifecycleService lifecycleService;
    private final ObjectProvider<CommerceGrpcClientAdapter> commerceGrpcClientProvider;
    private final PlatformTransactionManager transactionManager;
    private final ObjectMapper objectMapper;

    @Transactional
    public PartsRequestResponse createPartsRequest(ActorContext actor, UUID bookingId, CreatePartsRequest request) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCanMutateParts(actor, booking);
        if (!ACTIVE_EXECUTION_STATUSES.contains(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Parts requests can only be created during IN_PROGRESS, WAITING_FOR_PARTS, or REVISION_REQUESTED.");
        }
        if (booking.getProviderId() == null) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Booking has no assigned provider.");
        }
        String source = normalizePartSource(request.partSource());
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        boolean needsApproval = "EXTERNAL_SUPPLIER".equals(source);
        boolean isProviderManager = isOrgManagerOrAdmin(actor, booking);

        String initialStatus = (needsApproval && !isProviderManager)
                ? "PENDING_PROVIDER_APPROVAL"
                : "PROVIDER_APPROVED";

        BookingPartsRequestEntity saved = partsRequestRepository.saveAndFlush(BookingPartsRequestEntity.builder()
                .id(UUID.randomUUID())
                .bookingId(bookingId)
                .providerId(booking.getProviderId())
                .requestedByProfileId(actor.userId())
                .partName(request.partName().trim())
                .partCode(trimOrNull(request.partCode()))
                .quantity(request.quantity())
                .partSource(source)
                .supplierName(trimOrNull(request.supplierName()))
                .costPrice(isProviderManager ? request.costPrice() : null)
                .unitPrice(request.unitPrice())
                .status(initialStatus)
                .compatibilityNote(trimOrNull(request.compatibilityNote()))
                .evidenceRef(trimOrNull(request.evidenceRef()))
                .approvedByProfileId("PROVIDER_APPROVED".equals(initialStatus) ? actor.userId() : null)
                .approvedAt("PROVIDER_APPROVED".equals(initialStatus) ? now : null)
                .build());

        if ("PENDING_PROVIDER_APPROVAL".equals(initialStatus)) {
            publishPartsEvent(DomainEventContracts.PARTS_REQUEST_CREATED, saved, now);
        }
        return toRequestResponse(saved, canSeeCostPrice(actor, booking));
    }

    @Transactional(readOnly = true)
    public List<PartsRequestResponse> listPartsRequests(ActorContext actor, UUID bookingId) {
        BookingEntity booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!accessPolicy.isVisible(actor, booking)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        boolean includeCostPrice = canSeeCostPrice(actor, booking);
        return partsRequestRepository.findByBookingIdOrderByCreatedAtDesc(bookingId).stream()
                .map(r -> toRequestResponse(r, includeCostPrice))
                .toList();
    }

    @Transactional
    public PartsRequestResponse reviewPartsRequest(
            ActorContext actor,
            UUID bookingId,
            UUID requestId,
            String ifMatch,
            ReviewPartsRequest request) {
        BookingEntity booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!isOrgManagerOrAdmin(actor, booking)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Only Provider ORG_OWNER/ORG_ADMIN or Admin can approve/reject EXTERNAL_SUPPLIER parts requests (BR-PART-01).");
        }
        BookingPartsRequestEntity entity = partsRequestRepository.lockById(requestId)
                .filter(r -> bookingId.equals(r.getBookingId()))
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Parts request not found."));
        EtagSupport.verifyIfMatch(ifMatch, entity.getVersion());
        if (!"PENDING_PROVIDER_APPROVAL".equals(entity.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Only PENDING_PROVIDER_APPROVAL requests can be reviewed.");
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        if (Boolean.TRUE.equals(request.approved())) {
            entity.setStatus("PROVIDER_APPROVED");
            if (request.costPrice() != null) {
                entity.setCostPrice(request.costPrice());
            }
            if (request.unitPrice() != null) {
                entity.setUnitPrice(request.unitPrice());
            }
            entity.setApprovedByProfileId(actor.userId());
            entity.setApprovedAt(now);
            entity.setRefusalReason(null);
        } else {
            if (request.reason() == null || request.reason().isBlank()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Rejection reason is required when rejecting a parts request.");
            }
            entity.setStatus("PROVIDER_REJECTED");
            entity.setRefusalReason(request.reason().trim());
            entity.setApprovedByProfileId(actor.userId());
            entity.setApprovedAt(now);
        }
        BookingPartsRequestEntity saved = partsRequestRepository.saveAndFlush(entity);
        publishPartsEvent(DomainEventContracts.PARTS_REQUEST_REVIEWED, saved, now);
        return toRequestResponse(saved, true);
    }

    @Transactional
    public PartsRequestResponse refuseCustomerPart(
            ActorContext actor,
            UUID bookingId,
            UUID requestId,
            String ifMatch,
            RefuseCustomerPartRequest request) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCanMutateParts(actor, booking);
        if (!actor.isGlobalAdmin()
                && (booking.getAssignedTechnicianProfileId() == null
                        || !booking.getAssignedTechnicianProfileId().equals(actor.userId()))) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN,
                    "Only the assigned technician can refuse a customer-supplied part (BR-PART-03).");
        }
        BookingPartsRequestEntity entity = partsRequestRepository.lockById(requestId)
                .filter(r -> bookingId.equals(r.getBookingId()))
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Parts request not found."));
        EtagSupport.verifyIfMatch(ifMatch, entity.getVersion());
        if (!"CUSTOMER_SUPPLIED".equals(entity.getPartSource())) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Compatibility refusal applies only to CUSTOMER_SUPPLIED parts (BR-PART-03).");
        }
        if ("USED".equals(entity.getStatus()) || "CANCELLED".equals(entity.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Cannot refuse a USED or CANCELLED parts request.");
        }

        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        entity.setStatus("CUSTOMER_PART_REFUSED");
        entity.setRefusalReason(request.refusalReason().trim());
        if (request.evidenceRef() != null && !request.evidenceRef().isBlank()) {
            entity.setEvidenceRef(request.evidenceRef().trim());
        }
        BookingPartsRequestEntity saved = partsRequestRepository.saveAndFlush(entity);

        // D-30 CAND-BD-05: Move IN_PROGRESS booking to WAITING_FOR_PARTS on CUSTOMER_SUPPLIED refusal
        if (BookingStatus.IN_PROGRESS.name().equals(booking.getStatus())) {
            String previous = booking.getStatus();
            lifecycleService.releaseActiveAllocationIfPresent(
                    booking, "CUSTOMER_PART_REFUSED: " + request.refusalReason().trim());
            booking.setStatus(BookingStatus.WAITING_FOR_PARTS.name());
            booking.setWaitingForPartsSince(now);
            booking.setWaitingForPartsReminderStage(0);
            booking.setUpdatedAt(now);
            BookingEntity savedBooking = bookingRepository.saveAndFlush(booking);
            lifecycleService.recordHistory(bookingId, previous, savedBooking.getStatus(), actor.userId(),
                    "CUSTOMER_SUPPLIED part refused: " + request.refusalReason().trim());
            lifecycleService.publishDomainEvent(DomainEventContracts.BOOKING_WAITING_FOR_PARTS, savedBooking);
        } else {
            lifecycleService.recordHistory(bookingId, booking.getStatus(), booking.getStatus(), actor.userId(),
                    "CUSTOMER_SUPPLIED part refused: " + request.refusalReason().trim());
        }
        return toRequestResponse(saved, canSeeCostPrice(actor, booking));
    }

    @Transactional
    public PartsRequestResponse cancelPartsRequest(
            ActorContext actor,
            UUID bookingId,
            UUID requestId,
            String ifMatch,
            String reason) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCanMutateParts(actor, booking);
        BookingPartsRequestEntity entity = partsRequestRepository.lockById(requestId)
                .filter(r -> bookingId.equals(r.getBookingId()))
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Parts request not found."));
        EtagSupport.verifyIfMatch(ifMatch, entity.getVersion());
        if ("USED".equals(entity.getStatus()) || "CANCELLED".equals(entity.getStatus())) {
            throw new DomainException(CommonErrorCode.CONFLICT, "Cannot cancel a USED or already CANCELLED parts request.");
        }
        entity.setStatus("CANCELLED");
        if (reason != null && !reason.isBlank()) {
            entity.setRefusalReason(reason.trim());
        }
        BookingPartsRequestEntity saved = partsRequestRepository.saveAndFlush(entity);
        return toRequestResponse(saved, canSeeCostPrice(actor, booking));
    }

    @Transactional
    public PartsUsageResponse recordPartsUsage(ActorContext actor, UUID bookingId, RecordPartsUsageRequest request) {
        return recordPartsUsage(actor, bookingId, request, null);
    }

    @Transactional
    public PartsUsageResponse recordPartsUsage(
            ActorContext actor, UUID bookingId, RecordPartsUsageRequest request, String idempotencyKey) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCanMutateParts(actor, booking);
        if (!ACTIVE_EXECUTION_STATUSES.contains(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Parts usage can only be recorded while booking is IN_PROGRESS, WAITING_FOR_PARTS, or REVISION_REQUESTED.");
        }

        String normalizedIdem = trimOrNull(idempotencyKey);
        if (normalizedIdem != null) {
            var existingUsage = partsUsageRepository.findByBookingIdAndIdempotencyKey(bookingId, normalizedIdem);
            if (existingUsage.isPresent()) {
                return toUsageResponse(existingUsage.get());
            }
        }

        String source = normalizePartSource(request.partSource());
        BookingPartsRequestEntity linkedRequest = null;
        if (request.partsRequestId() != null) {
            linkedRequest = partsRequestRepository.lockById(request.partsRequestId())
                    .filter(r -> bookingId.equals(r.getBookingId()))
                    .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND, "Parts request not found."));
            if (!"PROVIDER_APPROVED".equals(linkedRequest.getStatus())) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Parts request must be PROVIDER_APPROVED before recording installation (BR-PART-02).");
            }
        } else if ("EXTERNAL_SUPPLIER".equals(source)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "EXTERNAL_SUPPLIER usage requires an approved partsRequestId (BR-PART-02).");
        }

        String warrantyStatus = normalizeWarrantyStatus(request.partsWarrantyStatus(), source);
        String warrantyIssuer = trimOrNull(request.warrantyIssuer());
        if (warrantyIssuer != null) {
            warrantyIssuer = warrantyIssuer.toUpperCase();
            if (!VALID_PARTS_WARRANTY_ISSUERS.contains(warrantyIssuer)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Invalid parts warrantyIssuer.");
            }
        }
        String evidenceRef = trimOrNull(request.evidenceRef());
        if ("AVAILABLE".equals(warrantyStatus)) {
            if (warrantyIssuer == null || evidenceRef == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "warrantyIssuer and evidenceRef are required when partsWarrantyStatus = AVAILABLE (BR-WARR-07).");
            }
        }

        long unitPrice = "CUSTOMER_SUPPLIED".equals(source) ? 0L : (request.unitPrice() != null ? request.unitPrice() : 0L);
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        UUID usageId = UUID.randomUUID();
        String claimOperationId = request.orderLineId() != null
                ? derivePartsClaimOperationId("pu", bookingId, normalizedIdem)
                : null;
        String claimAttemptToken = request.orderLineId() != null
                ? nextPartsAttemptToken()
                : null;
        String resolvedPartName = request.partName().trim();
        String resolvedPartCode = trimOrNull(request.partCode());
        boolean commerceClaimed = false;

        if (request.orderLineId() != null) {
            var claim = claimPartsWithRollbackCompensation(PartsClaimCompensationCommand.builder()
                    .commerceGrpcClientProvider(commerceGrpcClientProvider)
                    .outboxRepository(outboxRepository)
                    .transactionManager(transactionManager)
                    .objectMapper(objectMapper)
                    .bookingId(bookingId)
                    .orderLineId(request.orderLineId())
                    .customerProfileId(booking.getRequesterProfileId())
                    .targetDeviceId(booking.getDeviceId())
                    .quantity(request.quantity())
                    .claimOperationId(claimOperationId)
                    .attemptToken(claimAttemptToken)
                    .failureReason("BOOKING_TX_FAILED")
                    .conflictFallbackMessage("Order line cannot be attributed to this parts usage.")
                    .build());
            commerceClaimed = true;
            if (!claim.getProductName().isBlank()) {
                resolvedPartName = claim.getProductName();
            }
            if (resolvedPartCode == null && !claim.getProductSku().isBlank()) {
                resolvedPartCode = claim.getProductSku();
            }
        }

        try {
            BookingPartsUsageEntity saved = partsUsageRepository.saveAndFlush(BookingPartsUsageEntity.builder()
                    .id(usageId)
                    .bookingId(bookingId)
                    .partsRequestId(linkedRequest != null ? linkedRequest.getId() : null)
                    .orderLineId(request.orderLineId())
                    .partName(resolvedPartName)
                    .partCode(resolvedPartCode)
                    .quantity(request.quantity())
                    .partSource(source)
                    .unitPrice(unitPrice)
                    .partsWarrantyStatus(warrantyStatus)
                    .warrantyIssuer(warrantyIssuer)
                    .warrantyDurationDays(request.warrantyDurationDays())
                    .warrantyTerms(trimOrNull(request.warrantyTerms()))
                    .evidenceRef(evidenceRef)
                    .purchaseProofRef(trimOrNull(request.purchaseProofRef()))
                    .idempotencyKey(normalizedIdem)
                    .claimOperationId(claimOperationId)
                    .recordedByProfileId(actor.userId())
                    .createdAt(now)
                    .build());

            if (linkedRequest != null) {
                linkedRequest.setStatus("USED");
                partsRequestRepository.saveAndFlush(linkedRequest);
            }
            return toUsageResponse(saved);
        } catch (RuntimeException ex) {
            if (commerceClaimed && !TransactionSynchronizationManager.isSynchronizationActive()) {
                compensatePartsClaimRelease(PartsReleaseCompensationCommand.builder()
                        .commerceGrpcClientProvider(commerceGrpcClientProvider)
                        .outboxRepository(outboxRepository)
                        .transactionManager(transactionManager)
                        .objectMapper(objectMapper)
                        .bookingId(bookingId)
                        .orderLineId(request.orderLineId())
                        .claimOperationId(claimOperationId)
                        .attemptToken(claimAttemptToken)
                        .queueOnNotFound(false)
                        .reason("BOOKING_TX_FAILED")
                        .build());
            }
            throw ex;
        }
    }

    static String derivePartsClaimOperationId(String prefix, UUID bookingId, String stableKey) {
        if (stableKey != null && !stableKey.isBlank()) {
            UUID derived = UUID.nameUUIDFromBytes(
                    (prefix + ":" + bookingId + ":" + stableKey.trim()).getBytes(StandardCharsets.UTF_8));
            return prefix + ":" + derived;
        }
        return prefix + ":" + UUID.randomUUID();
    }

    static String nextPartsAttemptToken() {
        long nowMs = System.currentTimeMillis();
        long stamped = LAST_ATTEMPT_STAMP.updateAndGet(prev -> {
            long candidate = nowMs << 16;
            return candidate > prev ? candidate : prev + 1;
        });
        return String.format("v1:%016x-%s", stamped, UUID.randomUUID().toString().substring(0, 12));
    }

    @Builder
    record PartsClaimCompensationCommand(
            ObjectProvider<CommerceGrpcClientAdapter> commerceGrpcClientProvider,
            BookingOutboxEventRepository outboxRepository,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper,
            UUID bookingId,
            UUID orderLineId,
            String customerProfileId,
            UUID targetDeviceId,
            int quantity,
            String claimOperationId,
            String attemptToken,
            String failureReason,
            String conflictFallbackMessage) {}

    @Builder
    record PartsReleaseCompensationCommand(
            ObjectProvider<CommerceGrpcClientAdapter> commerceGrpcClientProvider,
            BookingOutboxEventRepository outboxRepository,
            PlatformTransactionManager transactionManager,
            ObjectMapper objectMapper,
            UUID bookingId,
            UUID orderLineId,
            String claimOperationId,
            String attemptToken,
            boolean queueOnNotFound,
            String reason) {}

    static ClaimPartsOrderLineResponse claimPartsWithRollbackCompensation(PartsClaimCompensationCommand cmd) {
        CommerceGrpcClientAdapter commerceClient = cmd.commerceGrpcClientProvider() != null
                ? cmd.commerceGrpcClientProvider().getIfAvailable()
                : null;
        if (commerceClient == null) {
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                    "Commerce verification client unavailable.");
        }
        String effectiveAttempt = (cmd.attemptToken() != null && !cmd.attemptToken().isBlank())
                ? cmd.attemptToken().trim()
                : nextPartsAttemptToken();
        AtomicBoolean ambiguousClaimFailure = new AtomicBoolean(false);
        AtomicBoolean needsRelease = new AtomicBoolean(false);
        AtomicBoolean syncRegistered = new AtomicBoolean(false);

        Runnable compensate = () -> compensatePartsClaimRelease(PartsReleaseCompensationCommand.builder()
                .commerceGrpcClientProvider(cmd.commerceGrpcClientProvider())
                .outboxRepository(cmd.outboxRepository())
                .transactionManager(cmd.transactionManager())
                .objectMapper(cmd.objectMapper())
                .bookingId(cmd.bookingId())
                .orderLineId(cmd.orderLineId())
                .claimOperationId(cmd.claimOperationId())
                .attemptToken(effectiveAttempt)
                .queueOnNotFound(ambiguousClaimFailure.get())
                .reason(cmd.failureReason())
                .build());

        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            syncRegistered.set(true);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED && needsRelease.get()) {
                        compensate.run();
                    }
                }
            });
        }

        final ClaimPartsOrderLineResponse claim;
        try {
            claim = commerceClient.claimPartsOrderLine(ClaimPartsRpcCommand.builder()
                    .orderLineId(cmd.orderLineId())
                    .customerProfileId(cmd.customerProfileId())
                    .targetDeviceId(cmd.targetDeviceId())
                    .quantity(cmd.quantity())
                    .bookingId(cmd.bookingId())
                    .claimOperationId(cmd.claimOperationId())
                    .attemptToken(effectiveAttempt)
                    .build());
        } catch (RuntimeException ex) {
            // Timeout or transport interruption may occur after Commerce committed the claim.
            ambiguousClaimFailure.set(true);
            needsRelease.set(true);
            if (!syncRegistered.get()) {
                compensate.run();
            }
            throw ex;
        }

        if (!claim.getClaimed()) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    claim.getReason().isBlank() ? cmd.conflictFallbackMessage() : claim.getReason());
        }
        needsRelease.set(true);
        return claim;
    }

    static void compensatePartsClaimRelease(PartsReleaseCompensationCommand cmd) {
        if (cmd.orderLineId() == null || cmd.claimOperationId() == null) {
            return;
        }
        boolean shouldQueueRetry = false;
        CommerceGrpcClientAdapter commerceClient = cmd.commerceGrpcClientProvider() != null
                ? cmd.commerceGrpcClientProvider().getIfAvailable()
                : null;
        if (commerceClient == null) {
            shouldQueueRetry = true;
        } else {
            try {
                var released = commerceClient.releasePartsOrderLine(ReleasePartsRpcCommand.builder()
                        .orderLineId(cmd.orderLineId())
                        .claimOperationId(cmd.claimOperationId())
                        .reason(cmd.reason())
                        .expectedAttemptToken(cmd.attemptToken())
                        .build());
                String outcome = released.getOutcome();
                if (!released.getReleased()
                        && !"STALE_ATTEMPT".equalsIgnoreCase(outcome)
                        && cmd.queueOnNotFound()) {
                    // Slow Commerce commit may finish slightly after immediate rollback compensation probed it.
                    shouldQueueRetry = true;
                }
            } catch (Exception releaseEx) {
                log.warn("ReleasePartsOrderLine failed for line {} op {} attempt {} — queuing outbox recovery: {}",
                        cmd.orderLineId(), cmd.claimOperationId(), cmd.attemptToken(), releaseEx.getMessage());
                shouldQueueRetry = true;
            }
        }
        if (shouldQueueRetry) {
            enqueuePartsReleaseRecovery(cmd);
        }
    }

    private static void enqueuePartsReleaseRecovery(PartsReleaseCompensationCommand cmd) {
        if (cmd.outboxRepository() == null || cmd.objectMapper() == null) {
            return;
        }
        Runnable saveTask = () -> {
            UUID eventId = UUID.randomUUID();
            Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("bookingId", cmd.bookingId().toString());
            data.put("orderLineId", cmd.orderLineId().toString());
            data.put("claimOperationId", cmd.claimOperationId());
            if (cmd.attemptToken() != null && !cmd.attemptToken().isBlank()) {
                data.put("attemptToken", cmd.attemptToken());
            }
            data.put("reason", cmd.reason() != null ? cmd.reason() : "BOOKING_TX_FAILED");
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put(DomainEventContracts.FIELD_EVENT_ID, eventId.toString());
            envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY);
            envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
            envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
            envelope.put(DomainEventContracts.FIELD_DATA, data);
            String payload;
            try {
                payload = cmd.objectMapper().writeValueAsString(envelope);
            } catch (Exception ex) {
                throw new IllegalStateException("Failed to serialize parts claim release recovery payload", ex);
            }
            cmd.outboxRepository().saveAndFlush(BookingOutboxEventEntity.builder()
                    .id(eventId)
                    .aggregateType("BOOKING")
                    .aggregateId(cmd.bookingId())
                    .eventType(DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY)
                    .routingKey(DomainEventContracts.BOOKING_PARTS_CLAIM_RELEASE_RETRY)
                    .payloadJson(payload)
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        };
        if (cmd.transactionManager() != null) {
            TransactionTemplate retryTx = new TransactionTemplate(cmd.transactionManager());
            retryTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            retryTx.executeWithoutResult(status -> saveTask.run());
        } else {
            saveTask.run();
        }
    }

    @Transactional(readOnly = true)
    public List<PartsUsageResponse> listPartsUsage(ActorContext actor, UUID bookingId) {
        BookingEntity booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!accessPolicy.isVisible(actor, booking)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        return partsUsageRepository.findByBookingIdOrderByCreatedAtAsc(bookingId).stream()
                .map(this::toUsageResponse)
                .toList();
    }

    @Transactional(readOnly = true)
    public void assertCanMutateParts(ActorContext actor, UUID bookingId) {
        BookingEntity booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCanMutateParts(actor, booking);
    }

    private void assertCanMutateParts(ActorContext actor, BookingEntity booking) {
        if (isOrgManagerOrAdmin(actor, booking)) {
            return;
        }
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
    }

    private boolean isOrgManagerOrAdmin(ActorContext actor, BookingEntity booking) {
        if (actor.isGlobalAdmin()) {
            return true;
        }
        return actor.mode() == AccessMode.ORGANIZATION
                && actor.organizationId() != null
                && actor.organizationId().equals(booking.getProviderId())
                && actor.hasOrgRole("ORG_OWNER", "ORG_ADMIN");
    }

    private boolean canSeeCostPrice(ActorContext actor, BookingEntity booking) {
        if (actor.isGlobalAdmin()) {
            return true;
        }
        return actor.mode() == AccessMode.ORGANIZATION
                && actor.organizationId() != null
                && actor.organizationId().equals(booking.getProviderId());
    }

    private String normalizePartSource(String raw) {
        String normalized = raw == null ? "" : raw.trim().toUpperCase();
        if (!VALID_PART_SOURCES.contains(normalized)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "partSource must be one of PROVIDER_INVENTORY, PROVIDER_SUPPLIER, EXTERNAL_SUPPLIER, CUSTOMER_SUPPLIED.");
        }
        return normalized;
    }

    private String normalizeWarrantyStatus(String raw, String source) {
        if (raw == null || raw.isBlank()) {
            return "CUSTOMER_SUPPLIED".equals(source) ? "NONE" : "UNVERIFIED";
        }
        String normalized = raw.trim().toUpperCase();
        if (!VALID_PARTS_WARRANTY_STATUS.contains(normalized)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "partsWarrantyStatus must be AVAILABLE, NONE, or UNVERIFIED.");
        }
        return normalized;
    }

    private String trimOrNull(String val) {
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private void publishPartsEvent(String eventType, BookingPartsRequestEntity req, Instant now) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("partsRequestId", req.getId().toString());
            data.put("bookingId", req.getBookingId().toString());
            data.put("providerId", req.getProviderId().toString());
            data.put("requestedByProfileId", req.getRequestedByProfileId());
            data.put("partName", req.getPartName());
            data.put("partSource", req.getPartSource());
            data.put("status", req.getStatus());

            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
            envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, eventType);
            envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
            envelope.put(DomainEventContracts.FIELD_PRODUCER, "booking-service");
            envelope.put(DomainEventContracts.FIELD_DATA, data);

            outboxRepository.save(BookingOutboxEventEntity.builder()
                    .id(UUID.randomUUID())
                    .aggregateType("BOOKING")
                    .aggregateId(req.getBookingId())
                    .eventType(eventType)
                    .routingKey(eventType)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to persist parts outbox event " + eventType, ex);
        }
    }

    private PartsRequestResponse toRequestResponse(BookingPartsRequestEntity e, boolean includeCostPrice) {
        return new PartsRequestResponse(
                e.getId(), e.getBookingId(), e.getProviderId(), e.getRequestedByProfileId(),
                e.getPartName(), e.getPartCode(), e.getQuantity(), e.getPartSource(),
                e.getSupplierName(), includeCostPrice ? e.getCostPrice() : null, e.getUnitPrice(),
                e.getStatus(), e.getCompatibilityNote(), e.getRefusalReason(), e.getEvidenceRef(),
                e.getApprovedByProfileId(), e.getApprovedAt(), e.getVersion(), e.getCreatedAt(), e.getUpdatedAt());
    }

    private PartsUsageResponse toUsageResponse(BookingPartsUsageEntity e) {
        return PartsUsageResponse.builder()
                .id(e.getId())
                .bookingId(e.getBookingId())
                .partsRequestId(e.getPartsRequestId())
                .orderLineId(e.getOrderLineId())
                .partName(e.getPartName())
                .partCode(e.getPartCode())
                .quantity(e.getQuantity())
                .partSource(e.getPartSource())
                .unitPrice(e.getUnitPrice())
                .partsWarrantyStatus(e.getPartsWarrantyStatus())
                .warrantyIssuer(e.getWarrantyIssuer())
                .warrantyDurationDays(e.getWarrantyDurationDays())
                .warrantyTerms(e.getWarrantyTerms())
                .evidenceRef(e.getEvidenceRef())
                .purchaseProofRef(e.getPurchaseProofRef())
                .recordedByProfileId(e.getRecordedByProfileId())
                .createdAt(e.getCreatedAt())
                .build();
    }
}
