package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import java.math.BigDecimal;
import java.sql.Connection;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

/**
 * Executes public marketplace catalog discovery in native PostgreSQL with unaccent keyword matching,
 * typed JSONB dynamic attribute filters, FIXED-only price range filtering, coverage matching,
 * complete two-tier (Organization + Technician) live qualification parity, and deterministic sorting.
 */
@Service
@RequiredArgsConstructor
public class ServiceCatalogSearchService {

    private static final Set<String> ALLOWED_SORTS = Set.of("rating", "price_asc", "price_desc", "newest");
    private static final Map<String, String> SORT_CLAUSES = Map.of(
            "rating", "p.rating_avg DESC, o.created_at DESC, o.id ASC",
            "price_asc", "o.base_price ASC, p.rating_avg DESC, o.id ASC",
            "price_desc", "o.base_price DESC, p.rating_avg DESC, o.id ASC",
            "newest", "o.created_at DESC, o.id ASC");

    private final DataSource dataSource;
    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ServiceOfferingRepository offeringRepository;
    private final ProviderRepository providerRepository;
    private final ServiceCategoryRepository categoryRepository;
    private final ServiceCategoryFieldRepository categoryFieldRepository;
    private final ProviderDomainService providerDomainService;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private volatile Boolean postgresDatabase;

    public record CatalogSearchCriteria(
            String q,
            String category,
            UUID providerId,
            ServicePriceType priceType,
            Long minPrice,
            Long maxPrice,
            String provinceCode,
            String wardCode,
            Double minRating,
            Map<String, String> attributeFilters,
            String sort,
            int page,
            int size) {}

    private record ValidatedAttributeFilter(
            ServiceCategoryFieldEntity field,
            BigDecimal minNum,
            BigDecimal maxNum,
            BigDecimal exactNum,
            Boolean boolVal,
            String textVal) {}

    @Transactional(readOnly = true)
    public PageResponse<ServiceOfferingResponse> searchPublicCatalog(CatalogSearchCriteria criteria) {
        int safePage = Math.max(1, criteria.page());
        int safeSize = Math.min(Math.max(1, criteria.size()), 50);
        String sortKey = normalizeSort(criteria.sort());
        validatePriceBounds(criteria.minPrice(), criteria.maxPrice());
        if (criteria.minRating() != null && (criteria.minRating() < 0 || criteria.minRating() > 5)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "minRating must be between 0 and 5.");
        }

        String normCategory = blankToNull(criteria.category());
        List<ValidatedAttributeFilter> attrFilters = validateAttributeFilters(normCategory, criteria.attributeFilters());

        if (!isPostgreSql()) {
            // H2 in-memory test profile reuses existing JPA catalog search instead of duplicating search logic.
            return providerDomainService.offeringsPage(normCategory, criteria.providerId(), criteria.q(), false, safePage, safeSize);
        }

