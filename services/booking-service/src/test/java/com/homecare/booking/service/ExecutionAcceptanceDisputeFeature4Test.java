package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.springframework.transaction.PlatformTransactionManager;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.ObjectMapper;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.CreateWorkUpdateRequest;
import com.homecare.booking.dto.BookingExecutionDtos.AcceptBookingRequest;
import com.homecare.booking.dto.BookingExecutionDtos.CustomerNoShowRequest;
import com.homecare.booking.dto.BookingExecutionDtos.RequestRevisionRequest;
import com.homecare.booking.dto.BookingExecutionDtos.ResumeFromPartsRequest;
import com.homecare.booking.dto.BookingExecutionDtos.StartReworkRequest;
import com.homecare.booking.dto.BookingExecutionDtos.SubmitCompletionRequest;
import com.homecare.booking.dto.BookingExecutionDtos.WaitingForPartsRequest;
import com.homecare.booking.dto.DisputeDtos.OpenDisputeRequest;
import com.homecare.booking.dto.DisputeDtos.ProviderDisputeResponseRequest;
import com.homecare.booking.dto.DisputeDtos.ResolveDisputeRequest;
import com.homecare.booking.entity.AssignmentStatus;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.entity.DisputeStatus;
import com.homecare.booking.repository.BookingOutboxEventRepository;
import com.homecare.booking.repository.BookingPartsUsageRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.DisputeRepository;
import com.homecare.booking.repository.WorkEvidenceRepository;
import com.homecare.booking.repository.WorkUpdateRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.EtagSupport;
import com.homecare.booking.dto.BookingDtos;
import com.homecare.provider.v1.AllocateTechnicianResponse;

@SpringBootTest
@ActiveProfiles("test")
class ExecutionAcceptanceDisputeFeature4Test {
    @Autowired PlatformTransactionManager transactionManager;

    @Autowired BookingLifecycleService lifecycleService;
    @Autowired BookingExecutionService executionService;
    @Autowired BookingAcceptanceService acceptanceService;
    @Autowired BookingAcceptanceTimerWorker acceptanceTimerWorker;
    @Autowired DisputeService disputeService;
    @Autowired DisputeSlaWorker disputeSlaWorker;
    @Autowired BookingRepository bookingRepository;
    @Autowired BookingOutboxEventRepository outboxRepository;
    @Autowired QuotationService quotationService;
    @Autowired DisputeRepository disputeRepository;
    @Autowired WorkEvidenceRepository workEvidenceRepository;
    @Autowired ObjectMapper objectMapper;

    @MockitoBean HouseholdVerificationClient householdClient;
    @MockitoBean ProviderGrpcClientAdapter providerGrpcClient;
    @MockitoBean WorkEvidenceStoragePort storagePort;

    private ActorContext customerActor(String userId) {
        return new ActorContext(userId, AccessMode.PERSONAL, null, Set.of("CUSTOMER"), Set.of(), Set.of(), Set.of());
    }

    private ActorContext techActor(String userId) {
        return new ActorContext(userId, AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
    }

    private ActorContext orgActor(String userId, UUID orgId) {
        return new ActorContext(userId, AccessMode.ORGANIZATION, orgId, Set.of("CUSTOMER"),
                Set.of(), Set.of("ORG_OWNER"), Set.of(RbacConstants.PERM_BOOKING_DISPATCH, RbacConstants.PERM_BOOKING_READ));
    }

    private ActorContext adminActor(String userId) {
        return new ActorContext(userId, AccessMode.PERSONAL, null, Set.of(RbacConstants.ROLE_ADMIN), Set.of(), Set.of(), Set.of());
    }

    private BookingEntity seedBooking(String customer, UUID providerId, String techProfileId, String status) {
        Instant now = Instant.now();
        return bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(UUID.randomUUID())
                .requesterProfileId(customer)
                .requesterName("Khách F4")
                .serviceId(UUID.randomUUID())
                .serviceName("Sửa máy lạnh")
                .providerId(providerId)
                .assignedTechnicianId(UUID.randomUUID())
                .assignedTechnicianProfileId(techProfileId)
                .assignedTechnicianName("Thợ A")
                .preferredStart(now.minus(1, ChronoUnit.HOURS))
                .preferredEnd(now.plus(1, ChronoUnit.HOURS))
                .address("100 Lê Lợi, Q1")
                .status(status)
                .allocationStatus("ALLOCATED")
                .quotedPrice(400_000L)
                .createdAt(now)
                .updatedAt(now)
                .build());
    }

    @Test
    void enforcesEvidenceGateNotificationProofTimersRevisionsAndDisputes() {
        when(storagePort.upload(any(), anyString(), anyString(), any()))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("evidence", "f4/proof.jpg"));
        when(storagePort.createSignedUrl(anyString(), anyString(), any(Integer.class)))
                .thenReturn("https://signed.example/f4/proof.jpg");

        String customer = "cust-f4-" + UUID.randomUUID();
        String tech = "tech-f4-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        BookingEntity booking = seedBooking(customer, providerId, tech, BookingStatus.IN_PROGRESS.name());

        // FR-005 / SC-001: Completion without evidence is rejected
        assertThatThrownBy(() -> executionService.submitCompletionForAcceptance(
                techActor(tech), booking.getId(), EtagSupport.format(booking.getVersion()),
                new SubmitCompletionRequest("Đã thay tụ", List.of())))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("photo evidence");

