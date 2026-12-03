package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.repository.CategoryQualificationRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.service.ServiceCategoryService.AdminServiceCategoryResponse;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import com.homecare.provider.service.ServiceCategoryService.UpdateServiceCategoryRequest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

class ServiceCategoryServiceTest {

    private ServiceCategoryRepository categoryRepository;
    private ServiceOfferingRepository offeringRepository;
    private CategoryQualificationRepository qualificationRepository;
    private ProviderMediaAdapter mediaAdapter;
    private ServiceCategoryService service;

    @BeforeEach
    void setUp() {
        categoryRepository = mock(ServiceCategoryRepository.class);
        offeringRepository = mock(ServiceOfferingRepository.class);
        qualificationRepository = mock(CategoryQualificationRepository.class);
        mediaAdapter = mock(ProviderMediaAdapter.class);
        service = new ServiceCategoryService(
                categoryRepository, offeringRepository, qualificationRepository, mediaAdapter);
    }

    @Test
    void createNormalizesCodeAttachesThumbnailAndSupportsZeroDayWorkmanship() {
        UUID mediaId = UUID.randomUUID();
        when(categoryRepository.existsByCodeIgnoreCase("SOLAR_CLEAN")).thenReturn(false);
        when(categoryRepository.save(any(ServiceCategoryEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), any(UUID.class), eq(List.of(mediaId)), eq(List.of()), any(Instant.class)))
                .thenReturn(List.of("https://cdn.example/public-catalog/solar.webp"));

        AdminServiceCategoryResponse created = service.createCategory(
                new CreateServiceCategoryRequest(
                        " solar_clean ",
                        "Vệ sinh pin mặt trời",
                        "Bảo dưỡng định kỳ",
                        mediaId,
                        null,
                        "sun",
                        7,
                        true,
                        false,
                        0,
                        14,
                        0),
                "admin-1");

        assertThat(created.code()).isEqualTo("SOLAR_CLEAN");
        assertThat(created.minWorkmanshipDays()).isEqualTo(0);
        assertThat(created.defaultWorkmanshipDays()).isEqualTo(0);
        assertThat(created.thumbnailMediaId()).isEqualTo(mediaId);
        assertThat(created.thumbnailUrl()).isEqualTo("https://cdn.example/public-catalog/solar.webp");
        verify(mediaAdapter).reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), eq(created.id()), eq(List.of(mediaId)), eq(List.of()), any(Instant.class));
    }

    @Test
    void createRejectsDuplicateCodeAndInvalidBounds() {
        when(categoryRepository.existsByCodeIgnoreCase("PLUMBING")).thenReturn(true);

        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "plumbing", "Ống nước", null, null, null, null, 1, true, false, 7, 90, 30),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        when(categoryRepository.existsByCodeIgnoreCase("NEW_CAT")).thenReturn(false);
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "NEW_CAT", "New", null, null, null, null, 1, true, false, 7, 30, 5),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "NEW_CAT", "New", "x".repeat(501), null, null, null, 1, true, false, 7, 30, 14),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        assertThatThrownBy(() -> service.createCategory(
                new CreateServiceCategoryRequest(
                        "NEW_CAT", "New", null, null, "https://spoofed.example/a.png", null, 1, true, false, 7, 30, 14),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.VALIDATION_FAILED.name());
        verifyNoInteractions(mediaAdapter);
    }

    @Test
    void updateRejectsCodeMutationReplacesAndClearsThumbnailAndTogglesStatus() {
        UUID id = UUID.randomUUID();
        UUID oldMediaId = UUID.randomUUID();
        UUID newMediaId = UUID.randomUUID();
        ServiceCategoryEntity existing = ServiceCategoryEntity.builder()
                .id(id)
                .code("ELECTRICAL_REPAIR")
                .name("Điện dân dụng")
                .thumbnailMediaId(oldMediaId)
                .thumbnailUrl("https://cdn.example/old.png")
                .displayOrder(3)
                .active(true)
                .requiresQualification(true)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

        when(categoryRepository.findById(id)).thenReturn(Optional.of(existing));
        when(categoryRepository.save(any(ServiceCategoryEntity.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        when(mediaAdapter.reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), eq(id), eq(List.of(newMediaId)), eq(List.of(oldMediaId)), any(Instant.class)))
                .thenReturn(List.of("https://cdn.example/new.png"));

        assertThatThrownBy(() -> service.updateCategory(
                id,
                new UpdateServiceCategoryRequest(
                        "OTHER_CODE", null, null, null, null, null, null, null, null, null, null, null),
                "admin-1"))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo(CommonErrorCode.CONFLICT.name());

        AdminServiceCategoryResponse replaced = service.updateCategory(
                id,
                new UpdateServiceCategoryRequest(
                        null, "Điện dân dụng Pro", null, newMediaId, null, null, null, null, null, null, null, false),
                "admin-1");
        assertThat(replaced.name()).isEqualTo("Điện dân dụng Pro");
        assertThat(replaced.thumbnailMediaId()).isEqualTo(newMediaId);
        assertThat(replaced.thumbnailUrl()).isEqualTo("https://cdn.example/new.png");
        verify(mediaAdapter).reserveMediaIdsAndEnqueueAttached(
                eq("admin-1"), eq(null), eq(MediaPurpose.PUBLIC_IMAGE),
                eq("SERVICE_CATEGORY"), eq(id), eq(List.of(newMediaId)), eq(List.of(oldMediaId)), any(Instant.class));

        AdminServiceCategoryResponse cleared = service.updateCategory(
                id,
                new UpdateServiceCategoryRequest(
                        null, null, null, null, null, null, null, null, null, null, null, true),
                "admin-1");
        assertThat(cleared.thumbnailMediaId()).isNull();
        assertThat(cleared.thumbnailUrl()).isNull();
        verify(mediaAdapter).enqueueDetached(
                eq("SERVICE_CATEGORY"), eq(id), eq(List.of(newMediaId)), any(Instant.class));

        AdminServiceCategoryResponse deactivated = service.updateCategoryStatus(id, false, "admin-1");
        assertThat(deactivated.active()).isFalse();
        assertThat(deactivated.id()).isEqualTo(id);
        assertThat(deactivated.code()).isEqualTo("ELECTRICAL_REPAIR");
    }

    @Test
    void listAdminCategoriesFiltersAndPaginates() {
        ServiceCategoryEntity cat = ServiceCategoryEntity.builder()
                .id(UUID.randomUUID())
                .code("PLUMBING")
                .name("Sửa chữa ống nước")
                .active(true)
                .displayOrder(4)
                .minWorkmanshipDays(7)
                .maxWorkmanshipDays(90)
                .defaultWorkmanshipDays(30)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();
        when(categoryRepository.searchAdmin(eq("ống"), eq(true), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(cat)));
        when(offeringRepository.countByCategoryCodes(List.of("PLUMBING")))
                .thenReturn(List.<Object[]>of(new Object[]{"PLUMBING", 3L}));
        when(qualificationRepository.countByCategoryCodes(List.of("PLUMBING")))
                .thenReturn(List.of());

        PageResponse<AdminServiceCategoryResponse> page = service.listAdminCategories("ống", true, 1, 20);
        assertThat(page.items()).hasSize(1);
        assertThat(page.items().getFirst().offeringCount()).isEqualTo(3L);
        assertThat(page.items().getFirst().referenced()).isTrue();
    }
}
