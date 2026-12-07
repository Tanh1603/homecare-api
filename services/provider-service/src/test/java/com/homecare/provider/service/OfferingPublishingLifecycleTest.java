package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.exception.ProviderErrorCode;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;

@SpringBootTest
@ActiveProfiles("test")
class OfferingPublishingLifecycleTest {

    @Autowired
    private ProviderDomainService providerDomainService;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialDocumentRepository credentialDocumentRepository;

    @Autowired
    private ServiceOfferingRepository offeringRepository;

    @Autowired
    private OfferingEligibilityReconciliationService reconciliationService;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void draftEnrichmentGalleryBoundsAndExplicitPublishRecoveryLifecycle() {
        when(mediaAdapter.reserveMediaIdsWithMetadata(anyString(), any(), any(), anyString(), any(), anyList(),
                anyList(), any()))
                .thenAnswer(inv -> {
                    MediaPurpose purpose = inv.getArgument(2);
                    List<UUID> ids = inv.getArgument(5);
                    UUID orgId = inv.getArgument(1);
                    String entityType = inv.getArgument(3);
                    String entityId = inv.getArgument(4).toString();
                    return ids.stream().map(mid -> new AuthoritativeMediaItem(
                            mid, "public-catalog", "public/" + mid + ".jpg", "pic.jpg", "image/jpeg", 2048L,
                            "/api/v1/media/" + mid + "/public", purpose.name(), "RESERVED",
                            ProviderMediaAdapter.SERVICE_NAME, entityType, entityId, inv.getArgument(0), orgId))
                            .toList();
                });

        ActorContext orgActor = new ActorContext(
                "demo-organization", AccessMode.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        UUID thumbId = UUID.randomUUID();
        UUID g1 = UUID.randomUUID();
        UUID g2 = UUID.randomUUID();

        // Gallery > 6 images rejected; duplicate IDs rejected
        List<UUID> sevenImages = IntStream.range(0, 7).mapToObj(i -> UUID.randomUUID()).toList();
        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh điều hòa chuẩn")
                .category("AC_REPAIR_INSTALL")
                .description("Chi tiết đầy đủ")
                .basePrice(250_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Bảo dưỡng máy lạnh toàn diện")
                .includedWork("Xịt rửa dàn lạnh, kiểm tra gas")
                .excludedWork("Không bao gồm thay linh kiện")
                .preparationNotes("Ngắt nguồn điện trước khi thợ đến")
                .thumbnailMediaId(thumbId)
                .clearThumbnail(false)
                .galleryMediaIds(sevenImages)
                .build(), orgActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh điều hòa chuẩn")
                .category("AC_REPAIR_INSTALL")
                .description("Chi tiết đầy đủ")
                .basePrice(250_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Bảo dưỡng máy lạnh toàn diện")
                .includedWork("Xịt rửa")
                .excludedWork("Không thay board")
                .preparationNotes("Dọn gọn khu vực")
                .thumbnailMediaId(thumbId)
                .clearThumbnail(false)
                .galleryMediaIds(List.of(g1, g1))
                .build(), orgActor))
                .isInstanceOf(DomainException.class);

        // Create enriched DRAFT offering (active = false, hidden from public GET)
        ServiceOfferingResponse draft = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh điều hòa chuẩn")
                .category("AC_REPAIR_INSTALL")
                .description("Chi tiết quy trình")
                .basePrice(250_000L)
                .estimatedDurationMinutes(60)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .shortDescription("Bảo dưỡng máy lạnh toàn diện")
                .includedWork("Xịt rửa dàn lạnh, dàn nóng")
                .excludedWork("Không bao gồm nạp gas R32 bổ sung")
                .preparationNotes("Vui lòng dọn trống khu vực dưới máy lạnh")
                .thumbnailMediaId(thumbId)
                .clearThumbnail(false)
                .galleryMediaIds(List.of(g1, g2))
                .build(), orgActor);
        assertThat(draft.publicationStatus()).isEqualTo(PublicationStatus.DRAFT);
        assertThat(draft.active()).isFalse();
        assertThat(draft.galleryMedia()).extracting("mediaId").containsExactly(g1, g2);

        // Public caller cannot see DRAFT
        assertThatThrownBy(() -> providerDomainService.getPublicOrOwnedOffering(draft.id(), null))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(ProviderErrorCode.SERVICE_NOT_FOUND.name()));
        // Owner can view DRAFT
        assertThat(providerDomainService.getPublicOrOwnedOffering(draft.id(), orgActor).id()).isEqualTo(draft.id());

