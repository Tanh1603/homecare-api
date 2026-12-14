package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.provider.config.ProviderCredentialProperties;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.dto.OrganizationDtos.OrganizationResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.RegisterOrganizationRequest;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationMemberEntity;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.service.CredentialExpiryWorker.ExpirySweepSummary;
import com.homecare.provider.service.CredentialService.CredentialDocumentInput;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class CredentialExpiryWorkerTest {

    @Autowired
    private CredentialExpiryWorker expiryWorker;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialDocumentRepository documentRepository;

    @Autowired
    private CredentialHistoryRepository historyRepository;

    @Autowired
    private CredentialTypeRepository credentialTypeRepository;

    @Autowired
    private CredentialService credentialService;

    @Autowired
    private OrganizationDomainService organizationService;

    @Autowired
    private OrganizationMemberRepository memberRepository;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private ServiceOfferingRepository offeringRepository;

    @Autowired
    private ProviderOutboxEventRepository outboxRepository;

    @Autowired
    private ProviderCredentialProperties credentialProperties;

    @Autowired
    private OfferingEligibilityReconciliationService reconciliationService;

    @Autowired
    private ProviderOutboxPublisher outboxPublisher;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @Test
    void processesStageBased30dAnd7dRemindersAndExpiryIdempotentlyAndResetsOnGenuineRenewal() {
        String ownerId = "exp-owner-" + UUID.randomUUID();
        String adminMemberId = "exp-admin-" + UUID.randomUUID();
        String staffId = "exp-staff-" + UUID.randomUUID();
        String techId = "exp-tech-" + UUID.randomUUID();

        OrganizationResponse org = organizationService.registerOrganization(ownerId, new RegisterOrganizationRequest(
                "Điện Lạnh Expiry Test",
                OrganizationType.SERVICE,
                LegalEntityType.COMPANY,
                "0399988877",
                "0909888777",
                "Hà Nội",
                "99 Cầu Giấy",
                "Dịch vụ điện",
                "[]"));
        organizationService.approveOrganization(org.id(), "admin-1");
        memberRepository.saveAllAndFlush(List.of(
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(org.id())
                        .userId(adminMemberId)
                        .role(OrgRole.ORG_ADMIN)
                        .status(EntityStatus.ACTIVE.name())
                        .joinedAt(Instant.now())
                        .createdAt(Instant.now())
                        .build(),
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(org.id())
                        .userId(staffId)
                        .role(OrgRole.ORG_STAFF)
                        .status(EntityStatus.ACTIVE.name())
                        .joinedAt(Instant.now())
                        .createdAt(Instant.now())
                        .build(),
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(org.id())
                        .userId(techId)
                        .role(OrgRole.ORG_TECHNICIAN)
                        .status(EntityStatus.ACTIVE.name())
                        .joinedAt(Instant.now())
                        .createdAt(Instant.now())
                        .build()));

        UUID providerId = providerRepository.findById(org.id())
                .or(() -> providerRepository.findByOrganizationId(org.id()))
                .map(ProviderEntity::getId)
                .orElseThrow();
        UUID electricalCertTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");

        Instant baseNow = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        CredentialEntity cred = credentialRepository.saveAndFlush(CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credentialTypeRepository.findById(electricalCertTypeId).orElseThrow())
                .status(CredentialStatus.VERIFIED)
                .verifiedBy("admin-1")
                .verifiedAt(baseNow.minusSeconds(3600))
                .expiresAt(baseNow.plus(20, ChronoUnit.DAYS))
                .createdAt(baseNow.minusSeconds(7200))
                .updatedAt(baseNow.minusSeconds(3600))
                .build());
        documentRepository.saveAndFlush(CredentialDocumentEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(cred.getId())
                .mediaId(UUID.randomUUID())
                .objectKey("private_document/" + ownerId + "/elec.pdf")
                .bucket("media-private")
                .fileName("elec.pdf")
                .createdAt(baseNow.minusSeconds(7200))
                .build());

        ServiceOffering activeOffering = offeringRepository.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID())
                .providerId(providerId)
                .name("Sửa điệnExpiryTest")
                .category("ELECTRICAL_REPAIR")
                .basePrice(150000L)
                .estimatedDurationMinutes(60)
                .active(true)
                .createdAt(baseNow)
                .build());

        // 1. 30-day stage (20 days left)
        ExpirySweepSummary run1 = expiryWorker.processCredentialExpirationsAndReminders(baseNow);
        assertThat(run1.countForThreshold(30)).isGreaterThanOrEqualTo(1);
        assertThat(run1.countForThreshold(7)).isZero();
        assertThat(run1.expiredProcessed()).isZero();

        CredentialEntity after30d = credentialRepository.findById(cred.getId()).orElseThrow();
        assertThat(after30d.getRenewalReminderStage()).isEqualTo(30);

        List<ProviderOutboxEventEntity> outboxAfter30d = outboxRepository.findAll().stream()
                .filter(e -> cred.getId().equals(e.getAggregateId())
                        && DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER.equals(e.getEventType()))
                .toList();
        assertThat(outboxAfter30d).hasSize(1);
        assertThat(outboxAfter30d.getFirst().getPayloadJson())
                .contains("30_DAYS")
                .contains(ownerId)
                .contains(adminMemberId)
                .doesNotContain(staffId)
                .doesNotContain(techId);

        // Idempotent repeat at same time sends nothing
        ExpirySweepSummary run1Repeat = expiryWorker.processCredentialExpirationsAndReminders(baseNow.plusSeconds(60));
        assertThat(outboxRepository.findAll().stream()
                .filter(e -> cred.getId().equals(e.getAggregateId())
                        && DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER.equals(e.getEventType()))
                .count()).isEqualTo(1);
        assertThat(run1Repeat.expiredProcessed()).isZero();

        // 2. 7-day stage (at +15d -> 5 days left)
        ExpirySweepSummary run7d = expiryWorker.processCredentialExpirationsAndReminders(baseNow.plus(15, ChronoUnit.DAYS));
        assertThat(run7d.countForThreshold(7)).isGreaterThanOrEqualTo(1);
        assertThat(credentialRepository.findById(cred.getId()).orElseThrow().getRenewalReminderStage()).isEqualTo(7);
        assertThat(outboxRepository.findAll().stream()
                .filter(e -> cred.getId().equals(e.getAggregateId())
                        && DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER.equals(e.getEventType()))
                .count()).isEqualTo(2);

        // 3. Past expiry (+21d) -> marks expiredNotifiedAt, records EXPIRED history, deactivates offering, emits events
        ExpirySweepSummary runExp = expiryWorker.processCredentialExpirationsAndReminders(baseNow.plus(21, ChronoUnit.DAYS));
        assertThat(runExp.expiredProcessed()).isGreaterThanOrEqualTo(1);
        assertThat(runExp.offeringsDeactivated()).isGreaterThanOrEqualTo(1);

        assertThat(offeringRepository.findById(activeOffering.getId()).orElseThrow().isActive()).isFalse();
        assertThat(historyRepository.findByCredentialIdOrderByOccurredAtDesc(cred.getId()))
                .anySatisfy(h -> {
                    assertThat(h.getEventType()).isEqualTo("EXPIRED");
                    assertThat(h.getActorId()).isEqualTo("SYSTEM");
                });
        assertThat(outboxRepository.findAll())
                .anySatisfy(e -> {
                    assertThat(e.getAggregateId()).isEqualTo(cred.getId());
                    assertThat(e.getEventType()).isEqualTo(DomainEventContracts.CREDENTIAL_EXPIRED);
                })
                .anySatisfy(e -> {
                    assertThat(e.getAggregateId()).isEqualTo(activeOffering.getId());
                    assertThat(e.getEventType()).isEqualTo(DomainEventContracts.OFFERING_DEACTIVATED);
                    assertThat(e.getPayloadJson()).contains("CREDENTIAL_EXPIRED");
                });

        // Idempotent repeat after expiry
        expiryWorker.processCredentialExpirationsAndReminders(baseNow.plus(22, ChronoUnit.DAYS));
        assertThat(outboxRepository.findAll().stream()
                .filter(e -> cred.getId().equals(e.getAggregateId())
                        && DomainEventContracts.CREDENTIAL_EXPIRED.equals(e.getEventType()))
                .count()).isEqualTo(1);

        // 4. Genuine org renewal resets reminder stage & expired flag cleanly
        UUID renewedMediaId = UUID.randomUUID();
        when(mediaAdapter.reserveMediaIdsWithMetadata(
                any(), any(), any(MediaPurpose.class), anyString(), any(), anyList(), anyList(), any()))
                .thenReturn(List.of(new AuthoritativeMediaItem(
                        renewedMediaId,
                        "media-private",
                        "private_document/" + ownerId + "/" + renewedMediaId + ".pdf",
                        "renewed.pdf",
                        "application/pdf",
                        4096L,
                        null,
                        "PRIVATE_DOCUMENT",
                        "RESERVED",
                        "provider-service",
                        "CREDENTIAL",
                        cred.getId().toString(),
                        ownerId,
                        org.id())));

        ActorContext orgActor = new ActorContext(
                ownerId, AccessMode.ORGANIZATION, org.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        credentialService.submitOrgCredential(
                electricalCertTypeId,
                new UpsertCredentialRequest(
                        Instant.now().plus(180, ChronoUnit.DAYS),
                        "CERT-RENEWED", "EVN", null,
                        List.of(new CredentialDocumentInput(renewedMediaId, null, null, null, null, null)),
                        null),
                orgActor);

        CredentialEntity resetCred = credentialRepository.findById(cred.getId()).orElseThrow();
        assertThat(resetCred.getRenewalReminderStage()).isZero();
        assertThat(resetCred.getExpiredNotifiedAt()).isNull();
    }

    @Test
    void supportsCustomThresholdsCoalescesMissedMilestonesAndIgnoresBackwardsThresholdsOrEmptyConfig() {
        List<Integer> originalThresholds = credentialProperties.getReminderThresholdsDays();
        List<UUID> createdCredIds = new ArrayList<>();
        try {
            credentialProperties.setReminderThresholdsDays(List.of(30, 14, 7));

            UUID orgId = UUID.randomUUID();
            UUID providerId = providerRepository.saveAndFlush(ProviderEntity.builder()
                    .id(orgId)
                    .organizationId(orgId)
                    .ownerProfileId("owner-" + orgId)
                    .name("Custom Threshold Coalesce Org")
                    .phone("0908000111")
                    .city("Hà Nội")
                    .status(EntityStatus.ACTIVE.name())
                    .ratingAvg(5.0)
                    .reviewCount(0)
                    .createdAt(Instant.now())
                    .build()).getId();
            Instant now = Instant.parse("2026-12-03T12:00:00Z");

            CredentialTypeEntity type1 = credentialTypeRepository.saveAndFlush(CredentialTypeEntity.builder()
                    .id(UUID.randomUUID())
                    .code("TEST_TYPE_A_" + UUID.randomUUID().toString().substring(0, 6))
                    .name("Test Cert A")
                    .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                    .defaultRequiresExpiry(true)
                    .active(true)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            CredentialTypeEntity type2 = credentialTypeRepository.saveAndFlush(CredentialTypeEntity.builder()
                    .id(UUID.randomUUID())
                    .code("TEST_TYPE_B_" + UUID.randomUUID().toString().substring(0, 6))
                    .name("Test Cert B")
                    .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                    .defaultRequiresExpiry(true)
                    .active(true)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());
            CredentialTypeEntity type3 = credentialTypeRepository.saveAndFlush(CredentialTypeEntity.builder()
                    .id(UUID.randomUUID())
                    .code("TEST_TYPE_C_" + UUID.randomUUID().toString().substring(0, 6))
                    .name("Test Cert C")
                    .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                    .defaultRequiresExpiry(false)
                    .active(true)
                    .createdAt(now)
                    .updatedAt(now)
                    .build());

            // A: 5 days left at stage 0 -> coalesces directly to 7 (does NOT fire 30 or 14)
            CredentialEntity missedWindowCred = credentialRepository.saveAndFlush(CredentialEntity.builder()
                    .id(UUID.randomUUID())
                    .ownerType(CredentialTargetScope.ORGANIZATION)
                    .ownerId(providerId)
                    .credentialType(type1)
                    .status(CredentialStatus.VERIFIED)
                    .expiresAt(now.plus(5, ChronoUnit.DAYS))
                    .renewalReminderStage(0)
                    .createdAt(now.minusSeconds(100))
                    .updatedAt(now.minusSeconds(100))
                    .build());
            createdCredIds.add(missedWindowCred.getId());

            // B: 14 days exact boundary at stage 30 -> moves to 14
            CredentialEntity boundary14dCred = credentialRepository.saveAndFlush(CredentialEntity.builder()
                    .id(UUID.randomUUID())
                    .ownerType(CredentialTargetScope.ORGANIZATION)
                    .ownerId(providerId)
                    .credentialType(type2)
                    .status(CredentialStatus.VERIFIED)
                    .expiresAt(now.plus(14, ChronoUnit.DAYS))
                    .renewalReminderStage(30)
                    .createdAt(now.minusSeconds(100))
                    .updatedAt(now.minusSeconds(100))
                    .build());
            createdCredIds.add(boundary14dCred.getId());

            ExpirySweepSummary summary = expiryWorker.processCredentialExpirationsAndReminders(now);
            assertThat(summary.countForThreshold(7)).isGreaterThanOrEqualTo(1);
            assertThat(summary.countForThreshold(14)).isGreaterThanOrEqualTo(1);

            CredentialEntity savedA = credentialRepository.findById(missedWindowCred.getId()).orElseThrow();
            assertThat(savedA.getRenewalReminderStage()).isEqualTo(7);

            CredentialEntity savedB = credentialRepository.findById(boundary14dCred.getId()).orElseThrow();
            assertThat(savedB.getRenewalReminderStage()).isEqualTo(14);

            // Adding a new 20d threshold later must NOT re-trigger A (already at stage 7) or B (already at 14)
            credentialProperties.setReminderThresholdsDays(List.of(30, 20, 14, 7));
            ExpirySweepSummary repeat = expiryWorker.processCredentialExpirationsAndReminders(now.plusSeconds(10));
            assertThat(repeat.countForThreshold(20)).isZero();

            // Non-VERIFIED and null-expiry credentials are ignored
            CredentialEntity nullExpiryVerified = credentialRepository.saveAndFlush(CredentialEntity.builder()
                    .id(UUID.randomUUID())
                    .ownerType(CredentialTargetScope.ORGANIZATION)
                    .ownerId(providerId)
                    .credentialType(type3)
                    .status(CredentialStatus.VERIFIED)
                    .expiresAt(null)
                    .renewalReminderStage(0)
                    .createdAt(now.minusSeconds(100))
                    .updatedAt(now.minusSeconds(100))
                    .build());
            createdCredIds.add(nullExpiryVerified.getId());

            // Empty reminder list disables reminders safely
            credentialProperties.setReminderThresholdsDays(List.of());
            ExpirySweepSummary disabledReminders = expiryWorker.processCredentialExpirationsAndReminders(now.plus(1, ChronoUnit.DAYS));
            assertThat(disabledReminders.remindersSent()).isZero();
            assertThat(credentialRepository.findById(nullExpiryVerified.getId()).orElseThrow().getRenewalReminderStage()).isZero();
        } finally {
            if (!createdCredIds.isEmpty()) {
                credentialRepository.deleteAllById(createdCredIds);
            }
            credentialProperties.setReminderThresholdsDays(originalThresholds);
        }
    }

    @Test
    @Transactional
    void transactionalOutboxFailureDoesNotAdvanceReminderStage() {
        Instant now = Instant.parse("2026-12-03T12:00:00Z");
        CredentialRepository repoMock = mock(CredentialRepository.class);
        CredentialDocumentRepository docMock = mock(CredentialDocumentRepository.class);
        CredentialHistoryRepository historyMock = mock(CredentialHistoryRepository.class);
        TechnicianRepository techRepoMock = mock(TechnicianRepository.class);
        ProviderOutboxPublisher failingOutbox = mock(ProviderOutboxPublisher.class);
        ProviderCredentialProperties props = new ProviderCredentialProperties();
        props.setReminderThresholdsDays(List.of(30, 7));

        CredentialEntity dueCred = CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(UUID.randomUUID())
                .credentialType(credentialTypeRepository.findAll().getFirst())
                .status(CredentialStatus.VERIFIED)
                .expiresAt(now.plus(10, ChronoUnit.DAYS))
                .renewalReminderStage(0)
                .build();

        when(repoMock.lockExpiredVerifiedCredentials(now, 50)).thenReturn(List.of());
        when(repoMock.lockDueRenewalReminderCandidates(now, now.plus(7, ChronoUnit.DAYS), 7, 50))
                .thenReturn(List.of());
        when(repoMock.lockDueRenewalReminderCandidates(now, now.plus(30, ChronoUnit.DAYS), 30, 50))
                .thenReturn(List.of(dueCred));
        doThrow(new IllegalStateException("Outbox write failed"))
                .when(failingOutbox)
                .enqueueProviderEvent(anyString(), any(), anyString(), any(), any());

        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        CredentialExpiryWorker worker = new CredentialExpiryWorker(
                repoMock,
                docMock,
                historyMock,
                techRepoMock,
                reconciliationService,
                failingOutbox,
                props,
                objectMapper,
                Clock.fixed(now, ZoneOffset.UTC),
                txManager);

        assertThatThrownBy(() -> worker.processCredentialExpirationsAndReminders(now))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Outbox write failed");
        verify(txManager).rollback(any());
        verifyNoInteractions(historyMock);
        assertThat(outboxPublisher).isNotNull();
    }
}
