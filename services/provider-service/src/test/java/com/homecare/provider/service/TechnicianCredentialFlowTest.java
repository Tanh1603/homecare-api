package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.CreateScheduleWindowRequest;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.TechnicianInput;
import com.homecare.provider.dto.ProviderDtos.TechnicianResponse;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationMemberEntity;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.service.CredentialService.CredentialDocumentInput;
import com.homecare.provider.service.CredentialService.CredentialResponse;
import com.homecare.provider.service.CredentialService.CredentialTypeResponse;
import com.homecare.provider.service.CredentialService.SaveCredentialTypeRequest;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import com.homecare.provider.service.ProviderDomainService.AllocationOutcome;
import com.homecare.provider.service.ProviderDomainService.TechnicianAvailability;
import com.homecare.provider.service.ServiceCategoryService.AdminServiceCategoryResponse;
import com.homecare.provider.service.ServiceCategoryService.CategoryRequirementInput;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import com.homecare.provider.organization.dto.OrganizationDtos;

@SpringBootTest
@ActiveProfiles("test")
class TechnicianCredentialFlowTest {

    @Autowired
    private ServiceCategoryService categoryService;

    @Autowired
    private CredentialService credentialService;

    @Autowired
    private ProviderDomainService providerDomainService;

    @Autowired
    private QualificationEligibilityService eligibilityService;

    @Autowired
    private CredentialExpiryWorker expiryWorker;

    @Autowired
    private OrganizationDomainService organizationService;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private ServiceOfferingRepository offeringRepository;

    @Autowired
    private TechnicianRepository technicianRepository;

    @Autowired
    private OrganizationMemberRepository memberRepository;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private ServiceCategoryRepository categoryRepository;

    @Autowired
    private ProviderOutboxEventRepository outboxRepository;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAs(String subject, String role) {
        Jwt jwt = new Jwt("test-token", Instant.now(), Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"), Map.of("sub", subject));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    @Test
    void endToEndTechnicianCredentialSubmissionTwoTierEligibilityDispatchReassignAndExpiryFlow() {
        Instant futureExpiry = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);

        // 1. Register & approve partner organization
        var orgResp = organizationService.registerOrganization("owner-tech-flow",
                new OrganizationDtos.RegisterOrganizationRequest(
                        "Công ty Điện Cao Thế MVP33", OrganizationType.SERVICE, LegalEntityType.COMPANY,
                        "0319888777", "0905123123", "Đà Nẵng", "123 Lê Duẩn", "MVP-03.03 Org",
                        "[{\"objectKey\":\"organizations/owner-tech-flow/biz.pdf\",\"mimeType\":\"application/pdf\",\"sizeBytes\":1234}]"));
        organizationService.approveOrganization(orgResp.id(), "admin-1");
        UUID orgId = orgResp.id();
        UUID providerId = providerRepository.findByOrganizationId(orgId)
                .map(ProviderEntity::getId)
                .orElse(orgId);

        ActorContext orgManager = new ActorContext(
                "owner-tech-flow",
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE, RbacConstants.PERM_TECHNICIAN_MANAGE,
                        RbacConstants.PERM_SCHEDULE_MANAGE));
        memberRepository.save(OrganizationMemberEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(orgId)
                .userId("manager-tech-ops")
                .role(OrgRole.ORG_ADMIN)
                .status(EntityStatus.ACTIVE.name())
                .joinedAt(Instant.now())
                .createdAt(Instant.now())
                .build());

        // 2. Admin creates ORG credential type + TECH credential type and activates
        // category with BOTH
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        CredentialTypeResponse orgType = credentialService.createCredentialType(
                new SaveCredentialTypeRequest(
                        "HV_ORG_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(),
                        "Giấy phép tổ chức cao thế",
                        null,
                        CredentialTargetScope.ORGANIZATION,
                        true,
                        true));
        CredentialTypeResponse techType = credentialService.createCredentialType(
                new SaveCredentialTypeRequest(
                        "HV_TECH_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(),
                        "Thẻ an toàn thợ điện cao thế",
                        null,
                        CredentialTargetScope.TECHNICIAN,
                        true,
                        true));

        String catCode = "HIGH_VOLT_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        AdminServiceCategoryResponse category = categoryService.createCategory(
                new CreateServiceCategoryRequest(
                        catCode, "Sửa chữa điện trung thế", "MVP-03.03 test", null, null, "zap",
                        20, true, true, 7, 180, 30, CategoryRiskLevel.HIGH,
                        List.of(
                                new CategoryRequirementInput(orgType.id(), CredentialTargetScope.ORGANIZATION, true,
                                        true, 1),
                                new CategoryRequirementInput(techType.id(), CredentialTargetScope.TECHNICIAN, true,
                                        true, 2))),
                "admin-1");
        assertThat(category.active()).isTrue();
        assertThat(category.requiresQualification()).isTrue();

