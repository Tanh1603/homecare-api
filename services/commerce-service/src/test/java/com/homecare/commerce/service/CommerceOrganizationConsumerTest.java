package com.homecare.commerce.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.entity.OrderEntity;
import com.homecare.commerce.repository.MerchantRepository;
import com.homecare.commerce.repository.OrderRepository;
import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.OrgRolePermissionMapper;
import com.homecare.common.security.RbacConstants;

@SpringBootTest
@ActiveProfiles("test")
class CommerceOrganizationConsumerTest {

    @Autowired
    private CommerceOrganizationConsumer consumer;

    @Autowired
    private MerchantRepository merchantRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private CommerceDomainService commerceDomainService;

    @Test
    void createsMerchantIdempotentlyOnApproveAndDeactivatesOnSuspend() {
        UUID orgId = UUID.randomUUID();
        UUID approveEventId = UUID.randomUUID();
        String approvedJson = """
                {"eventId":"%s","eventType":"organization.approved.v1","data":{"organizationId":"%s","name":"Cửa Hàng Linh Kiện A","type":"BOTH","ownerUserId":"user-owner-1","city":"Hà Nội","phone":"0901112223"}}
                """.formatted(approveEventId, orgId).strip();

        // First call creates ACTIVE MerchantEntity
        consumer.onOrganizationEvent(approvedJson);
        MerchantEntity created = merchantRepository.findByOrganizationId(orgId).orElseThrow();
        assertThat(created.getStatus()).isEqualTo(EntityStatus.ACTIVE.name());
        assertThat(created.getName()).isEqualTo("Cửa Hàng Linh Kiện A");

        // Duplicate event is ignored idempotently
        created.setStatus(EntityStatus.ACTIVE.name());
        merchantRepository.save(created);
        consumer.onOrganizationEvent(approvedJson);
        MerchantEntity afterDup = merchantRepository.findByOrganizationId(orgId).orElseThrow();
        assertThat(afterDup.getStatus()).isEqualTo(EntityStatus.ACTIVE.name());

        // Suspend event sets status back to INACTIVE without deleting
        UUID suspendEventId = UUID.randomUUID();
        String suspendedJson = """
                {"eventId":"%s","eventType":"organization.suspended.v1","data":{"organizationId":"%s"}}
                """.formatted(suspendEventId, orgId).strip();
        consumer.onOrganizationEvent(suspendedJson);
        MerchantEntity suspended = merchantRepository.findByOrganizationId(orgId).orElseThrow();
        assertThat(suspended.getStatus()).isEqualTo(EntityStatus.INACTIVE.name());
    }