        StringBuilder where = new StringBuilder("""
                WHERE o.active = TRUE
                  AND o.publication_status = 'PUBLISHED'
                  AND c.active = TRUE
                  AND p.status = 'ACTIVE'
                  AND (
                      (c.requires_qualification = FALSE
                       AND NOT EXISTS (SELECT 1 FROM category_requirements r0 WHERE r0.category_id = c.id))
                      OR (
                          EXISTS (SELECT 1 FROM category_requirements r1 WHERE r1.category_id = c.id)
                          AND NOT EXISTS (
                              SELECT 1 FROM category_requirements req
                              WHERE req.category_id = c.id
                                AND req.required = TRUE
                                AND req.target_scope = 'ORGANIZATION'
                                AND NOT EXISTS (
                                    SELECT 1 FROM credentials cred
                                    WHERE cred.owner_type = 'ORGANIZATION'
                                      AND cred.owner_id = COALESCE(p.organization_id, o.provider_id)
                                      AND cred.credential_type_id = req.credential_type_id
                                      AND cred.status = 'VERIFIED'
                                      AND (cred.expires_at IS NULL OR cred.expires_at > :now)
                                      AND (req.requires_expiry = FALSE OR cred.expires_at IS NOT NULL)
                                      AND EXISTS (SELECT 1 FROM credential_documents doc WHERE doc.credential_id = cred.id)
                                )
                          )
                          AND (
                              NOT EXISTS (
                                  SELECT 1 FROM category_requirements tr
                                  WHERE tr.category_id = c.id
                                    AND tr.required = TRUE
                                    AND tr.target_scope = 'TECHNICIAN'
                              )
                              OR EXISTS (
                                  SELECT 1 FROM technicians t
                                  WHERE t.provider_id = o.provider_id
                                    AND UPPER(t.status) = 'ACTIVE'
                                    AND t.specialties IS NOT NULL
                                    AND EXISTS (
                                        SELECT 1 FROM unnest(regexp_split_to_array(UPPER(TRIM(t.specialties)), '\\s*,\\s*')) AS sp(token)
                                        WHERE sp.token = 'ALL'
                                           OR sp.token = UPPER(c.code)
                                           OR (UPPER(c.code) IN ('AC_CLEANING_MAINTENANCE', 'AC_REPAIR_INSTALL')
                                               AND sp.token IN ('AIR_CONDITIONER', 'AC', 'ĐIỆN LẠNH'))
                                    )
                                    AND NOT EXISTS (
                                        SELECT 1 FROM category_requirements treq
                                        WHERE treq.category_id = c.id
                                          AND treq.required = TRUE
                                          AND treq.target_scope = 'TECHNICIAN'
                                          AND NOT EXISTS (
                                              SELECT 1 FROM credentials tcred
                                              WHERE tcred.owner_type = 'TECHNICIAN'
                                                AND tcred.owner_id = t.id
                                                AND tcred.credential_type_id = treq.credential_type_id
                                                AND tcred.status = 'VERIFIED'
                                                AND (tcred.expires_at IS NULL OR tcred.expires_at > :now)
                                                AND (treq.requires_expiry = FALSE OR tcred.expires_at IS NOT NULL)
                                                AND EXISTS (SELECT 1 FROM credential_documents tdoc WHERE tdoc.credential_id = tcred.id)
                                          )
                                    )
                              )
                          )
                      )
                  )
                """);

        MapSqlParameterSource params = new MapSqlParameterSource("now", java.sql.Timestamp.from(clock.instant()));

