package com.homecare.booking.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.WorkEvidenceResponse;
import com.homecare.booking.dto.BookingExecutionDtos.CustomerNoShowRequest;
import com.homecare.booking.dto.BookingExecutionDtos.ResumeFromPartsRequest;
import com.homecare.booking.dto.BookingExecutionDtos.SubmitCompletionRequest;
import com.homecare.booking.dto.BookingExecutionDtos.WaitingForPartsRequest;
import com.homecare.booking.entity.AssignmentAttemptEntity;
import com.homecare.booking.entity.AssignmentStatus;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.entity.WorkEvidenceEntity;
import com.homecare.booking.entity.WorkUpdateEntity;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.AssignmentAttemptRepository;
import com.homecare.booking.repository.BookingPartsRequestRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.QuotationRepository;
import com.homecare.booking.repository.WorkEvidenceRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.booking.security.BookingAccessPolicy;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.EtagSupport;

import lombok.RequiredArgsConstructor;

/**
 * Cohesive service for Field Execution (Feature 4):
 * - Lock-free work evidence upload (Guardrail #14)
 * - WAITING_FOR_PARTS pause / same-org resume (D-26, D-30)
 * - CUSTOMER_NO_SHOW 30-minute guard + evidence (D-26, D-30)
 * - Evidence-gated completion -> COMPLETED_PENDING_ACCEPTANCE (D-11.2)
 */
@Service
@RequiredArgsConstructor
public class BookingExecutionService {

    private static final Logger log = LoggerFactory.getLogger(BookingExecutionService.class);
    private static final long MAX_EVIDENCE_BYTES = 5L * 1024L * 1024L;
    private static final long CUSTOMER_NO_SHOW_MIN_WAIT_MINUTES = 30L;
    private static final Set<String> ALLOWED_EVIDENCE_TYPES = Set.of(
            "image/jpeg", "image/jpg", "image/png", "image/webp");
    private static final Set<String> EVIDENCE_UPLOAD_STATUSES = Set.of(
            BookingStatus.ASSIGNED.name(),
            BookingStatus.IN_PROGRESS.name(),
            BookingStatus.WAITING_FOR_PARTS.name(),
            BookingStatus.REVISION_REQUESTED.name(),
            BookingStatus.DISPUTED.name());

    private final BookingRepository bookingRepository;
    private final WorkEvidenceRepository workEvidenceRepository;
    private final WorkUpdateRepository workUpdateRepository;
    private final QuotationRepository quotationRepository;
    private final WorkEvidenceStoragePort workEvidenceStorage;
    private final BookingAccessPolicy accessPolicy;
    private final BookingLifecycleService lifecycleService;
    private final ObjectProvider<ProviderGrpcClientAdapter> providerGrpcClientProvider;
    private final ObjectProvider<BookingPartsRequestRepository> partsRequestRepositoryProvider;
    private final ObjectProvider<AssignmentAttemptRepository> attemptRepositoryProvider;
    private final PlatformTransactionManager transactionManager;

