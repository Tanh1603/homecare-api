package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckRequest;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckResponse;
import com.homecare.provider.entity.CompatibilityEvaluationStatus;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.entity.DeviceCompatibilitySpec.DeviceAttributeRule;
import com.homecare.provider.entity.ServiceCategoryFieldEntity;
import com.homecare.provider.entity.ServiceCategoryFieldType;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.repository.ServiceCategoryFieldRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Validates offering compatibility rules (reusing Dynamic Service Fields when linked,
 * including single or paired min/max linked bounds) and evaluates customer household
 * devices fail-closed as COMPATIBLE, INCOMPATIBLE, or UNKNOWN.
 */
@Component
@RequiredArgsConstructor
public class DeviceCompatibilityEvaluator {

    private static final int MAX_SUPPORTED_TYPES = 20;
    private static final int MAX_SUPPORTED_BRANDS = 50;
    private static final int MAX_ATTRIBUTE_RULES = 15;
    private static final Pattern SPEC_KEY_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{1,59}$");
    private static final Set<String> VALID_COMPARATORS = Set.of(
            "LTE_LINKED", "GTE_LINKED", "RANGE_LINKED", "IN_LINKED", "EQUALS_LINKED",
            "BOOLEAN_SUPPORTED_BY_LINKED", "RANGE", "EXACT");
    private static final Map<String, Set<String>> CANONICAL_SPEC_UNITS = Map.of(
            "cooling_capacity_btu", Set.of("BTU"),
            "load_capacity_kg", Set.of("KG"),
            "capacity_liters", Set.of("L", "LITER", "LITERS"),
            "tank_volume_l", Set.of("L", "LITER", "LITERS"),
            "power_w", Set.of("W", "WATT", "KW"));

    private final ServiceCategoryFieldRepository fieldRepository;

    public DeviceCompatibilitySpec validateAndNormalize(
            UUID categoryId,
            CompatibilityMode mode,
            DeviceCompatibilitySpec rawSpec) {
        CompatibilityMode effectiveMode = mode != null ? mode : CompatibilityMode.NOT_APPLICABLE;
        if (effectiveMode == CompatibilityMode.NOT_APPLICABLE || rawSpec == null) {
            return DeviceCompatibilitySpec.empty();
        }
        List<String> types = normalizeTokenList(rawSpec.supportedDeviceTypes(), true, MAX_SUPPORTED_TYPES, "supportedDeviceTypes");
        List<String> brands = effectiveMode == CompatibilityMode.RESTRICTED
                ? normalizeTokenList(rawSpec.supportedBrands(), false, MAX_SUPPORTED_BRANDS, "supportedBrands")
                : List.of();
        List<DeviceAttributeRule> rules = effectiveMode == CompatibilityMode.RESTRICTED
                ? normalizeRules(categoryId, rawSpec.attributeRules())
                : List.of();
        return new DeviceCompatibilitySpec(types, brands, rules);
    }

