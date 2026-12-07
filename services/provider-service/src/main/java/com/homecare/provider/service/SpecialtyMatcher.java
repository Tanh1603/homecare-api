package com.homecare.provider.service;

import com.homecare.provider.entity.ServiceCategoryEntity;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

/**
 * Shared specialty matching and parsing helpers used identically by dispatch eligibility
 * and organization-level technician credential qualification checks.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class SpecialtyMatcher {

    public static List<String> parseSpecialties(String specialtiesCsv) {
        if (specialtiesCsv == null || specialtiesCsv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(specialtiesCsv.split(","))
                .map(String::trim)
                .filter(s -> !s.isBlank())
                .toList();
    }

    public static boolean matchesCategory(String specialtiesCsv, String categoryCode) {
        return matches(specialtiesCsv, categoryCode, categoryCode);
    }

    public static boolean matches(String specialtiesCsv, String requiredSpecialty, String offeringCategory) {
        if (specialtiesCsv == null || specialtiesCsv.isBlank() || offeringCategory == null || offeringCategory.isBlank()) {
            return false;
        }
        String normOffering = ServiceCategoryEntity.normalizeCode(offeringCategory);
        String effectiveRequired = (requiredSpecialty == null || requiredSpecialty.isBlank())
                ? offeringCategory
                : requiredSpecialty;
        String required = specialtyKey(effectiveRequired);
        String legacyRequired = switch (required) {
            case "AC_CLEANING_MAINTENANCE", "AC_REPAIR_INSTALL" -> "AIR_CONDITIONER";
            default -> required;
        };
        return Arrays.stream(specialtiesCsv.split(","))
                .map(SpecialtyMatcher::specialtyKey)
                .filter(s -> !s.isEmpty())
                .anyMatch(specialty -> specialty.equals("ALL")
                        || specialty.equals(normOffering)
                        || specialty.equals(legacyRequired));
    }

    public static String specialtyKey(String value) {
        if (value == null) {
            return "";
        }
        String key = Normalizer.normalize(value.strip().toUpperCase(Locale.ROOT), Normalizer.Form.NFC);
        return switch (key) {
            // Portal label, seed data and device taxonomy use different values for air conditioning.
            case "ĐIỆN LẠNH", "AC" -> "AIR_CONDITIONER";
            default -> key;
        };
    }
}