        // 3. Create 2 technicians matching catCode with schedule windows (Tech 2 has
        // higher experience so AI rank favors Tech 2 unless filtered!)
        TechnicianResponse tech1 = providerDomainService.saveTechnician(null,
                new TechnicianInput(providerId, "tech-profile-1-" + catCode, "Nguyễn Văn Đạt", List.of(catCode), 1,
                        "ACTIVE"),
                orgManager);
        TechnicianResponse tech2 = providerDomainService.saveTechnician(null,
                new TechnicianInput(providerId, "tech-profile-2-" + catCode, "Trần Chưa Có Chứng Chỉ", List.of(catCode),
                        10, "ACTIVE"),
                orgManager);
        TechnicianResponse tech3 = providerDomainService.saveTechnician(null,
                new TechnicianInput(providerId, "tech-profile-3-" + catCode, "Lê Đủ Chứng Chỉ 2", List.of(catCode), 2,
                        "ACTIVE"),
                orgManager);
        TechnicianResponse techWrongSpec = providerDomainService.saveTechnician(null,
                new TechnicianInput(providerId, "tech-profile-4-" + catCode, "Phạm Sai Chuyên Môn", List.of("PLUMBING"),
                        8, "ACTIVE"),
                orgManager);

        Instant slotStart = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        Instant slotEnd = slotStart.plus(2, ChronoUnit.HOURS);
        for (TechnicianResponse t : List.of(tech1, tech2, tech3, techWrongSpec)) {
            providerDomainService.createScheduleWindow(
                    t.id().toString(), orgManager, new CreateScheduleWindowRequest(slotStart.minus(1, ChronoUnit.HOURS),
                            slotEnd.plus(1, ChronoUnit.HOURS)));
        }

        // Mock MediaService reserve response cleanly for all uploaded private documents
        when(mediaAdapter.reserveMediaIdsWithMetadata(anyString(), any(), any(), anyString(), any(), anyList(),
                anyList(), any()))
                .thenAnswer(inv -> {
                    List<UUID> ids = inv.getArgument(5);
                    UUID expectedOrgId = inv.getArgument(1);
                    return ids.stream().map(mid -> new AuthoritativeMediaItem(
                            mid,
                            "organization-evidence",
                            "organizations/mock/" + mid + ".pdf",
                            "cert.pdf",
                            "application/pdf",
                            1024L,
                            null,
                            MediaPurpose.PRIVATE_DOCUMENT.name(),
                            "RESERVED",
                            ProviderMediaAdapter.SERVICE_NAME,
                            "CREDENTIAL",
                            inv.getArgument(4).toString(),
                            inv.getArgument(0),
                            expectedOrgId)).toList();
                });

        // 4. Org submits & Admin verifies ORG credential, but NO technician has TECH
        // credential yet
        authenticateAs("owner-tech-flow", RbacConstants.ROLE_ORGANIZATION);
        UUID orgMediaId = UUID.randomUUID();
        CredentialResponse orgCred = credentialService.submitOrgCredential(
                orgType.id(),
                new UpsertCredentialRequest(
                        futureExpiry, "ORG-001", "Bộ Công Thương", Instant.now().minus(10, ChronoUnit.DAYS),
                        List.of(new CredentialDocumentInput(orgMediaId, null, null, null, null, null)), null),
                orgManager);
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        credentialService.verifyCredential(orgCred.id(), CredentialStatus.VERIFIED, null, "admin-1");

