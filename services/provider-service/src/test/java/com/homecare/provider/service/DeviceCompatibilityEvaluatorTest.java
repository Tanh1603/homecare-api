package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckRequest;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.entity.CompatibilityEvaluationStatus;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.entity.DeviceCompatibilitySpec.DeviceAttributeRule;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.service.ServiceCategoryFieldService.CreateCategoryFieldRequest;
import com.homecare.provider.service.ServiceCategoryFieldService.UpdateCategoryFieldRequest;
import com.homecare.provider.service.ServiceCategoryFieldService.UpdateCategoryFieldStatusRequest;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import java.math.BigDecimal;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
@ActiveProfiles("test")
class DeviceCompatibilityEvaluatorTest {

    @Autowired
    private ProviderDomainService providerDomainService;

    @Autowired
    private ServiceCategoryService categoryService;

    @Autowired
    private ServiceCategoryFieldService fieldService;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void restrictedCompatibilityReusesDynamicFieldLinksAndDistinguishesCompatibleIncompatibleUnknown() {
        ActorContext orgActor = new ActorContext(
                "demo-organization", AccessMode.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        String catCode = "AC_COMPAT_" + UUID.randomUUID().toString().substring(0, 5).toUpperCase();
        var cat = categoryService.createCategory(new CreateServiceCategoryRequest(
                catCode, "Bảo dưỡng điều hòa compat", "Test compat",
                null, null, "wind", 10, true, false, 0, 30, 14, null, List.of()), "admin-1");
        fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "capacity_btu", "Công suất tối đa", null,
                ServiceCategoryFieldType.NUMBER, false, true, true, 1, "BTU",
                new BigDecimal("9000"), new BigDecimal("120000"), null, List.of()));
        fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "inverter_supported", "Hỗ trợ Inverter", null,
                ServiceCategoryFieldType.BOOLEAN, false, true, true, 2, null,
                null, null, null, List.of()));

        // Linked field code that does not exist in category must be rejected
        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh AC chuyên sâu")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(280_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Vệ sinh AC công suất lớn")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("capacity_btu", 18000))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("AIR_CONDITIONER"),
                        List.of("Daikin", "Panasonic"),
                        List.of(new DeviceAttributeRule(
                                "cooling_capacity_btu", "nonexistent_field", "LTE_LINKED",
                                null, null, null, null))))
                .build(), orgActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        // Valid restricted configuration linking dynamic field 'capacity_btu' and 'inverter_supported'
        ServiceOfferingResponse draft = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh AC Inverter ≤ 18000 BTU")
                .category(catCode)
                .description("Chi tiết vệ sinh dàn lạnh/dàn nóng")
                .basePrice(280_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Vệ sinh AC Inverter chuyên dụng")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("capacity_btu", 18000, "inverter_supported", false))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("AIR_CONDITIONER"),
                        List.of("Daikin", "Panasonic"),
                        List.of(
                                new DeviceAttributeRule("cooling_capacity_btu", "capacity_btu", null, null, null, null, null),
                                new DeviceAttributeRule("inverter", "inverter_supported", null, null, null, null, null))))
                .build(), orgActor);

        providerDomainService.replaceOfferingCoverage(
                draft.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        ServiceOfferingResponse published = providerDomainService.publishOffering(draft.id(), orgActor);
        assertThat(published.compatibilityMode()).isEqualTo(CompatibilityMode.RESTRICTED);

        // 1. Compatible device (Daikin, 12000 BTU <= 18000, inverter=false)
        var compatible = providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest(
                        "AIR_CONDITIONER", "Daikin", "FTC35",
                        Map.of("cooling_capacity_btu", 12000, "inverter", false)), null);
        assertThat(compatible.status()).isEqualTo(CompatibilityEvaluationStatus.COMPATIBLE);

        // 2. Wrong brand -> INCOMPATIBLE even if other specs are missing (mismatch takes precedence over unknown)
        var wrongBrand = providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest("AIR_CONDITIONER", "Casper", null, null), null);
        assertThat(wrongBrand.status()).isEqualTo(CompatibilityEvaluationStatus.INCOMPATIBLE);

        // 3. Capacity > 18000 BTU -> INCOMPATIBLE
        var overCapacity = providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest(
                        "AIR_CONDITIONER", "Daikin", "FTKY",
                        Map.of("cooling_capacity_btu", 24000, "inverter", false)), null);
        assertThat(overCapacity.status()).isEqualTo(CompatibilityEvaluationStatus.INCOMPATIBLE);

        // 4. Missing device specs on compatible type + brand -> UNKNOWN (not falsely COMPATIBLE)
        var missingSpecs = providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest("AIR_CONDITIONER", "Panasonic", null, null), null);
        assertThat(missingSpecs.status()).isEqualTo(CompatibilityEvaluationStatus.UNKNOWN);
        assertThat(missingSpecs.missingSpecKeys()).containsExactlyInAnyOrder("cooling_capacity_btu", "inverter");

        // 5. Offering with ALL_OF_SUPPORTED_TYPES matches deviceType without extra specs
        ServiceOfferingResponse broad = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh mọi máy lạnh")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(220_000L)
                .estimatedDurationMinutes(45)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Áp dụng mọi hãng điều hòa")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of())
                .compatibilityMode(CompatibilityMode.ALL_OF_SUPPORTED_TYPES)
                .deviceCompatibility(new DeviceCompatibilitySpec(List.of("AIR_CONDITIONER"), List.of(), List.of()))
                .build(), orgActor);
        var matchBroad = providerDomainService.checkOfferingCompatibility(broad.id(),
                new DeviceCompatibilityCheckRequest("AIR_CONDITIONER", "Casper", null, null), orgActor);
        assertThat(matchBroad.status()).isEqualTo(CompatibilityEvaluationStatus.COMPATIBLE);
    }

    @Test
    void failClosedOnMissingLinkedValuesInvalidComparatorsAndPairedLinkedRangeBounds() {
        ActorContext orgActor = new ActorContext(
                "demo-organization", AccessMode.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        String catCode = "AC_PAIR_" + UUID.randomUUID().toString().substring(0, 5).toUpperCase();
        var cat = categoryService.createCategory(new CreateServiceCategoryRequest(
                catCode, "Bảo dưỡng điều hòa paired", "Test paired bounds",
                null, null, "wind", 10, true, false, 0, 30, 14, null, List.of()), "admin-1");
        var minBtuField = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "min_btu", "Công suất tối thiểu", null,
                ServiceCategoryFieldType.NUMBER, false, true, true, 1, "BTU",
                new BigDecimal("9000"), new BigDecimal("120000"), null, List.of()));
        fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "max_btu", "Công suất tối đa", null,
                ServiceCategoryFieldType.NUMBER, false, true, true, 2, "BTU",
                new BigDecimal("9000"), new BigDecimal("120000"), null, List.of()));
        var weightKgField = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "load_capacity_kg", "Khối lượng tải", null,
                ServiceCategoryFieldType.NUMBER, false, true, true, 3, "kg",
                new BigDecimal("1"), new BigDecimal("50"), null, List.of()));
        fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "inverter_supported", "Hỗ trợ Inverter", null,
                ServiceCategoryFieldType.BOOLEAN, false, true, true, 4, null,
                null, null, null, List.of()));

        // Incompatible unit/semantic linked fields (kg vs BTU for cooling_capacity_btu) must fail validation at save
        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Mismatched unit bounds")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(280_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Mô tả")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("load_capacity_kg", 10, "max_btu", 18000))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("AIR_CONDITIONER"),
                        List.of(),
                        List.of(new DeviceAttributeRule(
                                "cooling_capacity_btu", null, "load_capacity_kg", "max_btu", "RANGE_LINKED",
                                null, null, null, null))))
                .build(), orgActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        // Single linked field with incompatible unit (kg linked to cooling_capacity_btu) must also fail validation
        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Mismatched single unit")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(280_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Mô tả")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("load_capacity_kg", 10))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("AIR_CONDITIONER"),
                        List.of(),
                        List.of(new DeviceAttributeRule(
                                "cooling_capacity_btu", "load_capacity_kg", "LTE_LINKED",
                                null, null, null, null))))
                .build(), orgActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        // Unsupported comparator combination (LTE_LINKED on BOOLEAN field) must fail validation
        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Invalid comparator")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(280_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Mô tả")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("inverter_supported", true))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("AIR_CONDITIONER"),
                        List.of(),
                        List.of(new DeviceAttributeRule(
                                "inverter", "inverter_supported", "LTE_LINKED",
                                null, null, null, null))))
                .build(), orgActor))
                .isInstanceOf(DomainException.class);

        // Missing linked value on draft: publish readiness must block AND evaluation must be UNKNOWN (never COMPATIBLE)
        ServiceOfferingResponse missingLinkedDraft = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Missing linked value")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(280_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Mô tả")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("min_btu", 9000))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("AIR_CONDITIONER"),
                        List.of(),
                        List.of(new DeviceAttributeRule(
                                "cooling_capacity_btu", null, "min_btu", "max_btu", "RANGE_LINKED",
                                null, null, null, null))))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                missingLinkedDraft.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        var readiness = providerDomainService.getOfferingPublishReadiness(missingLinkedDraft.id(), orgActor);
        assertThat(readiness.readyToPublish()).isFalse();
        assertThat(readiness.blockingReasons()).anyMatch(r -> r.contains("max_btu"));

        var evalMissingLinked = providerDomainService.checkOfferingCompatibility(missingLinkedDraft.id(),
                new DeviceCompatibilityCheckRequest(
                        "AIR_CONDITIONER", "Daikin", "FTC35",
                        Map.of("cooling_capacity_btu", 12000)), orgActor);
        assertThat(evalMissingLinked.status()).isEqualTo(CompatibilityEvaluationStatus.UNKNOWN);

        // Populate both bounds [9000, 18000] -> publish succeeds and RANGE_LINKED evaluates accurately
        ServiceOfferingResponse populated = providerDomainService.saveOffering(missingLinkedDraft.id(), OfferingInput.builder()
                .clearThumbnail(false)
                .attributes(Map.of("min_btu", 9000, "max_btu", 18000))
                .build(), orgActor);
        ServiceOfferingResponse published = providerDomainService.publishOffering(populated.id(), orgActor);

        assertThat(providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest(
                        "AIR_CONDITIONER", "Daikin", null, Map.of("cooling_capacity_btu", 12000)), null).status())
                .isEqualTo(CompatibilityEvaluationStatus.COMPATIBLE);
        assertThat(providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest(
                        "AIR_CONDITIONER", "Daikin", null, Map.of("cooling_capacity_btu", 7000)), null).status())
                .isEqualTo(CompatibilityEvaluationStatus.INCOMPATIBLE);
        assertThat(providerDomainService.checkOfferingCompatibility(published.id(),
                new DeviceCompatibilityCheckRequest(
                        "AIR_CONDITIONER", "Daikin", null, Map.of("cooling_capacity_btu", 24000)), null).status())
                .isEqualTo(CompatibilityEvaluationStatus.INCOMPATIBLE);

        // Changing unit of a field referenced by a published compatibility rule must be rejected
        assertThatThrownBy(() -> fieldService.updateField(cat.id(), minBtuField.id(), new UpdateCategoryFieldRequest(
                null, null, null, null, null, null, null, "kg", null, null, null, null, minBtuField.version())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.CONFLICT.name()));

        // DRAFT offering referencing a field that Admin later deactivates must fail publish readiness and publish
        ServiceOfferingResponse draftWithWeight = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Draft with soon-inactive field")
                .category(catCode)
                .description("Chi tiết")
                .basePrice(250_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Mô tả")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("load_capacity_kg", 10))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("WASHING_MACHINE"),
                        List.of(),
                        List.of(new DeviceAttributeRule(
                                "load_capacity_kg", "load_capacity_kg", "LTE_LINKED",
                                null, null, null, null))))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                draftWithWeight.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        fieldService.updateFieldStatus(cat.id(), weightKgField.id(),
                new UpdateCategoryFieldStatusRequest(false, weightKgField.version()));
        var staleReadiness = providerDomainService.getOfferingPublishReadiness(draftWithWeight.id(), orgActor);
        assertThat(staleReadiness.readyToPublish()).isFalse();
        assertThat(staleReadiness.blockingReasons()).anyMatch(r -> r.contains("load_capacity_kg"));
        assertThatThrownBy(() -> providerDomainService.publishOffering(draftWithWeight.id(), orgActor))
                .isInstanceOf(DomainException.class);

        // Availability preview (MVP-05.1): non-mutating coverage, interval, and compatibility checks
        Instant futureStart = Instant.now().plus(4, ChronoUnit.HOURS);
        var outsideCoverage = providerDomainService.previewOfferingAvailability(
                published.id(), "01", null, futureStart, futureStart.plus(1, ChronoUnit.HOURS),
                "AIR_CONDITIONER", "Daikin", null, "{\"cooling_capacity_btu\":12000}", true);
        assertThat(outsideCoverage.status()).isEqualTo("UNAVAILABLE");
        assertThat(outsideCoverage.reasonCodes()).contains("OUTSIDE_COVERAGE");

        var incompatiblePreview = providerDomainService.previewOfferingAvailability(
                published.id(), "79", null, futureStart, futureStart.plus(1, ChronoUnit.HOURS),
                "AIR_CONDITIONER", "Daikin", null, "{\"cooling_capacity_btu\":24000}", true);
        assertThat(incompatiblePreview.status()).isEqualTo("UNAVAILABLE");
        assertThat(incompatiblePreview.reasonCodes()).contains("DEVICE_INCOMPATIBLE");

        var missingSpecPreview = providerDomainService.previewOfferingAvailability(
                published.id(), "79", null, futureStart, futureStart.plus(1, ChronoUnit.HOURS),
                "AIR_CONDITIONER", "Daikin", null, "{}", true);
        assertThat(missingSpecPreview.reasonCodes()).contains("MISSING_DEVICE_ATTRIBUTES");

        var missingStartPreview = providerDomainService.previewOfferingAvailability(
                published.id(), "79", null, null, futureStart.minus(1, ChronoUnit.HOURS),
                "AIR_CONDITIONER", "Daikin", null, "{\"cooling_capacity_btu\":12000}", true);
        assertThat(missingStartPreview.status()).isEqualTo("MISSING_REQUIRED_INFO");
        assertThat(missingStartPreview.reasonCodes()).contains("INVALID_INTERVAL");
    }
}