    @Test
    void reApprovalReactivatesSuspendedMerchant() {
        UUID orgId = UUID.randomUUID();
        String approve = """
                {"eventId":"%s","eventType":"organization.approved.v1","data":{"organizationId":"%s","name":"Shop","type":"COMMERCE","ownerUserId":"u-1"}}
                """;
        String suspend = """
                {"eventId":"%s","eventType":"organization.suspended.v1","data":{"organizationId":"%s"}}
                """;
        consumer.onOrganizationEvent(approve.formatted(UUID.randomUUID(), orgId).strip());
        consumer.onOrganizationEvent(suspend.formatted(UUID.randomUUID(), orgId).strip());
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus())
                .isEqualTo(EntityStatus.INACTIVE.name());
        consumer.onOrganizationEvent(approve.formatted(UUID.randomUUID(), orgId).strip());
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus())
                .isEqualTo(EntityStatus.ACTIVE.name());
    }

    @Test
    void ignoresServiceOnlyOrganizationOnApprove() {
        UUID serviceOrgId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String json = """
                {"eventId":"%s","eventType":"organization.approved.v1","data":{"organizationId":"%s","name":"Service Only Org","type":"SERVICE","ownerUserId":"user-2"}}
                """.formatted(eventId, serviceOrgId).strip();

        consumer.onOrganizationEvent(json);
        assertThat(merchantRepository.existsByOrganizationId(serviceOrgId)).isFalse();
    }

    @Test
    void createsMerchantIdempotentlyOnTypeUpgradeUpdatedEvent() {
        UUID upgradedOrgId = UUID.randomUUID();
        String updatedJson = """
                {"eventId":"%s","eventType":"organization.updated.v1","data":{"organizationId":"%s","name":"Service Plus Shop","type":"BOTH","ownerUserId":"owner-up","city":"Đà Nẵng"}}
                """.formatted(UUID.randomUUID(), upgradedOrgId).strip();

        consumer.onOrganizationEvent(updatedJson);
        MerchantEntity merchant = merchantRepository.findByOrganizationId(upgradedOrgId).orElseThrow();
        assertThat(merchant.getStatus()).isEqualTo(EntityStatus.ACTIVE.name());
        assertThat(merchant.getName()).isEqualTo("Service Plus Shop");
    }

    @Test
    void fulfillOrderLineRejectsInactiveMerchantAndMismatchedOrgHeader() {
        UUID orgId = UUID.randomUUID();
        MerchantEntity merchant = merchantRepository.save(MerchantEntity.builder()
                .id(orgId)
                .organizationId(orgId)
                .ownerProfileId("owner-1")
                .name("Suspended Shop")
                .city("HCM")
                .ratingAvg(0.0)
                .status(EntityStatus.INACTIVE.name())
                .createdAt(Instant.now())
                .build());
        OrderEntity order = orderRepository.save(OrderEntity.builder()
                .id(UUID.randomUUID())
                .buyerProfileId("buyer-1")
                .merchantId(merchant.getId())
                .status("CONFIRMED")
                .paymentStatus("PAID")
                .totalAmount(100000L)
                .shippingAddress("HCM")
                .quoteExpiresAt(Instant.now().plusSeconds(3600))
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build());

        assertThatThrownBy(() -> commerceDomainService.fulfillOrderLine(
                        orgOwnerActor("actor-1", orgId), order.getId(), UUID.randomUUID()))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).status())
                .isEqualTo(HttpStatus.FORBIDDEN);

        merchant.setStatus(EntityStatus.ACTIVE.name());
        merchantRepository.save(merchant);

        UUID otherOrgId = UUID.randomUUID();
        assertThatThrownBy(() -> commerceDomainService.fulfillOrderLine(
                        orgOwnerActor("actor-1", otherOrgId), order.getId(), UUID.randomUUID()))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).status())
                .isEqualTo(HttpStatus.FORBIDDEN);

        assertThatThrownBy(() -> commerceDomainService.fulfillOrderLine(
                        personalActor("actor-1"), order.getId(), UUID.randomUUID()))
                .isInstanceOf(DomainException.class)
                .extracting(ex -> ((DomainException) ex).status())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void bannedEventDeactivatesMerchantBlocksDelayedApproveAndAllowsVerifiedAppealRestoration() {
        UUID orgId = UUID.randomUUID();
        String approveT1 = """
                {"eventId":"%s","eventType":"organization.approved.v1","occurredAt":"2026-12-06T10:00:00Z","data":{"organizationId":"%s","name":"Banned Shop","type":"BOTH","ownerUserId":"owner-ban"}}
                """.formatted(UUID.randomUUID(), orgId).strip();
        String banT2 = """
                {"eventId":"%s","eventType":"organization.banned.v1","occurredAt":"2026-12-06T11:00:00Z","data":{"organizationId":"%s"}}
                """.formatted(UUID.randomUUID(), orgId).strip();
        String staleApproveT0 = """
                {"eventId":"%s","eventType":"organization.approved.v1","occurredAt":"2026-12-06T09:00:00Z","data":{"organizationId":"%s","name":"Banned Shop","type":"BOTH","ownerUserId":"owner-ban"}}
                """.formatted(UUID.randomUUID(), orgId).strip();
        String appealRestoreT3 = """
                {"eventId":"%s","eventType":"organization.approved.v1","occurredAt":"2026-12-06T12:00:00Z","data":{"organizationId":"%s","name":"Banned Shop","type":"BOTH","ownerUserId":"owner-ban","appealRestored":true}}
                """.formatted(UUID.randomUUID(), orgId).strip();

        consumer.onOrganizationEvent(approveT1);
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus())
                .isEqualTo(EntityStatus.ACTIVE.name());

        consumer.onOrganizationEvent(banT2);
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus())
                .isEqualTo("BANNED");

        // Delayed older approval or non-appeal approve cannot resurrect a BANNED merchant
        consumer.onOrganizationEvent(staleApproveT0);
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus())
                .isEqualTo("BANNED");

        // Verified appeal restoration restores ACTIVE merchant
        consumer.onOrganizationEvent(appealRestoreT3);
        assertThat(merchantRepository.findByOrganizationId(orgId).orElseThrow().getStatus())
                .isEqualTo(EntityStatus.ACTIVE.name());
    }

    private static ActorContext orgOwnerActor(String userId, UUID orgId) {
        return new ActorContext(
                userId,
                AccessMode.ORGANIZATION,
                orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION),
                Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER),
                OrgRolePermissionMapper.permissionsFor(RbacConstants.ORG_ROLE_OWNER));
    }

    private static ActorContext personalActor(String userId) {
        return new ActorContext(
                userId,
                AccessMode.PERSONAL,
                null,
                Set.of(RbacConstants.ROLE_CUSTOMER),
                Set.of(),
                Set.of(),
                Set.of());
    }
}
