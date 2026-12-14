package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import com.homecare.provider.entity.ServiceCategoryFieldOption;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Manages category-specific dynamic offering attribute schemas configured by Admin
 * and exposed for both provider authoring and customer catalog filtering.
 */
@Service
@RequiredArgsConstructor
public class ServiceCategoryFieldService {

    public static final int MAX_FIELDS_PER_CATEGORY = 30;
    private static final int MAX_LABEL_LENGTH = 120;
    private static final int MAX_HELP_TEXT_LENGTH = 300;
    private static final int MAX_UNIT_LENGTH = 30;
    private static final int MAX_TEXT_FIELD_LENGTH = 500;
    private static final Pattern FIELD_CODE_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{1,59}$");
    private static final Pattern OPTION_VALUE_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,60}$");

    private final ServiceCategoryRepository categoryRepository;
    private final ServiceCategoryFieldRepository fieldRepository;
    private final ServiceOfferingRepository offeringRepository;
    private final DynamicOfferingAttributeValidator attributeValidator;
    private final DeviceCompatibilityEvaluator compatibilityEvaluator;
    private final ProviderOutboxPublisher outboxPublisher;
    private final Clock clock;

    public record ServiceCategoryFieldResponse(
            UUID id,
            UUID categoryId,
            String code,
            String label,
            String helpText,
            ServiceCategoryFieldType fieldType,
            boolean required,
            boolean filterable,
            boolean active,
            int displayOrder,
            String unit,
            BigDecimal minValue,
            BigDecimal maxValue,
            Integer maxLength,
            List<ServiceCategoryFieldOption> options,
            Long version) {

        public static ServiceCategoryFieldResponse from(ServiceCategoryFieldEntity e) {
            return new ServiceCategoryFieldResponse(
                    e.getId(),
                    e.getCategoryId(),
                    e.getCode(),
                    e.getLabel(),
                    e.getHelpText(),
                    e.getFieldType(),
                    e.isRequired(),
                    e.isFilterable(),
                    e.isActive(),
                    e.getDisplayOrder(),
                    e.getUnit(),
                    e.getMinValue(),
                    e.getMaxValue(),
                    e.getMaxLength(),
                    e.getOptions() != null ? List.copyOf(e.getOptions()) : List.of(),
                    e.getVersion());
        }
    }

    public record CreateCategoryFieldRequest(
            String code,
            String label,
            String helpText,
            ServiceCategoryFieldType fieldType,
            Boolean required,
            Boolean filterable,
            Boolean active,
            Integer displayOrder,
            String unit,
            BigDecimal minValue,
            BigDecimal maxValue,
            Integer maxLength,
            List<ServiceCategoryFieldOption> options) {}

    public record UpdateCategoryFieldRequest(
            String label,
            String helpText,
            ServiceCategoryFieldType fieldType,
            Boolean required,
            Boolean filterable,
            Boolean active,
            Integer displayOrder,
            String unit,
            BigDecimal minValue,
            BigDecimal maxValue,
            Integer maxLength,
            List<ServiceCategoryFieldOption> options,
            Long version) {}

    public record UpdateCategoryFieldStatusRequest(
            @NotNull Boolean active,
            Long version) {}

    public record ReorderCategoryFieldsRequest(
            @NotNull List<UUID> fieldIds) {}

    @Transactional(readOnly = true)
    public List<ServiceCategoryFieldResponse> listAdminFields(UUID categoryId) {
        requireCategory(categoryId);
        return fieldRepository.findByCategoryIdOrderByDisplayOrderAscCodeAsc(categoryId).stream()
                .map(ServiceCategoryFieldResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<ServiceCategoryFieldResponse> listPublicFieldsByCategoryCode(String rawCode) {
        String code = ServiceCategoryEntity.normalizeCode(rawCode);
        ServiceCategoryEntity category = categoryRepository.findByCodeIgnoreCase(code)
                .filter(ServiceCategoryEntity::isActive)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Active service category not found: " + code));
        return fieldRepository.findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(category.getId()).stream()
                .map(ServiceCategoryFieldResponse::from)
                .toList();
    }

    @Transactional
    public ServiceCategoryFieldResponse createField(UUID categoryId, CreateCategoryFieldRequest req) {
        ServiceCategoryEntity category = requireCategory(categoryId);
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        if (fieldRepository.countByCategoryId(categoryId) >= MAX_FIELDS_PER_CATEGORY) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Mỗi danh mục tối đa " + MAX_FIELDS_PER_CATEGORY + " trường thuộc tính.");
        }
        String code = ServiceCategoryFieldEntity.normalizeCode(req.code());
        if (!FIELD_CODE_PATTERN.matcher(code).matches()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field code must match ^[a-z][a-z0-9_]{1,59}$.");
        }
        if (fieldRepository.existsByCategoryIdAndCodeIgnoreCase(categoryId, code)) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Field code already exists in category: " + code);
        }
        if (req.fieldType() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "fieldType is required.");
        }

        String label = requireNonBlank(req.label(), "label", MAX_LABEL_LENGTH);
        String helpText = normalizeOptional(req.helpText(), "helpText", MAX_HELP_TEXT_LENGTH);
        String unit = normalizeOptional(req.unit(), "unit", MAX_UNIT_LENGTH);
        List<ServiceCategoryFieldOption> normalizedOptions = normalizeOptions(req.fieldType(), req.options());
        validateConstraints(req.fieldType(), req.minValue(), req.maxValue(), req.maxLength(), normalizedOptions);

        int defaultOrder = (int) fieldRepository.countByCategoryId(categoryId) + 1;
        ServiceCategoryFieldEntity entity = ServiceCategoryFieldEntity.builder()
                .id(UUID.randomUUID())
                .categoryId(categoryId)
                .code(code)
                .label(label)
                .helpText(helpText)
                .fieldType(req.fieldType())
                .required(Boolean.TRUE.equals(req.required()))
                .filterable(Boolean.TRUE.equals(req.filterable()))
                .active(req.active() == null || req.active())
                .displayOrder(req.displayOrder() != null ? req.displayOrder() : defaultOrder)
                .unit(unit)
                .minValue(req.fieldType() == ServiceCategoryFieldType.NUMBER ? req.minValue() : null)
                .maxValue(req.fieldType() == ServiceCategoryFieldType.NUMBER ? req.maxValue() : null)
                .maxLength(req.fieldType() == ServiceCategoryFieldType.TEXT ? req.maxLength() : null)
                .options(normalizedOptions)
                .build();
        ServiceCategoryFieldEntity saved = fieldRepository.saveAndFlush(entity);
        if (saved.isActive() && saved.isRequired()) {
            reconcilePublishedOfferingsAfterFieldPolicyChange(category);
        }
        return ServiceCategoryFieldResponse.from(saved);
    }

    @Transactional
    public ServiceCategoryFieldResponse updateField(UUID categoryId, UUID fieldId, UpdateCategoryFieldRequest req) {
        ServiceCategoryEntity category = requireCategory(categoryId);
        if (req == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Request body is required.");
        }
        ServiceCategoryFieldEntity entity = fieldRepository.findByIdAndCategoryId(fieldId, categoryId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Category field not found."));
        verifyExpectedVersion(entity, req.version());

        if (req.fieldType() != null && req.fieldType() != entity.getFieldType()) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "fieldType is immutable once created to protect existing offering attributes.");
        }
        boolean wasActive = entity.isActive();
        if (Boolean.FALSE.equals(req.active()) && wasActive) {
            assertNotReferencedByPublishedCompatibility(category.getCode(), entity.getCode());
        }

        boolean policyTightened = false;
        if (req.label() != null) {
            entity.setLabel(requireNonBlank(req.label(), "label", MAX_LABEL_LENGTH));
        }
        if (req.helpText() != null) {
            entity.setHelpText(normalizeOptional(req.helpText(), "helpText", MAX_HELP_TEXT_LENGTH));
        }
        if (req.unit() != null) {
            String nextUnit = normalizeOptional(req.unit(), "unit", MAX_UNIT_LENGTH);
            String prevUnit = normalizeOptional(entity.getUnit(), "unit", MAX_UNIT_LENGTH);
            boolean unitChanged = !Objects.equals(
                    prevUnit != null ? prevUnit.toUpperCase(Locale.ROOT) : null,
                    nextUnit != null ? nextUnit.toUpperCase(Locale.ROOT) : null);
            if (unitChanged) {
                assertNotReferencedByPublishedCompatibility(category.getCode(), entity.getCode());
            }
            entity.setUnit(nextUnit);
        }
        if (req.required() != null) {
            if (!entity.isRequired() && req.required()) {
                policyTightened = true;
            }
            entity.setRequired(req.required());
        }
        if (req.filterable() != null) {
            entity.setFilterable(req.filterable());
        }
        if (req.active() != null) {
            entity.setActive(req.active());
        }
        if (req.displayOrder() != null) {
            entity.setDisplayOrder(req.displayOrder());
        }

        BigDecimal nextMin = req.minValue() != null ? req.minValue() : entity.getMinValue();
        BigDecimal nextMax = req.maxValue() != null ? req.maxValue() : entity.getMaxValue();
        Integer nextMaxLen = req.maxLength() != null ? req.maxLength() : entity.getMaxLength();
        List<ServiceCategoryFieldOption> nextOptions = req.options() != null
                ? normalizeOptions(entity.getFieldType(), req.options())
                : entity.getOptions();

        validateConstraints(entity.getFieldType(), nextMin, nextMax, nextMaxLen, nextOptions);
        if (entity.getFieldType() == ServiceCategoryFieldType.NUMBER) {
            if ((nextMin != null && (entity.getMinValue() == null || nextMin.compareTo(entity.getMinValue()) > 0))
                    || (nextMax != null && (entity.getMaxValue() == null || nextMax.compareTo(entity.getMaxValue()) < 0))) {
                policyTightened = true;
            }
        }
        if (entity.getFieldType() == ServiceCategoryFieldType.TEXT
                && nextMaxLen != null
                && (entity.getMaxLength() == null || nextMaxLen < entity.getMaxLength())) {
            policyTightened = true;
        }
        if (req.options() != null) {
            assertRemovedOptionsUnused(category.getCode(), entity.getCode(), entity.getOptions(), nextOptions);
        }

        entity.setMinValue(entity.getFieldType() == ServiceCategoryFieldType.NUMBER ? nextMin : null);
        entity.setMaxValue(entity.getFieldType() == ServiceCategoryFieldType.NUMBER ? nextMax : null);
        entity.setMaxLength(entity.getFieldType() == ServiceCategoryFieldType.TEXT ? nextMaxLen : null);
        entity.setOptions(nextOptions);

        ServiceCategoryFieldEntity saved = fieldRepository.saveAndFlush(entity);
        if (saved.isActive() && (policyTightened || !wasActive)) {
            reconcilePublishedOfferingsAfterFieldPolicyChange(category);
        }
        return ServiceCategoryFieldResponse.from(saved);
    }

    @Transactional
    public ServiceCategoryFieldResponse updateFieldStatus(
            UUID categoryId, UUID fieldId, UpdateCategoryFieldStatusRequest req) {
        ServiceCategoryEntity category = requireCategory(categoryId);
        if (req == null || req.active() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "active flag is required.");
        }
        ServiceCategoryFieldEntity entity = fieldRepository.findByIdAndCategoryId(fieldId, categoryId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Category field not found."));
        verifyExpectedVersion(entity, req.version());
        boolean wasActive = entity.isActive();
        if (Boolean.FALSE.equals(req.active()) && wasActive) {
            assertNotReferencedByPublishedCompatibility(category.getCode(), entity.getCode());
        }
        entity.setActive(req.active());
        ServiceCategoryFieldEntity saved = fieldRepository.saveAndFlush(entity);
        if (!wasActive && saved.isActive()) {
            reconcilePublishedOfferingsAfterFieldPolicyChange(category);
        }
        return ServiceCategoryFieldResponse.from(saved);
    }

    private void assertNotReferencedByPublishedCompatibility(String categoryCode, String fieldCode) {
        List<ServiceOffering> activeOfferings = offeringRepository.findByCategoryIgnoreCaseAndActiveTrue(categoryCode);
        for (ServiceOffering offering : activeOfferings) {
            var spec = offering.getDeviceCompatibility();
            if (spec == null || spec.attributeRules() == null) {
                continue;
            }
            boolean referenced = spec.attributeRules().stream().anyMatch(rule ->
                    fieldCode.equalsIgnoreCase(rule.linkedFieldCode())
                            || fieldCode.equalsIgnoreCase(rule.minLinkedFieldCode())
                            || fieldCode.equalsIgnoreCase(rule.maxLinkedFieldCode()));
            if (referenced) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Không thể tắt trường '" + fieldCode
                                + "' vì đang được sử dụng trong điều kiện tương thích thiết bị của dịch vụ đang mở bán.");
            }
        }
    }

    private void assertRemovedOptionsUnused(
            String categoryCode,
            String fieldCode,
            List<ServiceCategoryFieldOption> previous,
            List<ServiceCategoryFieldOption> next) {
        Set<String> nextValues = next.stream()
                .map(o -> o.value().toUpperCase(Locale.ROOT))
                .collect(Collectors.toSet());
        Set<String> removed = previous.stream()
                .map(o -> o.value().toUpperCase(Locale.ROOT))
                .filter(v -> !nextValues.contains(v))
                .collect(Collectors.toSet());
        if (removed.isEmpty()) {
            return;
        }
        List<ServiceOffering> activeOfferings = offeringRepository.findByCategoryIgnoreCaseAndActiveTrue(categoryCode);
        for (ServiceOffering offering : activeOfferings) {
            Map<String, Object> attrs = offering.getAttributes();
            if (attrs == null || !attrs.containsKey(fieldCode)) {
                continue;
            }
            Object raw = attrs.get(fieldCode);
            if (raw instanceof String s && removed.contains(s.trim().toUpperCase(Locale.ROOT))) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Không thể xóa tùy chọn đang được sử dụng bởi dịch vụ đang mở bán (" + s + ").");
            }
            if (raw instanceof Collection<?> col && col.stream()
                    .anyMatch(v -> v != null && removed.contains(v.toString().trim().toUpperCase(Locale.ROOT)))) {
                throw new DomainException(CommonErrorCode.CONFLICT,
                        "Không thể xóa tùy chọn đang được sử dụng bởi dịch vụ đang mở bán.");
            }
        }
    }

    private void reconcilePublishedOfferingsAfterFieldPolicyChange(ServiceCategoryEntity category) {
        int nextPolicyVersion = Math.max(1, category.getPolicyVersion()) + 1;
        category.setPolicyVersion(nextPolicyVersion);
        categoryRepository.save(category);
        List<ServiceCategoryFieldEntity> activeFields =
                fieldRepository.findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(category.getId());
        List<ServiceOffering> activeOfferings = offeringRepository.findByCategoryIgnoreCaseAndActiveTrue(category.getCode());
        List<ServiceOffering> toDeactivate = new ArrayList<>();
        for (ServiceOffering offering : activeOfferings) {
            List<String> attrIssues = attributeValidator.evaluateRequiredForPublish(activeFields, offering.getAttributes());
            List<String> compatIssues = compatibilityEvaluator.evaluatePublishReadiness(activeFields, offering);
            if (!attrIssues.isEmpty() || !compatIssues.isEmpty()) {
                offering.transitionTo(PublicationStatus.INACTIVE);
                toDeactivate.add(offering);
            }
        }
        if (toDeactivate.isEmpty()) {
            return;
        }
        offeringRepository.saveAll(toDeactivate);
        outboxPublisher.enqueueOfferingDeactivatedEvents(
                toDeactivate, "DYNAMIC_FIELD_POLICY_CHANGED", nextPolicyVersion, clock.instant());
    }

    @Transactional
    public List<ServiceCategoryFieldResponse> reorderFields(UUID categoryId, ReorderCategoryFieldsRequest req) {
        requireCategory(categoryId);
        if (req == null || req.fieldIds() == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "fieldIds list is required.");
        }
        List<ServiceCategoryFieldEntity> existing = fieldRepository.findByCategoryIdOrderByDisplayOrderAscCodeAsc(categoryId);
        Map<UUID, ServiceCategoryFieldEntity> byId = new HashMap<>();
        for (ServiceCategoryFieldEntity f : existing) {
            byId.put(f.getId(), f);
        }
        Set<UUID> seen = new HashSet<>();
        int order = 1;
        for (UUID fieldId : req.fieldIds()) {
            if (fieldId == null || !seen.add(fieldId) || !byId.containsKey(fieldId)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "fieldIds must contain valid unique field IDs belonging to the category.");
            }
            byId.get(fieldId).setDisplayOrder(order++);
        }
        for (ServiceCategoryFieldEntity remaining : existing) {
            if (!seen.contains(remaining.getId())) {
                remaining.setDisplayOrder(order++);
            }
        }
        fieldRepository.saveAllAndFlush(existing);
        return fieldRepository.findByCategoryIdOrderByDisplayOrderAscCodeAsc(categoryId).stream()
                .map(ServiceCategoryFieldResponse::from)
                .toList();
    }

    private ServiceCategoryEntity requireCategory(UUID categoryId) {
        if (categoryId == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "categoryId is required.");
        }
        return categoryRepository.findById(categoryId)
                .orElseThrow(() -> new DomainException(CommonErrorCode.RESOURCE_NOT_FOUND,
                        "Service category not found."));
    }

    private static void verifyExpectedVersion(ServiceCategoryFieldEntity entity, Long expectedVersion) {
        if (expectedVersion != null && entity.getVersion() != null && !expectedVersion.equals(entity.getVersion())) {
            throw new DomainException(CommonErrorCode.CONFLICT,
                    "Category field was modified concurrently. Please reload and retry.");
        }
    }

    private static String requireNonBlank(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, field + " must not be blank.");
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, field + " must be <= " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static String normalizeOptional(String raw, String field, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > maxLen) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED, field + " must be <= " + maxLen + " characters.");
        }
        return trimmed;
    }

    private static List<ServiceCategoryFieldOption> normalizeOptions(
            ServiceCategoryFieldType type, List<ServiceCategoryFieldOption> raw) {
        if (type != ServiceCategoryFieldType.SELECT && type != ServiceCategoryFieldType.MULTI_SELECT) {
            return List.of();
        }
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<ServiceCategoryFieldOption> normalized = new ArrayList<>(raw.size());
        Set<String> seenValues = new HashSet<>();
        for (ServiceCategoryFieldOption opt : raw) {
            if (opt == null || opt.value() == null || opt.value().isBlank()
                    || opt.label() == null || opt.label().isBlank()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Each option requires non-blank value and label.");
            }
            String value = opt.value().trim();
            if (!OPTION_VALUE_PATTERN.matcher(value).matches()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Option value must match ^[A-Za-z0-9_-]{1,60}$: " + value);
            }
            String key = value.toUpperCase(Locale.ROOT);
            if (!seenValues.add(key)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Duplicate option value: " + value);
            }
            normalized.add(new ServiceCategoryFieldOption(value, opt.label().trim()));
        }
        return List.copyOf(normalized);
    }

    private static void validateConstraints(
            ServiceCategoryFieldType type,
            BigDecimal minValue,
            BigDecimal maxValue,
            Integer maxLength,
            List<ServiceCategoryFieldOption> options) {
        if (type == ServiceCategoryFieldType.SELECT || type == ServiceCategoryFieldType.MULTI_SELECT) {
            if (options == null || options.isEmpty()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        type + " field requires at least one option.");
            }
        }
        if (type == ServiceCategoryFieldType.NUMBER && minValue != null && maxValue != null
                && minValue.compareTo(maxValue) > 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "minValue must be <= maxValue.");
        }
        if (type == ServiceCategoryFieldType.TEXT && maxLength != null
                && (maxLength <= 0 || maxLength > MAX_TEXT_FIELD_LENGTH)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "maxLength must be between 1 and " + MAX_TEXT_FIELD_LENGTH + ".");
        }
    }
}
