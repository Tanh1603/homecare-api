package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceCategoryFieldOption;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.service.ServiceCategoryFieldService.CreateCategoryFieldRequest;
import com.homecare.provider.service.ServiceCategoryFieldService.ReorderCategoryFieldsRequest;
import com.homecare.provider.service.ServiceCategoryFieldService.UpdateCategoryFieldRequest;
import com.homecare.provider.service.ServiceCategoryFieldService.UpdateCategoryFieldStatusRequest;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.repository.ServiceCategoryRepository;

@SpringBootTest
@ActiveProfiles("test")
class DynamicServiceFieldValidationTest {

    @Autowired
    private ServiceCategoryService categoryService;

    @Autowired
    private ServiceCategoryFieldService fieldService;

    @Autowired
    private ProviderDomainService providerDomainService;

    @Autowired
    private ServiceCategoryRepository categoryRepository;

    @Autowired
    private ProviderOutboxEventRepository outboxEventRepository;

    @Autowired
    private WebApplicationContext webApplicationContext;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(webApplicationContext).apply(springSecurity()).build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void adminFieldLifecycleAndOfferingValidationEnforcesZeroFalseBoundsAndCategorySwitch() throws Exception {
        String catCode = "SMART_DRYER_" + UUID.randomUUID().toString().substring(0, 5).toUpperCase();
        var cat = categoryService.createCategory(new CreateServiceCategoryRequest(
                catCode, "Máy sấy thông minh", "Danh mục test dynamic fields",
                null, null, "sparkles", 20, true, false, 7, 60, 30, null, List.of()), "admin-1");

        // Unauthenticated cannot call admin field endpoint, customer gets 403
        mvc.perform(get("/api/v1/admin/service-categories/" + cat.id() + "/fields"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/admin/service-categories/" + cat.id() + "/fields")
                        .with(jwt().jwt(j -> j.subject("cust-1"))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_CUSTOMER)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"drum_size\",\"label\":\"Size\",\"fieldType\":\"NUMBER\"}"))
                .andExpect(status().isForbidden());

        var fNum = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "floor_level", "Tầng lắp đặt tối thiểu", "0 là tầng trệt",
                ServiceCategoryFieldType.NUMBER, true, true, true, 1, "tầng",
                BigDecimal.ZERO, new BigDecimal("50"), null, List.of()));
        var fBool = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "requires_vent", "Cần ống thoát hơi", null,
                ServiceCategoryFieldType.BOOLEAN, true, true, true, 2, null,
                null, null, null, List.of()));
        var fSelect = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "heat_mode", "Công nghệ sấy", null,
                ServiceCategoryFieldType.SELECT, false, true, true, 3, null,
                null, null, null, List.of(
                        new ServiceCategoryFieldOption("HEAT_PUMP", "Bơm nhiệt"),
                        new ServiceCategoryFieldOption("CONDENSER", "Ngưng tụ"))));
        var fInactive = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "legacy_note", "Ghi chú cũ", null,
                ServiceCategoryFieldType.TEXT, false, false, true, 4, null,
                null, null, 100, List.of()));

        // Duplicate code rejected; fieldType immutable
        assertThatThrownBy(() -> fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "floor_level", "Dup", null, ServiceCategoryFieldType.TEXT,
                false, false, true, 5, null, null, null, 50, List.of())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.CONFLICT.name()));

        assertThatThrownBy(() -> fieldService.updateField(cat.id(), fNum.id(), new UpdateCategoryFieldRequest(
                null, null, ServiceCategoryFieldType.TEXT, null, null, null, null,
                null, null, null, null, null, fNum.version())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.CONFLICT.name()));

        // Deactivate legacy field and reorder active fields
        fieldService.updateFieldStatus(cat.id(), fInactive.id(),
                new UpdateCategoryFieldStatusRequest(false, fInactive.version()));
        var reordered = fieldService.reorderFields(cat.id(),
                new ReorderCategoryFieldsRequest(List.of(fSelect.id(), fNum.id(), fBool.id(), fInactive.id())));
        assertThat(reordered.getFirst().code()).isEqualTo("heat_mode");

        // Public fields endpoint excludes deactivated field
        mvc.perform(get("/api/v1/service-categories/" + catCode + "/fields"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3));

        ActorContext orgActor = new ActorContext(
                "demo-organization", AccessMode.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        // Unknown key, inactive key, and out-of-range numeric value fail even on draft
        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Bảo dưỡng máy sấy")
                .category(catCode)
                .description("Mô tả chi tiết")
                .basePrice(300_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Bảo dưỡng máy sấy chuẩn")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("unknown_key", "abc"))
                .build(), orgActor))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        assertThatThrownBy(() -> providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Bảo dưỡng máy sấy")
                .category(catCode)
                .description("Mô tả chi tiết")
                .basePrice(300_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Bảo dưỡng máy sấy chuẩn")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("floor_level", 99))
                .build(), orgActor))
                .isInstanceOf(DomainException.class);

        // Draft succeeds even when required fields are omitted
        ServiceOfferingResponse draft = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Bảo dưỡng máy sấy")
                .category(catCode)
                .description("Mô tả chi tiết")
                .basePrice(300_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Bảo dưỡng máy sấy chuẩn")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("heat_mode", "HEAT_PUMP"))
                .build(), orgActor);
        assertThat(draft.publicationStatus()).isEqualTo(PublicationStatus.DRAFT);

        providerDomainService.replaceOfferingCoverage(
                draft.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);

        // Readiness blocks publish until required fields are filled
        var blockedReadiness = providerDomainService.getOfferingPublishReadiness(draft.id(), orgActor);
        assertThat(blockedReadiness.readyToPublish()).isFalse();
        assertThat(blockedReadiness.blockingReasons()).anyMatch(r -> r.contains("Tầng lắp đặt tối thiểu"));

        // 0 and false MUST be accepted as valid populated values for required fields
        ServiceOfferingResponse completedDraft = providerDomainService.saveOffering(draft.id(), OfferingInput.builder()
                .clearThumbnail(false)
                .attributes(Map.of("floor_level", 0, "requires_vent", false, "heat_mode", "HEAT_PUMP"))
                .build(), orgActor);

        ServiceOfferingResponse published = providerDomainService.publishOffering(completedDraft.id(), orgActor);
        assertThat(published.publicationStatus()).isEqualTo(PublicationStatus.PUBLISHED);
        assertThat(published.attributeDetails()).extracting("displayValue")
                .contains("Bơm nhiệt", "0 tầng", "Không");

        // Category switch clears incompatible keys cleanly
        ServiceOfferingResponse switched = providerDomainService.saveOffering(published.id(), OfferingInput.builder()
                .category("PLUMBING")
                .workmanshipDurationDays(30)
                .clearThumbnail(false)
                .build(), orgActor);
        assertThat(switched.attributes()).isEmpty();
    }

    @Test
    void fieldPolicyChangesBlockCompatibilityOrUsedOptionBreaksAndDeactivateNonCompliantPublishedOfferings() {
        ActorContext orgActor = new ActorContext(
                "demo-organization", AccessMode.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        String catCode = "POLICY_CHG_" + UUID.randomUUID().toString().substring(0, 5).toUpperCase();
        var cat = categoryService.createCategory(new CreateServiceCategoryRequest(
                catCode, "Danh mục kiểm thử policy", "Test field changes",
                null, null, "wrench", 20, true, false, 7, 60, 30, null, List.of()), "admin-1");

        var modeField = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "heat_mode", "Chế độ sấy", null,
                ServiceCategoryFieldType.SELECT, true, true, true, 1, null,
                null, null, null, List.of(
                        new ServiceCategoryFieldOption("HEAT_PUMP", "Bơm nhiệt"),
                        new ServiceCategoryFieldOption("CONDENSER", "Ngưng tụ"))));
        var maxCapField = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "max_kg", "Khối lượng tối đa", null,
                ServiceCategoryFieldType.NUMBER, false, true, true, 2, "kg",
                new BigDecimal("5"), new BigDecimal("20"), null, List.of()));
        var optionalNoteField = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "extra_note", "Ghi chú thêm", null,
                ServiceCategoryFieldType.TEXT, false, true, true, 3, null,
                null, null, 100, List.of()));

        ServiceOfferingResponse compliant = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Dịch vụ tuân thủ")
                .category(catCode)
                .description("Mô tả")
                .basePrice(300_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Tóm tắt")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("heat_mode", "HEAT_PUMP", "max_kg", 10, "extra_note", "OK"))
                .compatibilityMode(CompatibilityMode.RESTRICTED)
                .deviceCompatibility(new DeviceCompatibilitySpec(
                        List.of("WASHING_MACHINE"),
                        List.of(),
                        List.of(new DeviceCompatibilitySpec.DeviceAttributeRule(
                                "load_capacity_kg", "max_kg", "LTE_LINKED", null, null, null, null))))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                compliant.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(compliant.id(), orgActor);

        ServiceOfferingResponse willBecomeNonCompliant = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Dịch vụ thiếu ghi chú")
                .category(catCode)
                .description("Mô tả")
                .basePrice(320_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Tóm tắt")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("heat_mode", "CONDENSER", "max_kg", 9))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                willBecomeNonCompliant.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(willBecomeNonCompliant.id(), orgActor);

        // 1. Deactivating a field referenced by compatibility rule on a PUBLISHED offering must be blocked
        assertThatThrownBy(() -> fieldService.updateFieldStatus(
                cat.id(), maxCapField.id(), new UpdateCategoryFieldStatusRequest(false, maxCapField.version())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.CONFLICT.name()));

        // 2. Removing an option value currently used by an active offering must be blocked
        assertThatThrownBy(() -> fieldService.updateField(
                cat.id(), modeField.id(), new UpdateCategoryFieldRequest(
                        "Chế độ sấy", null, ServiceCategoryFieldType.SELECT, true, true, true, 1, null,
                        null, null, null,
                        List.of(new ServiceCategoryFieldOption("HEAT_PUMP", "Bơm nhiệt")),
                        modeField.version())))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.CONFLICT.name()));

        // 3. Tightening required=true increments policyVersion and transitions only non-compliant PUBLISHED offering to INACTIVE
        fieldService.updateField(cat.id(), optionalNoteField.id(), new UpdateCategoryFieldRequest(
                "Ghi chú thêm", null, ServiceCategoryFieldType.TEXT, true, true, true, 3, null,
                null, null, 100, List.of(), optionalNoteField.version()));

        var updatedCat = categoryRepository.findById(cat.id()).orElseThrow();
        assertThat(updatedCat.getPolicyVersion()).isGreaterThan(cat.policyVersion());

        var allOfferings = providerDomainService.offeringsPage(catCode, ProviderDataInitializer.PROVIDER_1_ID, null, true, 1, 20).items();
        var reloadedCompliant = allOfferings.stream().filter(o -> o.id().equals(compliant.id())).findFirst().orElseThrow();
        var reloadedNonCompliant = allOfferings.stream().filter(o -> o.id().equals(willBecomeNonCompliant.id())).findFirst().orElseThrow();
        assertThat(reloadedCompliant.publicationStatus()).isEqualTo(PublicationStatus.PUBLISHED);
        assertThat(reloadedNonCompliant.publicationStatus()).isEqualTo(PublicationStatus.INACTIVE);
        assertThat(outboxEventRepository.findAll()).anySatisfy(ev -> {
            assertThat(ev.getAggregateId()).isEqualTo(willBecomeNonCompliant.id());
            assertThat(ev.getEventType()).isEqualTo(DomainEventContracts.OFFERING_DEACTIVATED);
            assertThat(ev.getPayloadJson()).contains("DYNAMIC_FIELD_POLICY_CHANGED");
        });

        // 4. Creating a new required=true, active=true field reconciles & deactivates newly non-compliant PUBLISHED offering
        fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "newly_required_spec", "Thông số mới bắt buộc", null,
                ServiceCategoryFieldType.TEXT, true, true, true, 4, null,
                null, null, 50, List.of()));
        var afterCreate = providerDomainService.offeringsPage(catCode, ProviderDataInitializer.PROVIDER_1_ID, null, true, 1, 20)
                .items().stream().filter(o -> o.id().equals(compliant.id())).findFirst().orElseThrow();
        assertThat(afterCreate.publicationStatus()).isEqualTo(PublicationStatus.INACTIVE);

        // 5. Reactivating an inactive required field reconciles & deactivates newly non-compliant PUBLISHED offering
        var reactivatedTarget = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Dịch vụ kiểm tra kích hoạt lại")
                .category(catCode)
                .description("Mô tả")
                .basePrice(310_000L)
                .estimatedDurationMinutes(60)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Tóm tắt")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("heat_mode", "HEAT_PUMP", "max_kg", 10, "extra_note", "OK", "newly_required_spec", "V1"))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                reactivatedTarget.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(reactivatedTarget.id(), orgActor);

        var inactiveReqField = fieldService.createField(cat.id(), new CreateCategoryFieldRequest(
                "reactivated_req", "Trường kích hoạt lại", null,
                ServiceCategoryFieldType.BOOLEAN, true, false, false, 5, null,
                null, null, null, List.of()));
        fieldService.updateFieldStatus(cat.id(), inactiveReqField.id(),
                new UpdateCategoryFieldStatusRequest(true, inactiveReqField.version()));
        var afterReactivate = providerDomainService.offeringsPage(catCode, ProviderDataInitializer.PROVIDER_1_ID, null, true, 1, 20)
                .items().stream().filter(o -> o.id().equals(reactivatedTarget.id())).findFirst().orElseThrow();
        assertThat(afterReactivate.publicationStatus()).isEqualTo(PublicationStatus.INACTIVE);
    }
}
