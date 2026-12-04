package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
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
import com.homecare.provider.service.CredentialExpiryWorker.ExpirySweepSummary;
import com.homecare.provider.service.CredentialService.CredentialDocumentInput;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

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

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @Test
    void processes30d7dRemindersAndExpiryIdempotentlyAndResetsOnRenewal() {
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

        // 1. 30-day milestone (20 days left)
        ExpirySweepSummary run1 = expiryWorker.processCredentialExpirationsAndReminders(baseNow);
        assertThat(run1.reminders30dSent()).isGreaterThanOrEqualTo(1);
        assertThat(run1.reminders7dSent()).isZero();
        assertThat(run1.expiredProcessed()).isZero();

        CredentialEntity after30d = credentialRepository.findById(cred.getId()).orElseThrow();
        assertThat(after30d.getRenewalReminder30dSentAt()).isNotNull();
        assertThat(after30d.getRenewalReminder7dSentAt()).isNull();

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

        // 2. 7-day milestone (at +15d -> 5 days left)
        ExpirySweepSummary run7d = expiryWorker.processCredentialExpirationsAndReminders(baseNow.plus(15, ChronoUnit.DAYS));
        assertThat(run7d.reminders7dSent()).isGreaterThanOrEqualTo(1);
        assertThat(credentialRepository.findById(cred.getId()).orElseThrow().getRenewalReminder7dSentAt()).isNotNull();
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

        // 4. Org renewal submission resets notification tracking flags cleanly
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
        assertThat(resetCred.getRenewalReminder30dSentAt()).isNull();
        assertThat(resetCred.getRenewalReminder7dSentAt()).isNull();
        assertThat(resetCred.getExpiredNotifiedAt()).isNull();
    }
}
