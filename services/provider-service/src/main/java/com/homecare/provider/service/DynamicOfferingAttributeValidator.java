package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.provider.dto.ProviderDtos.OfferingAttributeDetailDto;
import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import com.homecare.provider.entity.ServiceCategoryFieldOption;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import java.math.BigDecimal;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Validates and normalizes offering attributes against category field definitions
 * and projects stored attributes into human-readable detail items.
 */
@Component
@RequiredArgsConstructor
public class DynamicOfferingAttributeValidator {

    private static final int MAX_ATTRIBUTES_COUNT = ServiceCategoryFieldService.MAX_FIELDS_PER_CATEGORY;
    private static final int DEFAULT_MAX_TEXT_LENGTH = 500;

    private final ServiceCategoryFieldRepository fieldRepository;

    /**
     * Validates and normalizes offering attributes on draft save or publish.
     * Draft saves allow omitting required fields, while type/bounds/unknown/inactive errors are rejected.
     */
    public Map<String, Object> normalizeAndValidateForSave(
            UUID categoryId,
            Map<String, Object> existingAttributes,
            Map<String, Object> incomingAttributes,
            boolean categoryChanged) {
        List<ServiceCategoryFieldEntity> allFields =
                fieldRepository.findByCategoryIdOrderByDisplayOrderAscCodeAsc(categoryId);
        Map<String, ServiceCategoryFieldEntity> byCode = new LinkedHashMap<>();
        for (ServiceCategoryFieldEntity field : allFields) {
            byCode.put(field.getCode(), field);
        }

        Map<String, Object> existingSafe = existingAttributes != null ? existingAttributes : Map.of();
        Map<String, Object> source;
        if (incomingAttributes != null) {
            source = incomingAttributes;
        } else if (categoryChanged) {
            // Re-validate and retain only compatible active attributes when switching category.
            Map<String, Object> retained = new LinkedHashMap<>();
            for (var entry : existingSafe.entrySet()) {
                String code = ServiceCategoryFieldEntity.normalizeCode(entry.getKey());
                ServiceCategoryFieldEntity targetField = byCode.get(code);
                if (targetField == null || !targetField.isActive() || entry.getValue() == null) {
                    continue;
                }
                try {
                    Object coerced = coerceAndValidateValue(targetField, entry.getValue());
                    if (coerced != null) {
                        retained.put(targetField.getCode(), coerced);
                    }
                } catch (DomainException ignored) {
                    // Incompatible value from old category is dropped during category change.
                }
            }
            return retained;
        } else {
            return new LinkedHashMap<>(existingSafe);
        }

        if (source.size() > MAX_ATTRIBUTES_COUNT) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Too many dynamic attributes supplied (max " + MAX_ATTRIBUTES_COUNT + ").");
        }

