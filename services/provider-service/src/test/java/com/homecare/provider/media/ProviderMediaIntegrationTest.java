package com.homecare.provider.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.StaleReservationInfo;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.organization.dto.OrganizationDtos.OrganizationResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.RegisterOrganizationRequest;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationMemberEntity;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.service.CredentialService;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import com.homecare.provider.service.ProviderDomainService;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class ProviderMediaIntegrationTest {

    @Autowired
    private ProviderMediaAdapter mediaAdapter;

    @Autowired
    private OrganizationDomainService organizationService;

    @Autowired
    private CredentialService credentialService;

    @Autowired
    private ProviderDomainService providerService;

    @Autowired
    private OrganizationRepository organizationRepository;

    @Autowired
    private OrganizationMemberRepository organizationMemberRepository;

    @Autowired
    private ProviderOutboxEventRepository outboxRepository;

    @Autowired
    private CredentialDocumentRepository credentialDocumentRepository;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialTypeRepository credentialTypeRepository;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HomecareSecurityProperties securityProperties;

    @MockitoBean
    private com.homecare.provider.organization.service.SupabaseRoleClient supabaseRoleClient;

    @Test
    void reservesAndEnqueuesMediaAttachedOutboxAndProtectsImmutableEvidence() {
        MediaInternalClient mockClient = mock(MediaInternalClient.class);
        when(mockClient.reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> ReserveMediaResponse.newBuilder()
                        .setReservationId(inv.getArgument(0).toString())
                        .build());

        ProviderMediaAdapter isolatedAdapter = new ProviderMediaAdapter(
                outboxRepository, objectMapper, securityProperties);
        isolatedAdapter.overrideClientForTest(mockClient);

        UUID orgId = UUID.randomUUID();
        UUID mediaId = UUID.randomUUID();
        String refs = "[{\"mediaId\":\"" + mediaId + "\",\"objectKey\":\"organizations/u1/doc.pdf\",\"bucket\":\"organization-evidence\"}]";

        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> isolatedAdapter.reserveAndEnqueueAttached(
                "u1", orgId, MediaPurpose.PRIVATE_DOCUMENT, "ORGANIZATION", orgId, refs, Instant.now()));

        ArgumentCaptor<UUID> resCaptor = ArgumentCaptor.forClass(UUID.class);
        verify(mockClient).reserveMedia(resCaptor.capture(), eq(List.of(mediaId)), eq("u1"), eq(orgId),
                eq("PRIVATE_DOCUMENT"), eq("provider-service"), eq("ORGANIZATION"), eq(orgId.toString()));

        UUID reservationId = resCaptor.getValue();
        ProviderOutboxEventEntity outbox = outboxRepository.findById(reservationId).orElseThrow();
        assertThat(outbox.getEventType()).isEqualTo(DomainEventContracts.MEDIA_ATTACHED);
        assertThat(outbox.getStatus()).isEqualTo(EntityStatus.PENDING.name());
        assertThat(outbox.getPayloadJson()).contains(mediaId.toString());

        // Transaction rollback triggers best-effort abortReservation and writes no outbox row
        UUID failResOrg = UUID.randomUUID();
        UUID media2 = UUID.randomUUID();
        String refs2 = "[{\"mediaId\":\"" + media2 + "\"}]";
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            isolatedAdapter.reserveAndEnqueueAttached(
                    "u1", failResOrg, MediaPurpose.PRIVATE_DOCUMENT, "ORGANIZATION", failResOrg, refs2, Instant.now());
            throw new IllegalStateException("Simulated DB failure");
        })).isInstanceOf(IllegalStateException.class);
        verify(mockClient).abortReservation(any(), eq(List.of(media2)), eq("provider_tx_rolled_back"));

        // Stale reservation sweeper uses outbox existence to prove commit vs abort
        UUID unCommittedRes = UUID.randomUUID();
        when(mockClient.listStaleReservations("provider-service", 100)).thenReturn(
                ListStaleReservationsResponse.newBuilder()
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(reservationId.toString())
                                .setOwnerEntityType("ORGANIZATION")
                                .setOwnerEntityId(orgId.toString())
                                .build())
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(unCommittedRes.toString())
                                .setOwnerEntityType("ORGANIZATION")
                                .setOwnerEntityId(failResOrg.toString())
                                .build())
                        .build());

        isolatedAdapter.reconcileStaleReservations();
        verify(mockClient).resolveReservation(reservationId, "COMMITTED", "provider-service", "ORGANIZATION", orgId.toString(), List.of());
        verify(mockClient).resolveReservation(unCommittedRes, "NOT_COMMITTED", "provider-service", "ORGANIZATION", failResOrg.toString(), List.of());
    }

    @Test
    void preservesLegacyRefsAndBlocksCrossOrgReserveAndImmutableDelete() {
        String ownerId = "legacy-owner-" + UUID.randomUUID();
        String legacyRefs = "[{\"documentType\":\"HOUSEHOLD_BUSINESS\",\"fileName\":\"hkd.pdf\",\"objectKey\":\"organizations/" + ownerId + "/hkd.pdf\"}]";
        OrganizationResponse org = organizationService.registerOrganization(ownerId, new RegisterOrganizationRequest(
                "Legacy Elec",
                OrganizationType.SERVICE,
                LegalEntityType.HOUSEHOLD_BUSINESS,
                "001090012345",
                "0901234567",
                "Hà Nội",
                "123 Kim Mã",
                "Dịch vụ",
                legacyRefs));
        assertThat(organizationRepository.findById(org.id())).isPresent();

        // Immutable attached org evidence cannot be deleted directly
        assertThatThrownBy(() -> organizationService.assertEvidenceDeletable(
                org.id(), ownerId, false, "organizations/" + ownerId + "/hkd.pdf"))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("immutable");

        // Option A: Credential submission cannot reuse org-level identityEvidenceRefs without mediaId
        organizationService.approveOrganization(org.id(), "admin-1");
        ActorContext actor = new ActorContext(
                ownerId, AccessMode.ORGANIZATION, org.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        UUID electricalCertTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");
        assertThatThrownBy(() -> credentialService.submitOrgCredential(
                electricalCertTypeId,
                new UpsertCredentialRequest(Instant.now().plusSeconds(86400 * 30L), null, null, null, null, legacyRefs),
                actor))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        // Cross-org gRPC error mapping check
        MediaInternalClient forbiddenClient = mock(MediaInternalClient.class);
        when(forbiddenClient.reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Wrong organization")));
        ProviderMediaAdapter failingAdapter = new ProviderMediaAdapter(
                outboxRepository, objectMapper, securityProperties);
        failingAdapter.overrideClientForTest(forbiddenClient);
        UUID foreignMedia = UUID.randomUUID();
        assertThatThrownBy(() -> failingAdapter.reserveAndEnqueueAttached(
                ownerId, org.id(), MediaPurpose.PRIVATE_DOCUMENT, "CATEGORY_QUALIFICATION",
                UUID.randomUUID(), "[{\"mediaId\":\"" + foreignMedia + "\"}]", Instant.now()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Wrong organization");
    }

    @Test
    void enforcesCrossOrgMediaAndObjectKeyIsolationAndResolvesStoredLegacyBucket() {
        String ownerA = "org-a-owner-" + UUID.randomUUID();
        String ownerB = "org-b-owner-" + UUID.randomUUID();
        String keyA = "organizations/" + ownerA + "/license-a.pdf";
        String injectedVictimKey = "organizations/" + ownerA + "/victim-cccd.pdf";
        UUID mediaA = UUID.randomUUID();

        OrganizationResponse orgA = organizationService.registerOrganization(ownerA, new RegisterOrganizationRequest(
                "Org A Services",
                OrganizationType.SERVICE,
                LegalEntityType.COMPANY,
                "0312345678",
                "0901234501",
                "Hà Nội",
                "10 Trần Phú",
                "Dịch vụ A",
                "[{\"documentType\":\"COMPANY\",\"fileName\":\"license-a.pdf\",\"objectKey\":\"" + keyA + "\",\"bucket\":\"private-docs\"}]"));
        organizationService.approveOrganization(orgA.id(), "admin-1");

        // Attacker orgB tries to inject ownerA's objectKey into identityEvidenceRefs during registration
        OrganizationResponse orgB = organizationService.registerOrganization(ownerB, new RegisterOrganizationRequest(
                "Org B Services",
                OrganizationType.SERVICE,
                LegalEntityType.COMPANY,
                "0312345679",
                "0901234502",
                "Hà Nội",
                "20 Trần Phú",
                "Dịch vụ B",
                "[{\"documentType\":\"COMPANY\",\"fileName\":\"victim-cccd.pdf\",\"objectKey\":\"" + injectedVictimKey + "\",\"bucket\":\"private-docs\"}]"));
        organizationService.approveOrganization(orgB.id(), "admin-1");

        // Org B cannot obtain a signed URL for victim key even though Org B wrote it into identityEvidenceRefs
        assertThatThrownBy(() -> organizationService.resolveAuthorizedEvidenceBucket(orgB.id(), ownerB, false, injectedVictimKey))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("does not belong");

        // Org B cannot submit ownerA's objectKey or mediaId to its credential
        ActorContext actorB = new ActorContext(
                ownerB, AccessMode.ORGANIZATION, orgB.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        UUID credTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");
        assertThatThrownBy(() -> credentialService.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        Instant.now().plusSeconds(86400 * 30L),
                        null, null, null, null,
                        "[{\"objectKey\":\"" + injectedVictimKey + "\"}]"),
                actorB))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Media Service");

        // Option A: Org A cannot submit its org-level KYC key without mediaId, but CAN resubmit a legacy key stored on THIS credential
        ActorContext actorA = new ActorContext(
                ownerA, AccessMode.ORGANIZATION, orgA.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        assertThatThrownBy(() -> credentialService.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        Instant.now().plusSeconds(86400 * 30L),
                        null, null, null, null,
                        "[{\"objectKey\":\"" + keyA + "\"}]"),
                actorA))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());

        UUID providerAId = providerRepository.findById(orgA.id())
                .or(() -> providerRepository.findByOrganizationId(orgA.id()))
                .orElseThrow()
                .getId();
        String migratedCredKeyA = "organizations/" + ownerA + "/migrated-cert-a.pdf";
        CredentialEntity seededCredA = credentialRepository.saveAndFlush(CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerAId)
                .credentialType(credentialTypeRepository.findById(credTypeId).orElseThrow())
                .status(CredentialStatus.PENDING)
                .createdAt(Instant.now().minusSeconds(60))
                .updatedAt(Instant.now().minusSeconds(60))
                .build());
        credentialDocumentRepository.saveAndFlush(CredentialDocumentEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(seededCredA.getId())
                .objectKey(migratedCredKeyA)
                .bucket("private-docs")
                .fileName("license-a.pdf")
                .createdAt(Instant.now().minusSeconds(60))
                .build());

        var credA = credentialService.submitOrgCredential(
                credTypeId,
                new UpsertCredentialRequest(
                        Instant.now().plusSeconds(86400 * 30L),
                        null, null, null, null,
                        "[{\"objectKey\":\"" + migratedCredKeyA + "\",\"bucket\":\"spoofed-bucket\"}]"),
                actorA);
        assertThat(organizationService.resolveAuthorizedEvidenceBucket(orgA.id(), ownerA, false, keyA))
                .isEqualTo("private-docs");
        assertThat(organizationService.resolveAuthorizedEvidenceBucket(orgA.id(), ownerA, false, migratedCredKeyA))
                .isEqualTo("private-docs");
        assertThat(organizationService.resolveAuthorizedEvidenceBucket(orgA.id(), "admin-1", true, migratedCredKeyA))
                .isEqualTo("private-docs");

        // Persist a credential doc with mediaId on Org A and confirm Org B is blocked from cross-org mediaId read
        var docWithMedia = credentialDocumentRepository.saveAndFlush(
                com.homecare.provider.entity.CredentialDocumentEntity.builder()
                        .id(UUID.randomUUID())
                        .credentialId(credA.id())
                        .mediaId(mediaA)
                        .objectKey("private_document/" + ownerA + "/" + mediaA + ".pdf")
                        .bucket("private-docs")
                        .fileName("doc-a.pdf")
                        .createdAt(Instant.now())
                        .build());
        assertThat(docWithMedia.getMediaId()).isEqualTo(mediaA);
        organizationService.assertEvidenceMediaAuthorized(orgA.id(), ownerA, false, mediaA);
        assertThatThrownBy(() -> organizationService.assertEvidenceMediaAuthorized(orgB.id(), ownerB, false, mediaA))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("does not belong");

        // Same-org ORG_STAFF and ORG_TECHNICIAN without service:manage cannot sign credential proof media or object keys
        String staffA = "org-a-staff-" + UUID.randomUUID();
        String techA = "org-a-tech-" + UUID.randomUUID();
        organizationMemberRepository.saveAllAndFlush(List.of(
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(orgA.id())
                        .userId(staffA)
                        .role(OrgRole.ORG_STAFF)
                        .status(EntityStatus.ACTIVE.name())
                        .joinedAt(Instant.now())
                        .createdAt(Instant.now())
                        .build(),
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(orgA.id())
                        .userId(techA)
                        .role(OrgRole.ORG_TECHNICIAN)
                        .status(EntityStatus.ACTIVE.name())
                        .joinedAt(Instant.now())
                        .createdAt(Instant.now())
                        .build()));
        assertThatThrownBy(() -> organizationService.assertEvidenceMediaAuthorized(orgA.id(), staffA, false, mediaA))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Service management permission");
        assertThatThrownBy(() -> organizationService.assertEvidenceMediaAuthorized(orgA.id(), techA, false, mediaA))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Technicians cannot access");
    }
}
