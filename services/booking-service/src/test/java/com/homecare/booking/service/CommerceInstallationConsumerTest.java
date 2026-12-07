package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.common.event.DomainEventContracts;

import tools.jackson.databind.ObjectMapper;

class CommerceInstallationConsumerTest {

    @Test
    void marksInstallationBookingReadyOnVersionedOrderLineDeliveredEvent() {
        BookingRepository bookingRepository = mock(BookingRepository.class);
        BookingLifecycleService lifecycleService = mock(BookingLifecycleService.class);
        CommerceInstallationConsumer consumer = new CommerceInstallationConsumer(
                lifecycleService, bookingRepository, new ObjectMapper());

        UUID orderLineId = UUID.randomUUID();
        String unitKey = orderLineId + ":1";
        BookingEntity booking = BookingEntity.builder()
                .id(UUID.randomUUID())
                .orderId(UUID.randomUUID())
                .orderLineId(orderLineId)
                .unitKey(unitKey)
                .purpose("INSTALLATION")
                .productReady(false)
                .build();

        when(bookingRepository.findByOrderLineIdAndUnitKeyAndPurpose(orderLineId, unitKey, "INSTALLATION"))
                .thenReturn(Optional.of(booking));
        when(bookingRepository.findAllByOrderLineIdAndPurpose(orderLineId, "INSTALLATION"))
                .thenReturn(List.of(booking));

        String deliveredJson = """
                {"eventId":"%s","eventType":"%s","data":{"orderLineId":"%s","unitKeys":["%s"]}}
                """.formatted(UUID.randomUUID(), DomainEventContracts.ORDER_LINE_DELIVERED, orderLineId, unitKey).strip();

        consumer.onDomainEvent(deliveredJson);

        assertThat(booking.isProductReady()).isTrue();
        verify(bookingRepository).save(booking);
    }

    @Test
    void createsInstallationBookingIdempotentlyPerUnitKey() {
        BookingRepository bookingRepository = mock(BookingRepository.class);
        BookingLifecycleService lifecycleService = mock(BookingLifecycleService.class);
        CommerceInstallationConsumer consumer = new CommerceInstallationConsumer(
                lifecycleService, bookingRepository, new ObjectMapper());

        UUID orderId = UUID.randomUUID();
        UUID orderLineId = UUID.randomUUID();
        UUID offeringId = UUID.randomUUID();
        UUID addressId = UUID.randomUUID();
        UUID bookingId = UUID.randomUUID();
        String unitKey = orderLineId + ":1";

        BookingEntity createdEntity = BookingEntity.builder()
                .id(bookingId)
                .purpose("INSTALLATION")
                .build();
        when(bookingRepository.findByOrderLineIdAndUnitKeyAndPurpose(orderLineId, unitKey, "INSTALLATION"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(createdEntity));
        when(bookingRepository.findAllByOrderLineIdAndPurpose(orderLineId, "INSTALLATION"))
                .thenReturn(List.of());
        when(lifecycleService.createBooking(eq("buyer-1"), eq("An"), any(CreateBookingRequest.class)))
                .thenReturn(BookingResponse.builder()
                        .id(bookingId)
                        .requesterProfileId("buyer-1")
                        .requesterName("An")
                        .serviceId(offeringId)
                        .serviceName("Lắp máy lạnh")
                        .providerId(UUID.randomUUID())
                        .bookingType("INSTALLATION")
                        .orderId(orderId)
                        .orderLineId(orderLineId)
                        .purpose("INSTALLATION")
                        .preferredStart(Instant.now())
                        .address("HCM")
                        .notes("Note")
                        .status("REQUESTED")
                        .allocationStatus("UNALLOCATED")
                        .quotedPrice(250000L)
                        .version(0L)
                        .createdAt(Instant.now())
                        .updatedAt(Instant.now())
                        .history(List.of())
                        .workUpdates(List.of())
                        .issueMediaIds(List.of())
                        .build());
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(createdEntity));

        String requestJson = """
                {"eventId":"%s","eventType":"ORDER_INSTALLATION_REQUESTED","data":{"orderId":"%s","orderLineId":"%s","unitKey":"%s","serviceOfferingId":"%s","serviceAddressId":"%s","buyerProfileId":"buyer-1","buyerName":"An","productName":"Máy lạnh Inverter"}}
                """.formatted(UUID.randomUUID(), orderId, orderLineId, unitKey, offeringId, addressId).strip();

        consumer.onDomainEvent(requestJson);
        consumer.onDomainEvent(requestJson);

        verify(lifecycleService, times(1)).createBooking(eq("buyer-1"), eq("An"), any(CreateBookingRequest.class));
        assertThat(createdEntity.getUnitKey()).isEqualTo(unitKey);
        assertThat(createdEntity.getDependencyType()).isEqualTo("ORDER_INSTALL");
        assertThat(createdEntity.isProductReady()).isFalse();
    }
}