        Map<String, Object> normalized = new LinkedHashMap<>();
        for (var entry : source.entrySet()) {
            String rawKey = entry.getKey();
            if (rawKey == null || rawKey.isBlank()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Attribute key must not be blank.");
            }
            String code = ServiceCategoryFieldEntity.normalizeCode(rawKey);
            ServiceCategoryFieldEntity field = byCode.get(code);
            if (field == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Unknown attribute code for category: " + code);
            }
            Object rawValue = entry.getValue();
            if (!field.isActive()) {
                boolean unchangedExisting = existingSafe.containsKey(code)
                        && Objects.equals(existingSafe.get(code), rawValue);
                if (!unchangedExisting) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Attribute field is inactive and cannot be modified or added: " + code);
                }
            }
            Object coerced = coerceAndValidateValue(field, rawValue);
            if (coerced != null) {
                normalized.put(field.getCode(), coerced);
            }
        }
        return normalized;
    }

    /**
     * Checks publish readiness against all active required fields and constraints of the category.
     */
    public List<String> evaluateRequiredForPublish(UUID categoryId, Map<String, Object> attributes) {
        if (categoryId == null) {
            return List.of();
        }
        return evaluateRequiredForPublish(
                fieldRepository.findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(categoryId),
                attributes);
    }

    public List<String> evaluateRequiredForPublish(
            List<ServiceCategoryFieldEntity> activeFields, Map<String, Object> attributes) {
        if (activeFields == null || activeFields.isEmpty()) {
            return List.of();
        }
        Map<String, Object> safeAttrs = attributes != null ? attributes : Map.of();
        List<String> issues = new ArrayList<>();
        for (ServiceCategoryFieldEntity field : activeFields) {
            if (!field.isActive()) {
                continue;
            }
            Object raw = safeAttrs.get(field.getCode());
            if (raw == null) {
                if (field.isRequired()) {
                    issues.add("Thiếu thông số bắt buộc: " + field.getLabel() + ".");
                }
                continue;
            }
            try {
                Object coerced = coerceAndValidateValue(field, raw);
                if (coerced == null && field.isRequired()) {
                    issues.add("Thiếu thông số bắt buộc: " + field.getLabel() + ".");
                }
            } catch (DomainException ex) {
                issues.add(ex.getMessage());
            }
        }
        return issues;
    }

    /**
     * Converts raw stored attributes into sorted, UI-friendly detail items.
     */
    public List<OfferingAttributeDetailDto> buildAttributeDetails(
            List<ServiceCategoryFieldEntity> categoryFields, Map<String, Object> attributes) {
        if (attributes == null || attributes.isEmpty() || categoryFields == null || categoryFields.isEmpty()) {
            return List.of();
        }
        List<OfferingAttributeDetailDto> details = new ArrayList<>();
        for (ServiceCategoryFieldEntity field : categoryFields) {
            Object raw = attributes.get(field.getCode());
            if (raw == null) {
                continue;
            }
            String formatted = formatDisplayValue(field, raw);
            if (formatted != null) {
                details.add(new OfferingAttributeDetailDto(
                        field.getCode(),
                        field.getLabel(),
                        field.getFieldType(),
                        raw,
                        formatted,
                        field.getUnit()));
            }
        }
        return details;
    }

    private Object coerceAndValidateValue(ServiceCategoryFieldEntity field, Object raw) {
        if (raw == null) {
            return null;
        }
        return switch (field.getFieldType()) {
            case TEXT -> validateText(field, raw);
            case NUMBER -> validateNumber(field, raw);
            case BOOLEAN -> validateBoolean(field, raw);
            case SELECT -> validateSelect(field, raw);
            case MULTI_SELECT -> validateMultiSelect(field, raw);
        };
    }

    private static String validateText(ServiceCategoryFieldEntity field, Object raw) {
        if (!(raw instanceof String str)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' requires a text value.");
        }
        String trimmed = str.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int limit = field.getMaxLength() != null ? field.getMaxLength() : DEFAULT_MAX_TEXT_LENGTH;
        if (trimmed.length() > limit) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' exceeds max length " + limit + ".");
        }
        return trimmed;
    }

    private static Number validateNumber(ServiceCategoryFieldEntity field, Object raw) {
        BigDecimal number;
        if (raw instanceof BigDecimal bd) {
            number = bd;
        } else if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            number = BigDecimal.valueOf(((Number) raw).longValue());
        } else if (raw instanceof Number num) {
            double d = num.doubleValue();
            if (!Double.isFinite(d)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Field '" + field.getCode() + "' must be a finite number.");
            }
            number = BigDecimal.valueOf(d);
        } else {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' requires a numeric value.");
        }

        if (field.getMinValue() != null && number.compareTo(field.getMinValue()) < 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' must be >= " + stripZerosString(field.getMinValue()) + ".");
        }
        if (field.getMaxValue() != null && number.compareTo(field.getMaxValue()) > 0) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' must be <= " + stripZerosString(field.getMaxValue()) + ".");
        }
        BigDecimal stripped = number.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            return stripped.longValueExact();
        }
        return stripped;
    }

    private static Boolean validateBoolean(ServiceCategoryFieldEntity field, Object raw) {
        if (!(raw instanceof Boolean b)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' requires a boolean value.");
        }
        return b;
    }

    private static String validateSelect(ServiceCategoryFieldEntity field, Object raw) {
        if (!(raw instanceof String str)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' requires a single option value string.");
        }
        String trimmed = str.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        Map<String, String> allowed = optionLookup(field);
        String canonical = allowed.get(trimmed.toUpperCase(Locale.ROOT));
        if (canonical == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Invalid option '" + trimmed + "' for field '" + field.getCode() + "'.");
        }
        return canonical;
    }

    private static List<String> validateMultiSelect(ServiceCategoryFieldEntity field, Object raw) {
        if (!(raw instanceof Collection<?> col)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Field '" + field.getCode() + "' requires a list of option values.");
        }
        if (col.isEmpty()) {
            return null;
        }
        Map<String, String> allowed = optionLookup(field);
        Set<String> deduped = new LinkedHashSet<>();
        for (Object item : col) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Each option in '" + field.getCode() + "' must be a non-blank string.");
            }
            String canonical = allowed.get(s.trim().toUpperCase(Locale.ROOT));
            if (canonical == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Invalid option '" + s + "' for field '" + field.getCode() + "'.");
            }
            deduped.add(canonical);
        }
        return List.copyOf(deduped);
    }

    private static Map<String, String> optionLookup(ServiceCategoryFieldEntity field) {
        if (field.getOptions() == null) {
            return Map.of();
        }
        return field.getOptions().stream()
                .filter(o -> o.value() != null)
                .collect(Collectors.toMap(
                        o -> o.value().toUpperCase(Locale.ROOT),
                        ServiceCategoryFieldOption::value,
                        (a, b) -> a));
    }

    private static String formatDisplayValue(ServiceCategoryFieldEntity field, Object raw) {
        return switch (field.getFieldType()) {
            case TEXT -> raw.toString();
            case BOOLEAN -> Boolean.TRUE.equals(raw) ? "Có" : "Không";
            case NUMBER -> {
                String numStr;
                if (raw instanceof Number n) {
                    NumberFormat nf = NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN"));
                    nf.setMaximumFractionDigits(4);
                    numStr = nf.format(n);
                } else {
                    numStr = raw.toString();
                }
                yield field.getUnit() != null && !field.getUnit().isBlank()
                        ? numStr + " " + field.getUnit()
                        : numStr;
            }
            case SELECT -> {
                String code = raw.toString();
                yield field.getOptions().stream()
                        .filter(o -> o.value().equalsIgnoreCase(code))
                        .map(ServiceCategoryFieldOption::label)
                        .findFirst()
                        .orElse(code);
            }
            case MULTI_SELECT -> {
                if (!(raw instanceof Collection<?> col) || col.isEmpty()) {
                    yield null;
                }
                Map<String, String> labels = field.getOptions().stream()
                        .collect(Collectors.toMap(
                                o -> o.value().toUpperCase(Locale.ROOT),
                                ServiceCategoryFieldOption::label,
                                (a, b) -> a));
                yield col.stream()
                        .map(Object::toString)
                        .map(v -> labels.getOrDefault(v.toUpperCase(Locale.ROOT), v))
                        .collect(Collectors.joining(", "));
            }
        };
    }

    private static String stripZerosString(BigDecimal val) {
        return val.stripTrailingZeros().toPlainString();
    }
}
