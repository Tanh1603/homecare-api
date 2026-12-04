package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.web.PageResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.entity.ServiceCoverageAreaEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceCoverageAreaRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import java.math.BigDecimal;
import java.sql.Connection;
import java.text.Normalizer;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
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
 * Executes public marketplace catalog discovery with PostgreSQL unaccent keyword matching,
 * typed JSONB dynamic attribute filters, FIXED-only price range filtering, coverage matching,
 * live qualification enforcement, and deterministic sorting.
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
    private final ServiceCoverageAreaRepository coverageAreaRepository;
    private final QualificationEligibilityService qualificationEligibilityService;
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
            String rawValue,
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

        if (isPostgreSql()) {
            return searchPostgres(criteria, normCategory, attrFilters, sortKey, safePage, safeSize);
        }
        return searchFallback(criteria, normCategory, attrFilters, sortKey, safePage, safeSize);
    }

    private PageResponse<ServiceOfferingResponse> searchPostgres(
            CatalogSearchCriteria criteria,
            String normCategory,
            List<ValidatedAttributeFilter> attrFilters,
            String sortKey,
            int page,
            int size) {
        StringBuilder where = new StringBuilder("""
                WHERE o.active = TRUE
                  AND o.publication_status = 'PUBLISHED'
                  AND c.active = TRUE
                  AND p.status = 'ACTIVE'
                  AND (
                      (c.requires_qualification = FALSE
                       AND NOT EXISTS (SELECT 1 FROM category_requirements r0 WHERE r0.category_id = c.id AND r0.required = TRUE))
                      OR (
                          EXISTS (SELECT 1 FROM category_requirements r1 WHERE r1.category_id = c.id AND r1.required = TRUE)
                          AND NOT EXISTS (
                              SELECT 1 FROM category_requirements req
                              WHERE req.category_id = c.id AND req.required = TRUE
                                AND (
                                    req.target_scope <> 'ORGANIZATION'
                                    OR NOT EXISTS (
                                        SELECT 1 FROM credentials cred
                                        WHERE cred.owner_type = 'ORGANIZATION'
                                          AND cred.owner_id = o.provider_id
                                          AND cred.credential_type_id = req.credential_type_id
                                          AND cred.status = 'VERIFIED'
                                          AND (cred.expires_at IS NULL OR cred.expires_at > :now)
                                          AND (req.requires_expiry = FALSE OR cred.expires_at IS NOT NULL)
                                          AND EXISTS (SELECT 1 FROM credential_documents doc WHERE doc.credential_id = cred.id)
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
            params.addValue("qPattern", "%" + normQ.toLowerCase(Locale.ROOT) + "%");
            where.append("""
                     AND (
                         unaccent(lower(o.name)) LIKE unaccent(lower(:qPattern))
                         OR unaccent(lower(COALESCE(o.short_description, ''))) LIKE unaccent(lower(:qPattern))
                         OR unaccent(lower(COALESCE(o.description, ''))) LIKE unaccent(lower(:qPattern))
                         OR unaccent(lower(p.name)) LIKE unaccent(lower(:qPattern))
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
                    params.addValue(patParam, "%" + f.textVal().toLowerCase(Locale.ROOT) + "%");
                    where.append(" AND unaccent(lower(COALESCE(o.attributes ->> :").append(keyParam)
                            .append(", ''))) LIKE unaccent(lower(:").append(patParam).append("))");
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
            return PageResponse.of(List.of(), page, size, 0L);
        }

        params.addValue("limit", size);
        params.addValue("offset", (page - 1) * size);
        String orderBy = SORT_CLAUSES.get(sortKey);
        String idSql = "SELECT o.id " + fromSql + where + " ORDER BY " + orderBy + " LIMIT :limit OFFSET :offset";
        List<UUID> orderedIds = jdbcTemplate.query(idSql, params, (rs, rowNum) -> rs.getObject(1, UUID.class));
        if (orderedIds.isEmpty()) {
            return PageResponse.of(List.of(), page, size, total);
        }

        Map<UUID, ServiceOffering> byId = offeringRepository.findAllById(orderedIds).stream()
                .collect(Collectors.toMap(ServiceOffering::getId, o -> o));
        List<ServiceOffering> orderedOfferings = orderedIds.stream().map(byId::get).filter(Objects::nonNull).toList();
        Set<UUID> pIds = orderedOfferings.stream().map(ServiceOffering::getProviderId).collect(Collectors.toSet());
        Map<UUID, String> pNames = pIds.isEmpty() ? Map.of()
                : providerRepository.findAllById(pIds).stream()
                        .collect(Collectors.toMap(ProviderEntity::getId, ProviderEntity::getName));
        return PageResponse.of(providerDomainService.toOfferingResponses(orderedOfferings, pNames), page, size, total);
    }

    private PageResponse<ServiceOfferingResponse> searchFallback(
            CatalogSearchCriteria criteria,
            String normCategory,
            List<ValidatedAttributeFilter> attrFilters,
            String sortKey,
            int page,
            int size) {
        List<ServiceOffering> activeOfferings = offeringRepository.findByActiveTrueOrderByCreatedAtDesc();
        Map<String, ServiceCategoryEntity> activeCategories = categoryRepository.findAll().stream()
                .filter(ServiceCategoryEntity::isActive)
                .collect(Collectors.toMap(c -> ServiceCategoryEntity.normalizeCode(c.getCode()), c -> c, (a, b) -> a));
        Set<UUID> providerIds = activeOfferings.stream().map(ServiceOffering::getProviderId).collect(Collectors.toSet());
        Map<UUID, ProviderEntity> activeProviders = providerIds.isEmpty() ? Map.of()
                : providerRepository.findAllById(providerIds).stream()
                        .filter(p -> "ACTIVE".equalsIgnoreCase(p.getStatus()))
                        .collect(Collectors.toMap(ProviderEntity::getId, p -> p));

        String normProvince = blankToNull(criteria.provinceCode());
        String normWard = blankToNull(criteria.wardCode());
        Map<UUID, List<ServiceCoverageAreaEntity>> coverageMap = (normProvince != null || normWard != null) && !activeOfferings.isEmpty()
                ? coverageAreaRepository.findByServiceOfferingIdInAndActiveTrue(
                        activeOfferings.stream().map(ServiceOffering::getId).collect(Collectors.toSet()))
                        .stream()
                        .collect(Collectors.groupingBy(ServiceCoverageAreaEntity::getServiceOfferingId))
                : Map.of();

        String normQ = foldAccents(criteria.q());
        List<ServiceOffering> matched = activeOfferings.stream()
                .filter(o -> o.getPublicationStatus() == PublicationStatus.PUBLISHED)
                .filter(o -> activeCategories.containsKey(ServiceCategoryEntity.normalizeCode(o.getCategory())))
                .filter(o -> activeProviders.containsKey(o.getProviderId()))
                .filter(o -> normCategory == null || normCategory.equalsIgnoreCase(o.getCategory()))
                .filter(o -> criteria.providerId() == null || criteria.providerId().equals(o.getProviderId()))
                .filter(o -> criteria.priceType() == null || criteria.priceType() == o.getPriceType())
                .filter(o -> matchesPriceRange(o, criteria.minPrice(), criteria.maxPrice()))
                .filter(o -> criteria.minRating() == null
                        || activeProviders.get(o.getProviderId()).getRatingAvg() >= criteria.minRating())
                .filter(o -> normQ == null || matchesKeywordFallback(o, activeProviders.get(o.getProviderId()), normQ))
                .filter(o -> matchesCoverageFallback(coverageMap.getOrDefault(o.getId(), List.of()), normProvince, normWard))
                .filter(o -> matchesAttributesFallback(o, attrFilters))
                .filter(o -> qualificationEligibilityService.isEligible(o.getProviderId(), o.getCategory()))
                .sorted(fallbackComparator(sortKey, activeProviders))
                .toList();

        long total = matched.size();
        int fromIdx = Math.min((page - 1) * size, matched.size());
        int toIdx = Math.min(fromIdx + size, matched.size());
        List<ServiceOffering> pageItems = matched.subList(fromIdx, toIdx);
        Map<UUID, String> pNames = activeProviders.entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getName()));
        return PageResponse.of(providerDomainService.toOfferingResponses(pageItems, pNames), page, size, total);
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
                yield new ValidatedAttributeFilter(field, raw, null, null, null, Boolean.parseBoolean(raw), null);
            }
            case SELECT, MULTI_SELECT -> {
                String canonical = field.getOptions().stream()
                        .map(o -> o.value())
                        .filter(v -> v.equalsIgnoreCase(raw))
                        .findFirst()
                        .orElseThrow(() -> new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Invalid option filter '" + raw + "' for attribute '" + field.getCode() + "'."));
                yield new ValidatedAttributeFilter(field, raw, null, null, null, null, canonical);
            }
            case TEXT -> new ValidatedAttributeFilter(field, raw, null, null, null, null, raw);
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
                    yield new ValidatedAttributeFilter(field, raw, min, max, null, null, null);
                }
                BigDecimal exact = parseBigDecimal(field.getCode(), raw);
                yield new ValidatedAttributeFilter(field, raw, null, null, exact, null, null);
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

    private static boolean matchesPriceRange(ServiceOffering o, Long minPrice, Long maxPrice) {
        if (minPrice == null && maxPrice == null) {
            return true;
        }
        if (o.getPriceType() != ServicePriceType.FIXED) {
            return false;
        }
        return (minPrice == null || o.getBasePrice() >= minPrice)
                && (maxPrice == null || o.getBasePrice() <= maxPrice);
    }

    private static boolean matchesKeywordFallback(ServiceOffering o, ProviderEntity p, String foldedQ) {
        return containsFolded(o.getName(), foldedQ)
                || containsFolded(o.getShortDescription(), foldedQ)
                || containsFolded(o.getDescription(), foldedQ)
                || containsFolded(p.getName(), foldedQ);
    }

    private static boolean containsFolded(String candidate, String foldedQ) {
        String folded = foldAccents(candidate);
        return folded != null && folded.contains(foldedQ);
    }

    private static boolean matchesCoverageFallback(
            List<ServiceCoverageAreaEntity> areas, String normProvince, String normWard) {
        if (normProvince == null && normWard == null) {
            return true;
        }
        return areas.stream().anyMatch(a -> {
            if (!a.isActive() || a.getLocationCode() == null) return false;
            if ("WARD".equalsIgnoreCase(a.getLevel()) && normWard != null && normWard.equalsIgnoreCase(a.getLocationCode())) {
                return true;
            }
            return "PROVINCE".equalsIgnoreCase(a.getLevel()) && normProvince != null && normProvince.equalsIgnoreCase(a.getLocationCode());
        });
    }

    private static boolean matchesAttributesFallback(ServiceOffering o, List<ValidatedAttributeFilter> filters) {
        if (filters.isEmpty()) {
            return true;
        }
        Map<String, Object> attrs = o.getAttributes() != null ? o.getAttributes() : Map.of();
        for (ValidatedAttributeFilter f : filters) {
            Object raw = attrs.get(f.field().getCode());
            if (raw == null) return false;
            boolean ok = switch (f.field().getFieldType()) {
                case BOOLEAN -> raw instanceof Boolean b && f.boolVal().equals(b);
                case SELECT -> f.textVal().equalsIgnoreCase(raw.toString());
                case MULTI_SELECT -> raw instanceof Collection<?> col
                        && col.stream().anyMatch(v -> v != null && f.textVal().equalsIgnoreCase(v.toString()));
                case TEXT -> containsFolded(raw.toString(), foldAccents(f.textVal()));
                case NUMBER -> {
                    BigDecimal val = raw instanceof BigDecimal bd ? bd
                            : raw instanceof Number n ? BigDecimal.valueOf(n.doubleValue()) : null;
                    if (val == null) yield false;
                    if (f.exactNum() != null) yield val.compareTo(f.exactNum()) == 0;
                    yield (f.minNum() == null || val.compareTo(f.minNum()) >= 0)
                            && (f.maxNum() == null || val.compareTo(f.maxNum()) <= 0);
                }
            };
            if (!ok) return false;
        }
        return true;
    }

    private static Comparator<ServiceOffering> fallbackComparator(
            String sortKey, Map<UUID, ProviderEntity> providers) {
        return switch (sortKey) {
            case "price_asc" -> Comparator.comparingLong(ServiceOffering::getBasePrice)
                    .thenComparing(Comparator.comparingDouble((ServiceOffering o) -> providers.get(o.getProviderId()).getRatingAvg()).reversed())
                    .thenComparing(ServiceOffering::getId);
            case "price_desc" -> Comparator.comparingLong(ServiceOffering::getBasePrice).reversed()
                    .thenComparing(Comparator.comparingDouble((ServiceOffering o) -> providers.get(o.getProviderId()).getRatingAvg()).reversed())
                    .thenComparing(ServiceOffering::getId);
            case "newest" -> Comparator.comparing(ServiceOffering::getCreatedAt).reversed()
                    .thenComparing(ServiceOffering::getId);
            default -> Comparator.comparingDouble((ServiceOffering o) -> providers.get(o.getProviderId()).getRatingAvg()).reversed()
                    .thenComparing(Comparator.comparing(ServiceOffering::getCreatedAt).reversed())
                    .thenComparing(ServiceOffering::getId);
        };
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

    private static String foldAccents(String input) {
        if (input == null || input.isBlank()) {
            return null;
        }
        String replaced = input.replace('đ', 'd').replace('Đ', 'D');
        return Normalizer.normalize(replaced, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .trim();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