        // FR-004 / SC-005: Lock-free evidence upload succeeds
        var uploaded = executionService.uploadWorkEvidence(
                techActor(tech), booking.getId(), "proof.jpg", "image/jpeg", new byte[]{1, 2, 3});
        assertThat(uploaded.id()).isNotNull();

        // FR-003: WAITING_FOR_PARTS pauses, releases slot, and resumes
        var waiting = executionService.markWaitingForParts(
                techActor(tech), booking.getId(), EtagSupport.format(booking.getVersion()),
                new WaitingForPartsRequest("Chờ bo mạch"));
        assertThat(waiting.status()).isEqualTo(BookingStatus.WAITING_FOR_PARTS.name());
        UUID resumedTechId = UUID.randomUUID();
        when(providerGrpcClient.assignTechnician(
                any(), eq(booking.getId()), any(), any(), any(), any(), eq(providerId), eq(resumedTechId), eq(true)))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(resumedTechId.toString())
                        .setTechnicianProfileId(tech)
                        .setTechnicianName("Thợ A")
                        .setProviderId(providerId.toString())
                        .setAssignmentStatus(AssignmentStatus.COMMITTED.name())
                        .setAssignmentGeneration(2L)
                        .build());
        var resumed = executionService.resumeFromWaitingForParts(
                orgActor("mgr", providerId), booking.getId(), EtagSupport.format(waiting.version()),
                new ResumeFromPartsRequest(resumedTechId, tech, "Thợ A", "Đã có linh kiện"));
        assertThat(resumed.status()).isEqualTo(BookingStatus.IN_PROGRESS.name());

        // FR-005: Valid completion -> COMPLETED_PENDING_ACCEPTANCE (autoAcceptAt NULL until delivered!)
        var pending = executionService.submitCompletionForAcceptance(
                techActor(tech), booking.getId(), EtagSupport.format(resumed.version()),
                new SubmitCompletionRequest("Đã thay bo mạch & chạy thử ổn định", List.of(uploaded.id())));
        assertThat(pending.status()).isEqualTo(BookingStatus.COMPLETED_PENDING_ACCEPTANCE.name());
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getAutoAcceptAt()).isNull();

        // FR-006: Notification delivery proof sets completionNotifiedAt + Asia/Ho_Chi_Minh Day 0 + 7d autoAcceptAt
        Instant notifiedAt = Instant.parse("2026-11-26T04:00:00Z"); // 11:00+07:00
        acceptanceService.recordCompletionNotificationDelivered(booking.getId(), notifiedAt);
        BookingEntity afterNotify = bookingRepository.findById(booking.getId()).orElseThrow();
        assertThat(afterNotify.getAutoAcceptAt()).isEqualTo(Instant.parse("2026-12-03T16:59:59.999Z"));

        // FR-008: Revision 1 -> startRework -> complete again -> Customer accepts
        var rev1 = acceptanceService.requestRevision(
                customerActor(customer), booking.getId(), EtagSupport.format(afterNotify.getVersion()),
                new RequestRevisionRequest("Còn hơi ồn"));
        assertThat(rev1.status()).isEqualTo(BookingStatus.REVISION_REQUESTED.name());
        var rework = acceptanceService.startRework(
                techActor(tech), booking.getId(), EtagSupport.format(rev1.version()),
                new StartReworkRequest("Đang siết lại ốc"));
        assertThat(rework.status()).isEqualTo(BookingStatus.IN_PROGRESS.name());
        var pending2 = executionService.submitCompletionForAcceptance(
                techActor(tech), booking.getId(), EtagSupport.format(rework.version()),
                new SubmitCompletionRequest("Đã cố định lại dàn lạnh", List.of(uploaded.id())));
        var accepted = acceptanceService.acceptBooking(
                customerActor(customer), booking.getId(), EtagSupport.format(pending2.version()),
                new AcceptBookingRequest("Đã chạy êm"));
        assertThat(accepted.status()).isEqualTo(BookingStatus.ACCEPTED.name());
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getAcceptanceSource()).isEqualTo("CUSTOMER");

        // FR-009 / D-11.4: Post-ACCEPTED dispute allowed within 30d without reverting ACCEPTED
        var dispute = disputeService.openDispute(
                customerActor(customer), booking.getId(),
                new OpenDisputeRequest("QUALITY_ISSUE", "Sau 2 ngày vẫn rỉ nước", List.of(uploaded.id())));
        assertThat(dispute.openedStage()).isEqualTo("POST_ACCEPTANCE");
        assertThat(bookingRepository.findById(booking.getId()).orElseThrow().getStatus())
                .isEqualTo(BookingStatus.ACCEPTED.name());

        // Admin requests provider response (48h SLA), provider responds, admin resolves
        var awaitingProv = disputeService.adminRequestProviderResponse(
                adminActor("admin-1"), dispute.id(), EtagSupport.format(dispute.version()), null);
        assertThat(awaitingProv.status()).isEqualTo(DisputeStatus.AWAITING_PROVIDER_RESPONSE.name());
        var responded = disputeService.submitProviderResponse(
                orgActor("mgr", providerId), dispute.id(), EtagSupport.format(awaitingProv.version()),
                new ProviderDisputeResponseRequest("Sẽ kiểm tra ống thoát nước miễn phí", List.of()));
        assertThat(responded.status()).isEqualTo(DisputeStatus.UNDER_REVIEW.name());
        var resolved = disputeService.adminResolveDispute(
                adminActor("admin-1"), dispute.id(), EtagSupport.format(responded.version()),
                new ResolveDisputeRequest("RESOLVED", "PARTIAL_AGREEMENT", "Hai bên thống nhất xử lý"));
        assertThat(resolved.status()).isEqualTo(DisputeStatus.RESOLVED.name());
    }

    @Test
    void enforcesCustomerNoShow30MinGuardAutoAcceptTimerAndPreAcceptEscalation() {
        when(storagePort.upload(any(), anyString(), anyString(), any()))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("evidence", "f4/noshow.jpg"));

        String customer = "cust-ns-" + UUID.randomUUID();
        String tech = "tech-ns-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();

        // 1. CUSTOMER_NO_SHOW 30-min guard
        BookingEntity nsBooking = seedBooking(customer, providerId, tech, BookingStatus.IN_PROGRESS.name());
        var photo = executionService.uploadWorkEvidence(
                techActor(tech), nsBooking.getId(), "door.jpg", "image/jpeg", new byte[]{9, 8, 7});
        nsBooking = bookingRepository.findById(nsBooking.getId()).orElseThrow();
        nsBooking.setArrivedAt(Instant.now().minus(10, ChronoUnit.MINUTES));
        nsBooking = bookingRepository.saveAndFlush(nsBooking);

        BookingEntity tooEarly = nsBooking;
        assertThatThrownBy(() -> executionService.reportCustomerNoShow(
                techActor(tech), tooEarly.getId(), EtagSupport.format(tooEarly.getVersion()),
                new CustomerNoShowRequest(photo.id(), "Gọi 3 lần không nghe")))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("30 minutes");

        nsBooking.setArrivedAt(Instant.now().minus(35, ChronoUnit.MINUTES));
        nsBooking = bookingRepository.saveAndFlush(nsBooking);
        var noShowRes = executionService.reportCustomerNoShow(
                techActor(tech), nsBooking.getId(), EtagSupport.format(nsBooking.getVersion()),
                new CustomerNoShowRequest(photo.id(), "Chờ 35 phút, gọi 4 lần không nghe"));
        assertThat(noShowRes.status()).isEqualTo(BookingStatus.CUSTOMER_NO_SHOW.name());
        assertThat(noShowRes.quotedPrice()).isEqualTo(0L);

        // 2. Day 7 SYSTEM_TIMEOUT auto-accept timer
        BookingEntity autoBooking = seedBooking(customer, providerId, tech, BookingStatus.IN_PROGRESS.name());
        var ev2 = executionService.uploadWorkEvidence(
                techActor(tech), autoBooking.getId(), "done.jpg", "image/jpeg", new byte[]{1, 1});
        autoBooking = bookingRepository.findById(autoBooking.getId()).orElseThrow();
        executionService.submitCompletionForAcceptance(
                techActor(tech), autoBooking.getId(), EtagSupport.format(autoBooking.getVersion()),
                new SubmitCompletionRequest("Hoàn tất vệ sinh", List.of(ev2.id())));
        Instant t0 = Instant.now().minus(8, ChronoUnit.DAYS);
        acceptanceService.recordCompletionNotificationDelivered(autoBooking.getId(), t0);

        var timerSummary = acceptanceTimerWorker.processTimers(Instant.now());
        assertThat(timerSummary.autoAccepted()).isGreaterThanOrEqualTo(1);
        BookingEntity afterAuto = bookingRepository.findById(autoBooking.getId()).orElseThrow();
        assertThat(afterAuto.getStatus()).isEqualTo(BookingStatus.ACCEPTED.name());
        assertThat(afterAuto.getAcceptanceSource()).isEqualTo("SYSTEM_TIMEOUT");

        // 3. Pre-acceptance Dispute ESCALATED -> Booking CLOSED_UNRESOLVED + 48h Provider SLA timeout
        BookingEntity dispBooking = seedBooking(customer, providerId, tech, BookingStatus.COMPLETED_PENDING_ACCEPTANCE.name());
        var d = disputeService.openDispute(
                customerActor(customer), dispBooking.getId(),
                new OpenDisputeRequest("DAMAGE", "Làm trầy vỏ máy", List.of()));
        assertThat(bookingRepository.findById(dispBooking.getId()).orElseThrow().getStatus())
                .isEqualTo(BookingStatus.DISPUTED.name());

        var dAwait = disputeService.adminRequestProviderResponse(
                adminActor("admin-1"), d.id(), EtagSupport.format(d.version()), null);
        var slaSummary = disputeSlaWorker.processSla(dAwait.slaDueAt().plusSeconds(60));
        assertThat(slaSummary.providerNoResponses()).isGreaterThanOrEqualTo(1);
        var dNoResp = disputeRepository.findById(d.id()).orElseThrow();
        assertThat(dNoResp.isProviderNoResponse()).isTrue();
        assertThat(dNoResp.getStatus()).isEqualTo(DisputeStatus.UNDER_REVIEW.name());

        disputeService.adminResolveDispute(
                adminActor("admin-1"), d.id(), EtagSupport.format(dNoResp.getVersion()),
                new ResolveDisputeRequest("ESCALATED", "CLOSE_UNRESOLVED", "Chuyển xử lý ngoài nền tảng"));
        assertThat(bookingRepository.findById(dispBooking.getId()).orElseThrow().getStatus())
                .isEqualTo(BookingStatus.CLOSED_UNRESOLVED.name());
    }

    @Test
    void guardsLegacyCompletedBypassAdminListRbacAndReassignmentSlotPersistence() {
        String customer = "cust-g-" + UUID.randomUUID();
        String tech1 = "tech-g1-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID newTechId = UUID.randomUUID();
        BookingEntity booking = seedBooking(customer, providerId, tech1, BookingStatus.IN_PROGRESS.name());

        // 1. Legacy appendWorkUpdate(kind="COMPLETED") is rejected with 400
        assertThatThrownBy(() -> lifecycleService.appendWorkUpdate(
                techActor(tech1), booking.getId(), EtagSupport.format(booking.getVersion()),
                new CreateWorkUpdateRequest("COMPLETED", "done", null, null, null, null)))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("/complete");

        // 2. Non-admin calling adminListDisputes is rejected with 403
        assertThatThrownBy(() -> disputeService.adminListDisputes(customerActor(customer), null, 1, 20))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Admin");

        // 3. Reassign on REVISION_REQUESTED with UNALLOCATED calls assignTechnician and persists activeAllocationOperationId
        booking.setStatus(BookingStatus.REVISION_REQUESTED.name());
        booking.setAllocationStatus("UNALLOCATED");
        booking.setActiveAllocationOperationId(null);
        BookingEntity unallocated = bookingRepository.saveAndFlush(booking);

        when(providerGrpcClient.assignTechnician(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(newTechId.toString())
                        .setTechnicianProfileId("tech-g2")
                        .setTechnicianName("Thợ B")
                        .build());

        var reassigned = executionService.reassignSameOrgTechnician(
                orgActor("mgr", providerId), unallocated.getId(), EtagSupport.format(unallocated.getVersion()),
                new ResumeFromPartsRequest(newTechId, "tech-g2", "Thợ B", "Chuyển thợ xử lý lại"));
        assertThat(reassigned.assignedTechnicianId()).isEqualTo(newTechId);
        BookingEntity persisted = bookingRepository.findById(unallocated.getId()).orElseThrow();
        assertThat(persisted.getAllocationStatus()).isEqualTo("ALLOCATED");
        assertThat(persisted.getActiveAllocationOperationId()).isNotNull();
    }

    @Test
    void bookingMediaLifecycleFixesPreventDoubleReserveAndPurposeMismatch() {
        Mockito.reset(storagePort);
        String customer = "cust-m-" + UUID.randomUUID();
        String tech = "tech-m-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();

        // 1. Fix #2: Already-ATTACHED work evidence is skipped when submitting completion
        UUID workMediaId = UUID.randomUUID();
        when(storagePort.uploadForUser(any(), eq(tech), eq(MediaPurpose.PRIVATE_IMAGE.name()), anyString(), anyString(), any()))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("media-staging", "booking_work/work.jpg", workMediaId));

        BookingEntity compBooking = seedBooking(customer, providerId, tech, BookingStatus.IN_PROGRESS.name());
        var uploadedWork = executionService.uploadWorkEvidence(
                techActor(tech), compBooking.getId(), "work.jpg", "image/jpeg", new byte[]{1, 2, 3});
        lifecycleService.appendWorkUpdate(
                techActor(tech), compBooking.getId(), EtagSupport.format(compBooking.getVersion()),
                new CreateWorkUpdateRequest("NOTE", "Đã kiểm tra xong", null, List.of(uploadedWork.id()), null, null));

        compBooking = bookingRepository.findById(compBooking.getId()).orElseThrow();
        var completed = executionService.submitCompletionForAcceptance(
                techActor(tech), compBooking.getId(), EtagSupport.format(compBooking.getVersion()),
                new SubmitCompletionRequest("Hoàn tất sửa chữa", List.of()));
        assertThat(completed.status()).isEqualTo(BookingStatus.COMPLETED_PENDING_ACCEPTANCE.name());
        // Only once (at appendWorkUpdate), NOT twice on submitCompletionForAcceptance
        Mockito.verify(storagePort, Mockito.times(1))
                .reserveAndEnqueueAttached(eq(tech), eq(providerId), eq(MediaPurpose.PRIVATE_IMAGE.name()),
                        anyString(), any(), eq(List.of(workMediaId)), any());

        // 2. Fix #3: CUSTOMER_NO_SHOW preserves BOOKING_WORK_EVIDENCE for WorkEvidenceEntity,
        //    and uses BOOKING_NO_SHOW_EVIDENCE for direct confirmed mediaId
        UUID nsWorkMediaId = UUID.randomUUID();
        UUID nsDirectMediaId = UUID.randomUUID();
        when(storagePort.uploadForUser(any(), eq(tech), eq(MediaPurpose.PRIVATE_IMAGE.name()), eq("ns-work.jpg"), anyString(), any()))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("media-staging", "booking_work/ns.jpg", nsWorkMediaId));
        when(storagePort.lookupConfirmedMedia(nsDirectMediaId))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("media-staging", "no_show/direct.jpg", nsDirectMediaId));

        BookingEntity nsWorkBooking = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        nsWorkBooking.setArrivedAt(Instant.now().minus(40, ChronoUnit.MINUTES));
        nsWorkBooking = bookingRepository.saveAndFlush(nsWorkBooking);
        var nsUploaded = executionService.uploadWorkEvidence(
                techActor(tech), nsWorkBooking.getId(), "ns-work.jpg", "image/jpeg", new byte[]{9, 8});
        nsWorkBooking = bookingRepository.findById(nsWorkBooking.getId()).orElseThrow();
        executionService.reportCustomerNoShow(
                techActor(tech), nsWorkBooking.getId(), EtagSupport.format(nsWorkBooking.getVersion()),
                new CustomerNoShowRequest(nsUploaded.id(), "Khách vắng mặt"));
        Mockito.verify(storagePort).reserveAndEnqueueAttached(
                eq(tech), eq(providerId), eq(MediaPurpose.PRIVATE_IMAGE.name()),
                eq("BOOKING_NO_SHOW"), eq(nsWorkBooking.getId()), eq(List.of(nsWorkMediaId)), any());

        BookingEntity nsDirectBooking = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        nsDirectBooking.setArrivedAt(Instant.now().minus(40, ChronoUnit.MINUTES));
        nsDirectBooking = bookingRepository.saveAndFlush(nsDirectBooking);
        executionService.reportCustomerNoShow(
                techActor(tech), nsDirectBooking.getId(), EtagSupport.format(nsDirectBooking.getVersion()),
                new CustomerNoShowRequest(nsDirectMediaId, "Khách không nghe máy"));
        Mockito.verify(storagePort).reserveAndEnqueueAttached(
                eq(tech), eq(providerId), eq(MediaPurpose.PRIVATE_IMAGE.name()),
                eq("BOOKING_NO_SHOW"), eq(nsDirectBooking.getId()), eq(List.of(nsDirectMediaId)), any());

        // 3. Fix #4: Dispute links attached WorkEvidence without re-reserve, unattached WorkEvidence
        //    with uploader + BOOKING_WORK_EVIDENCE, and direct media with caller + DISPUTE_EVIDENCE
        UUID dispAttachedWorkMediaId = UUID.randomUUID();
        UUID dispUnattachedWorkMediaId = UUID.randomUUID();
        UUID dispDirectMediaId = UUID.randomUUID();
        when(storagePort.uploadForUser(any(), eq(tech), eq(MediaPurpose.PRIVATE_IMAGE.name()), eq("disp-attached.jpg"), anyString(), any()))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("media-staging", "booking_work/disp-a.jpg", dispAttachedWorkMediaId));
        when(storagePort.uploadForUser(any(), eq(tech), eq(MediaPurpose.PRIVATE_IMAGE.name()), eq("disp-unattached.jpg"), anyString(), any()))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("media-staging", "booking_work/disp-u.jpg", dispUnattachedWorkMediaId));
        when(storagePort.lookupConfirmedMedia(dispDirectMediaId))
                .thenReturn(new WorkEvidenceStoragePort.StoredObject("media-staging", "dispute/direct.jpg", dispDirectMediaId));

        BookingEntity dispBooking = seedBooking(customer, providerId, tech, BookingStatus.IN_PROGRESS.name());
        var attachedWork = executionService.uploadWorkEvidence(
                techActor(tech), dispBooking.getId(), "disp-attached.jpg", "image/jpeg", new byte[]{6, 7});
        var unattachedWork = executionService.uploadWorkEvidence(
                techActor(tech), dispBooking.getId(), "disp-unattached.jpg", "image/jpeg", new byte[]{4, 5});
        dispBooking = bookingRepository.findById(dispBooking.getId()).orElseThrow();
        executionService.submitCompletionForAcceptance(
                techActor(tech), dispBooking.getId(), EtagSupport.format(dispBooking.getVersion()),
                new SubmitCompletionRequest("Hoàn tất để kiểm tra tranh chấp", List.of(attachedWork.id())));

        var disputeResp = disputeService.openDispute(
                customerActor(customer),
                dispBooking.getId(),
                new OpenDisputeRequest(
                        "QUALITY_ISSUE",
                        "Kiểm tra bằng chứng",
                        List.of(attachedWork.id(), unattachedWork.id(), dispDirectMediaId)));

        // Already-attached attachedWork.id() reserved only once (at submitCompletionForAcceptance)
        Mockito.verify(storagePort, Mockito.times(1))
                .reserveAndEnqueueAttached(anyString(), eq(providerId), anyString(), anyString(), any(), eq(List.of(dispAttachedWorkMediaId)), any());
        // Unattached WorkEvidence reserved under uploader (tech) + BOOKING_WORK_EVIDENCE
        Mockito.verify(storagePort).reserveAndEnqueueAttached(
                eq(tech), eq(providerId), eq(MediaPurpose.PRIVATE_IMAGE.name()),
                eq("DISPUTE"), eq(disputeResp.id()), eq(List.of(dispUnattachedWorkMediaId)), any());
        assertThat(workEvidenceRepository.findById(unattachedWork.id()).orElseThrow().getStatus())
                .isEqualTo("ATTACHED");
        // Direct dispute upload reserved under caller (customer) + PRIVATE_EVIDENCE
        Mockito.verify(storagePort).reserveAndEnqueueAttached(
                eq(customer), eq(providerId), eq(MediaPurpose.PRIVATE_EVIDENCE.name()),
                eq("DISPUTE"), eq(disputeResp.id()), eq(List.of(dispDirectMediaId)), any());
    }

    @Test
    void guardsRevisedQuotationOnDiagnosticAndEmitsRescheduleConfirmationEvents() {
        String customer = "cust-ops-" + UUID.randomUUID();
        String tech = "tech-ops-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();

        // 1. Revised quotation blocked on DIAGNOSTIC booking
        BookingEntity diagBooking = seedBooking(customer, providerId, tech, BookingStatus.IN_PROGRESS.name());
        diagBooking.setPurpose("DIAGNOSTIC");
        diagBooking = bookingRepository.saveAndFlush(diagBooking);
        UUID diagId = diagBooking.getId();

        assertThatThrownBy(() -> quotationService.issueRevisedQuotation(
                orgActor("mgr", providerId),
                diagId,
                QuotationService.CreateRevisedQuotationInput.builder()
                        .items(List.of(new QuotationService.QuotationItemInput("LABOR", "Phát sinh", 1, 100_000L)))
                        .revisionReason("Thử gửi trên lịch khảo sát")
                        .validUntil(Instant.now().plus(24, ChronoUnit.HOURS))
                        .build()))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // 2. Revised quotation allowed on WAITING_FOR_PARTS REPAIR booking
        BookingEntity partsBooking = seedBooking(customer, providerId, tech, BookingStatus.WAITING_FOR_PARTS.name());
        partsBooking.setPurpose("REPAIR");
        partsBooking = bookingRepository.saveAndFlush(partsBooking);
        var revised = quotationService.issueRevisedQuotation(
                orgActor("mgr", providerId),
                partsBooking.getId(),
                QuotationService.CreateRevisedQuotationInput.builder()
                        .items(List.of(new QuotationService.QuotationItemInput("MATERIAL", "Van tiết lưu", 1, 220_000L)))
                        .revisionReason("Cần thay thêm van khi chờ linh kiện")
                        .validUntil(Instant.now().plus(24, ChronoUnit.HOURS))
                        .build());
        assertThat(revised.quoteKind()).isEqualTo(QuotationService.QUOTE_KIND_REVISED);
        assertThat(revised.totalDueAfterCredit()).isEqualTo(220_000L);

        // 3. confirmReschedule emits BOOKING_RESCHEDULE_CONFIRMED and BOOKING_RESCHEDULE_DECLINED
        BookingEntity reschedBooking = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        Instant newStart = Instant.now().plus(2, ChronoUnit.DAYS);
        Instant newEnd = newStart.plus(2, ChronoUnit.HOURS);
        var reqRes = lifecycleService.requestReschedule(
                customerActor(customer),
                reschedBooking.getId(),
                EtagSupport.format(reschedBooking.getVersion()),
                new BookingDtos.RescheduleBookingRequest(newStart, newEnd, "Khách bận"));
        var confRes = lifecycleService.confirmReschedule(
                orgActor("mgr", providerId),
                reschedBooking.getId(),
                EtagSupport.format(reqRes.version()),
                new BookingDtos.ConfirmRescheduleRequest(true, "Đồng ý đổi"));
        assertThat(outboxRepository.findByStatusOrderByCreatedAtAsc("PENDING"))
                .anySatisfy(ev -> {
                    assertThat(ev.getAggregateId()).isEqualTo(reschedBooking.getId());
                    assertThat(ev.getEventType()).isEqualTo(DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED);
                    assertThat(ev.getPayloadJson()).contains(tech);
                    assertThat(ev.getPayloadJson()).contains(providerId.toString());
                    assertThat(ev.getPayloadJson()).contains("\"rescheduleResponder\":\"PROVIDER\"");
                });

        var req2 = lifecycleService.requestReschedule(
                orgActor("mgr", providerId),
                reschedBooking.getId(),
                EtagSupport.format(confRes.version()),
                new BookingDtos.RescheduleBookingRequest(
                        newStart.plus(1, ChronoUnit.DAYS), newEnd.plus(1, ChronoUnit.DAYS), "Đổi lại"));
        lifecycleService.confirmReschedule(
                customerActor(customer),
                reschedBooking.getId(),
                EtagSupport.format(req2.version()),
                new BookingDtos.ConfirmRescheduleRequest(false, "Không tiện"));
        assertThat(outboxRepository.findByStatusOrderByCreatedAtAsc("PENDING"))
                .anySatisfy(ev -> {
                    assertThat(ev.getAggregateId()).isEqualTo(reschedBooking.getId());
                    assertThat(ev.getEventType()).isEqualTo(DomainEventContracts.BOOKING_RESCHEDULE_DECLINED);
                    assertThat(ev.getPayloadJson()).contains("\"rescheduleResponder\":\"CUSTOMER\"");
                });
    }

    @Test
    void enforcesPendingRescheduleOverwriteGuardConfirmationInvariantsAndCleanup() throws Exception {
        String customer = "cust-rs-" + UUID.randomUUID();
        String tech = "tech-rs-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        Instant futureStart = Instant.now().plus(2, ChronoUnit.DAYS);
        Instant futureEnd = futureStart.plus(2, ChronoUnit.HOURS);

        // 1. Overwrite guard (Finding 03) + concurrent requestReschedule race
        BookingEntity b1 = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        var first = lifecycleService.requestReschedule(
                customerActor(customer), b1.getId(), EtagSupport.format(b1.getVersion()),
                new BookingDtos.RescheduleBookingRequest(futureStart, futureEnd, "Lần 1"));

        // Second request with fresh ETag while proposal is still pending MUST fail with CONFLICT
        assertThatThrownBy(() -> lifecycleService.requestReschedule(
                orgActor("mgr", providerId), b1.getId(), EtagSupport.format(first.version()),
                new BookingDtos.RescheduleBookingRequest(
                        futureStart.plus(1, ChronoUnit.DAYS), futureEnd.plus(1, ChronoUnit.DAYS), "Ghi đè")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // Concurrent requestReschedule on a fresh booking: at most 1 succeeds, never double-writes
        BookingEntity raceBooking = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        String initialEtag = EtagSupport.format(raceBooking.getVersion());
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            var rA = pool.submit(() -> {
                ready.countDown();
                start.await();
                return lifecycleService.requestReschedule(
                        customerActor(customer), raceBooking.getId(), initialEtag,
                        new BookingDtos.RescheduleBookingRequest(futureStart, futureEnd, "Thread A"));
            });
            var rB = pool.submit(() -> {
                ready.countDown();
                start.await();
                return lifecycleService.requestReschedule(
                        orgActor("mgr", providerId), raceBooking.getId(), initialEtag,
                        new BookingDtos.RescheduleBookingRequest(
                                futureStart.plus(3, ChronoUnit.HOURS), futureEnd.plus(3, ChronoUnit.HOURS), "Thread B"));
            });
            ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            int wins = 0;
            for (var f : List.of(rA, rB)) {
                try {
                    f.get(10, TimeUnit.SECONDS);
                    wins++;
                } catch (ExecutionException ignored) {
                }
            }
            assertThat(wins).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // 2. cancelBooking clears pending reschedule fields and blocks subsequent confirmReschedule (Finding 02)
        BookingEntity bCancel = bookingRepository.findById(b1.getId()).orElseThrow();
        var cancelled = lifecycleService.cancelBooking(
                customerActor(customer), bCancel.getId(), EtagSupport.format(bCancel.getVersion()),
                new BookingDtos.CancelBookingRequest("Hủy lịch"));
        assertThat(cancelled.pendingRescheduleStart()).isNull();
        assertThat(cancelled.pendingRescheduleBy()).isNull();
        assertThatThrownBy(() -> lifecycleService.confirmReschedule(
                orgActor("mgr", providerId), bCancel.getId(), EtagSupport.format(cancelled.version()),
                new BookingDtos.ConfirmRescheduleRequest(true, "Cố duyệt")))
                .isInstanceOf(DomainException.class);

        // 3. appendWorkUpdate(ARRIVED) clears pending reschedule and blocks confirmation
        BookingEntity bArrived = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        bArrived.setAssignmentStatus(AssignmentStatus.COMMITTED.name());
        bArrived = bookingRepository.saveAndFlush(bArrived);
        var pArr = lifecycleService.requestReschedule(
                customerActor(customer), bArrived.getId(), EtagSupport.format(bArrived.getVersion()),
                new BookingDtos.RescheduleBookingRequest(futureStart, futureEnd, "Đổi trước khi thợ đến"));
        var afterArrived = lifecycleService.appendWorkUpdate(
                techActor(tech), bArrived.getId(), EtagSupport.format(pArr.version()),
                new CreateWorkUpdateRequest("ARRIVED", "Đã đến nhà khách"));
        assertThat(afterArrived.pendingRescheduleStart()).isNull();
        assertThat(afterArrived.status()).isEqualTo(BookingStatus.IN_PROGRESS.name());

        // 4. Stale pending proposal with expired past window or max rescheduleCount >= 2 fails on confirm
        BookingEntity bPast = seedBooking(customer, providerId, tech, BookingStatus.REQUESTED.name());
        bPast.setPendingRescheduleStart(Instant.now().minus(2, ChronoUnit.HOURS));
        bPast.setPendingRescheduleEnd(Instant.now().minus(1, ChronoUnit.HOURS));
        bPast.setPendingRescheduleBy("CUSTOMER");
        bPast = bookingRepository.saveAndFlush(bPast);
        UUID pastId = bPast.getId();
        String pastEtag = EtagSupport.format(bPast.getVersion());
        assertThatThrownBy(() -> lifecycleService.confirmReschedule(
                orgActor("mgr", providerId), pastId, pastEtag,
                new BookingDtos.ConfirmRescheduleRequest(true, "Duyệt lịch quá khứ")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        BookingEntity bMaxed = seedBooking(customer, providerId, tech, BookingStatus.REQUESTED.name());
        bMaxed.setRescheduleCount(BookingLifecycleService.MAX_RESCHEDULES_PER_BOOKING);
        bMaxed.setPendingRescheduleStart(futureStart);
        bMaxed.setPendingRescheduleEnd(futureEnd);
        bMaxed.setPendingRescheduleBy("PROVIDER");
        bMaxed = bookingRepository.saveAndFlush(bMaxed);
        UUID maxedId = bMaxed.getId();
        String maxedEtag = EtagSupport.format(bMaxed.getVersion());
        assertThatThrownBy(() -> lifecycleService.confirmReschedule(
                customerActor(customer), maxedId, maxedEtag,
                new BookingDtos.ConfirmRescheduleRequest(true, "Vượt giới hạn")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");
    }

    @Test
    void customerRescheduleEventsPopulateProviderRecipientProfileIds() {
        // Keep the 50-event relay batch independent of pending events left by other Spring test contexts.
        outboxRepository.deleteAll(outboxRepository.findByStatusOrderByCreatedAtAsc(EntityStatus.PENDING.name()));

        String customer = "cust-resched-notif-" + UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        String tech = "tech-resched-" + UUID.randomUUID();
        when(providerGrpcClient.listProviderNotificationRecipients(providerId))
                .thenReturn(List.of("org-owner-1", "org-staff-2"));

        Instant futureStart = Instant.now().plus(6, ChronoUnit.HOURS);
        Instant futureEnd = futureStart.plus(2, ChronoUnit.HOURS);

        // 1. Customer requests reschedule
        BookingEntity b1 = seedBooking(customer, providerId, tech, BookingStatus.REQUESTED.name());
        lifecycleService.requestReschedule(
                customerActor(customer), b1.getId(), EtagSupport.format(b1.getVersion()),
                new BookingDtos.RescheduleBookingRequest(
                        futureStart, futureEnd, "Khách đổi lịch"));

        // 2. Provider proposes reschedule -> customer confirms
        BookingEntity b2 = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        var p2 = lifecycleService.requestReschedule(
                orgActor("org-owner-1", providerId), b2.getId(), EtagSupport.format(b2.getVersion()),
                new BookingDtos.RescheduleBookingRequest(
                        futureStart, futureEnd, "Đơn vị đề xuất"));
        lifecycleService.confirmReschedule(
                customerActor(customer), b2.getId(), EtagSupport.format(p2.version()),
                new BookingDtos.ConfirmRescheduleRequest(true, "Đồng ý"));

        // 3. Provider proposes reschedule -> customer declines
        BookingEntity b3 = seedBooking(customer, providerId, tech, BookingStatus.ASSIGNED.name());
        var p3 = lifecycleService.requestReschedule(
                orgActor("org-owner-1", providerId), b3.getId(), EtagSupport.format(b3.getVersion()),
                new BookingDtos.RescheduleBookingRequest(
                        futureStart, futureEnd, "Đơn vị đề xuất 2"));
        lifecycleService.confirmReschedule(
                customerActor(customer), b3.getId(), EtagSupport.format(p3.version()),
                new BookingDtos.ConfirmRescheduleRequest(false, "Không phù hợp"));

        // Booking transactions must NOT block on gRPC recipient lookup
        verify(providerGrpcClient, never()).listProviderNotificationRecipients(providerId);

        // Outbox relay enriches customer reschedule events asynchronously and publishes them
        RabbitTemplate rabbitMock = mock(RabbitTemplate.class);
        Mockito.doAnswer(invocation -> {
            CorrelationData confirmation = invocation.getArgument(3);
            confirmation.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(rabbitMock).convertAndSend(anyString(), anyString(), anyString(), any(CorrelationData.class));
        BookingOutboxRelayWorker worker = new BookingOutboxRelayWorker(
                outboxRepository, rabbitMock, providerGrpcClient, objectMapper,
                mock(BookingPartsUsageRepository.class),
                mock(WorkUpdateRepository.class), transactionManager);
        worker.relayPendingEvents();
        worker.relayPendingEvents();

        var allOutbox = outboxRepository.findAll();
        var reqEvent = allOutbox.stream()
                .filter(e -> b1.getId().equals(e.getAggregateId())
                        && DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED.equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat(reqEvent.getStatus()).isEqualTo(EntityStatus.PUBLISHED.name());
        assertThat(reqEvent.getPayloadJson())
                .contains("\"providerRecipientProfileIds\":[\"org-owner-1\",\"org-staff-2\"]");

        var confEvent = allOutbox.stream()
                .filter(e -> b2.getId().equals(e.getAggregateId())
                        && DomainEventContracts.BOOKING_RESCHEDULE_CONFIRMED.equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat(confEvent.getStatus()).isEqualTo(EntityStatus.PUBLISHED.name());
        assertThat(confEvent.getPayloadJson())
                .contains("\"providerRecipientProfileIds\":[\"org-owner-1\",\"org-staff-2\"]");

        var declEvent = allOutbox.stream()
                .filter(e -> b3.getId().equals(e.getAggregateId())
                        && DomainEventContracts.BOOKING_RESCHEDULE_DECLINED.equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat(declEvent.getStatus()).isEqualTo(EntityStatus.PUBLISHED.name());
        assertThat(declEvent.getPayloadJson())
                .contains("\"providerRecipientProfileIds\":[\"org-owner-1\",\"org-staff-2\"]");

        // 4. Transient gRPC failure leaves event PENDING for outbox retry, then enriches once recovered
        UUID retryProviderId = UUID.randomUUID();
        when(providerGrpcClient.listProviderNotificationRecipients(retryProviderId))
                .thenThrow(new RuntimeException("provider-service unavailable"))
                .thenReturn(List.of("retry-staff-1"));

        BookingEntity bRetry = seedBooking(customer, retryProviderId, tech, BookingStatus.REQUESTED.name());
        lifecycleService.requestReschedule(
                customerActor(customer), bRetry.getId(), EtagSupport.format(bRetry.getVersion()),
                new BookingDtos.RescheduleBookingRequest(
                        futureStart, futureEnd, "Retry test"));

        worker.relayPendingEvents();

        var afterFirstTry = outboxRepository.findAll().stream()
                .filter(e -> bRetry.getId().equals(e.getAggregateId())
                        && DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED.equals(e.getEventType()))
                .findFirst().orElseThrow();
        assertThat(afterFirstTry.getStatus()).isEqualTo(EntityStatus.PENDING.name());
        assertThat(afterFirstTry.getRetryCount()).isEqualTo(1);
        assertThat(afterFirstTry.getNextAttemptAt()).isNotNull();
        verify(rabbitMock, never()).convertAndSend(
                eq(BookingLifecycleService.EXCHANGE),
                eq(DomainEventContracts.BOOKING_RESCHEDULE_REQUESTED),
                ArgumentMatchers.contains(bRetry.getId().toString()), ArgumentMatchers.any(CorrelationData.class));

        afterFirstTry.setNextAttemptAt(Instant.now().minusSeconds(1));
        outboxRepository.saveAndFlush(afterFirstTry);

        worker.relayPendingEvents();

        var afterRetry = outboxRepository.findById(afterFirstTry.getId()).orElseThrow();
        assertThat(afterRetry.getStatus()).isEqualTo(EntityStatus.PUBLISHED.name());
        assertThat(afterRetry.getPayloadJson())
                .contains("\"providerRecipientProfileIds\":[\"retry-staff-1\"]");
    }
}
