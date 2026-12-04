package com.homecare.commerce.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.homecare.commerce.entity.CommerceOutboxEventEntity;
import com.homecare.commerce.entity.MerchantEntity;
import com.homecare.commerce.entity.ProductEntity;
import com.homecare.commerce.repository.CommerceOutboxEventRepository;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.grpc.client.MediaInternalClient;
import com.homecare.media.v1.ListStaleReservationsResponse;
import com.homecare.media.v1.MediaItemSummary;
import com.homecare.media.v1.ReserveMediaResponse;
import com.homecare.media.v1.StaleReservationInfo;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class CommerceMediaReplacementTest {

    @Autowired
    private CommerceOutboxEventRepository outboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private HomecareSecurityProperties securityProperties;

    @MockitoBean
    private ProviderOrgClient providerOrgClient;

    @MockitoBean
    private ProviderOfferingClient providerOfferingClient;

    @MockitoBean
    private HouseholdAddressClient householdAddressClient;

    @Test
    void attachesReplacesAndAbortsProductImageSafely() {
        MediaInternalClient mockClient = mock(MediaInternalClient.class);
        UUID oldMediaId = UUID.randomUUID();
        UUID newMediaId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();

        when(mockClient.reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> {
                    UUID resId = inv.getArgument(0);
                    List<UUID> ids = inv.getArgument(1);
                    UUID targetId = ids.getFirst();
                    return ReserveMediaResponse.newBuilder()
                            .setReservationId(resId.toString())
                            .addItems(MediaItemSummary.newBuilder()
                                    .setMediaId(targetId.toString())
                                    .setPublicUrl("https://cdn.supa/public-catalog/" + targetId + ".png")
                                    .build())
                            .build();
                });

        CommerceMediaAdapter adapter = new CommerceMediaAdapter(
                outboxRepository, objectMapper, securityProperties);
        adapter.overrideClientForTest(mockClient);
        ActorContext seller = new ActorContext("seller-1", AccessMode.ORGANIZATION, orgId,
                Set.of("ORGANIZATION"), Set.of(), Set.of("ORG_OWNER"), Set.of());
        MerchantEntity merchant = MerchantEntity.builder().id(UUID.randomUUID()).organizationId(orgId).name("Shop").build();
        ProductEntity product = ProductEntity.builder()
                .id(productId)
                .merchantId(merchant.getId())
                .imageMediaId(oldMediaId)
                .imageUrl("https://cdn.supa/public-catalog/" + oldMediaId + ".png")
                .build();

        // Replace image inside committed tx -> oldMediaId included in replacedMediaIds outbox payload
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(s -> adapter.attachOrReplaceProductImage(
                seller, merchant, product, newMediaId, Instant.now()));

        assertThat(product.getImageMediaId()).isEqualTo(newMediaId);
        assertThat(product.getImageUrl()).isEqualTo("https://cdn.supa/public-catalog/" + newMediaId + ".png");

        ArgumentCaptor<UUID> resCaptor = ArgumentCaptor.forClass(UUID.class);
        verify(mockClient).reserveMedia(resCaptor.capture(), eq(List.of(newMediaId)), eq("seller-1"), eq(orgId),
                eq(MediaPurpose.PUBLIC_IMAGE.name()), eq("commerce-service"),
                eq("PRODUCT"), eq(productId.toString()));

        UUID committedResId = resCaptor.getValue();
        CommerceOutboxEventEntity outbox = outboxRepository.findById(committedResId).orElseThrow();
        assertThat(outbox.getEventType()).isEqualTo(DomainEventContracts.MEDIA_ATTACHED);
        assertThat(outbox.getPayloadJson()).contains("replacedMediaIds").contains(oldMediaId.toString());

        // Failed replacement preserves existing image and aborts new reservation
        UUID thirdMediaId = UUID.randomUUID();
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
            adapter.attachOrReplaceProductImage(seller, merchant, product, thirdMediaId, Instant.now());
            throw new IllegalStateException("DB save failed");
        })).isInstanceOf(IllegalStateException.class);
        verify(mockClient).abortReservation(any(), eq(List.of(thirdMediaId)), eq("commerce_tx_rolled_back"));

        // Sweeper checks outbox existence
        UUID unCommittedRes = UUID.randomUUID();
        when(mockClient.listStaleReservations("commerce-service", 100)).thenReturn(
                ListStaleReservationsResponse.newBuilder()
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(committedResId.toString())
                                .setOwnerEntityType("PRODUCT")
                                .setOwnerEntityId(productId.toString())
                                .build())
                        .addReservations(StaleReservationInfo.newBuilder()
                                .setReservationId(unCommittedRes.toString())
                                .setOwnerEntityType("PRODUCT")
                                .setOwnerEntityId(productId.toString())
                                .build())
                        .build());

        adapter.reconcileStaleReservations();
        verify(mockClient).resolveReservation(
                committedResId, "COMMITTED", "commerce-service", "PRODUCT", productId.toString(), List.of());
        verify(mockClient).resolveReservation(
                unCommittedRes, "NOT_COMMITTED", "commerce-service", "PRODUCT", productId.toString(), List.of());

        // Foreign media reserve rejection preserves product
        doThrow(new StatusRuntimeException(Status.PERMISSION_DENIED.withDescription("Not owner")))
                .when(mockClient)
                .reserveMedia(any(), anyList(), anyString(), any(), anyString(), anyString(), anyString(), anyString());
        assertThatThrownBy(() -> adapter.attachOrReplaceProductImage(
                seller, merchant, product, UUID.randomUUID(), Instant.now()))
                .isInstanceOf(DomainException.class)
                .hasMessageContaining("Not owner");
    }
}
