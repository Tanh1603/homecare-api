package com.homecare.provider.organization.service;

import static com.homecare.common.error.CommonErrorCode.INTERNAL_ERROR;
import static com.homecare.common.error.CommonErrorCode.OPERATION_FORBIDDEN;
import static com.homecare.common.error.CommonErrorCode.VALIDATION_FAILED;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.config.ProviderAuthProperties;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.entity.UserEnforcementAuditEntity;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.repository.UserEnforcementAuditRepository;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * Coordinates user account enforcement (Supabase status update, Redis blacklist sync,
 * enforcement audit persistence, org owner cascade, and outbox publication).
 */
@Service
public class UserEnforcementService {

    private static final Logger log = LoggerFactory.getLogger(UserEnforcementService.class);
    private static final String BLACKLIST_USER_KEY_PREFIX = "auth:blacklist:user:";

    private final SupabaseRoleClient supabaseRoleClient;
    private final ObjectProvider<StringRedisTemplate> redisTemplateProvider;
    private final ProviderAuthProperties authProperties;
    private final UserEnforcementAuditRepository auditRepository;
    private final OrganizationDomainService organizationService;
    private final ProviderOutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;

    public UserEnforcementService(
            SupabaseRoleClient supabaseRoleClient,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ProviderAuthProperties authProperties,
            ObjectProvider<UserEnforcementAuditRepository> auditRepositoryProvider,
            ObjectProvider<OrganizationDomainService> organizationServiceProvider,
            ObjectProvider<ProviderOutboxEventRepository> outboxRepositoryProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        this.supabaseRoleClient = supabaseRoleClient;
        this.redisTemplateProvider = redisTemplateProvider;
        this.authProperties = authProperties != null ? authProperties : new ProviderAuthProperties();
        this.auditRepository = auditRepositoryProvider != null ? auditRepositoryProvider.getIfAvailable() : null;
        this.organizationService = organizationServiceProvider != null ? organizationServiceProvider.getIfAvailable() : null;
        this.outboxRepository = outboxRepositoryProvider != null ? outboxRepositoryProvider.getIfAvailable() : null;
        this.objectMapper = objectMapperProvider != null && objectMapperProvider.getIfAvailable() != null
                ? objectMapperProvider.getIfAvailable()
                : new ObjectMapper();
    }

    public void updateUserStatus(UUID userId, String adminSubject, String status, String reasonInput) {
        if (userId.toString().equals(adminSubject) && "SUSPENDED".equals(status)) {
            throw new DomainException(OPERATION_FORBIDDEN);
        }
        if ("SUSPENDED".equals(status) && (reasonInput == null || reasonInput.isBlank())) {
            throw new DomainException(VALIDATION_FAILED, "Suspension reason is required.");
        }
        supabaseRoleClient.updateUserStatus(userId, status);
        syncUserBlacklist(userId, status);
        if ("SUSPENDED".equals(status)) {
            Instant now = Instant.now();
            String reason = reasonInput.trim();
            if (auditRepository != null) {
                auditRepository.save(UserEnforcementAuditEntity.builder()
                        .id(UUID.randomUUID())
                        .targetUserId(userId)
                        .newStatus(status)
                        .reason(reason)
                        .issuedByAdmin(adminSubject)
                        .issuedAt(now)
                        .build());
            }
            if (organizationService != null) {
                organizationService.handleOwnerUserSuspended(userId.toString(), reason, adminSubject);
            }
            if (outboxRepository != null) {
                publishUserSuspendedEvent(userId, reason, now);
            }
        }
    }

    private void publishUserSuspendedEvent(UUID userId, String reason, Instant now) {
        try {
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put(DomainEventContracts.FIELD_EVENT_ID, UUID.randomUUID().toString());
            envelope.put(DomainEventContracts.FIELD_EVENT_TYPE, DomainEventContracts.USER_SUSPENDED);
            envelope.put(DomainEventContracts.FIELD_OCCURRED_AT, now.toString());
            envelope.put(DomainEventContracts.FIELD_PRODUCER, "provider-service");
            envelope.put(DomainEventContracts.FIELD_DATA, Map.of(
                    "userId", userId.toString(),
                    "reason", reason,
                    "suspendedAt", now.toString()));
            outboxRepository.save(ProviderOutboxEventEntity.builder()
                    .id(UUID.randomUUID())
                    .aggregateType("User")
                    .aggregateId(userId)
                    .eventType(DomainEventContracts.USER_SUSPENDED)
                    .routingKey(DomainEventContracts.USER_SUSPENDED)
                    .payloadJson(objectMapper.writeValueAsString(envelope))
                    .status(EntityStatus.PENDING.name())
                    .retryCount(0)
                    .nextAttemptAt(now)
                    .createdAt(now)
                    .build());
        } catch (Exception ex) {
            log.error("Failed to enqueue user.suspended.v1 for userId={}: {}", userId, ex.getMessage());
            throw new DomainException(INTERNAL_ERROR, "Failed to persist user suspension governance event.");
        }
    }

    private void syncUserBlacklist(UUID userId, String status) {
        StringRedisTemplate redis = redisTemplateProvider != null ? redisTemplateProvider.getIfAvailable() : null;
        if (redis == null) {
            return;
        }
        String key = BLACKLIST_USER_KEY_PREFIX + userId;
        try {
            if ("SUSPENDED".equals(status)) {
                redis.opsForValue().set(key, "SUSPENDED", authProperties.getUserBlacklistTtl());
            } else {
                redis.delete(key);
            }
        } catch (Exception ex) {
            log.warn("Failed to sync Redis user blacklist for userId={}: {}", userId, ex.getMessage());
            if ("SUSPENDED".equals(status)) {
                throw new DomainException(INTERNAL_ERROR, "Failed to revoke active user session.");
            }
        }
    }
}
