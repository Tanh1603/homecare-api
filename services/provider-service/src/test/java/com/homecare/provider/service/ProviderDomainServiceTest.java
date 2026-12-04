package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;

import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.EtagSupport;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.CreateScheduleWindowRequest;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ScheduleWindowResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.TechnicianInput;
import com.homecare.provider.dto.ProviderDtos.TechnicianResponse;
import com.homecare.provider.dto.ProviderDtos.UpdateScheduleWindowRequest;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.service.ProviderDomainService.AllocationOutcome;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;

@SpringBootTest
@ActiveProfiles("test")
class ProviderDomainServiceTest {

    @Autowired
    private ProviderDomainService service;

    @Autowired
    private ServiceCategoryService categoryService;

    @Autowired
    private CredentialService credentialService;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialDocumentRepository credentialDocumentRepository;

    @Autowired
    private CredentialTypeRepository credentialTypeRepository;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String subject, String role) {
        Jwt jwt = new Jwt("test-token", Instant.now(), Instant.now().plusSeconds(3600),
                java.util.Map.of("alg", "HS256"), java.util.Map.of("sub", subject));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    @Test
    void seedsCatalogRanksHighestScoreTechnicianAndEnforcesIdempotentIntentAndOverlapGuard() {
        assertThat(service.offeringsPage(null, null, null, 1, 20).pagination().totalItems()).isGreaterThanOrEqualTo(6);
        assertThat(service.providersPage(null, null, 1, 20).pagination().totalItems()).isGreaterThanOrEqualTo(2);

        Instant start = Instant.now().plus(2, ChronoUnit.HOURS);
        Instant end = start.plus(60, ChronoUnit.MINUTES);
        UUID bookingId = UUID.randomUUID();
        String intentId = "intent-" + bookingId;

        AllocationOutcome outcome1 = service.allocateTechnicianForBooking(
                intentId,
                bookingId,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                "AC",
                start,
                end);
        assertThat(outcome1.allocated()).isTrue();
        assertThat(outcome1.technicianId()).isEqualTo(ProviderDataInitializer.DEMO_TECH_ID);

        AllocationOutcome outcome2 = service.allocateTechnicianForBooking(
                intentId,
                bookingId,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                "AC",
                start,
                end);
        assertThat(outcome2.allocationId()).isEqualTo(outcome1.allocationId());

        assertThatThrownBy(() -> service.createScheduleWindow(
                ProviderDataInitializer.DEMO_TECH_ID.toString(),
                orgAdminActor(ProviderDataInitializer.PROVIDER_1_ID),
                new CreateScheduleWindowRequest(start, end)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SCHEDULE_OVERLAP");
    }

    @Test
    void enforcesStrictProviderLockOnWarrantyClaimAndStoreAffinityOnStandardBooking() {
        Instant start = Instant.now().plus(8, ChronoUnit.HOURS);
        Instant end = start.plus(60, ChronoUnit.MINUTES);

        // Flow 1: Warranty claim locked to Organization 2 (PROVIDER_2_ID)
        UUID warrantyBookingId = UUID.randomUUID();
        AllocationOutcome strictOrg2 = service.allocateTechnicianForBooking(
                "intent-warranty-" + warrantyBookingId,
                warrantyBookingId,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                "AC",
                start,
                end,
                ProviderDataInitializer.PROVIDER_2_ID,
                true);
        assertThat(strictOrg2.allocated()).isTrue();
        assertThat(strictOrg2.providerId()).isEqualTo(ProviderDataInitializer.PROVIDER_2_ID);

        // If Organization 2's only technician is already allocated in [start, end], strictProviderMatch=true must NOT fallback to Organization 1
        UUID secondWarrantyBookingId = UUID.randomUUID();
        AllocationOutcome strictBusy = service.allocateTechnicianForBooking(
                "intent-warranty-" + secondWarrantyBookingId,
                secondWarrantyBookingId,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                "AC",
                start,
                end,
                ProviderDataInitializer.PROVIDER_2_ID,
                true);
        assertThat(strictBusy.allocated()).isFalse();
        assertThat(strictBusy.providerId()).isEqualTo(ProviderDataInitializer.PROVIDER_2_ID);
        assertThat(strictBusy.failureReason()).isEqualTo("NO_AVAILABLE_TECHNICIAN_IN_WARRANTY_ORGANIZATION");

        // Flow 2/3: Standard paid booking with preferredProviderId = PROVIDER_2_ID CAN fallback to Organization 1 when Organization 2 is busy
        UUID paidBookingId = UUID.randomUUID();
        AllocationOutcome fallbackPaid = service.allocateTechnicianForBooking(
                "intent-paid-" + paidBookingId,
                paidBookingId,
                ProviderDataInitializer.SERVICE_AC_CLEAN_ID,
                "AC",
                start,
                end,
                ProviderDataInitializer.PROVIDER_2_ID,
                false);
        assertThat(fallbackPaid.allocated()).isTrue();
        assertThat(fallbackPaid.providerId()).isEqualTo(ProviderDataInitializer.PROVIDER_1_ID);
    }

    @Test
    void rejectsCrossTechnicianScheduleMutationAndMeDemoFallbackAndInvalidUpdate() {
        Instant s1 = Instant.now().plus(40, ChronoUnit.DAYS);
        Instant e1 = s1.plus(2, ChronoUnit.HOURS);

        assertThatThrownBy(() -> service.createScheduleWindow(
                "me", personalActor("unknown-user-sub"), new CreateScheduleWindowRequest(s1, e1)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("TECHNICIAN_NOT_FOUND");

        Instant s2 = Instant.now().plus(41, ChronoUnit.DAYS);
        Instant e2 = s2.plus(2, ChronoUnit.HOURS);
        assertThatThrownBy(() -> service.createScheduleWindow(
                ProviderDataInitializer.DEMO_TECH_ID.toString(),
                personalActor("stranger-tech-sub"),
                new CreateScheduleWindowRequest(s2, e2)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        Instant s3 = Instant.now().plus(42, ChronoUnit.DAYS);
        Instant e3 = s3.plus(2, ChronoUnit.HOURS);
        ActorContext orgAdmin = orgAdminActor(ProviderDataInitializer.PROVIDER_1_ID);

        // Technician self-edit is forbidden (BR-04 / BR-05)
        assertThatThrownBy(() -> service.createScheduleWindow(
                "me", personalActor("demo-technician"), new CreateScheduleWindowRequest(s3, e3)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("RESOURCE_FORBIDDEN");

        ScheduleWindowResponse win = service.createScheduleWindow(
                ProviderDataInitializer.DEMO_TECH_ID.toString(), orgAdmin, new CreateScheduleWindowRequest(s3, e3));

        assertThatThrownBy(() -> service.updateScheduleWindow(
                ProviderDataInitializer.DEMO_TECH_ID.toString(),
                orgAdmin,
                win.id(),
                EtagSupport.format(win.version()),
                new UpdateScheduleWindowRequest(win.endsAt(), win.startsAt(), null)))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");

        assertThatThrownBy(() -> service.updateScheduleWindow(
                ProviderDataInitializer.DEMO_TECH_ID.toString(),
                orgAdmin,
                win.id(),
                EtagSupport.format(win.version()),
                new UpdateScheduleWindowRequest(null, null, "HACKED_STATUS")))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");
    }

    private ActorContext orgAdminActor(UUID orgId) {
        return new ActorContext(
                "org-admin-demo",
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of("ORG_ADMIN"),
                Set.of(RbacConstants.PERM_SCHEDULE_MANAGE));
    }

    @Test
    void eligibleServicesFiltersCoverageBeforeRankAndEnforcesInspectionFeeBounds() {
        ActorContext adminActor = new ActorContext(
                "admin-user",
                AccessMode.PERSONAL,
                null,
                Set.of(RbacConstants.ROLE_ADMIN),
                Set.of(),
                Set.of(),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        // 1. High inspectionFee (> 500,000 VND) is allowed with soft warning + Admin post-audit flag (D-22)
        ServiceOfferingResponse highFeeDraft = service.saveOffering(
                null,
                new OfferingInput(
                        ProviderDataInitializer.PROVIDER_1_ID,
                        "Khảo sát sửa ống nước",
                        "PLUMBING",
                        "Test soft-warning fee",
                        150_000L,
                        60,
                        false,
                        ServicePriceType.QUOTE_REQUIRED,
                        600_000L,
                        InspectionFeePolicy.CREDIT_FULL,
                        14),
                adminActor);
        assertThat(highFeeDraft.inspectionFee()).isEqualTo(600_000L);
        assertThat(highFeeDraft.inspectionFeeAuditFlag()).isTrue();
        assertThat(highFeeDraft.inspectionFeeWarning()).contains("500000");

        // 1b. High-risk category activation blocked without Qualification Verification (D-25)
        ServiceOfferingResponse elecDraft = service.saveOffering(
                null,
                new OfferingInput(
                        ProviderDataInitializer.PROVIDER_1_ID,
                        "Sửa điện dân dụng",
                        "ELECTRICAL_REPAIR",
                        "High-risk electrical",
                        200_000L,
                        60,
                        false,
                        ServicePriceType.FIXED,
                        0L,
                        InspectionFeePolicy.NO_FEE,
                        14),
                adminActor);
        service.replaceOfferingCoverage(
                elecDraft.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                adminActor);
        assertThatThrownBy(() -> service.saveOffering(
                elecDraft.id(),
                new OfferingInput(null, null, null, null, null, null, true),
                adminActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(ProviderErrorCode.ORGANIZATION_NOT_APPROVED.name());

        // Submit & verify electrical credential -> activation succeeds
        UUID electricalCertTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");
        var electricalType = credentialTypeRepository.findById(electricalCertTypeId).orElseThrow();
        Instant now = Instant.now();
        CredentialEntity pendingCred = credentialRepository.saveAndFlush(CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(ProviderDataInitializer.PROVIDER_1_ID)
                .credentialType(electricalType)
                .certificateNumber("ELEC-101")
                .issuedBy("EVN")
                .expiresAt(now.plus(180, ChronoUnit.DAYS))
                .status(CredentialStatus.PENDING)
                .createdAt(now)
                .updatedAt(now)
                .createdBy("org-owner-1")
                .updatedBy("org-owner-1")
                .build());
        credentialDocumentRepository.saveAndFlush(CredentialDocumentEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(pendingCred.getId())
                .mediaId(UUID.randomUUID())
                .objectKey("private_document/org-owner-1/elec-cert.pdf")
                .bucket("private-docs")
                .fileName("elec-cert.pdf")
                .contentType("application/pdf")
                .fileSize(2048L)
                .uploadedBy("org-owner-1")
                .createdAt(now)
                .build());
        credentialService.verifyCredential(
                pendingCred.getId(),
                CredentialStatus.VERIFIED,
                null,
                "admin-1");
        ServiceOfferingResponse elecActive = service.saveOffering(
                elecDraft.id(),
                new OfferingInput(null, null, null, null, null, null, true),
                adminActor);
        assertThat(elecActive.active()).isTrue();

        // Removing last active coverage while ACTIVE is blocked (Clarify Q1)
        assertThatThrownBy(() -> service.replaceOfferingCoverage(
                elecDraft.id(),
                new UpsertServiceCoverageRequest(List.of()),
                adminActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // 2. Provider 1 offering in Province 79 (HCM); Provider 2 offering in Ward 26734 (HCM)
        ServiceOfferingResponse p1Offering = service.saveOffering(
                null,
                new OfferingInput(
                        ProviderDataInitializer.PROVIDER_1_ID,
                        "Sửa máy lạnh HCM Tỉnh",
                        "AC_CLEANING_MAINTENANCE",
                        "Province coverage",
                        200_000L,
                        60,
                        false,
                        ServicePriceType.QUOTE_REQUIRED,
                        120_000L,
                        InspectionFeePolicy.CREDIT_FULL,
                        14),
                adminActor);
        assertThat(p1Offering.priceType()).isEqualTo(ServicePriceType.QUOTE_REQUIRED);
        assertThat(p1Offering.inspectionFee()).isEqualTo(120_000L);
        assertThat(p1Offering.priceVersion()).isEqualTo(1);

        ServiceOfferingResponse p2Offering = service.saveOffering(
                null,
                new OfferingInput(
                        ProviderDataInitializer.PROVIDER_2_ID,
                        "Sửa máy lạnh Phường Bến Nghé",
                        "AC_CLEANING_MAINTENANCE",
                        "Ward coverage",
                        220_000L,
                        60,
                        false,
                        ServicePriceType.FIXED,
                        null,
                        InspectionFeePolicy.NO_FEE,
                        14),
                adminActor);

        service.replaceOfferingCoverage(
                p1Offering.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                adminActor);
        service.replaceOfferingCoverage(
                p2Offering.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("26734", "WARD", true))),
                adminActor);
        service.saveOffering(p1Offering.id(), new OfferingInput(null, null, null, null, null, null, true), adminActor);
        service.saveOffering(p2Offering.id(), new OfferingInput(null, null, null, null, null, null, true), adminActor);

        // Querying HCM + Ward 26734 returns both, with exact WARD match ranked before PROVINCE match
        List<ServiceOfferingResponse> hcmEligible = service.listEligibleOfferings(
                "AC_CLEANING_MAINTENANCE", "79", "26734");
        assertThat(hcmEligible).extracting(ServiceOfferingResponse::id)
                .containsExactly(p2Offering.id(), p1Offering.id());

        // Querying Hanoi (Province 01) excludes both HCM offerings
        assertThat(service.listEligibleOfferings("AC_CLEANING_MAINTENANCE", "01", "00001")).isEmpty();

        // Updating price increments priceVersion
        ServiceOfferingResponse updatedP1 = service.saveOffering(
                p1Offering.id(),
                new OfferingInput(null, null, null, null, 250_000L, null, null, null, 150_000L),
                adminActor);
        assertThat(updatedP1.priceVersion()).isEqualTo(2);
    }

    @Test
    void deactivatingCategoryBlocksNewOfferingsActivationsAndSpecialtiesWhilePreservingExistingRecords() {
        ActorContext adminActor = new ActorContext(
                "admin-user",
                AccessMode.PERSONAL,
                null,
                Set.of(RbacConstants.ROLE_ADMIN),
                Set.of(),
                Set.of(),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE, RbacConstants.PERM_TECHNICIAN_MANAGE));

        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        String catCode = "CUSTOM_CAT_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        var cat = categoryService.createCategory(
                new CreateServiceCategoryRequest(
                        catCode, "Danh mục thử nghiệm", "Test", null, null, "wrench", 99, true, false, 7, 45, 14, null, null),
                "admin-1");

        ServiceOfferingResponse activeOffering = service.saveOffering(
                null,
                new OfferingInput(
                        ProviderDataInitializer.PROVIDER_1_ID,
                        "Dịch vụ thử nghiệm",
                        catCode,
                        "Mô tả",
                        180_000L,
                        45,
                        false,
                        ServicePriceType.FIXED,
                        null,
                        InspectionFeePolicy.NO_FEE,
                        14),
                adminActor);
        UUID activeOfferingId = activeOffering.id();
        service.replaceOfferingCoverage(
                activeOfferingId,
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                adminActor);
        activeOffering = service.saveOffering(
                activeOfferingId,
                new OfferingInput(null, null, null, null, null, null, true),
                adminActor);
        assertThat(activeOffering.active()).isTrue();

        TechnicianResponse tech = service.saveTechnician(
                null,
                new TechnicianInput(
                        ProviderDataInitializer.PROVIDER_1_ID,
                        "tech-cat-" + UUID.randomUUID().toString().substring(0, 6),
                        "KTV Test",
                        List.of(catCode),
                        3,
                        "ACTIVE"),
                adminActor);

        // Admin deactivates category
        categoryService.updateCategoryStatus(cat.id(), false, null);

        // Public catalog hides existing active offering in deactivated category
        assertThat(service.listEligibleOfferings(catCode, "79", null)).isEmpty();
        assertThat(service.offeringsPage(catCode, null, null, false, 1, 20).items()).isEmpty();

        // Creating new offering in deactivated category is blocked
        assertThatThrownBy(() -> service.saveOffering(
                null,
                new OfferingInput(
                        ProviderDataInitializer.PROVIDER_1_ID,
                        "Dịch vụ mới bị chặn",
                        catCode,
                        null,
                        100_000L,
                        30,
                        false),
                adminActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // Editing price/description on already-active offering succeeds without mutating active flag
        ServiceOfferingResponse edited = service.saveOffering(
                activeOfferingId,
                new OfferingInput(null, null, null, "Mô tả cập nhật", 210_000L, null, null),
                adminActor);
        assertThat(edited.active()).isTrue();
        assertThat(edited.basePrice()).isEqualTo(210_000L);

        // Deactivating offering then attempting false->true reactivation fails while category is inactive
        service.saveOffering(activeOfferingId, new OfferingInput(null, null, null, null, null, null, false), adminActor);
        assertThatThrownBy(() -> service.saveOffering(
                activeOfferingId,
                new OfferingInput(null, null, null, null, null, null, true),
                adminActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("CONFLICT");

        // Existing technician retains historical inactive specialty on edit, while adding a new unknown specialty fails
        TechnicianResponse updatedTech = service.saveTechnician(
                tech.id(),
                new TechnicianInput(null, null, "KTV Test Updated", List.of(catCode, "PLUMBING"), 4, "ACTIVE"),
                adminActor);
        assertThat(updatedTech.specialties()).containsExactlyInAnyOrder(catCode, "PLUMBING");

        assertThatThrownBy(() -> service.saveTechnician(
                tech.id(),
                new TechnicianInput(null, null, null, List.of(catCode, "UNKNOWN_CAT"), null, null),
                adminActor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("VALIDATION_FAILED");
    }

    private static ActorContext personalActor(String userId) {
        return new ActorContext(userId, AccessMode.PERSONAL, null,
                Set.of(), Set.of(), Set.of(), Set.of());
    }
}