        if (normCategory != null) {
            where.append(" AND UPPER(o.category) = UPPER(:category)");
            params.addValue("category", normCategory);
        }
        if (criteria.providerId() != null) {
            where.append(" AND o.provider_id = :providerId");
            params.addValue("providerId", criteria.providerId());
        }
        String normQ = blankToNull(criteria.q());
        if (normQ != null) {
            params.addValue("qPattern", "%" + escapeLike(normQ.toLowerCase(Locale.ROOT)) + "%");
            where.append("""
                     AND (
                         unaccent(lower(o.name)) LIKE unaccent(lower(:qPattern)) ESCAPE '\\'
                         OR unaccent(lower(COALESCE(o.short_description, ''))) LIKE unaccent(lower(:qPattern)) ESCAPE '\\'
                         OR unaccent(lower(COALESCE(o.description, ''))) LIKE unaccent(lower(:qPattern)) ESCAPE '\\'
                         OR unaccent(lower(p.name)) LIKE unaccent(lower(:qPattern)) ESCAPE '\\'
                     )
                    """);
        }
        if (criteria.priceType() != null) {
            where.append(" AND o.price_type = :priceType");
            params.addValue("priceType", criteria.priceType().name());
        }
        if (criteria.minPrice() != null || criteria.maxPrice() != null) {
            // Fixed price range strictly filters FIXED offerings and never matches QUOTE_REQUIRED offerings.
            where.append(" AND o.price_type = 'FIXED'");
            if (criteria.minPrice() != null) {
                where.append(" AND o.base_price >= :minPrice");
                params.addValue("minPrice", criteria.minPrice());
            }
            if (criteria.maxPrice() != null) {
                where.append(" AND o.base_price <= :maxPrice");
                params.addValue("maxPrice", criteria.maxPrice());
            }
        }
        if (criteria.minRating() != null) {
            where.append(" AND p.rating_avg >= :minRating");
            params.addValue("minRating", criteria.minRating());
        }
        String normProvince = blankToNull(criteria.provinceCode());
        String normWard = blankToNull(criteria.wardCode());
        if (normProvince != null && normWard != null) {
            where.append("""
                     AND EXISTS (
                         SELECT 1 FROM service_coverage_areas ca
                         WHERE ca.service_offering_id = o.id AND ca.active = TRUE
                           AND ((ca.level = 'WARD' AND UPPER(ca.location_code) = UPPER(:wardCode))
                             OR (ca.level = 'PROVINCE' AND UPPER(ca.location_code) = UPPER(:provinceCode)))
                     )
                    """);
            params.addValue("wardCode", normWard);
            params.addValue("provinceCode", normProvince);
        } else if (normWard != null) {
            where.append("""
                     AND EXISTS (
                         SELECT 1 FROM service_coverage_areas ca
                         WHERE ca.service_offering_id = o.id AND ca.active = TRUE
                           AND ca.level = 'WARD' AND UPPER(ca.location_code) = UPPER(:wardCode)
                     )
                    """);
            params.addValue("wardCode", normWard);
        } else if (normProvince != null) {
            where.append("""
                     AND EXISTS (
                         SELECT 1 FROM service_coverage_areas ca
                         WHERE ca.service_offering_id = o.id AND ca.active = TRUE
                           AND ca.level = 'PROVINCE' AND UPPER(ca.location_code) = UPPER(:provinceCode)
                     )
                    """);
            params.addValue("provinceCode", normProvince);
        }

        int idx = 0;
        for (ValidatedAttributeFilter f : attrFilters) {
            String keyParam = "attrKey" + idx;
            params.addValue(keyParam, f.field().getCode());
            switch (f.field().getFieldType()) {
                case BOOLEAN -> {
                    String valParam = "attrBool" + idx;
                    params.addValue(valParam, Boolean.toString(f.boolVal()));
                    where.append(" AND (o.attributes ->> :").append(keyParam).append(") = :").append(valParam);
                }
                case SELECT -> {
                    String valParam = "attrSel" + idx;
                    params.addValue(valParam, f.textVal());
                    where.append(" AND LOWER(o.attributes ->> :").append(keyParam).append(") = LOWER(:").append(valParam).append(")");
                }
                case MULTI_SELECT -> {
                    String jsonParam = "attrMulti" + idx;
                    params.addValue(jsonParam, toJsonArray(f.textVal()));
                    where.append(" AND (o.attributes -> :").append(keyParam).append(") @> CAST(:").append(jsonParam).append(" AS jsonb)");
                }
                case TEXT -> {
                    String patParam = "attrTxt" + idx;
                    params.addValue(patParam, "%" + escapeLike(f.textVal().toLowerCase(Locale.ROOT)) + "%");
                    where.append(" AND unaccent(lower(COALESCE(o.attributes ->> :").append(keyParam)
                            .append(", ''))) LIKE unaccent(lower(:").append(patParam).append(")) ESCAPE '\\'");
                }
                case NUMBER -> {
                    where.append(" AND (o.attributes ->> :").append(keyParam).append(") ~ '^-?[0-9]+(\\.[0-9]+)?$'");
                    if (f.exactNum() != null) {
                        String valParam = "attrNumEq" + idx;
                        params.addValue(valParam, f.exactNum());
                        where.append(" AND CAST(o.attributes ->> :").append(keyParam).append(" AS NUMERIC) = :").append(valParam);
                    } else {
                        if (f.minNum() != null) {
                            String minParam = "attrNumMin" + idx;
                            params.addValue(minParam, f.minNum());
                            where.append(" AND CAST(o.attributes ->> :").append(keyParam).append(" AS NUMERIC) >= :").append(minParam);
                        }
                        if (f.maxNum() != null) {
                            String maxParam = "attrNumMax" + idx;
                            params.addValue(maxParam, f.maxNum());
                            where.append(" AND CAST(o.attributes ->> :").append(keyParam).append(" AS NUMERIC) <= :").append(maxParam);
                        }
                    }
                }
            }
            idx++;
        }

