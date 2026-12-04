package com.homecare.provider.entity;

import java.math.BigDecimal;
import java.util.List;

public record DeviceCompatibilitySpec(
        List<String> supportedDeviceTypes,
        List<String> supportedBrands,
        List<DeviceAttributeRule> attributeRules) {

    public static DeviceCompatibilitySpec empty() {
        return new DeviceCompatibilitySpec(List.of(), List.of(), List.of());
    }

    public record DeviceAttributeRule(
            String specKey,
            String linkedFieldCode,
            String minLinkedFieldCode,
            String maxLinkedFieldCode,
            String comparator,
            BigDecimal minValue,
            BigDecimal maxValue,
            List<String> allowedValues,
            Boolean requiredBoolean) {
        public DeviceAttributeRule(
                String specKey,
                String linkedFieldCode,
                String comparator,
                BigDecimal minValue,
                BigDecimal maxValue,
                List<String> allowedValues,
                Boolean requiredBoolean) {
            this(specKey, linkedFieldCode, null, null, comparator, minValue, maxValue, allowedValues, requiredBoolean);
        }
    }
}
