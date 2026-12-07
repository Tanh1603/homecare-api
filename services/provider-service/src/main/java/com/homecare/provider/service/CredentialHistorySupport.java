package com.homecare.provider.service;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialHistoryEntity;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.service.QualificationEligibilityService.CredentialDocumentSummary;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class CredentialHistorySupport {

    static void appendHistory(
            CredentialHistoryRepository historyRepository,
            ObjectMapper objectMapper,
            CredentialEntity cred,
            String eventType,
            String reason,
            String actorId,
            List<CredentialDocumentEntity> docs,
            Instant occurredAt) {
        List<CredentialDocumentSummary> summaries = docs == null
                ? List.of()
                : docs.stream().map(CredentialDocumentSummary::from).toList();
        String docsJson;
        try {
            docsJson = objectMapper.writeValueAsString(summaries);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to serialize credential history documents.", ex);
        }
        historyRepository.save(CredentialHistoryEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(cred.getId())
                .ownerType(cred.getOwnerType())
                .ownerId(cred.getOwnerId())
                .credentialTypeId(cred.getCredentialType().getId())
                .eventType(eventType)
                .status(cred.getStatus())
                .certificateNumber(cred.getCertificateNumber())
                .issuedBy(cred.getIssuedBy())
                .issuedAt(cred.getIssuedAt())
                .expiresAt(cred.getExpiresAt())
                .reason(trimToNull(reason))
                .actorId(trimToNull(actorId))
                .documentsJson(docsJson)
                .occurredAt(occurredAt)
                .build());
    }

    static List<CredentialDocumentSummary> parseHistoryDocuments(ObjectMapper objectMapper, String documentsJson) {
        if (documentsJson == null || documentsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(documentsJson, new TypeReference<>() {});
        } catch (Exception ex) {
            throw new DomainException(
                    CommonErrorCode.INTERNAL_ERROR,
                    "Dữ liệu lịch sử chứng chỉ bị lỗi định dạng, không thể xử lý an toàn.");
        }
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