    public List<String> evaluatePublishReadiness(List<ServiceCategoryFieldEntity> activeFields, ServiceOffering item) {
        CompatibilityMode mode = item.getCompatibilityMode() != null
                ? item.getCompatibilityMode()
                : CompatibilityMode.NOT_APPLICABLE;
        if (mode == CompatibilityMode.NOT_APPLICABLE) {
            return List.of();
        }
        DeviceCompatibilitySpec spec = item.getDeviceCompatibility();
        if (spec == null || spec.supportedDeviceTypes() == null || spec.supportedDeviceTypes().isEmpty()) {
            return List.of("Cần chọn ít nhất 1 loại thiết bị hỗ trợ cho chế độ tương thích.");
        }
        if (mode != CompatibilityMode.RESTRICTED || spec.attributeRules() == null || spec.attributeRules().isEmpty()) {
            return List.of();
        }
        Map<String, ServiceCategoryFieldEntity> activeByCode = activeFields == null ? null : activeFields.stream()
                .filter(ServiceCategoryFieldEntity::isActive)
                .collect(Collectors.toMap(
                        f -> ServiceCategoryFieldEntity.normalizeCode(f.getCode()),
                        f -> f,
                        (a, b) -> a));
        Map<String, Object> attrs = item.getAttributes() != null ? item.getAttributes() : Map.of();
        List<String> issues = new ArrayList<>();
        for (DeviceAttributeRule rule : spec.attributeRules()) {
            ServiceCategoryFieldEntity linkedField = checkLinkedFieldReady(
                    rule.specKey(), rule.linkedFieldCode(), activeByCode, attrs, false, issues);
            ServiceCategoryFieldEntity minField = checkLinkedFieldReady(
                    rule.specKey(), rule.minLinkedFieldCode(), activeByCode, attrs, true, issues);
            ServiceCategoryFieldEntity maxField = checkLinkedFieldReady(
                    rule.specKey(), rule.maxLinkedFieldCode(), activeByCode, attrs, true, issues);
            if (linkedField != null && linkedField.getFieldType() == ServiceCategoryFieldType.NUMBER) {
                checkCanonicalUnitIssue(rule.specKey(), linkedField, issues);
            }
            if (minField != null) {
                checkCanonicalUnitIssue(rule.specKey(), minField, issues);
            }
            if (maxField != null) {
                checkCanonicalUnitIssue(rule.specKey(), maxField, issues);
            }
            if (minField != null && maxField != null) {
                String minUnit = normalizeUnit(minField.getUnit());
                String maxUnit = normalizeUnit(maxField.getUnit());
                if (minUnit == null || maxUnit == null || !minUnit.equals(maxUnit)) {
                    issues.add("Hai thông số min/max (" + rule.minLinkedFieldCode() + ", "
                            + rule.maxLinkedFieldCode() + ") phải có cùng đơn vị đo hợp lệ.");
                }
            }
            if (rule.minLinkedFieldCode() != null && rule.maxLinkedFieldCode() != null) {
                BigDecimal minBound = toBigDecimal(attrs.get(rule.minLinkedFieldCode()));
                BigDecimal maxBound = toBigDecimal(attrs.get(rule.maxLinkedFieldCode()));
                if (minBound != null && maxBound != null && minBound.compareTo(maxBound) > 0) {
                    issues.add("Giới hạn dưới (" + rule.minLinkedFieldCode()
                            + ") không được lớn hơn giới hạn trên (" + rule.maxLinkedFieldCode() + ").");
                }
            }
        }
        return issues;
    }

    private ServiceCategoryFieldEntity checkLinkedFieldReady(
            String specKey,
            String linkedCode,
            Map<String, ServiceCategoryFieldEntity> activeByCode,
            Map<String, Object> attrs,
            boolean numericOnly,
            List<String> issues) {
        if (linkedCode == null || linkedCode.isBlank()) {
            return null;
        }
        String norm = ServiceCategoryFieldEntity.normalizeCode(linkedCode);
        ServiceCategoryFieldEntity field = null;
        if (activeByCode != null) {
            field = activeByCode.get(norm);
            if (field == null) {
                issues.add("Thông số liên kết '" + linkedCode + "' không còn tồn tại hoặc đã bị vô hiệu hóa.");
                return null;
            }
            if (numericOnly && field.getFieldType() != ServiceCategoryFieldType.NUMBER) {
                issues.add("Thông số liên kết '" + linkedCode + "' phải có kiểu NUMBER.");
                return null;
            }
        }
        checkLinkedValuePresent(linkedCode, attrs, issues);
        return field;
    }

    private static void checkCanonicalUnitIssue(
            String specKey, ServiceCategoryFieldEntity field, List<String> issues) {
        Set<String> expectedUnits = specKey == null ? null : CANONICAL_SPEC_UNITS.get(specKey.trim().toLowerCase(Locale.ROOT));
        if (expectedUnits == null) {
            return;
        }
        String unit = normalizeUnit(field.getUnit());
        if (unit == null || !expectedUnits.contains(unit)) {
            issues.add("Đơn vị đo của thông số '" + field.getCode() + "' không khớp với tiêu chuẩn của '"
                    + specKey + "' (yêu cầu: " + String.join("/", expectedUnits) + ").");
        }
    }