        String fromSql = """
                FROM service_offerings o
                JOIN providers p ON p.id = o.provider_id
                JOIN service_categories c ON UPPER(c.code) = UPPER(o.category)
                """;
        Long totalObj = jdbcTemplate.queryForObject("SELECT COUNT(*) " + fromSql + where, params, Long.class);
        long total = totalObj != null ? totalObj : 0L;
        if (total == 0) {
            return PageResponse.of(List.of(), safePage, safeSize, 0L);
        }

        params.addValue("limit", safeSize);
        params.addValue("offset", (safePage - 1) * safeSize);
        String orderBy = SORT_CLAUSES.get(sortKey);
        String idSql = "SELECT o.id " + fromSql + where + " ORDER BY " + orderBy + " LIMIT :limit OFFSET :offset";
        List<UUID> orderedIds = jdbcTemplate.query(idSql, params, (rs, rowNum) -> rs.getObject(1, UUID.class));
        if (orderedIds.isEmpty()) {
            return PageResponse.of(List.of(), safePage, safeSize, total);
        }

        Map<UUID, ServiceOffering> byId = offeringRepository.findAllById(orderedIds).stream()
                .collect(Collectors.toMap(ServiceOffering::getId, o -> o));
        List<ServiceOffering> orderedOfferings = orderedIds.stream().map(byId::get).filter(Objects::nonNull).toList();
        Set<UUID> pIds = orderedOfferings.stream().map(ServiceOffering::getProviderId).collect(Collectors.toSet());
        Map<UUID, String> pNames = pIds.isEmpty() ? Map.of()
                : providerRepository.findAllById(pIds).stream()
                        .collect(Collectors.toMap(ProviderEntity::getId, ProviderEntity::getName));
        return PageResponse.of(providerDomainService.toOfferingResponses(orderedOfferings, pNames), safePage, safeSize, total);
    }

    private List<ValidatedAttributeFilter> validateAttributeFilters(
            String normCategory, Map<String, String> rawFilters) {
        if (rawFilters == null || rawFilters.isEmpty()) {
            return List.of();
        }
        Map<String, String> nonBlank = new LinkedHashMap<>();
        for (var e : rawFilters.entrySet()) {
            if (e.getKey() != null && !e.getKey().isBlank() && e.getValue() != null && !e.getValue().isBlank()) {
                nonBlank.put(ServiceCategoryFieldEntity.normalizeCode(e.getKey()), e.getValue().trim());
            }
        }
        if (nonBlank.isEmpty()) {
            return List.of();
        }
        if (normCategory == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "category is required when filtering by dynamic attributes.");
        }
        ServiceCategoryEntity category = categoryRepository
                .findByCodeIgnoreCase(ServiceCategoryEntity.normalizeCode(normCategory))
                .filter(ServiceCategoryEntity::isActive)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Active service category not found: " + normCategory));
        Map<String, ServiceCategoryFieldEntity> filterableFields = categoryFieldRepository
                .findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(category.getId())
                .stream()
                .filter(ServiceCategoryFieldEntity::isFilterable)
                .collect(Collectors.toMap(ServiceCategoryFieldEntity::getCode, f -> f, (a, b) -> a));

        List<ValidatedAttributeFilter> parsed = new java.util.ArrayList<>(nonBlank.size());
        for (var entry : nonBlank.entrySet()) {
            ServiceCategoryFieldEntity field = filterableFields.get(entry.getKey());
            if (field == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Unknown or non-filterable attribute code for category " + category.getCode() + ": " + entry.getKey());
            }
            parsed.add(parseFilterValue(field, entry.getValue()));
        }
        return parsed;
    }

    private static ValidatedAttributeFilter parseFilterValue(ServiceCategoryFieldEntity field, String raw) {
        return switch (field.getFieldType()) {
            case BOOLEAN -> {
                if (!"true".equalsIgnoreCase(raw) && !"false".equalsIgnoreCase(raw)) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Boolean attribute filter '" + field.getCode() + "' must be true or false.");
                }
                yield new ValidatedAttributeFilter(field, null, null, null, Boolean.parseBoolean(raw), null);
            }
            case SELECT, MULTI_SELECT -> {
                String canonical = field.getOptions().stream()
                        .map(o -> o.value())
                        .filter(v -> v.equalsIgnoreCase(raw))
                        .findFirst()
                        .orElseThrow(() -> new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Invalid option filter '" + raw + "' for attribute '" + field.getCode() + "'."));
                yield new ValidatedAttributeFilter(field, null, null, null, null, canonical);
            }
            case TEXT -> new ValidatedAttributeFilter(field, null, null, null, null, raw);
            case NUMBER -> {
                if (raw.contains("..")) {
                    String[] parts = raw.split("\\.\\.", 2);
                    BigDecimal min = parts[0].isBlank() ? null : parseBigDecimal(field.getCode(), parts[0]);
                    BigDecimal max = parts[1].isBlank() ? null : parseBigDecimal(field.getCode(), parts[1]);
                    if (min == null && max == null) {
                        throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Numeric range filter '" + field.getCode() + "' is empty.");
                    }
                    if (min != null && max != null && min.compareTo(max) > 0) {
                        throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Numeric range min must be <= max for '" + field.getCode() + "'.");
                    }
                    yield new ValidatedAttributeFilter(field, min, max, null, null, null);
                }
                BigDecimal exact = parseBigDecimal(field.getCode(), raw);
                yield new ValidatedAttributeFilter(field, null, null, exact, null, null);
            }
        };
    }

    private static BigDecimal parseBigDecimal(String code, String raw) {
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ex) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Invalid numeric filter for attribute '" + code + "': " + raw);
        }
    }

    private String toJsonArray(String singleValue) {
        try {
            return objectMapper.writeValueAsString(List.of(singleValue));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize JSON array filter", e);
        }
    }

    private boolean isPostgreSql() {
        Boolean cached = postgresDatabase;
        if (cached != null) {
            return cached;
        }
        try (Connection conn = dataSource.getConnection()) {
            String product = conn.getMetaData().getDatabaseProductName();
            boolean pg = product != null && product.toLowerCase(Locale.ROOT).contains("postgres");
            postgresDatabase = pg;
            return pg;
        } catch (Exception e) {
            postgresDatabase = false;
            return false;
        }
    }

    private static String normalizeSort(String sort) {
        if (sort == null || sort.isBlank()) {
            return "rating";
        }
        String norm = sort.trim().toLowerCase(Locale.ROOT);
        if (!ALLOWED_SORTS.contains(norm)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Unsupported sort option: " + sort + ". Allowed: " + ALLOWED_SORTS);
        }
        return norm;
    }

    private static void validatePriceBounds(Long minPrice, Long maxPrice) {
        if (minPrice != null && minPrice < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "minPrice must be >= 0.");
        }
        if (maxPrice != null && maxPrice < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "maxPrice must be >= 0.");
        }
        if (minPrice != null && maxPrice != null && minPrice > maxPrice) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "minPrice must be <= maxPrice.");
        }
    }

    private static String escapeLike(String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
