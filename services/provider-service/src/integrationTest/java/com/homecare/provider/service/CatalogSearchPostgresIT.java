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
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.organization.service.SupabaseRoleClient;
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

        ServiceOfferingResponse fixedAc = providerDomainService.saveOffering(null, new OfferingInput(
                ProviderDataInitializer.PROVIDER_1_ID,
                "Vệ sinh máy lạnh âm trần chuyên sâu",
                "AC_CLEANING_MAINTENANCE",
                "Xịt rửa cao áp & khử khuẩn dàn lạnh",
                320_000L, 75, false, ServicePriceType.FIXED, null,
                InspectionFeePolicy.NO_FEE, 14, PublicationStatus.DRAFT,
                "Bảo dưỡng máy lạnh sạch khuẩn", null, null, null, null, false, List.of(),
                Map.of("ac_type", "CASSETTE", "capacity_btu", 24000, "inverter_supported", true),
                CompatibilityMode.ALL_OF_SUPPORTED_TYPES,
                new DeviceCompatibilitySpec(List.of("AIR_CONDITIONER"), List.of(), List.of())), orgActor);
        providerDomainService.replaceOfferingCoverage(
                fixedAc.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(fixedAc.id(), orgActor);

        ServiceOfferingResponse quoteAc = providerDomainService.saveOffering(null, new OfferingInput(
                ProviderDataInitializer.PROVIDER_1_ID,
                "Khảo sát & vệ sinh hệ thống điều hòa trung tâm",
                "AC_CLEANING_MAINTENANCE",
                "Kiểm tra toàn hệ thống VRV",
                0L, 90, false, ServicePriceType.QUOTE_REQUIRED, 100_000L,
                InspectionFeePolicy.CREDIT_FULL, 14, PublicationStatus.DRAFT,
                "Báo giá sau khảo sát", null, null, null, null, false, List.of(),
                Map.of("ac_type", "DUCTED", "capacity_btu", 48000, "inverter_supported", true)), orgActor);
        providerDomainService.replaceOfferingCoverage(
                quoteAc.id(),
                new UpsertServiceCoverageRequest(List.of(new CoverageAreaItem("79", "PROVINCE", true))),
                orgActor);
        providerDomainService.publishOffering(quoteAc.id(), orgActor);

        ServiceOfferingResponse unpublishedDraft = providerDomainService.saveOffering(null, new OfferingInput(
                ProviderDataInitializer.PROVIDER_1_ID,
                "Vệ sinh máy lạnh bản nháp bí mật",
                "AC_CLEANING_MAINTENANCE",
                "Chưa mở bán",
                150_000L, 45, false, ServicePriceType.FIXED, null,
                InspectionFeePolicy.NO_FEE, 14, PublicationStatus.DRAFT,
                "Draft hidden", null, null, null, null, false, List.of()), orgActor);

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
}