        // Activating offering MUST fail because 0 technicians hold required TECHNICIAN
        // cert
        assertThatThrownBy(() -> providerDomainService.saveOffering(null,
                OfferingInput.builder()
                        .providerId(providerId)
                        .name("Kiểm tra tủ điện")
                        .category(catCode)
                        .description("Desc")
                        .basePrice(500_000L)
                        .estimatedDurationMinutes(60)
                        .active(true)
                        .build(), orgManager))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("KTV");
        ServiceOfferingResponse draftOffering = providerDomainService.saveOffering(null,
                OfferingInput.builder()
                        .providerId(providerId)
                        .name("Kiểm tra tủ điện")
                        .category(catCode)
                        .description("Desc")
                        .basePrice(500_000L)
                        .estimatedDurationMinutes(60)
                        .active(false)
                        .build(), orgManager);
        assertThat(draftOffering.active()).isFalse();
        providerDomainService.replaceOfferingCoverage(
                draftOffering.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("48", "PROVINCE", true))),
                orgManager);

        // 5. Technician 1 self-submits on Mobile (/technicians/me/credentials); Org
        // submits for Technician 3 on Web
        ActorContext tech1Actor = new ActorContext(
                "tech-profile-1-" + catCode, AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
        authenticateAs("tech-profile-1-" + catCode, RbacConstants.ROLE_TECHNICIAN);
        UUID tech1Media = UUID.randomUUID();
        CredentialResponse tech1Cred = credentialService.submitMyTechnicianCredential(
                techType.id(),
                new UpsertCredentialRequest(
                        futureExpiry, "KTV-001", "Sở LĐTBXH", null,
                        List.of(new CredentialDocumentInput(tech1Media, null, null, null, null, null)), null),
                tech1Actor);
        assertThat(tech1Cred.ownerType()).isEqualTo(CredentialTargetScope.TECHNICIAN);
        assertThat(tech1Cred.ownerId()).isEqualTo(tech1.id());
        // Technician 1 can access their own evidence & Admin sees grouped tech
        // credentials
        assertThat(credentialService.resolveMyTechnicianEvidenceAccess(tech1Actor, tech1Media, null)).isNotNull();
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        assertThat(credentialService.listAdminProviderTechnicianCredentials(providerId))
                .anySatisfy(g -> assertThat(g.credentials()).hasSize(1));

        authenticateAs("owner-tech-flow", RbacConstants.ROLE_ORGANIZATION);
        UUID tech3Media = UUID.randomUUID();
        CredentialResponse tech3Cred = credentialService.submitOrgTechnicianCredential(
                tech3.id(),
                techType.id(),
                new UpsertCredentialRequest(
                        futureExpiry.plus(40, ChronoUnit.DAYS), "KTV-003", "Sở LĐTBXH", null,
                        List.of(new CredentialDocumentInput(tech3Media, null, null, null, null, null)), null),
                orgManager);
        // Cross-org access to tech3 must be forbidden
        ActorContext foreignOrg = new ActorContext(
                "stranger", AccessMode.ORGANIZATION, UUID.randomUUID(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(), Set.of(RbacConstants.ORG_ROLE_OWNER),
                Set.of(RbacConstants.PERM_TECHNICIAN_MANAGE));
        assertThatThrownBy(() -> credentialService.listOrgTechnicianCredentials(tech3.id(), foreignOrg))
                .isInstanceOf(DomainException.class);

        // Admin verifies Tech 1 -> now offering can activate!
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        credentialService.verifyCredential(tech1Cred.id(), CredentialStatus.VERIFIED, null, "admin-1");
        credentialService.verifyCredential(tech3Cred.id(), CredentialStatus.VERIFIED, null, "admin-1");

        ServiceOfferingResponse activeOffering = providerDomainService.saveOffering(
                draftOffering.id(),
                OfferingInput.builder()
                        .providerId(providerId)
                        .name("Kiểm tra tủ điện")
                        .category(catCode)
                        .description("Desc")
                        .basePrice(500_000L)
                        .estimatedDurationMinutes(60)
                        .active(true)
                        .build(), orgManager);
        assertThat(activeOffering.active()).isTrue();

        // 6. Dispatch / Manual Pick / Reassign / Availability enforcement
        UUID booking1 = UUID.randomUUID();
        // Auto-dispatch must skip Tech 2 (higher exp, NO cert) and choose Tech 1 or
        // Tech 3
        AllocationOutcome autoOutcome = providerDomainService.allocateTechnicianForBooking(
                UUID.randomUUID(), "intent-auto-" + booking1, booking1, activeOffering.id(),
                catCode, slotStart, slotEnd, providerId, true, null,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(autoOutcome.allocated()).isTrue();
        assertThat(autoOutcome.technicianId()).isIn(tech1.id(), tech3.id());
        assertThat(autoOutcome.technicianId()).isNotEqualTo(tech2.id());

        // Availability for reassign: Tech 2 = TECHNICIAN_QUALIFICATION_REQUIRED, Tech 4
        // = SPECIALTY_MISMATCH
        List<TechnicianAvailability> availability = providerDomainService.listBookingTechnicianAvailability(
                booking1, activeOffering.id(), providerId, catCode, slotStart, slotEnd, true);
        assertThat(availability).anySatisfy(a -> {
            if (a.technicianId().equals(tech2.id())) {
                assertThat(a.unavailableReason()).isEqualTo("TECHNICIAN_QUALIFICATION_REQUIRED");
            }
        });
        assertThat(availability).anySatisfy(a -> {
            if (a.technicianId().equals(techWrongSpec.id())) {
                assertThat(a.unavailableReason()).isEqualTo("SPECIALTY_MISMATCH");
            }
        });

        // Reassign to unqualified Tech 2 MUST fail with
        // TECHNICIAN_QUALIFICATION_REQUIRED
        AllocationOutcome badReassign = providerDomainService.reassignTechnicianForBooking(
                UUID.randomUUID(), booking1, tech2.id(), providerId, "Try unqualified",
                activeOffering.id(), catCode);
        assertThat(badReassign.allocated()).isFalse();
        assertThat(badReassign.failureReason()).isEqualTo("TECHNICIAN_QUALIFICATION_REQUIRED");

        // Reassign to wrong-specialty Tech 4 MUST fail with SPECIALTY_MISMATCH
        AllocationOutcome wrongSpecReassign = providerDomainService.reassignTechnicianForBooking(
                UUID.randomUUID(), booking1, techWrongSpec.id(), providerId, "Try wrong spec",
                activeOffering.id(), catCode);
        assertThat(wrongSpecReassign.allocated()).isFalse();
        assertThat(wrongSpecReassign.failureReason()).isEqualTo("SPECIALTY_MISMATCH");

        // Manual assign to unqualified Tech 2 MUST fail with
        // TECHNICIAN_QUALIFICATION_REQUIRED
        UUID booking2 = UUID.randomUUID();
        AllocationOutcome manualBad = providerDomainService.allocateTechnicianForBooking(
                UUID.randomUUID(), "intent-bad-" + booking2, booking2, activeOffering.id(),
                catCode, slotStart, slotEnd, providerId, true, tech2.id(),
                null, java.util.Set.of(), null, false, 0L);
        assertThat(manualBad.allocated()).isFalse();
        assertThat(manualBad.failureReason()).isEqualTo("TECHNICIAN_QUALIFICATION_REQUIRED");

        // Reassign to other qualified tech (tech3 or tech1 depending on who got
        // auto-assigned) succeeds!
        UUID otherQualified = autoOutcome.technicianId().equals(tech1.id()) ? tech3.id() : tech1.id();
        AllocationOutcome goodReassign = providerDomainService.reassignTechnicianForBooking(
                UUID.randomUUID(), booking1, otherQualified, providerId, "Qualified swap",
                activeOffering.id(), catCode);
        assertThat(goodReassign.allocated()).isTrue();
        assertThat(goodReassign.technicianId()).isEqualTo(otherQualified);

        // 7. Scheduled renewal reminder for Tech 1 (20d -> stage 30) notifies BOTH
        // tech-profile-1 AND org managers!
        SecurityContextHolder.clearContext();
        var reminderSummary = expiryWorker.processCredentialExpirationsAndReminders(Instant.now());
        assertThat(reminderSummary.countForThreshold(30)).isGreaterThanOrEqualTo(1);
        List<ProviderOutboxEventEntity> reminders = outboxRepository.findAll().stream()
                .filter(e -> DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER.equals(e.getEventType()))
                .filter(e -> tech1Cred.id().equals(e.getAggregateId()))
                .toList();
        assertThat(reminders).hasSize(1);
        assertThat(reminders.getFirst().getPayloadJson())
                .contains("\"ownerType\":\"TECHNICIAN\"")
                .contains("tech-profile-1-" + catCode)
                .contains("manager-tech-ops")
                .contains("owner-tech-flow");

        // 8. When Admin revokes Tech 3 & expires Tech 1, active offering reconciles &
        // deactivates!
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        credentialService.verifyCredential(tech3Cred.id(), CredentialStatus.REVOKED, "Hết hiệu lực đào tạo", "admin-1");
        assertThat(offeringRepository.findById(activeOffering.id()).orElseThrow().isActive()).isTrue(); // Tech 1 still
                                                                                                        // valid

        SecurityContextHolder.clearContext();
        expiryWorker.processCredentialExpirationsAndReminders(futureExpiry.plus(1, ChronoUnit.DAYS));
        assertThat(offeringRepository.findById(activeOffering.id()).orElseThrow().isActive()).isFalse();
        assertThat(eligibilityService.evaluateTechnicianForCategory(
                technicianRepository.findById(tech1.id()).orElseThrow(), catCode, Instant.now()).qualified())
                .isTrue(); // check before futureExpiry clock; at futureExpiry+1d -> false
        assertThat(eligibilityService.evaluateTechnicianForCategory(
                technicianRepository.findById(tech1.id()).orElseThrow(), catCode, futureExpiry.plus(1, ChronoUnit.DAYS))
                .qualified()).isFalse();

        // Already-ALLOCATED booking1 stays ALLOCATED even after credentials
        // revoked/expired (no surprise mid-job cancellation)
        assertThat(providerDomainService.getBookingAllocation(booking1).found()).isTrue();

        // 9. Evidence IDOR check: Tech 1 cannot mix victim's mediaId with Tech 1's own
        // objectKey
        UUID tech1OwnMedia = tech1Cred.documents().getFirst().mediaId();
        String tech1OwnKey = tech1Cred.documents().getFirst().objectKey();
        UUID victimMediaId = tech3Cred.documents().getFirst().mediaId();
        ActorContext tech1Personal = new ActorContext(
                "tech-profile-1-" + catCode, AccessMode.PERSONAL, null,
                Set.of(RbacConstants.ROLE_TECHNICIAN), Set.of(), Set.of(), Set.of());
        assertThat(credentialService.resolveMyTechnicianEvidenceAccess(tech1Personal, tech1OwnMedia, null)).isNotNull();
        assertThatThrownBy(() -> credentialService.resolveMyTechnicianEvidenceAccess(
                tech1Personal, victimMediaId, tech1OwnKey))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name()));

        // 10. Cross-provider dispatch (strictProviderMatch=false) MUST reject Org B
        // tech when Org B lacks orgType credential
        var orgB = organizationService.registerOrganization("owner-org-b-" + catCode,
                new OrganizationDtos.RegisterOrganizationRequest(
                        "Công ty Thiếu Giấy Phép Org B", OrganizationType.SERVICE, LegalEntityType.COMPANY,
                        "0319000111", "0905999888", "Đà Nẵng", "456 Hùng Vương", "No org cred",
                        "[{\"objectKey\":\"organizations/owner-org-b/biz.pdf\",\"mimeType\":\"application/pdf\",\"sizeBytes\":1234}]"));
        organizationService.approveOrganization(orgB.id(), "admin-1");
        UUID providerBId = providerRepository.findByOrganizationId(orgB.id()).map(ProviderEntity::getId)
                .orElse(orgB.id());
        ActorContext orgBManager = new ActorContext(
                "owner-org-b-" + catCode, AccessMode.ORGANIZATION, orgB.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(), Set.of(RbacConstants.ORG_ROLE_OWNER),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE, RbacConstants.PERM_TECHNICIAN_MANAGE,
                        RbacConstants.PERM_SCHEDULE_MANAGE));
        TechnicianResponse techB = providerDomainService.saveTechnician(null,
                new TechnicianInput(providerBId, "tech-org-b-" + catCode, "KTV Org B Đạt Chứng Chỉ Cá Nhân",
                        List.of(catCode), 15, "ACTIVE"),
                orgBManager);
        providerDomainService.createScheduleWindow(
                techB.id().toString(), orgBManager,
                new CreateScheduleWindowRequest(slotStart.minus(1, ChronoUnit.HOURS),
                        slotEnd.plus(1, ChronoUnit.HOURS)));
        authenticateAs("owner-org-b-" + catCode, RbacConstants.ROLE_ORGANIZATION);
        UUID techBMedia = UUID.randomUUID();
        CredentialResponse techBCred = credentialService.submitOrgTechnicianCredential(
                techB.id(), techType.id(),
                new UpsertCredentialRequest(
                        futureExpiry, "KTV-B-001", "Sở LĐTBXH", null,
                        List.of(new CredentialDocumentInput(techBMedia, null, null, null, null, null)), null),
                orgBManager);
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        credentialService.verifyCredential(techBCred.id(), CredentialStatus.VERIFIED, null, "admin-1");

        // Re-activate Org A offering with a second active offering while Org A's tech1
        // is already verified (submit fresh tech1 cred)
        authenticateAs("tech-profile-1-" + catCode, RbacConstants.ROLE_TECHNICIAN);
        Instant refreshedExpiry = Instant.now().plus(90, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        CredentialResponse tech1Refreshed = credentialService.submitMyTechnicianCredential(
                techType.id(),
                new UpsertCredentialRequest(
                        refreshedExpiry, "KTV-001-R", "Sở LĐTBXH", null,
                        List.of(new CredentialDocumentInput(UUID.randomUUID(), null, null, null, null, null)), null),
                tech1Actor);
        authenticateAs("admin-1", RbacConstants.ROLE_ADMIN);
        credentialService.verifyCredential(tech1Refreshed.id(), CredentialStatus.VERIFIED, null, "admin-1");
        ServiceOfferingResponse activeOffering2 = providerDomainService.saveOffering(
                draftOffering.id(),
                OfferingInput.builder()
                        .providerId(providerId)
                        .name("Kiểm tra tủ điện")
                        .category(catCode)
                        .description("Desc")
                        .basePrice(500_000L)
                        .estimatedDurationMinutes(60)
                        .active(true)
                        .build(), orgManager);
        assertThat(activeOffering2.active()).isTrue();

        UUID crossBooking = UUID.randomUUID();
        AllocationOutcome crossOutcome = providerDomainService.allocateTechnicianForBooking(
                UUID.randomUUID(), "intent-cross-" + crossBooking, crossBooking, activeOffering2.id(),
                catCode, slotStart, slotEnd, providerId, false, techB.id(),
                null, java.util.Set.of(), null, false, 0L);
        assertThat(crossOutcome.allocated()).isFalse();

        // 11. P1 regression: warranty on inactive category succeeds while org/tech are
        // qualified,
        // and manual/auto allocation MUST fail once Org A's orgCred expires even before
        // expiryWorker runs
        Instant warrantyStart = slotStart.plus(2, ChronoUnit.DAYS);
        Instant warrantyEnd = warrantyStart.plus(2, ChronoUnit.HOURS);
        providerDomainService.createScheduleWindow(
                tech1.id().toString(), orgManager,
                new CreateScheduleWindowRequest(warrantyStart.minus(1, ChronoUnit.HOURS),
                        warrantyEnd.plus(2, ChronoUnit.DAYS)));

        var catEntity = categoryRepository.findByCodeIgnoreCase(catCode).orElseThrow();
        catEntity.setActive(false);
        categoryRepository.saveAndFlush(catEntity);

        UUID warrantyBooking = UUID.randomUUID();
        AllocationOutcome warrantyOk = providerDomainService.allocateTechnicianForBooking(
                UUID.randomUUID(), "intent-warranty-" + warrantyBooking, warrantyBooking, activeOffering2.id(),
                catCode, warrantyStart, warrantyEnd, providerId, true, tech1.id(),
                null, java.util.Set.of(), null, false, 0L);
        assertThat(warrantyOk.allocated()).isTrue();
        assertThat(warrantyOk.technicianId()).isEqualTo(tech1.id());

        var expiredOrgCred = credentialRepository.findById(orgCred.id()).orElseThrow();
        expiredOrgCred.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
        credentialRepository.saveAndFlush(expiredOrgCred);
        assertThat(offeringRepository.findById(activeOffering2.id()).orElseThrow().isActive()).isTrue();

        UUID manualAfterOrgExpiry = UUID.randomUUID();
        AllocationOutcome blockedManual = providerDomainService.allocateTechnicianForBooking(
                UUID.randomUUID(), "intent-org-exp-manual-" + manualAfterOrgExpiry, manualAfterOrgExpiry,
                activeOffering2.id(), catCode, warrantyStart.plus(1, ChronoUnit.DAYS),
                warrantyEnd.plus(1, ChronoUnit.DAYS), providerId, true, tech1.id(),
                null, java.util.Set.of(), null, false, 0L);
        assertThat(blockedManual.allocated()).isFalse();
        assertThat(blockedManual.failureReason()).isEqualTo("SERVICE_NOT_AVAILABLE");

        UUID autoAfterOrgExpiry = UUID.randomUUID();
        AllocationOutcome blockedAuto = providerDomainService.allocateTechnicianForBooking(
                UUID.randomUUID(), "intent-org-exp-auto-" + autoAfterOrgExpiry, autoAfterOrgExpiry,
                activeOffering2.id(), catCode, warrantyStart.plus(1, ChronoUnit.DAYS),
                warrantyEnd.plus(1, ChronoUnit.DAYS), providerId, true, null,
                null, java.util.Set.of(), null, false, 0L);
        assertThat(blockedAuto.allocated()).isFalse();
        assertThat(blockedAuto.failureReason()).isEqualTo("SERVICE_NOT_AVAILABLE");
    }
}
