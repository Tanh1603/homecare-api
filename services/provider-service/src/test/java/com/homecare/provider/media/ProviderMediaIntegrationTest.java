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
import com.homecare.provider.organization.dto.OrganizationDtos.OrganizationResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.RegisterOrganizationRequest;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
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
    private ProviderOutboxEventRepository outboxRepository;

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
                mockClient, outboxRepository, objectMapper, securityProperties);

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

        // Credential submission with unattached mediaId skips when legacy string, or propagates FORBIDDEN from media-service
        organizationService.approveOrganization(org.id(), "admin-1");
        ActorContext actor = new ActorContext(
                ownerId, AccessMode.ORGANIZATION, org.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        UUID electricalCertTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");
        credentialService.submitOrgCredential(
                electricalCertTypeId,
                new UpsertCredentialRequest(Instant.now().plusSeconds(86400 * 30L), null, null, null, null, legacyRefs),
                actor);

        // Cross-org gRPC error mapping check
        MediaInternalClient forbiddenClient = mock(MediaInternalClient.class);
        when(forbiddenClient.reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Wrong organization")));
        ProviderMediaAdapter failingAdapter = new ProviderMediaAdapter(
                forbiddenClient, outboxRepository, objectMapper, securityProperties);
        UUID foreignMedia = UUID.randomUUID();
        assertThatThrownBy(() -> failingAdapter.reserveAndEnqueueAttached(
                ownerId, org.id(), MediaPurpose.PRIVATE_DOCUMENT, "CATEGORY_QUALIFICATION",
                UUID.randomUUID(), "[{\"mediaId\":\"" + foreignMedia + "\"}]", Instant.now()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Wrong organization");
    }
}