    public DeviceCompatibilityCheckResponse evaluate(ServiceOffering offering, DeviceCompatibilityCheckRequest device) {
        CompatibilityMode mode = offering.getCompatibilityMode() != null
                ? offering.getCompatibilityMode()
                : CompatibilityMode.NOT_APPLICABLE;
        if (mode == CompatibilityMode.NOT_APPLICABLE) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.COMPATIBLE,
                    List.of("Gói dịch vụ áp dụng chung cho danh mục, không giới hạn loại thiết bị."),
                    List.of());
        }

        DeviceCompatibilitySpec spec = offering.getDeviceCompatibility() != null
                ? offering.getDeviceCompatibility()
                : DeviceCompatibilitySpec.empty();
        if (device == null || device.deviceType() == null || device.deviceType().isBlank()) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.UNKNOWN,
                    List.of("Thiết bị chưa có thông tin loại thiết bị để kiểm tra tương thích."),
                    List.of("deviceType"));
        }

        String normDeviceType = device.deviceType().trim().toUpperCase(Locale.ROOT);
        List<String> supportedTypes = spec.supportedDeviceTypes() != null ? spec.supportedDeviceTypes() : List.of();
        if (supportedTypes.isEmpty()) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.UNKNOWN,
                    List.of("Gói dịch vụ chưa cấu hình danh sách loại thiết bị hỗ trợ."),
                    List.of());
        }
        if (!supportedTypes.contains(normDeviceType)) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.INCOMPATIBLE,
                    List.of("Gói dịch vụ chỉ hỗ trợ loại thiết bị: " + String.join(", ", supportedTypes) + "."),
                    List.of());
        }

        if (mode == CompatibilityMode.ALL_OF_SUPPORTED_TYPES) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.COMPATIBLE,
                    List.of("Thiết bị thuộc loại được gói dịch vụ hỗ trợ."),
                    List.of());
        }

        List<String> incompatibleReasons = new ArrayList<>();
        List<String> unknownReasons = new ArrayList<>();
        Set<String> missingSpecKeys = new LinkedHashSet<>();

        List<String> supportedBrands = spec.supportedBrands() != null ? spec.supportedBrands() : List.of();
        if (!supportedBrands.isEmpty()) {
            if (device.brand() == null || device.brand().isBlank()) {
                missingSpecKeys.add("brand");
                unknownReasons.add("Thiết bị chưa khai báo hãng sản xuất để đối chiếu.");
            } else {
                String deviceBrand = device.brand().trim();
                boolean matchedBrand = supportedBrands.stream().anyMatch(b -> b.equalsIgnoreCase(deviceBrand));
                if (!matchedBrand) {
                    incompatibleReasons.add("Hãng thiết bị '" + deviceBrand + "' không thuộc phạm vi hỗ trợ ("
                            + String.join(", ", supportedBrands) + ").");
                }
            }
        }

        Map<String, Object> deviceSpecs = device.specs() != null ? device.specs() : Map.of();
        Map<String, Object> offeringAttrs = offering.getAttributes() != null ? offering.getAttributes() : Map.of();
        List<DeviceAttributeRule> rules = spec.attributeRules() != null ? spec.attributeRules() : List.of();

        for (DeviceAttributeRule rule : rules) {
            Object rawDeviceVal = deviceSpecs.get(rule.specKey());
            if (rawDeviceVal == null) {
                missingSpecKeys.add(rule.specKey());
                unknownReasons.add("Thiết bị thiếu thông số '" + rule.specKey() + "'.");
                continue;
            }
            evaluateSingleRule(rule, rawDeviceVal, offeringAttrs, incompatibleReasons, unknownReasons, missingSpecKeys);
        }

        if (!incompatibleReasons.isEmpty()) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.INCOMPATIBLE,
                    List.copyOf(incompatibleReasons),
                    List.of());
        }
        if (!missingSpecKeys.isEmpty() || !unknownReasons.isEmpty()) {
            return new DeviceCompatibilityCheckResponse(
                    CompatibilityEvaluationStatus.UNKNOWN,
                    List.copyOf(unknownReasons),
                    List.copyOf(missingSpecKeys));
        }
        return new DeviceCompatibilityCheckResponse(
                CompatibilityEvaluationStatus.COMPATIBLE,
                List.of("Thiết bị đáp ứng đầy đủ điều kiện tương thích của gói dịch vụ."),
                List.of());
    }

    private void evaluateSingleRule(
            DeviceAttributeRule rule,
            Object rawDeviceVal,
            Map<String, Object> offeringAttrs,
            List<String> incompatibleReasons,
            List<String> unknownReasons,
            Set<String> missingSpecKeys) {
        if (hasRangeLinks(rule)) {
            BigDecimal devNum = toBigDecimal(rawDeviceVal);
            if (devNum == null) {
                missingSpecKeys.add(rule.specKey());
                unknownReasons.add("Thông số '" + rule.specKey() + "' không ở dạng số hợp lệ.");
                return;
            }
            if (rule.minLinkedFieldCode() != null) {
                Object minObj = offeringAttrs.get(rule.minLinkedFieldCode());
                BigDecimal minBound = toBigDecimal(minObj);
                if (minBound == null) {
                    unknownReasons.add("Gói dịch vụ chưa có giá trị giới hạn dưới '" + rule.minLinkedFieldCode() + "' để đối chiếu.");
                    return;
                }
                if (devNum.compareTo(minBound) < 0) {
                    incompatibleReasons.add("Thông số '" + rule.specKey() + "' (" + devNum.stripTrailingZeros().toPlainString()
                            + ") nhỏ hơn mức tối thiểu (" + minBound.stripTrailingZeros().toPlainString() + ").");
                }
            }
            if (rule.maxLinkedFieldCode() != null) {
                Object maxObj = offeringAttrs.get(rule.maxLinkedFieldCode());
                BigDecimal maxBound = toBigDecimal(maxObj);
                if (maxBound == null) {
                    unknownReasons.add("Gói dịch vụ chưa có giá trị giới hạn trên '" + rule.maxLinkedFieldCode() + "' để đối chiếu.");
                    return;
                }
                if (devNum.compareTo(maxBound) > 0) {
                    incompatibleReasons.add("Thông số '" + rule.specKey() + "' (" + devNum.stripTrailingZeros().toPlainString()
                            + ") vượt quá giới hạn gói (" + maxBound.stripTrailingZeros().toPlainString() + ").");
                }
            }
            return;
        }

        if (rule.linkedFieldCode() != null && !rule.linkedFieldCode().isBlank()) {
            Object linkedOfferingVal = offeringAttrs.get(rule.linkedFieldCode());
            if (linkedOfferingVal == null) {
                // Fail-closed: never treat a missing linked offering attribute as COMPATIBLE.
                unknownReasons.add("Gói dịch vụ chưa có giá trị liên kết '" + rule.linkedFieldCode() + "' để đối chiếu.");
                return;
            }
            String cmp = rule.comparator() != null ? rule.comparator().toUpperCase(Locale.ROOT) : inferLinkedComparator(linkedOfferingVal);
            switch (cmp) {
                case "LTE_LINKED" -> {
                    BigDecimal devNum = toBigDecimal(rawDeviceVal);
                    BigDecimal offNum = toBigDecimal(linkedOfferingVal);
                    if (devNum == null || offNum == null) {
                        missingSpecKeys.add(rule.specKey());
                        unknownReasons.add("Thông số '" + rule.specKey() + "' không ở dạng số hợp lệ.");
                    } else if (devNum.compareTo(offNum) > 0) {
                        incompatibleReasons.add("Thông số '" + rule.specKey() + "' (" + devNum.stripTrailingZeros().toPlainString()
                                + ") vượt quá giới hạn gói (" + offNum.stripTrailingZeros().toPlainString() + ").");
                    }
                }
                case "GTE_LINKED" -> {
                    BigDecimal devNum = toBigDecimal(rawDeviceVal);
                    BigDecimal offNum = toBigDecimal(linkedOfferingVal);
                    if (devNum == null || offNum == null) {
                        missingSpecKeys.add(rule.specKey());
                        unknownReasons.add("Thông số '" + rule.specKey() + "' không ở dạng số hợp lệ.");
                    } else if (devNum.compareTo(offNum) < 0) {
                        incompatibleReasons.add("Thông số '" + rule.specKey() + "' (" + devNum.stripTrailingZeros().toPlainString()
                                + ") nhỏ hơn mức tối thiểu (" + offNum.stripTrailingZeros().toPlainString() + ").");
                    }
                }
                case "BOOLEAN_SUPPORTED_BY_LINKED" -> {
                    if (rawDeviceVal instanceof Boolean devBool && linkedOfferingVal instanceof Boolean offBool) {
                        if (devBool && !offBool) {
                            incompatibleReasons.add("Gói dịch vụ không hỗ trợ thiết bị có '" + rule.specKey() + "'.");
                        }
                    } else {
                        missingSpecKeys.add(rule.specKey());
                        unknownReasons.add("Thông số '" + rule.specKey() + "' cần giá trị Đúng/Sai.");
                    }
                }
                case "IN_LINKED", "EQUALS_LINKED", "EXACT" -> {
                    String devStr = rawDeviceVal.toString().trim();
                    if (linkedOfferingVal instanceof Collection<?> col) {
                        boolean match = col.stream().anyMatch(v -> v != null && v.toString().trim().equalsIgnoreCase(devStr));
                        if (!match) {
                            incompatibleReasons.add("Giá trị '" + rule.specKey() + "=" + devStr + "' không nằm trong danh sách hỗ trợ.");
                        }
                    } else if (!linkedOfferingVal.toString().trim().equalsIgnoreCase(devStr)) {
                        incompatibleReasons.add("Giá trị '" + rule.specKey() + "=" + devStr + "' không khớp cấu hình gói.");
                    }
                }
                default -> throw new IllegalStateException("Unsupported compatibility comparator: " + cmp);
            }
            return;
        }

        if (rule.minValue() != null || rule.maxValue() != null) {
            BigDecimal devNum = toBigDecimal(rawDeviceVal);
            if (devNum == null) {
                missingSpecKeys.add(rule.specKey());
                unknownReasons.add("Thông số '" + rule.specKey() + "' không ở dạng số hợp lệ.");
                return;
            }
            if ((rule.minValue() != null && devNum.compareTo(rule.minValue()) < 0)
                    || (rule.maxValue() != null && devNum.compareTo(rule.maxValue()) > 0)) {
                incompatibleReasons.add("Thông số '" + rule.specKey() + "' nằm ngoài ngưỡng kỹ thuật của gói.");
            }
        }
        if (rule.allowedValues() != null && !rule.allowedValues().isEmpty()) {
            String devStr = rawDeviceVal.toString().trim();
            boolean matched = rule.allowedValues().stream().anyMatch(v -> v.equalsIgnoreCase(devStr));
            if (!matched) {
                incompatibleReasons.add("Thông số '" + rule.specKey() + "=" + devStr + "' không được hỗ trợ.");
            }
        }
        if (rule.requiredBoolean() != null) {
            if (!(rawDeviceVal instanceof Boolean b)) {
                missingSpecKeys.add(rule.specKey());
                unknownReasons.add("Thông số '" + rule.specKey() + "' cần giá trị Đúng/Sai.");
            } else if (!rule.requiredBoolean().equals(b)) {
                incompatibleReasons.add("Yêu cầu '" + rule.specKey() + "' = " + rule.requiredBoolean() + ".");
            }
        }
    }

    private static void checkLinkedValuePresent(String code, Map<String, Object> attrs, List<String> issues) {
        if (code != null && !code.isBlank() && attrs.get(code) == null) {
            issues.add("Cần nhập thông số '" + code + "' trước khi mở bán vì điều kiện tương thích đang liên kết tới trường này.");
        }
    }

    private static boolean hasRangeLinks(DeviceAttributeRule rule) {
        return (rule.minLinkedFieldCode() != null && !rule.minLinkedFieldCode().isBlank())
                || (rule.maxLinkedFieldCode() != null && !rule.maxLinkedFieldCode().isBlank());
    }

    private static String inferLinkedComparator(Object linkedVal) {
        if (linkedVal instanceof Boolean) return "BOOLEAN_SUPPORTED_BY_LINKED";
        if (linkedVal instanceof Number) return "LTE_LINKED";
        return "IN_LINKED";
    }

    private static BigDecimal toBigDecimal(Object raw) {
        if (raw instanceof BigDecimal bd) return bd;
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? BigDecimal.valueOf(d) : null;
        }
        if (raw instanceof String s) {
            try {
                return new BigDecimal(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private List<DeviceAttributeRule> normalizeRules(UUID categoryId, List<DeviceAttributeRule> rawRules) {
        if (rawRules == null || rawRules.isEmpty()) {
            return List.of();
        }
        if (rawRules.size() > MAX_ATTRIBUTE_RULES) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "At most " + MAX_ATTRIBUTE_RULES + " device compatibility attribute rules are allowed.");
        }
        Map<String, ServiceCategoryFieldEntity> fieldsByCode = categoryId == null
                ? Map.of()
                : fieldRepository.findByCategoryIdAndActiveTrueOrderByDisplayOrderAscCodeAsc(categoryId).stream()
                        .collect(Collectors.toMap(ServiceCategoryFieldEntity::getCode, f -> f, (a, b) -> a));

        List<DeviceAttributeRule> normalized = new ArrayList<>(rawRules.size());
        Set<String> seenSpecKeys = new LinkedHashSet<>();
        for (DeviceAttributeRule rule : rawRules) {
            if (rule == null || rule.specKey() == null) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Compatibility rule specKey is required.");
            }
            String specKey = rule.specKey().trim().toLowerCase(Locale.ROOT);
            if (!SPEC_KEY_PATTERN.matcher(specKey).matches()) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Compatibility specKey must match ^[a-z][a-z0-9_]{1,59}$: " + specKey);
            }
            if (!seenSpecKeys.add(specKey)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Duplicate compatibility specKey: " + specKey);
            }
            String linked = normalizeOptionalCode(rule.linkedFieldCode());
            String minLinked = normalizeOptionalCode(rule.minLinkedFieldCode());
            String maxLinked = normalizeOptionalCode(rule.maxLinkedFieldCode());
            if (linked != null && (minLinked != null || maxLinked != null)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Cannot combine linkedFieldCode with minLinkedFieldCode/maxLinkedFieldCode on rule: " + specKey);
            }
            String comparator = rule.comparator() == null || rule.comparator().isBlank()
                    ? null
                    : rule.comparator().trim().toUpperCase(Locale.ROOT);
            if (comparator != null && !VALID_COMPARATORS.contains(comparator)) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Unsupported compatibility comparator: " + comparator);
            }

            if (minLinked != null || maxLinked != null) {
                ServiceCategoryFieldEntity minField = minLinked != null
                        ? requireActiveLinkedFieldType(fieldsByCode, minLinked, ServiceCategoryFieldType.NUMBER)
                        : null;
                ServiceCategoryFieldEntity maxField = maxLinked != null
                        ? requireActiveLinkedFieldType(fieldsByCode, maxLinked, ServiceCategoryFieldType.NUMBER)
                        : null;
                if (minField != null) {
                    requireCanonicalUnit(specKey, minField);
                }
                if (maxField != null) {
                    requireCanonicalUnit(specKey, maxField);
                }
                if (minField != null && maxField != null) {
                    String minUnit = normalizeUnit(minField.getUnit());
                    String maxUnit = normalizeUnit(maxField.getUnit());
                    if (minUnit == null || maxUnit == null) {
                        throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Paired bound fields require an explicit unit for both min and max fields.");
                    }
                    if (!minUnit.equals(maxUnit)) {
                        throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                                "Paired bound fields '" + minLinked + "' (" + minUnit + ") and '" + maxLinked
                                        + "' (" + maxUnit + ") must share the same unit.");
                    }
                }
                if (comparator != null && !"RANGE_LINKED".equals(comparator)) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Paired bound rules require comparator RANGE_LINKED.");
                }
                normalized.add(new DeviceAttributeRule(specKey, null, minLinked, maxLinked, "RANGE_LINKED",
                        null, null, null, null));
            } else if (linked != null) {
                ServiceCategoryFieldEntity field = fieldsByCode.get(linked);
                if (field == null) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "linkedFieldCode is not an active field in this category: " + linked);
                }
                if (field.getFieldType() == ServiceCategoryFieldType.NUMBER) {
                    requireCanonicalUnit(specKey, field);
                }
                String resolvedComparator = resolveAndValidateLinkedComparator(field, comparator);
                normalized.add(new DeviceAttributeRule(specKey, linked, null, null, resolvedComparator,
                        null, null, null, null));
            } else {
                if (rule.minValue() != null && rule.maxValue() != null && rule.minValue().compareTo(rule.maxValue()) > 0) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Rule minValue must be <= maxValue.");
                }
                List<String> allowed = normalizeTokenList(rule.allowedValues(), false, 30, "allowedValues");
                if (rule.minValue() == null && rule.maxValue() == null && allowed.isEmpty() && rule.requiredBoolean() == null) {
                    throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Compatibility rule '" + specKey + "' requires linkedFieldCode, min/max linked fields, or explicit constraint.");
                }
                normalized.add(new DeviceAttributeRule(
                        specKey, null, null, null, comparator != null ? comparator : "RANGE",
                        rule.minValue(), rule.maxValue(), allowed.isEmpty() ? null : allowed, rule.requiredBoolean()));
            }
        }
        return List.copyOf(normalized);
    }

    private static ServiceCategoryFieldEntity requireActiveLinkedFieldType(
            Map<String, ServiceCategoryFieldEntity> fieldsByCode,
            String code,
            ServiceCategoryFieldType expectedType) {
        ServiceCategoryFieldEntity field = fieldsByCode.get(code);
        if (field == null) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Linked field is not an active field in this category: " + code);
        }
        if (field.getFieldType() != expectedType) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Linked bound field '" + code + "' must have type " + expectedType + ".");
        }
        return field;
    }

    private static void requireCanonicalUnit(String specKey, ServiceCategoryFieldEntity field) {
        Set<String> expectedUnits = CANONICAL_SPEC_UNITS.get(specKey);
        if (expectedUnits == null) {
            return;
        }
        String unit = normalizeUnit(field.getUnit());
        if (unit == null || !expectedUnits.contains(unit)) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Linked field '" + field.getCode() + "' unit (" + (unit != null ? unit : "none")
                            + ") is incompatible with specKey '" + specKey + "' (expected: "
                            + String.join("/", expectedUnits) + ").");
        }
    }

    private static String normalizeUnit(String unit) {
        return unit == null || unit.isBlank() ? null : unit.trim().toUpperCase(Locale.ROOT);
    }

    private static String resolveAndValidateLinkedComparator(ServiceCategoryFieldEntity field, String comparator) {
        String effective = comparator != null ? comparator : switch (field.getFieldType()) {
            case NUMBER -> "LTE_LINKED";
            case BOOLEAN -> "BOOLEAN_SUPPORTED_BY_LINKED";
            case SELECT, MULTI_SELECT, TEXT -> "IN_LINKED";
        };
        boolean allowed = switch (field.getFieldType()) {
            case NUMBER -> Set.of("LTE_LINKED", "GTE_LINKED", "EQUALS_LINKED", "EXACT").contains(effective);
            case BOOLEAN -> Set.of("BOOLEAN_SUPPORTED_BY_LINKED", "EQUALS_LINKED", "EXACT").contains(effective);
            case SELECT, MULTI_SELECT, TEXT -> Set.of("IN_LINKED", "EQUALS_LINKED", "EXACT").contains(effective);
        };
        if (!allowed) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    "Comparator '" + effective + "' is incompatible with field type " + field.getFieldType()
                            + " for field '" + field.getCode() + "'.");
        }
        return effective;
    }

    private static String normalizeOptionalCode(String raw) {
        return raw == null || raw.isBlank() ? null : ServiceCategoryFieldEntity.normalizeCode(raw);
    }

    private static List<String> normalizeTokenList(
            List<String> raw, boolean upper, int maxItems, String fieldName) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > maxItems) {
            throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                    fieldName + " exceeds max size " + maxItems + ".");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String s : raw) {
            if (s != null && !s.isBlank()) {
                String val = upper ? s.trim().toUpperCase(Locale.ROOT) : s.trim();
                seen.add(val);
            }
        }
        return List.copyOf(seen);
    }
}
