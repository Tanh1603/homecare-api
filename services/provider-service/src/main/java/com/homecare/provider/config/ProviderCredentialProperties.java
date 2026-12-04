package com.homecare.provider.config;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Getter
@Setter
@Validated
@ConfigurationProperties(prefix = "homecare.credential")
public class ProviderCredentialProperties {

    @NotBlank
    private String expiryCron = "0 0 * * * *";

    @NotNull
    private List<@NotNull @Positive Integer> reminderThresholdsDays = List.of(30, 7);

    @Min(1)
    @Max(500)
    private int batchSize = 50;

    @AssertTrue(message = "homecare.credential.reminder-thresholds-days must not contain duplicates")
    public boolean isReminderThresholdsDistinct() {
        if (reminderThresholdsDays == null) {
            return true;
        }
        return new HashSet<>(reminderThresholdsDays).size() == reminderThresholdsDays.size();
    }

    public List<Integer> getSortedThresholdsDescending() {
        if (reminderThresholdsDays == null || reminderThresholdsDays.isEmpty()) {
            return List.of();
        }
        return reminderThresholdsDays.stream()
                .distinct()
                .sorted(Comparator.reverseOrder())
                .toList();
    }
}
