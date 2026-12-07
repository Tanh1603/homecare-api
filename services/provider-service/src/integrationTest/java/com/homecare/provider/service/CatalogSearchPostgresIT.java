package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.UpsertServiceCoverageRequest;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianRepository;
import com.homecare.provider.service.ServiceCatalogSearchService.CatalogSearchCriteria;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
@Testcontainers
class CatalogSearchPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    private ServiceCatalogSearchService searchService;

    @Autowired
    private ProviderDomainService providerDomainService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ServiceOfferingRepository offeringRepository;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private OrganizationRepository organizationRepository;

    @Autowired
    private TechnicianRepository technicianRepository;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @BeforeAll
    static void migrate(@Autowired DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    @Test
    void postgresUnaccentPriceRangeDynamicAttributeFiltersAndCheckConstraintsWorkEndToEnd() {
        ActorContext orgActor = new ActorContext(
                "demo-organization", AccessMode.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        ServiceOfferingResponse fixedAc = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh máy lạnh âm trần chuyên sâu")
                .category("AC_CLEANING_MAINTENANCE")
                .description("Xịt rửa cao áp & khử khuẩn dàn lạnh")
                .basePrice(320_000L)
                .estimatedDurationMinutes(75)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Bảo dưỡng máy lạnh sạch khuẩn")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("ac_type", "CASSETTE", "capacity_btu", 24000, "inverter_supported", true))
                .compatibilityMode(CompatibilityMode.ALL_OF_SUPPORTED_TYPES)
                .deviceCompatibility(new DeviceCompatibilitySpec(List.of("AIR_CONDITIONER"), List.of(), List.of()))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                fixedAc.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(fixedAc.id(), orgActor);

        ServiceOfferingResponse quoteAc = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Khảo sát & vệ sinh hệ thống điều hòa trung tâm")
                .category("AC_CLEANING_MAINTENANCE")
                .description("Kiểm tra toàn hệ thống VRV")
                .basePrice(0L)
                .estimatedDurationMinutes(90)
                .active(false)
                .priceType(ServicePriceType.QUOTE_REQUIRED)
                .inspectionFee(100_000L)
                .inspectionFeePolicy(InspectionFeePolicy.CREDIT_FULL)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Báo giá sau khảo sát")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .attributes(Map.of("ac_type", "DUCTED", "capacity_btu", 48000, "inverter_supported", true))
                .build(), orgActor);
        providerDomainService.replaceOfferingCoverage(
                quoteAc.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(quoteAc.id(), orgActor);

        ServiceOfferingResponse unpublishedDraft = providerDomainService.saveOffering(null, OfferingInput.builder()
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Vệ sinh máy lạnh bản nháp bí mật")
                .category("AC_CLEANING_MAINTENANCE")
                .description("Chưa mở bán")
                .basePrice(150_000L)
                .estimatedDurationMinutes(45)
                .active(false)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.DRAFT)
                .shortDescription("Draft hidden")
                .clearThumbnail(false)
                .galleryMediaIds(List.of())
                .build(), orgActor);

        // 1. Vietnamese unaccent search finds accented title & provider, hides DRAFT
        var qPage = searchService.searchPublicCatalog(new CatalogSearchCriteria(
                "ve sinh may lanh am tran", "AC_CLEANING_MAINTENANCE", null, null, null, null,
                null, null, null, Map.of(), "rating", 1, 20));
        assertThat(qPage.items()).extracting(ServiceOfferingResponse::id)
                .contains(fixedAc.id())
                .doesNotContain(unpublishedDraft.id());

        // 2. Fixed price range strictly excludes QUOTE_REQUIRED even though basePrice=0 falls under maxPrice
        var fixedRangePage = searchService.searchPublicCatalog(new CatalogSearchCriteria(
                null, "AC_CLEANING_MAINTENANCE", null, null, 0L, 400_000L,
                "79", null, null, Map.of(), "price_asc", 1, 20));
        assertThat(fixedRangePage.items()).extracting(ServiceOfferingResponse::id)
                .contains(fixedAc.id())
                .doesNotContain(quoteAc.id());

        // 3. Filterable JSONB dynamic attribute query
        var attrPage = searchService.searchPublicCatalog(new CatalogSearchCriteria(
                null, "AC_CLEANING_MAINTENANCE", null, null, null, null,
                null, null, null, Map.of("ac_type", "CASSETTE", "capacity_btu", "24000"), "newest", 1, 20));
        assertThat(attrPage.items()).extracting(ServiceOfferingResponse::id).containsExactly(fixedAc.id());

        // 4. Reject unknown attribute filter key / unsafe input
        assertThatThrownBy(() -> searchService.searchPublicCatalog(new CatalogSearchCriteria(
                null, "AC_CLEANING_MAINTENANCE", null, null, null, null,
                null, null, null, Map.of("malicious_col", "1; DROP TABLE providers"), "rating", 1, 20)))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode()).isEqualTo(CommonErrorCode.VALIDATION_FAILED.name()));

        // 5. DB CHECK constraint enforces active <-> publication_status sync
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE service_offerings SET publication_status = 'DRAFT', active = TRUE WHERE id = ?",
                fixedAc.id()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void postgresSearchPreservesTwoTierOrganizationAndTechnicianQualificationEligibility() {
        String catCode = "QUAL_SEARCH_" + java.util.UUID.randomUUID().toString().substring(0, 5).toUpperCase();
        java.util.UUID catId = java.util.UUID.randomUUID();
        java.util.UUID credTypeId = java.util.UUID.randomUUID();
        java.util.UUID qualOfferingId = java.util.UUID.randomUUID();
        java.util.UUID unqualOfferingId = java.util.UUID.randomUUID();

        jdbcTemplate.update("""
                INSERT INTO service_categories (id, code, name, display_order, active, requires_qualification, min_workmanship_days, max_workmanship_days, default_workmanship_days, policy_version)
                VALUES (?, ?, 'Điện lạnh có chứng chỉ', 99, TRUE, TRUE, 0, 30, 14, 1)
                """, catId, catCode);
        jdbcTemplate.update("""
                INSERT INTO credential_types (id, code, name, default_target_scope, default_requires_expiry, active, created_at, updated_at)
                VALUES (?, ?, 'Chứng chỉ an toàn điện', 'TECHNICIAN', FALSE, TRUE, NOW(), NOW())
                """, credTypeId, "CERT_" + catCode);
        jdbcTemplate.update("""
                INSERT INTO category_requirements (id, category_id, credential_type_id, required, target_scope, requires_expiry, display_order, created_at, updated_at)
                VALUES (?, ?, ?, TRUE, 'TECHNICIAN', FALSE, 1, NOW(), NOW())
                """, java.util.UUID.randomUUID(), catId, credTypeId);

        jdbcTemplate.update(
                "UPDATE technicians SET specialties = COALESCE(specialties, '') || ',' || ? WHERE id = ?",
                catCode, ProviderDataInitializer.DEMO_TECH_ID);

        java.util.UUID credId = java.util.UUID.randomUUID();
        jdbcTemplate.update("""
                INSERT INTO credentials (id, owner_type, owner_id, credential_type_id, status, created_at, updated_at)
                VALUES (?, 'TECHNICIAN', ?, ?, 'VERIFIED', NOW(), NOW())
                """, credId, ProviderDataInitializer.DEMO_TECH_ID, credTypeId);
        jdbcTemplate.update("""
                INSERT INTO credential_documents (id, credential_id, object_key, file_name, created_at)
                VALUES (?, ?, 'credentials/cert.pdf', 'cert.pdf', NOW())
                """, java.util.UUID.randomUUID(), credId);

        offeringRepository.saveAndFlush(ServiceOffering.builder()
                .id(qualOfferingId)
                .providerId(ProviderDataInitializer.PROVIDER_1_ID)
                .name("Dịch vụ đạt chuẩn KTV")
                .category(catCode)
                .basePrice(350_000L)
                .estimatedDurationMinutes(60)
                .active(true)
                .priceType(ServicePriceType.FIXED)
                .inspectionFee(0L)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.PUBLISHED)
                .shortDescription("Đạt chuẩn")
                .compatibilityMode(CompatibilityMode.NOT_APPLICABLE)
                .createdAt(java.time.Instant.now())
                .build());
        offeringRepository.saveAndFlush(ServiceOffering.builder()
                .id(unqualOfferingId)
                .providerId(ProviderDataInitializer.PROVIDER_2_ID)
                .name("Dịch vụ thiếu chứng chỉ KTV")
                .category(catCode)
                .basePrice(250_000L)
                .estimatedDurationMinutes(60)
                .active(true)
                .priceType(ServicePriceType.FIXED)
                .inspectionFee(0L)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(14)
                .publicationStatus(PublicationStatus.PUBLISHED)
                .shortDescription("Thiếu chứng chỉ")
                .compatibilityMode(CompatibilityMode.NOT_APPLICABLE)
                .createdAt(java.time.Instant.now())
                .build());

        var page = searchService.searchPublicCatalog(new CatalogSearchCriteria(
                null, catCode, null, null, null, null,
                null, null, null, Map.of(), "rating", 1, 20));
        assertThat(page.items()).extracting(ServiceOfferingResponse::id)
                .containsExactly(qualOfferingId)
                .doesNotContain(unqualOfferingId);

        // Regression: providerId != organizationId uses canonical ownerId=o.provider_id and Vietnamese specialty matching
        java.util.UUID distinctOrgId = java.util.UUID.randomUUID();
        java.util.UUID distinctProviderId = java.util.UUID.randomUUID();
        java.util.UUID distinctTechId = java.util.UUID.randomUUID();
        java.util.UUID distinctOfferingId = java.util.UUID.randomUUID();

        java.time.Instant now = java.time.Instant.now();
        organizationRepository.saveAndFlush(OrganizationEntity.builder()
                .id(distinctOrgId)
                .name("Org Tách Biệt ID")
                .ownerUserId("owner-distinct")
                .type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY)
                .status(OrganizationStatus.APPROVED)
                .phone("0901112233")
                .city("TP. Hồ Chí Minh")
                .address("789 Hai Bà Trưng, Q1")
                .createdAt(now)
                .updatedAt(now)
                .build());
        providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(distinctProviderId)
                .organizationId(distinctOrgId)
                .ownerProfileId("owner-distinct")
                .name("Provider Khác Org ID")
                .city("TP. Hồ Chí Minh")
                .phone("0901112233")
                .ratingAvg(4.9)
                .status("ACTIVE")
                .createdAt(now)
                .build());
        technicianRepository.saveAndFlush(Technician.builder()
                .id(distinctTechId)
                .providerId(distinctProviderId)
                .profileId("tech-distinct-1")
                .fullName("Thợ Điện Lạnh")
                .specialties("Điện lạnh")
                .status("ACTIVE")
                .createdAt(now)
                .build());

        java.util.UUID orgCredTypeId = jdbcTemplate.queryForObject(
                "SELECT r.credential_type_id FROM category_requirements r JOIN service_categories c ON c.id = r.category_id "
                        + "WHERE c.code = 'AC_REPAIR_INSTALL' AND r.target_scope = 'ORGANIZATION' AND r.required = TRUE LIMIT 1",
                java.util.UUID.class);
        if (orgCredTypeId != null) {
            java.util.UUID orgCredId = java.util.UUID.randomUUID();
            jdbcTemplate.update("""
                    INSERT INTO credentials (id, owner_type, owner_id, credential_type_id, status, expires_at, created_at, updated_at)
                    VALUES (?, 'ORGANIZATION', ?, ?, 'VERIFIED', NOW() + INTERVAL '365 days', NOW(), NOW())
                    """, orgCredId, distinctProviderId, orgCredTypeId);
            jdbcTemplate.update("""
                    INSERT INTO credential_documents (id, credential_id, object_key, file_name, created_at)
                    VALUES (?, ?, 'credentials/org-cert.pdf', 'org-cert.pdf', NOW())
                    """, java.util.UUID.randomUUID(), orgCredId);
        }

        offeringRepository.saveAndFlush(ServiceOffering.builder()
                .id(distinctOfferingId)
                .providerId(distinctProviderId)
                .name("Sửa điều hòa Org ID tách biệt")
                .category("AC_REPAIR_INSTALL")
                .basePrice(450_000L)
                .estimatedDurationMinutes(60)
                .active(true)
                .priceType(ServicePriceType.FIXED)
                .inspectionFee(0L)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .workmanshipDurationDays(30)
                .publicationStatus(PublicationStatus.PUBLISHED)
                .shortDescription("Hợp lệ với providerId != organizationId")
                .compatibilityMode(CompatibilityMode.NOT_APPLICABLE)
                .createdAt(java.time.Instant.now())
                .build());

        var distinctPage = searchService.searchPublicCatalog(new CatalogSearchCriteria(
                null, "AC_REPAIR_INSTALL", distinctProviderId, null, null, null,
                null, null, null, Map.of(), "rating", 1, 20));
        assertThat(distinctPage.items()).extracting(ServiceOfferingResponse::id)
                .containsExactly(distinctOfferingId);
    }
}
