package com.homecare.booking;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.homecare.booking.client.HouseholdVerificationClient;
import com.homecare.booking.client.ProviderGrpcClientAdapter;
import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.entity.BookingStatus;
import com.homecare.booking.entity.InspectionFeePolicy;
import com.homecare.booking.entity.QuotationEntity;
import com.homecare.booking.entity.ServiceRequestEntity;
import com.homecare.booking.repository.BookingPaymentRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.QuotationRepository;
import com.homecare.booking.repository.ServiceRequestRepository;
import com.homecare.booking.service.WorkEvidenceStoragePort;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.security.VerifiedMembership;

/**
 * Verifies SERVICE_ONLY BookingPaymentService + BookingPaymentController RBAC,
 * idempotency, over-refund protection, and CREDIT_FULL guard on real PostgreSQL 16.
 */
@SpringBootTest
@Testcontainers
@TestPropertySource(properties = {
        "spring.flyway.enabled=true",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "homecare.booking.acceptance-timer-poll-ms=3600000",
        "homecare.booking.warranty-claim-sla-poll-ms=3600000",
        "homecare.dispute.sla-poll-ms=3600000"
})
class BookingPaymentPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired WebApplicationContext context;
    @Autowired ServiceRequestRepository serviceRequestRepository;
    @Autowired QuotationRepository quotationRepository;
    @Autowired BookingRepository bookingRepository;
    @Autowired BookingPaymentRepository paymentRepository;

    @MockitoBean HouseholdVerificationClient householdClient;
    @MockitoBean ProviderGrpcClientAdapter providerGrpcClient;
    @MockitoBean WorkEvidenceStoragePort storagePort;

    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void enforcesRbacIdempotencyPartialRefundAndAppliedInspectionCreditGuardOnPostgres() throws Exception {
        UUID orgId = UUID.randomUUID();
        UUID otherOrgId = UUID.randomUUID();
        String customerId = "cust-pay-" + UUID.randomUUID();
        String cashierId = "org-owner-pay-" + UUID.randomUUID();
        String techId = "tech-pay-" + UUID.randomUUID();
        String otherOrgUserId = "other-org-" + UUID.randomUUID();

        when(providerGrpcClient.verify(orgId, cashierId))
                .thenReturn(VerifiedMembership.of(orgId, cashierId, "ORG_OWNER", true));
        when(providerGrpcClient.verify(orgId, techId))
                .thenReturn(VerifiedMembership.of(orgId, techId, "ORG_TECHNICIAN", true));
        when(providerGrpcClient.verify(otherOrgId, otherOrgUserId))
                .thenReturn(VerifiedMembership.of(otherOrgId, otherOrgUserId, "ORG_OWNER", true));

        UUID requestId = UUID.randomUUID();
        UUID quotationId = UUID.randomUUID();
        UUID diagBookingId = UUID.randomUUID();
        Instant now = Instant.now();

        ServiceRequestEntity request = serviceRequestRepository.saveAndFlush(ServiceRequestEntity.builder()
                .id(requestId)
                .requesterProfileId(customerId)
                .requesterName("Trần Thị B")
                .requestType("PAID_REPAIR")
                .serviceCategory("AC_REPAIR_INSTALL")
                .priceType("QUOTE_REQUIRED")
                .requiresOnsiteSurvey(true)
                .inspectionFee(150_000L)
                .inspectionFeePolicy(InspectionFeePolicy.CREDIT_FULL.name())
                .preferredStart(now.plus(1, ChronoUnit.DAYS))
                .preferredEnd(now.plus(1, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS))
                .address("45 Nguyễn Huệ, Q1")
                .status("BOOKED")
                .diagnosticBookingId(diagBookingId)
                .acceptedQuotationId(quotationId)
                .build());

        quotationRepository.saveAndFlush(QuotationEntity.builder()
                .id(quotationId)
                .serviceRequestId(request.getId())
                .quoteKind("INITIAL")
                .providerId(orgId)
                .version(1)
                .itemsTotal(500_000L)
                .inspectionFeePaid(150_000L)
                .inspectionFeeCredit(150_000L)
                .totalDueAfterCredit(350_000L)
                .validUntil(now.plus(2, ChronoUnit.DAYS))
                .status("ACCEPTED")
                .acceptedAt(now)
                .build());

        bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(diagBookingId)
                .requesterProfileId(customerId)
                .requesterName("Trần Thị B")
                .serviceId(UUID.randomUUID())
                .serviceName("Khảo sát máy lạnh")
                .providerId(orgId)
                .preferredProviderId(orgId)
                .serviceRequestId(request.getId())
                .purpose(BookingPurpose.DIAGNOSTIC.name())
                .assignedTechnicianId(UUID.randomUUID())
                .assignedTechnicianProfileId(techId)
                .preferredStart(now.plus(1, ChronoUnit.DAYS))
                .preferredEnd(now.plus(1, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS))
                .address("45 Nguyễn Huệ, Q1")
                .status(BookingStatus.COMPLETED.name())
                .allocationStatus("COMPLETED")
                .quotedPrice(150_000L)
                .inspectionFeePolicy(InspectionFeePolicy.CREDIT_FULL.name())
                .createdAt(now)
                .updatedAt(now)
                .build());

        UUID opCollect = UUID.randomUUID();
        String collectPayload = """
                {"operationId":"%s","amount":150000,"method":"CASH","reference":"CASH-01"}
                """.formatted(opCollect);

        // Customer, Technician, and other-Org actor cannot record direct payments (403)
        // Even if client spoofs JWT org_role/permissions claims without membership, PERSONAL/unverified fails 403
        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(customerId).claim("org_role", "ORG_OWNER")))
                .contentType(MediaType.APPLICATION_JSON)
                .content(collectPayload))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(techId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(collectPayload))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(otherOrgUserId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, otherOrgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(collectPayload))
                .andExpect(status().isForbidden());

        // Authorized Org owner records diagnostic fee collection
        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(collectPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.collected").value(150000))
                .andExpect(jsonPath("$.data.outstanding").value(0));

        // Idempotent replay with same operationId + payload succeeds without duplicate row
        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(collectPayload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.entries.length()").value(1));
        assertThat(paymentRepository.findByBookingIdOrderByConfirmedAtAscIdAsc(diagBookingId)).hasSize(1);

        // Same operationId with different amount must be rejected (409 CONFLICT)
        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"operationId":"%s","amount":120000,"method":"CASH","reference":"CASH-01"}
                        """.formatted(opCollect)))
                .andExpect(status().isConflict());

        // Customer can view payment summary read-only (canRecord=false)
        mvc.perform(get("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(customerId))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.canRecord").value(false))
                .andExpect(jsonPath("$.data.collected").value(150000));

        // Refund of diagnostic payment already credited to accepted quotation is blocked (409)
        UUID paymentEntryId = paymentRepository.findByBookingIdOrderByConfirmedAtAscIdAsc(diagBookingId).getFirst().getId();
        mvc.perform(post("/api/v1/bookings/" + diagBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"operationId":"%s","amount":50000,"method":"CASH","reference":"REF-CREDIT","refundOf":"%s"}
                        """.formatted(UUID.randomUUID(), paymentEntryId)))
                .andExpect(status().isConflict());

        // Partial refund on a REPAIR booking succeeds while over-refund fails
        UUID repairBookingId = UUID.randomUUID();
        bookingRepository.saveAndFlush(BookingEntity.builder()
                .id(repairBookingId)
                .requesterProfileId(customerId)
                .serviceId(UUID.randomUUID())
                .serviceName("Sửa máy lạnh")
                .providerId(orgId)
                .preferredProviderId(orgId)
                .serviceRequestId(request.getId())
                .purpose(BookingPurpose.REPAIR.name())
                .preferredStart(now.plus(2, ChronoUnit.DAYS))
                .preferredEnd(now.plus(2, ChronoUnit.DAYS).plus(1, ChronoUnit.HOURS))
                .address("45 Nguyễn Huệ, Q1")
                .status(BookingStatus.ACCEPTED.name())
                .allocationStatus("COMPLETED")
                .quotedPrice(350_000L)
                .acceptedAt(now)
                .createdAt(now)
                .updatedAt(now)
                .build());

        mvc.perform(post("/api/v1/bookings/" + repairBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"operationId":"%s","amount":350000,"method":"BANK_TRANSFER","reference":"TX-350"}
                        """.formatted(UUID.randomUUID())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.outstanding").value(0));

        UUID repairPayId = paymentRepository.findByBookingIdOrderByConfirmedAtAscIdAsc(repairBookingId).getFirst().getId();
        mvc.perform(post("/api/v1/bookings/" + repairBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"operationId":"%s","amount":50000,"method":"BANK_TRANSFER","reference":"REF-50","refundOf":"%s"}
                        """.formatted(UUID.randomUUID(), repairPayId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.collected").value(350000))
                .andExpect(jsonPath("$.data.refunded").value(50000))
                .andExpect(jsonPath("$.data.outstanding").value(50000));

        // Over-refund > remaining 300000 is blocked
        mvc.perform(post("/api/v1/bookings/" + repairBookingId + "/payments")
                .with(jwt().jwt(j -> j.subject(cashierId)))
                .header(RbacConstants.HEADER_ORGANIZATION_ID, orgId.toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"operationId":"%s","amount":300001,"method":"BANK_TRANSFER","reference":"REF-OVER","refundOf":"%s"}
                        """.formatted(UUID.randomUUID(), repairPayId)))
                .andExpect(status().isConflict());
    }
}