    // Never @Transactional: remote HTTP upload to Supabase Storage must NOT hold DB locks (Guardrail #14).
    public WorkEvidenceResponse uploadWorkEvidence(
            ActorContext actor,
            UUID bookingId,
            String originalFilename,
            String contentType,
            byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_EVIDENCE_BYTES) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Evidence file must be 1 byte..5 MB.");
        }
        String normalizedType = contentType == null ? "" : contentType.trim().toLowerCase();
        if (!ALLOWED_EVIDENCE_TYPES.contains(normalizedType)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported evidence image contentType.");
        }

        // 1. Short read-only validation outside write lock
        BookingEntity snapshot = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        assertCanUploadEvidence(actor, snapshot);
        if (!EVIDENCE_UPLOAD_STATUSES.contains(snapshot.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
        }

        // 2. Remote upload via media-service with ZERO DB lock held
        WorkEvidenceStoragePort.StoredObject uploaded = workEvidenceStorage.uploadForUser(
                bookingId,
                actor.userId(),
                MediaPurpose.PRIVATE_IMAGE.name(),
                originalFilename,
                normalizedType,
                bytes);
        WorkEvidenceStoragePort.StoredObject stored = uploaded != null
                ? uploaded
                : workEvidenceStorage.upload(bookingId, originalFilename, normalizedType, bytes);

        // 3. Persist metadata in short REQUIRES_NEW transaction
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        WorkEvidenceEntity saved = tx.execute(status -> {
            BookingEntity current = bookingRepository.findById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            if (!EVIDENCE_UPLOAD_STATUSES.contains(current.getStatus())) {
                log.warn("Booking {} moved to {} during upload; orphaned object {}/{}",
                        bookingId, current.getStatus(), stored.bucket(), stored.objectKey());
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE);
            }
            return workEvidenceRepository.saveAndFlush(WorkEvidenceEntity.builder()
                    .id(UUID.randomUUID())
                    .bookingId(bookingId)
                    .mediaId(stored.mediaId())
                    .uploaderProfileId(actor.userId())
                    .bucket(stored.bucket())
                    .objectKey(stored.objectKey())
                    .contentType(normalizedType)
                    .sizeBytes(bytes.length)
                    .status("UPLOADED")
                    .createdAt(Instant.now())
                    .build());
        });
        return new WorkEvidenceResponse(
                saved.getId(), saved.getBookingId(), saved.getContentType(), saved.getSizeBytes(), saved.getCreatedAt(), null);
    }

    @Transactional
    public BookingResponse markWaitingForParts(
            ActorContext actor,
            UUID bookingId,
            String ifMatch,
            WaitingForPartsRequest request) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
        EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
        if (!BookingStatus.IN_PROGRESS.name().equals(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Only IN_PROGRESS bookings can transition to WAITING_FOR_PARTS.");
        }
        Instant now = Instant.now();
        String previous = booking.getStatus();
        // D-30: Release technician allocation slot when entering WAITING_FOR_PARTS
        lifecycleService.releaseActiveAllocationIfPresent(booking, "WAITING_FOR_PARTS: " + request.reason().trim());
        booking.setStatus(BookingStatus.WAITING_FOR_PARTS.name());
        booking.setWaitingForPartsSince(now);
        booking.setWaitingForPartsReminderStage(0);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        lifecycleService.recordHistory(bookingId, previous, saved.getStatus(), actor.userId(),
                "WAITING_FOR_PARTS: " + request.reason().trim());
        lifecycleService.publishDomainEvent(DomainEventContracts.BOOKING_WAITING_FOR_PARTS, saved);
        return lifecycleService.toBookingResponse(saved);
    }

    // Never @Transactional: Provider gRPC calls must NOT hold Booking DB row locks.
    public BookingResponse resumeFromWaitingForParts(
            ActorContext actor,
            UUID bookingId,
            String ifMatch,
            ResumeFromPartsRequest request) {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        record ResumeSnapshot(
                UUID serviceId,
                String deviceType,
                Instant preferredStart,
                Instant preferredEnd,
                UUID providerId,
                UUID targetTechId,
                String targetProfileId,
                String targetName,
                boolean needsProviderCall,
                boolean needsFreshAllocation,
                UUID previousTechnicianId,
                UUID previousOperationId,
                boolean previousCommitted) {}

        ResumeSnapshot ctx = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertCanAppendWorkUpdate(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!BookingStatus.WAITING_FOR_PARTS.name().equals(booking.getStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                        "Only WAITING_FOR_PARTS bookings can be resumed.");
            }
            if (request != null && request.technicianId() != null) {
                accessPolicy.assertCanAssign(actor, booking);
            }
            boolean hasExplicitTech = request != null && request.technicianId() != null;
            boolean unallocatedExistingTech = !hasExplicitTech
                    && booking.getAssignedTechnicianId() != null
                    && (!"ALLOCATED".equalsIgnoreCase(booking.getAllocationStatus())
                            || booking.getActiveAllocationOperationId() == null);
            boolean needsProviderCall = hasExplicitTech || unallocatedExistingTech;
            assertNoPendingRecovery(booking);
            boolean needsFreshAllocation = !"ALLOCATED".equalsIgnoreCase(booking.getAllocationStatus())
                    || booking.getActiveAllocationOperationId() == null;
            UUID targetTechId = hasExplicitTech ? request.technicianId() : booking.getAssignedTechnicianId();
            String targetProfileId = hasExplicitTech
                    ? request.technicianProfileId()
                    : booking.getAssignedTechnicianProfileId();
            String targetName = hasExplicitTech ? request.technicianName() : booking.getAssignedTechnicianName();
            boolean previousCommitted = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(booking.getAssignmentStatus());
            return new ResumeSnapshot(
                    booking.getServiceId(),
                    booking.getDeviceType(),
                    booking.getPreferredStart(),
                    booking.getPreferredEnd(),
                    booking.getProviderId(),
                    targetTechId,
                    targetProfileId,
                    targetName,
                    needsProviderCall,
                    needsFreshAllocation,
                    booking.getAssignedTechnicianId(),
                    booking.getActiveAllocationOperationId(),
                    previousCommitted);
        });

        UUID opId = ctx.needsProviderCall() ? UUID.randomUUID() : null;
        AllocateTechnicianResponse resp = ctx.needsProviderCall()
                ? executeSameOrgAllocationCall(
                        opId,
                        bookingId,
                        ctx.serviceId(),
                        ctx.deviceType(),
                        ctx.preferredStart(),
                        ctx.preferredEnd(),
                        ctx.providerId(),
                        ctx.targetTechId(),
                        ctx.needsFreshAllocation(),
                        "RESUMED_FROM_WAITING_FOR_PARTS",
                        true)
                : null;

        try {
            return tx.execute(status -> {
                BookingEntity booking = bookingRepository.lockById(bookingId)
                        .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
                accessPolicy.assertCanAppendWorkUpdate(actor, booking);
                EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
                if (!BookingStatus.WAITING_FOR_PARTS.name().equals(booking.getStatus())) {
                    throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                            "Only WAITING_FOR_PARTS bookings can be resumed.");
                }
                Instant now = Instant.now();
                String previous = booking.getStatus();
                String oldTechnicianProfileId = booking.getAssignedTechnicianProfileId();
                boolean reassignedDifferentTech = request != null
                        && request.technicianId() != null
                        && !request.technicianId().equals(booking.getAssignedTechnicianId());
                if (ctx.needsProviderCall()) {
                    applySameOrgAllocationResponse(
                            booking,
                            resp,
                            opId,
                            ctx.targetProfileId(),
                            ctx.targetName(),
                            true,
                            now);
                }
                booking.setStatus(BookingStatus.IN_PROGRESS.name());
                booking.setWaitingForPartsSince(null);
                booking.setWaitingForPartsReminderStage(0);
                BookingLifecycleService.clearPendingReschedule(booking);
                booking.setUpdatedAt(now);
                BookingEntity saved = bookingRepository.saveAndFlush(booking);
                String note = request != null && request.note() != null && !request.note().isBlank()
                        ? request.note().trim()
                        : "Resumed from WAITING_FOR_PARTS";
                lifecycleService.recordHistory(bookingId, previous, saved.getStatus(), actor.userId(), note);
                if (reassignedDifferentTech
                        || !Objects.equals(oldTechnicianProfileId, saved.getAssignedTechnicianProfileId())) {
                    lifecycleService.publishBookingReassignedEvent(saved, oldTechnicianProfileId, note, now);
                }
                return lifecycleService.toBookingResponse(saved);
            });
        } catch (RuntimeException ex) {
            if (resp != null && resp.getAllocated() && opId != null) {
                compensateSameOrgAllocationFailure(
                        tx,
                        bookingId,
                        opId,
                        ctx.providerId(),
                        ctx.serviceId(),
                        ctx.deviceType(),
                        ctx.preferredStart(),
                        ctx.preferredEnd(),
                        ctx.needsFreshAllocation(),
                        ctx.targetTechId(),
                        ctx.previousTechnicianId(),
                        ctx.previousOperationId(),
                        ctx.previousCommitted(), null);
            }
            throw ex;
        }
    }

    // Never @Transactional: Provider gRPC calls must NOT hold Booking DB row locks.
    public BookingResponse reassignSameOrgTechnician(
            ActorContext actor,
            UUID bookingId,
            String ifMatch,
            ResumeFromPartsRequest request) {
        if (request == null || request.technicianId() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "technicianId is required.");
        }
        String reason = request.note() != null && !request.note().isBlank()
                ? request.note().trim()
                : "Same-org technician reassigned";

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        UUID opId = UUID.randomUUID();
        UUID token = UUID.randomUUID();
        AssignmentAttemptRepository attempts = attemptRepositoryProvider.getObject();
        record ReassignSnapshot(AssignmentAttemptEntity attempt, Long version, String previousAllocation,
                                boolean needsFreshAllocation, boolean forceCommit, boolean previousCommitted) {}

        ReassignSnapshot ctx = tx.execute(status -> {
            BookingEntity booking = bookingRepository.lockById(bookingId)
                    .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
            accessPolicy.assertCanAssign(actor, booking);
            EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
            if (!Set.of(
                    BookingStatus.WAITING_FOR_PARTS.name(),
                    BookingStatus.REVISION_REQUESTED.name(),
                    BookingStatus.IN_PROGRESS.name()).contains(booking.getStatus())) {
                throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                        "Same-org technician reassignment is only allowed in WAITING_FOR_PARTS, REVISION_REQUESTED, or IN_PROGRESS.");
            }
            assertNoPendingRecovery(booking);
            boolean needsFreshAllocation = !"ALLOCATED".equalsIgnoreCase(booking.getAllocationStatus())
                    || booking.getActiveAllocationOperationId() == null;
            if (booking.getProviderId() == null || providerGrpcClientProvider.getIfAvailable() == null) {
                throw new DomainException(BookingErrorCode.REASSIGNMENT_UNAVAILABLE);
            }
            Instant now = Instant.now();
            Instant start = booking.getPreferredStart() != null ? booking.getPreferredStart() : now;
            Instant end = booking.getPreferredEnd() != null ? booking.getPreferredEnd() : start.plus(Duration.ofHours(2));
            String previousAllocation = booking.getAllocationStatus();
            booking.setAllocationStatus("RECONCILIATION_PENDING");
            booking.setUpdatedAt(now);
            bookingRepository.saveAndFlush(booking);
            var attempt = attempts.saveAndFlush(AssignmentAttemptEntity.builder()
                    .operationId(opId).bookingId(bookingId).claimToken(token)
                    .serviceId(booking.getServiceId()).deviceType(booking.getDeviceType())
                    .preferredStart(start).preferredEnd(end).providerId(booking.getProviderId())
                    .strictProviderMatch(true).technicianId(request.technicianId())
                    .previousTechnicianId(booking.getAssignedTechnicianId())
                    .previousOperationId(booking.getActiveAllocationOperationId())
                    .attemptType("REASSIGN").reason(reason).status("RECONCILIATION_PENDING")
                    .leaseUntil(now.plusSeconds(15)).createdAt(now).updatedAt(now).build());
            return new ReassignSnapshot(attempt, booking.getVersion(), previousAllocation, needsFreshAllocation,
                    BookingStatus.IN_PROGRESS.name().equals(booking.getStatus()),
                    AssignmentStatus.COMMITTED.name().equalsIgnoreCase(booking.getAssignmentStatus()));
        });

        var attempt = ctx.attempt();
        AllocateTechnicianResponse resp;
        try {
            resp = executeSameOrgAllocationCall(opId, bookingId, attempt.getServiceId(), attempt.getDeviceType(),
                    attempt.getPreferredStart(), attempt.getPreferredEnd(), attempt.getProviderId(),
                    request.technicianId(), ctx.needsFreshAllocation(), reason, ctx.forceCommit());
        } catch (DomainException ex) {
            // Only a definitive rejection can release the claim. Lost replies need snapshot recovery.
            if (CommonErrorCode.CONFLICT.name().equals(ex.errorCode())) {
                tx.executeWithoutResult(status -> bookingRepository.lockById(bookingId).ifPresent(booking -> {
                    if ("RECONCILIATION_PENDING".equals(booking.getAllocationStatus())
                            && attempts.transitionWithFence(opId, token, "RECONCILIATION_PENDING",
                                    "FAILED", ex.errorCode(), Instant.now()) == 1) {
                        booking.setAllocationStatus(ctx.previousAllocation());
                        bookingRepository.save(booking);
                    }
                }));
            }
            throw ex;
        }

        try {
            return tx.execute(status -> {
                BookingEntity booking = bookingRepository.lockById(bookingId)
                        .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
                accessPolicy.assertCanAssign(actor, booking);
                EtagSupport.verifyIfMatch(EtagSupport.format(ctx.version()), booking.getVersion());
                if (!Set.of(
                        BookingStatus.WAITING_FOR_PARTS.name(),
                        BookingStatus.REVISION_REQUESTED.name(),
                        BookingStatus.IN_PROGRESS.name()).contains(booking.getStatus())) {
                    throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                            "Same-org technician reassignment is only allowed in WAITING_FOR_PARTS, REVISION_REQUESTED, or IN_PROGRESS.");
                }
                Instant now = Instant.now();
                if (!"RECONCILIATION_PENDING".equals(booking.getAllocationStatus())
                        || attempts.transitionWithFence(opId, token, "RECONCILIATION_PENDING",
                                "ALLOCATED", null, now) != 1) {
                    throw new DomainException(CommonErrorCode.CONFLICT);
                }
                String previous = booking.getStatus();
                String oldTechnicianProfileId = booking.getAssignedTechnicianProfileId();
                applySameOrgAllocationResponse(
                        booking,
                        resp,
                        opId,
                        request.technicianProfileId(),
                        request.technicianName(),
                        ctx.forceCommit(),
                        now);
                booking.setUpdatedAt(now);
                BookingEntity saved = bookingRepository.saveAndFlush(booking);
                lifecycleService.recordHistory(bookingId, previous, saved.getStatus(), actor.userId(), reason);
                lifecycleService.publishBookingReassignedEvent(saved, oldTechnicianProfileId, reason, now);
                return lifecycleService.toBookingResponse(saved);
            });
        } catch (RuntimeException ex) {
            // Fence late replies against a worker that already reclaimed the operation.
            boolean rollback = Boolean.TRUE.equals(tx.execute(status -> {
                var booking = bookingRepository.lockById(bookingId).orElseThrow();
                Instant now = Instant.now();
                if (ctx.needsFreshAllocation() || attempt.getPreviousTechnicianId() == null) {
                    if (attempts.transitionWithFence(opId, token, "RECONCILIATION_PENDING",
                            "COMPENSATION_PENDING", "TX2_CONFLICT", now) == 1
                            && "RECONCILIATION_PENDING".equals(booking.getAllocationStatus())) {
                        booking.setAllocationStatus("COMPENSATION_PENDING");
                        bookingRepository.save(booking);
                    }
                    return false;
                }
                return attempts.transitionKeepingLease(opId, token, "RECONCILIATION_PENDING",
                        "RECONCILIATION_PENDING", now.plusSeconds(15), "TX2_CONFLICT", now) == 1;
            }));
            if (rollback) {
                compensateSameOrgAllocationFailure(tx, bookingId, opId, attempt.getProviderId(),
                        attempt.getServiceId(), attempt.getDeviceType(), attempt.getPreferredStart(),
                        attempt.getPreferredEnd(), false, request.technicianId(),
                        attempt.getPreviousTechnicianId(), attempt.getPreviousOperationId(), ctx.previousCommitted(), token);
                // If rollback failed, let recovery inspect Provider immediately.
                tx.executeWithoutResult(status -> attempts.transitionWithFence(opId, token,
                        "RECONCILIATION_PENDING", "RECONCILIATION_PENDING", "TX2_CONFLICT", Instant.now()));
            }
            throw ex;
        }
    }

    private void assertNoPendingRecovery(BookingEntity booking) {
        if ("RECONCILIATION_PENDING".equals(booking.getAllocationStatus())
                || "COMPENSATION_PENDING".equals(booking.getAllocationStatus())
                || "MANUAL_INTERVENTION".equals(booking.getAllocationStatus())) {
            throw new DomainException(BookingErrorCode.REASSIGNMENT_UNAVAILABLE);
        }
    }

    private AllocateTechnicianResponse executeSameOrgAllocationCall(
            UUID opId,
            UUID bookingId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            UUID providerId,
            UUID targetTechnicianId,
            boolean needsFreshAllocation,
            String reason,
            boolean forceCommit) {
        ProviderGrpcClientAdapter grpcClient = providerGrpcClientProvider.getIfAvailable();
        if (grpcClient == null || providerId == null || targetTechnicianId == null) {
            throw new DomainException(
                    BookingErrorCode.REASSIGNMENT_UNAVAILABLE,
                    "Provider allocation client, providerId, or target technician is unavailable.");
        }
        AllocateTechnicianResponse resp;
        if (needsFreshAllocation) {
            Instant start = preferredStart != null ? preferredStart : Instant.now();
            Instant end = preferredEnd != null ? preferredEnd : start.plus(Duration.ofHours(2));
            resp = forceCommit
                    ? grpcClient.assignTechnician(
                            opId,
                            bookingId,
                            serviceId,
                            deviceType,
                            start,
                            end,
                            providerId,
                            targetTechnicianId,
                            true)
                    : grpcClient.assignTechnician(
                            opId,
                            bookingId,
                            serviceId,
                            deviceType,
                            start,
                            end,
                            providerId,
                            targetTechnicianId);
        } else {
            resp = forceCommit
                    ? grpcClient.reassignTechnician(
                            opId,
                            bookingId,
                            targetTechnicianId,
                            providerId,
                            reason,
                            serviceId,
                            deviceType,
                            true)
                    : grpcClient.reassignTechnician(
                            opId,
                            bookingId,
                            targetTechnicianId,
                            providerId,
                            reason,
                            serviceId,
                            deviceType);
        }
        if (resp == null) {
            throw new DomainException(
                    BookingErrorCode.REASSIGNMENT_UNAVAILABLE,
                    "Provider service did not return an allocation response.");
        }
        if (!resp.getAllocated()) {
            throw new DomainException(
                    CommonErrorCode.CONFLICT,
                    BookingLifecycleService.mapAllocationFailureReason(
                            resp.getFailureReason(),
                            "Technician does not belong to this organization or is unavailable."));
        }
        return resp;
    }

    private void applySameOrgAllocationResponse(
            BookingEntity booking,
            AllocateTechnicianResponse resp,
            UUID opId,
            String fallbackProfileId,
            String fallbackName,
            boolean forceCommit,
            Instant now) {
        if (resp == null || !resp.getAllocated() || resp.getTechnicianId().isBlank()) {
            throw new DomainException(
                    BookingErrorCode.REASSIGNMENT_UNAVAILABLE,
                    "Provider allocation response is missing or did not allocate a technician.");
        }
        booking.setAssignedTechnicianId(UUID.fromString(resp.getTechnicianId()));
        if (!resp.getTechnicianProfileId().isBlank()) {
            booking.setAssignedTechnicianProfileId(resp.getTechnicianProfileId());
        } else if (fallbackProfileId != null && !fallbackProfileId.isBlank()) {
            booking.setAssignedTechnicianProfileId(fallbackProfileId.trim());
        }
        if (!resp.getTechnicianName().isBlank()) {
            booking.setAssignedTechnicianName(resp.getTechnicianName());
        } else if (fallbackName != null && !fallbackName.isBlank()) {
            booking.setAssignedTechnicianName(fallbackName.trim());
        }
        if (opId != null) {
            booking.setActiveAllocationOperationId(opId);
        }
        booking.setAllocationStatus("ALLOCATED");
        String nextAssignmentStatus = !resp.getAssignmentStatus().isBlank()
                ? resp.getAssignmentStatus()
                : (forceCommit ? AssignmentStatus.COMMITTED.name() : AssignmentStatus.OFFERED.name());
        booking.setAssignmentStatus(nextAssignmentStatus);
        if (resp.getAssignmentGeneration() > 0) {
            booking.setAssignmentGeneration(resp.getAssignmentGeneration());
        }
        boolean committed = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(nextAssignmentStatus);
        booking.setOfferExpiresAt(committed ? null : parseOptionalInstant(resp.getOfferExpiresAtIso(), booking.getOfferExpiresAt()));
        booking.setAssignmentCommittedAt(committed ? now : null);
    }

    private void compensateSameOrgAllocationFailure(
            TransactionTemplate tx,
            UUID bookingId,
            UUID opId,
            UUID providerId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            boolean needsFreshAllocation,
            UUID targetTechnicianId,
            UUID previousTechnicianId,
            UUID previousOperationId,
            boolean previousCommitted,
            UUID claimToken) {
        BookingEntity latest = bookingRepository.findById(bookingId).orElse(null);
        if (needsFreshAllocation
                || latest == null
                || BookingStatus.CANCELLED.name().equals(latest.getStatus())
                || "UNALLOCATED".equalsIgnoreCase(latest.getAllocationStatus())
                || previousTechnicianId == null) {
            boolean released = safeReleaseOrphanAllocation(bookingId, opId, "SAME_ORG_REASSIGN_CONFLICT");
            if (!released && latest != null && !BookingStatus.CANCELLED.name().equals(latest.getStatus())) {
                enqueueSameOrgRecoveryAttempt(
                        tx, bookingId, opId, providerId, serviceId, deviceType,
                        preferredStart, preferredEnd, "ALLOCATE", targetTechnicianId,
                        previousTechnicianId, previousOperationId, "COMPENSATION_PENDING",
                        "SAME_ORG_REASSIGN_CONFLICT");
            }
            return;
        }
        if (!previousTechnicianId.equals(latest.getAssignedTechnicianId())
                || !Objects.equals(previousOperationId, latest.getActiveAllocationOperationId())) {
            return;
        }
        ProviderGrpcClientAdapter grpcClient = providerGrpcClientProvider.getIfAvailable();
        if (grpcClient == null || providerId == null) {
            enqueueSameOrgRecoveryAttempt(
                    tx, bookingId, opId, providerId, serviceId, deviceType,
                    preferredStart, preferredEnd, "REASSIGN", targetTechnicianId,
                    previousTechnicianId, previousOperationId, "RECONCILIATION_PENDING",
                    "SAME_ORG_REASSIGN_CONFLICT_NO_CLIENT");
            return;
        }
        UUID rollbackOpId = UUID.randomUUID();
        try {
            AllocateTechnicianResponse rollbackResp = grpcClient.reassignTechnician(
                    rollbackOpId,
                    bookingId,
                    previousTechnicianId,
                    providerId,
                    "SAME_ORG_REASSIGN_CONFLICT_ROLLBACK",
                    serviceId,
                    deviceType,
                    previousCommitted);
            if (rollbackResp != null && rollbackResp.getAllocated()) {
                tx.executeWithoutResult(status -> bookingRepository.lockById(bookingId).ifPresent(b -> {
                    if (previousTechnicianId.equals(b.getAssignedTechnicianId())
                            && Objects.equals(previousOperationId, b.getActiveAllocationOperationId())
                            && rollbackResp.getAssignmentGeneration() >= b.getAssignmentGeneration()
                            && (claimToken == null ? "ALLOCATED" : "RECONCILIATION_PENDING").equals(b.getAllocationStatus())) {
                        Instant syncNow = Instant.now();
                        if (claimToken != null && attemptRepositoryProvider.getObject().transitionWithFence(
                                opId, claimToken, "RECONCILIATION_PENDING", "FAILED", "ROLLED_BACK", syncNow) != 1) {
                            return;
                        }
                        b.setAllocationStatus("ALLOCATED");
                        b.setActiveAllocationOperationId(rollbackOpId);
                        if (!rollbackResp.getAssignmentStatus().isBlank()) {
                            b.setAssignmentStatus(rollbackResp.getAssignmentStatus());
                        }
                        if (rollbackResp.getAssignmentGeneration() > 0) {
                            b.setAssignmentGeneration(rollbackResp.getAssignmentGeneration());
                        }
                        boolean committed = AssignmentStatus.COMMITTED.name().equalsIgnoreCase(b.getAssignmentStatus());
                        b.setOfferExpiresAt(committed
                                ? null
                                : parseOptionalInstant(rollbackResp.getOfferExpiresAtIso(), b.getOfferExpiresAt()));
                        if (committed && b.getAssignmentCommittedAt() == null) {
                            b.setAssignmentCommittedAt(syncNow);
                        }
                        b.setUpdatedAt(syncNow);
                        bookingRepository.saveAndFlush(b);
                    }
                }));
                return;
            }
        } catch (Exception rollbackEx) {
            log.warn("Rollback reassignment to previous technician {} failed for booking {}: {}",
                    previousTechnicianId, bookingId, rollbackEx.getMessage());
        }
        // Rollback failed: never release Provider while leaving Booking ALLOCATED; defer to durable reconciliation.
        enqueueSameOrgRecoveryAttempt(
                tx, bookingId, opId, providerId, serviceId, deviceType,
                preferredStart, preferredEnd, "REASSIGN", targetTechnicianId,
                previousTechnicianId, previousOperationId, "RECONCILIATION_PENDING",
                "SAME_ORG_REASSIGN_ROLLBACK_FAILED");
    }

    private void enqueueSameOrgRecoveryAttempt(
            TransactionTemplate tx,
            UUID bookingId,
            UUID opId,
            UUID providerId,
            UUID serviceId,
            String deviceType,
            Instant preferredStart,
            Instant preferredEnd,
            String attemptType,
            UUID targetTechnicianId,
            UUID previousTechnicianId,
            UUID previousOperationId,
            String targetStatus,
            String reason) {
        AssignmentAttemptRepository attempts = attemptRepositoryProvider != null
                ? attemptRepositoryProvider.getIfAvailable()
                : null;
        tx.executeWithoutResult(status -> {
            Instant now = Instant.now();
            bookingRepository.lockById(bookingId).ifPresent(b -> {
                if (!BookingStatus.CANCELLED.name().equals(b.getStatus())
                        && Objects.equals(previousOperationId, b.getActiveAllocationOperationId())) {
                    b.setAllocationStatus(targetStatus);
                    b.setUpdatedAt(now);
                    bookingRepository.saveAndFlush(b);
                }
            });
            if (attempts != null && opId != null && !attempts.existsById(opId)) {
                attempts.saveAndFlush(AssignmentAttemptEntity.builder()
                        .operationId(opId)
                        .bookingId(bookingId)
                        .serviceId(serviceId)
                        .deviceType(deviceType)
                        .preferredStart(preferredStart)
                        .preferredEnd(preferredEnd)
                        .providerId(providerId)
                        .strictProviderMatch(providerId != null)
                        .technicianId(targetTechnicianId)
                        .attemptType(attemptType)
                        .previousTechnicianId(previousTechnicianId)
                        .previousOperationId(previousOperationId)
                        .reason(reason)
                        .status(targetStatus)
                        .claimToken(UUID.randomUUID())
                        .leaseUntil(now) // No RPC owner remains. nextAttemptAt controls the retry.
                        .nextAttemptAt(now.plusSeconds(2))
                        .retryCount(0)
                        .createdAt(now)
                        .updatedAt(now)
                        .build());
            }
        });
    }

    private boolean safeReleaseOrphanAllocation(UUID bookingId, UUID opId, String reason) {
        ProviderGrpcClientAdapter grpcClient = providerGrpcClientProvider.getIfAvailable();
        if (grpcClient == null) {
            return false;
        }
        try {
            var rel = grpcClient.releaseBooking(bookingId, opId, reason);
            return rel != null && rel.getReleased();
        } catch (Exception ex) {
            log.warn("Failed releasing orphan same-org allocation booking={} op={}: {}",
                    bookingId, opId, ex.getMessage());
            return false;
        }
    }

    private static Instant parseOptionalInstant(String iso, Instant fallback) {
        if (iso == null || iso.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(iso.trim());
        } catch (Exception ignored) {
            return fallback;
        }
    }

    @Transactional
    public BookingResponse reportCustomerNoShow(
            ActorContext actor,
            UUID bookingId,
            String ifMatch,
            CustomerNoShowRequest request) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
        EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
        if (!BookingStatus.ASSIGNED.name().equals(booking.getStatus())
                && !BookingStatus.IN_PROGRESS.name().equals(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Customer No-Show can only be reported in ASSIGNED or IN_PROGRESS after arrival.");
        }
        Instant now = Instant.now();
        if (booking.getArrivedAt() == null
                || Duration.between(booking.getArrivedAt(), now).toMinutes() < CUSTOMER_NO_SHOW_MIN_WAIT_MINUTES) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Technician must have arrived and waited at least 30 minutes before reporting CUSTOMER_NO_SHOW (D-26).");
        }
        List<WorkEvidenceEntity> noShowEvidence = request.evidenceId() == null
                ? List.of()
                : lifecycleService.resolveAndReserveEvidence(
                        booking, actor.userId(), MediaPurpose.PRIVATE_IMAGE.name(),
                        "BOOKING_NO_SHOW", bookingId, List.of(request.evidenceId()), false, now);
        if (noShowEvidence.isEmpty()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Valid site arrival photo evidence is required for CUSTOMER_NO_SHOW (D-26).");
        }
        WorkEvidenceEntity evidence = noShowEvidence.getFirst();
        evidence.setStatus("ATTACHED");
        workEvidenceRepository.save(evidence);

        String previous = booking.getStatus();
        lifecycleService.releaseActiveAllocationIfPresent(booking, "CUSTOMER_NO_SHOW");
        booking.setStatus(BookingStatus.CUSTOMER_NO_SHOW.name());
        booking.setQuotedPrice(0L);
        booking.setCustomerNoShowEvidenceId(evidence.getId());
        BookingLifecycleService.clearPendingReschedule(booking);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);
        lifecycleService.recordHistory(bookingId, previous, saved.getStatus(), actor.userId(),
                "[CUSTOMER_NO_SHOW_STRIKE] " + request.callLogNote().trim());
        lifecycleService.publishDomainEvent(DomainEventContracts.BOOKING_CUSTOMER_NO_SHOW, saved);
        return lifecycleService.toBookingResponse(saved);
    }

    @Transactional
    public BookingResponse submitCompletionForAcceptance(
            ActorContext actor,
            UUID bookingId,
            String ifMatch,
            SubmitCompletionRequest request) {
        BookingEntity booking = bookingRepository.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
        EtagSupport.verifyIfMatch(ifMatch, booking.getVersion());
        if (BookingPurpose.DIAGNOSTIC.name().equals(booking.getPurpose())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Hoàn tất lịch khảo sát bằng cách lưu kết quả khảo sát.");
        }
        if (!BookingStatus.IN_PROGRESS.name().equals(booking.getStatus())) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Only IN_PROGRESS bookings can be submitted for acceptance.");
        }
        if (request == null || request.workSummary() == null || request.workSummary().isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "A non-blank workSummary is required to complete a booking (D-11.2).");
        }

        if (BookingPurpose.INSTALLATION.name().equals(booking.getPurpose()) && !booking.isProductReady()) {
            throw new DomainException(BookingErrorCode.BOOKING_INVALID_STATE,
                    "Installation cannot complete before product delivery.");
        }
        if (workUpdateRepository.existsByBookingIdAndExtraCostStatus(bookingId, "PENDING_APPROVAL")) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Cannot submit completion while an extra-cost work update is awaiting customer approval.");
        }

        // Block completion if any REVISED quotation is still SENT (FR-009 / D-11.2)
        boolean hasPendingRevised = quotationRepository
                .findByBookingIdAndQuoteKindOrderByVersionDesc(bookingId, QuotationService.QUOTE_KIND_REVISED)
                .stream()
                .anyMatch(q -> "SENT".equals(q.getStatus()));
        if (hasPendingRevised) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Cannot submit completion while a REVISED quotation is awaiting customer approval.");
        }

        // BR-EVID-01: Block completion while approved/pending parts requests remain unrecorded
        BookingPartsRequestRepository partsReqRepo = partsRequestRepositoryProvider != null
                ? partsRequestRepositoryProvider.getIfAvailable()
                : null;
        if (partsReqRepo != null && partsReqRepo.existsByBookingIdAndStatusIn(
                bookingId, List.of("PENDING_PROVIDER_APPROVAL", "PROVIDER_APPROVED"))) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Cannot submit completion while approved or pending parts requests lack a Parts Usage Record (BR-EVID-01).");
        }

        Instant now = Instant.now();
        // D-11.2: Require >= 1 valid photo evidence belonging to this booking
        List<UUID> requestedIds = request.evidenceIds() != null ? request.evidenceIds() : List.of();
        List<WorkEvidenceEntity> validEvidence;
        if (requestedIds.isEmpty()) {
            validEvidence = workEvidenceRepository.findByBookingId(bookingId);
        } else {
            validEvidence = lifecycleService.resolveAndReserveEvidence(
                    booking, actor.userId(), MediaPurpose.PRIVATE_IMAGE.name(),
                    "BOOKING_COMPLETION", bookingId, requestedIds, false, now);
        }
        if (validEvidence.isEmpty()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "At least 1 valid completion photo evidence is required before entering COMPLETED_PENDING_ACCEPTANCE (D-11.2).");
        }

        String previous = booking.getStatus();
        WorkUpdateEntity completionUpdate = workUpdateRepository.saveAndFlush(WorkUpdateEntity.builder()
                .id(UUID.randomUUID())
                .bookingId(bookingId)
                .technicianProfileId(actor.userId())
                .kind("COMPLETED")
                .note(request.workSummary().trim())
                .extraCostStatus("NONE")
                .createdAt(now)
                .build());
        if (requestedIds.isEmpty()) {
            lifecycleService.reserveEvidenceList(
                    booking, actor.userId(), MediaPurpose.PRIVATE_IMAGE.name(),
                    "WORK_UPDATE", completionUpdate.getId(), validEvidence, now);
        }
        for (WorkEvidenceEntity ev : validEvidence) {
            if (ev.getWorkUpdateId() == null) {
                ev.setWorkUpdateId(completionUpdate.getId());
            }
            ev.setStatus("ATTACHED");
            workEvidenceRepository.save(ev);
        }

        lifecycleService.releaseActiveAllocationIfPresent(booking, "COMPLETED", false);
        booking.setStatus(BookingStatus.COMPLETED_PENDING_ACCEPTANCE.name());
        booking.setCompletionSubmittedAt(now);
        booking.setCompletionSummary(request.workSummary().trim());
        booking.setCompletionNotifiedAt(null);
        booking.setNotificationFailed(false);
        booking.setAutoAcceptAt(null);
        booking.setAcceptanceReminderSentAt(null);
        BookingLifecycleService.clearPendingReschedule(booking);
        booking.setUpdatedAt(now);
        BookingEntity saved = bookingRepository.saveAndFlush(booking);

        lifecycleService.recordHistory(bookingId, previous, saved.getStatus(), actor.userId(),
                "Submitted completion for customer acceptance");
        lifecycleService.publishDomainEvent(DomainEventContracts.BOOKING_COMPLETION_PENDING_ACCEPTANCE, saved);
        return lifecycleService.toBookingResponse(saved);
    }

    private void assertCanUploadEvidence(ActorContext actor, BookingEntity booking) {
        if (BookingStatus.DISPUTED.name().equals(booking.getStatus())
                && booking.getRequesterProfileId().equals(actor.userId())) {
            return;
        }
        accessPolicy.assertCanAppendWorkUpdate(actor, booking);
    }
}
