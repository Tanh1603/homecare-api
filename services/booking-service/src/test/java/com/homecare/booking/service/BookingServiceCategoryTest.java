package com.homecare.booking.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.HouseholdVerificationClient.WarrantyVerificationResult;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.dto.BookingDtos.BookingResponse;
import com.homecare.booking.dto.BookingDtos.CreateBookingRequest;
import com.homecare.booking.repository.WarrantyCommitmentSnapshotRepository;
import com.homecare.common.error.DomainException;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.VerifyOfferingResponse;

@SpringBootTest
@ActiveProfiles("test")
class BookingServiceCategoryTest {

    @BeforeEach
    void configureMarketplaceFixtures() {
        MarketplaceBookingTestFixtures.stubSavedAddressAndCoverage(
                householdVerificationClient, providerGrpcClient);
    }

    @Autowired
    private BookingLifecycleService service;

    @Autowired
    private WarrantyCommitmentSnapshotRepository commitmentRepository;

    @MockitoBean
    private ProviderGrpcClientAdapter providerGrpcClient;

    @MockitoBean
    private HouseholdVerificationClient householdVerificationClient;

    @Test
    void preservesZeroDayWorkmanshipWhenCategoryBoundsAllowZero() {
        UUID serviceId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");

        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), any()))
                .thenReturn("AC_CLEANING_MAINTENANCE");
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Vệ sinh điều hòa cơ bản")
                        .setBasePrice(200_000L)
                        .setActive(true)
                        .setCategory("AC_CLEANING_MAINTENANCE")
                        .setEstimatedDurationMinutes(60)
                        .setHasCategoryBounds(true)
                        .setWorkmanshipDurationDays(0)
                        .setMinWorkmanshipDays(0)
                        .setMaxWorkmanshipDays(90)
                        .setDefaultWorkmanshipDays(30)
                        .setWarrantyEligible(true)
                        .build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("demo-technician")
                        .setTechnicianName("Trần Văn Kỹ Thuật")
                        .setProviderId(providerId.toString())
                        .build());

        BookingResponse created = service.createBooking(
                "customer-zero-days",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(UUID.randomUUID())
                        .deviceType("AC_CLEANING_MAINTENANCE")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .address("123 Lê Lợi, Q1")
                        .notes("Vệ sinh máy lạnh")
                        .build()));

        assertThat(commitmentRepository.findTopByBookingIdOrderByQuotationVersionDesc(created.id())
                .orElseThrow()
                .getWorkmanshipDurationDays())
                .isZero();
    }

    @Test
    void blocksStandardBookingWhenCategoryInactiveButAllowsWarrantyClaim() {
        UUID serviceId = UUID.randomUUID();
        UUID warrantyId = UUID.randomUUID();
        UUID providerId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        UUID techId = UUID.fromString("44444444-4444-4444-4444-444444444401");

        when(householdVerificationClient.verifyDeviceOrFallback(any(), anyString(), any()))
                .thenReturn("LEGACY_CAT");
        when(householdVerificationClient.verifyWarranty(warrantyId, "customer-warranty"))
                .thenReturn(new WarrantyVerificationResult(
                        warrantyId,
                        UUID.randomUUID(),
                        "LEGACY_CAT",
                        providerId,
                        "Cửa hàng cũ"));
        when(providerGrpcClient.verifyOffering(serviceId))
                .thenReturn(VerifyOfferingResponse.newBuilder()
                        .setServiceId(serviceId.toString())
                        .setProviderId(providerId.toString())
                        .setName("Sửa máy nước nóng")
                        .setBasePrice(350_000L)
                        .setActive(false)
                        .setCategory("LEGACY_CAT")
                        .setCategoryInactive(true)
                        .setWarrantyEligible(true)
                        .setEstimatedDurationMinutes(60)
                        .build());
        when(providerGrpcClient.allocateTechnician(any(), anyString(), any(), any(), anyString(), any(), any(), any(), anyBoolean(), ArgumentMatchers.any()))
                .thenReturn(AllocateTechnicianResponse.newBuilder()
                        .setAllocated(true)
                        .setTechnicianId(techId.toString())
                        .setTechnicianProfileId("demo-technician")
                        .setTechnicianName("Trần Văn Kỹ Thuật")
                        .setProviderId(providerId.toString())
                        .build());

        assertThatThrownBy(() -> service.createBooking(
                "customer-std",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceId(UUID.randomUUID())
                        .deviceType("LEGACY_CAT")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .address("123 Lê Lợi, Q1")
                        .notes("Không hoạt động")
                        .build())))
                .isInstanceOf(DomainException.class)
                .extracting("errorCode")
                .isEqualTo("SERVICE_NOT_AVAILABLE");

        BookingResponse claim = service.createBooking(
                "customer-warranty",
                MarketplaceBookingTestFixtures.withSavedAddress(CreateBookingRequest.builder()
                        .serviceId(serviceId)
                        .deviceType("LEGACY_CAT")
                        .preferredStart(Instant.now().plus(2, ChronoUnit.HOURS))
                        .address("123 Lê Lợi, Q1")
                        .notes("Bảo hành thiết bị cũ")
                        .bookingType("WARRANTY_CLAIM")
                        .warrantyId(warrantyId)
                        .purpose("REPAIR")
                        .build()));

        assertThat(claim.bookingType()).isEqualTo("WARRANTY_CLAIM");
        assertThat(claim.quotedPrice()).isZero();
    }
}