        // Missing coverage blocks publish
        var readinessBefore = providerDomainService.getOfferingPublishReadiness(draft.id(), orgActor);
        assertThat(readinessBefore.readyToPublish()).isFalse();

        providerDomainService.replaceOfferingCoverage(
                draft.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);

        ServiceOfferingResponse published = providerDomainService.publishOffering(draft.id(), orgActor);
        assertThat(published.publicationStatus()).isEqualTo(PublicationStatus.PUBLISHED);
        assertThat(published.active()).isTrue();
        assertThat(providerDomainService.getPublicOrOwnedOffering(draft.id(), null).active()).isTrue();

        // Gallery reorder & replacement detaches removed item
        UUID g3 = UUID.randomUUID();
        ServiceOfferingResponse updatedGallery = providerDomainService.saveOffering(draft.id(), OfferingInput.builder()
                .clearThumbnail(false)
                .galleryMediaIds(List.of(g2, g3))
                .build(), orgActor);
        assertThat(updatedGallery.galleryMedia()).extracting("mediaId").containsExactly(g2, g3);
        verify(mediaAdapter).enqueueDetached(eq("SERVICE_OFFERING_GALLERY"), eq(draft.id()), eq(List.of(g1)),
                any(Instant.class));

        // Credential revocation deactivates PUBLISHED -> INACTIVE; credential recovery
        // NEVER auto-republishes
        UUID refrigTypeId = UUID.fromString("22222222-2222-4222-8222-222222222201");
        CredentialEntity orgCred = credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID, refrigTypeId).orElseThrow();
        orgCred.setStatus(CredentialStatus.REVOKED);
        credentialRepository.saveAndFlush(orgCred);
        reconciliationService.reconcileProviderOfferings(ProviderDataInitializer.PROVIDER_1_ID, "CREDENTIAL_REVOKED",
                Instant.now());

        ServiceOffering afterRevoke = offeringRepository.findById(draft.id()).orElseThrow();
        assertThat(afterRevoke.getPublicationStatus()).isEqualTo(PublicationStatus.INACTIVE);
        assertThat(afterRevoke.isActive()).isFalse();

        orgCred.setStatus(CredentialStatus.VERIFIED);
        orgCred.setExpiresAt(Instant.now().plus(30, ChronoUnit.DAYS));
        credentialRepository.saveAndFlush(orgCred);
        if (credentialDocumentRepository.findByCredentialIdOrderByCreatedAtAsc(orgCred.getId()).isEmpty()) {
            credentialDocumentRepository.saveAndFlush(CredentialDocumentEntity.builder()
                    .id(UUID.randomUUID()).credentialId(orgCred.getId()).objectKey("seed/doc.pdf")
                    .uploadedBy("admin-1").createdAt(Instant.now()).build());
        }

        ServiceOffering stillInactive = offeringRepository.findById(draft.id()).orElseThrow();
        assertThat(stillInactive.getPublicationStatus()).isEqualTo(PublicationStatus.INACTIVE);
        assertThat(stillInactive.isActive()).isFalse();

        // Explicit publish succeeds after credential recovery
        ServiceOfferingResponse republished = providerDomainService.publishOffering(draft.id(), orgActor);
        assertThat(republished.publicationStatus()).isEqualTo(PublicationStatus.PUBLISHED);
        assertThat(republished.active()).isTrue();
    }
}
