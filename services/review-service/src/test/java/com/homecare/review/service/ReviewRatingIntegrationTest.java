package com.homecare.review.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.OrganizationMembershipVerifier;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.security.VerifiedMembership;
import com.homecare.common.web.EtagSupport;
import com.homecare.review.client.EvidenceVerificationClient;
import com.homecare.review.client.EvidenceVerificationClient.BookingEligibility;
import com.homecare.review.client.EvidenceVerificationClient.OrderLineEligibility;
import com.homecare.review.client.OrgOwnershipResolverClient;
import com.homecare.review.dto.ReviewDtos.CreateProductReviewRequest;
import com.homecare.review.dto.ReviewDtos.CreateServiceReviewRequest;
import com.homecare.review.dto.ReviewDtos.UpdateReviewRequest;
import com.homecare.review.entity.ReviewRatingAggregateEntity.AggregateKey;
import com.homecare.review.repository.ReviewOutboxEventRepository;
import com.homecare.review.repository.ReviewRatingAggregateRepository;

@SpringBootTest
@ActiveProfiles("test")
class ReviewRatingIntegrationTest {

    @Autowired private ReviewDomainService service;
    @Autowired private ReviewOutboxEventRepository outboxRepository;
    @Autowired private ReviewRatingAggregateRepository aggregateRepository;
    @Autowired private ReviewOutboxRelayWorker relayWorker;
    @Autowired private WebApplicationContext webContext;

    @MockitoBean private EvidenceVerificationClient verificationClient;
    @MockitoBean private RabbitTemplate broker;
    @MockitoBean private OrganizationMembershipVerifier membershipVerifier;
    @MockitoBean private OrgOwnershipResolverClient ownershipClient;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(webContext)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(broker).convertAndSend(anyString(), anyString(), anyString(), any(CorrelationData.class));
    }

    @Test
    void lifecycleSummaryFilterPrivacyAndOutboxRecovery() throws Exception {
        UUID providerId = UUID.randomUUID();
        UUID booking1 = UUID.randomUUID();
        UUID booking2 = UUID.randomUUID();
        when(verificationClient.verifyBookingEligible(booking1, "cust-1"))
                .thenReturn(new BookingEligibility(true, providerId, "ACCEPTED", Instant.now().minusSeconds(60), false));
        when(verificationClient.verifyBookingEligible(booking2, "cust-2"))
                .thenReturn(new BookingEligibility(true, providerId, "ACCEPTED", Instant.now().minusSeconds(60), false));

        doThrow(new IllegalStateException("RabbitMQ down"))
                .when(broker).convertAndSend(anyString(), eq(DomainEventContracts.REVIEW_RATING_UPDATED), anyString(), any(CorrelationData.class));

        var r1 = service.createServiceReview("cust-1", "Nguyen Van A", new CreateServiceReviewRequest(booking1, providerId, 5, "Rat tot"));
        assertThat(outboxRepository.countByStatus(EntityStatus.PENDING.name())).isGreaterThanOrEqualTo(1L);

        doAnswer(inv -> {
            CorrelationData cd = inv.getArgument(3);
            cd.getFuture().complete(new CorrelationData.Confirm(true, null));
            return null;
        }).when(broker).convertAndSend(anyString(), eq(DomainEventContracts.REVIEW_RATING_UPDATED), anyString(), any(CorrelationData.class));
        relayWorker.relayPendingEvents();

        var r2 = service.createServiceReview("cust-2", "Tran Thi B", new CreateServiceReviewRequest(booking2, providerId, 3, "Tam on"));
        var summary = service.providerRatingSummary(providerId);
        assertThat(summary.ratingAvg()).isEqualTo(4.0);
        assertThat(summary.reviewCount()).isEqualTo(2);
        assertThat(summary.distribution().get("5")).isEqualTo(1L);
        assertThat(summary.distribution().get("3")).isEqualTo(1L);
        assertThat(summary.distribution().get("1")).isEqualTo(0L);

        mvc.perform(get("/api/v1/providers/" + providerId + "/service-reviews").param("rating", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].rating").value(5))
                .andExpect(jsonPath("$.data.items[0].authorProfileId").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].verified").value(true));

        mvc.perform(get("/api/v1/providers/" + providerId + "/service-reviews").param("rating", "6"))
                .andExpect(status().isBadRequest());

        mvc.perform(get("/api/v1/providers/" + providerId + "/service-reviews/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ratingAvg").value(4.0))
                .andExpect(jsonPath("$.data.reviewCount").value(2))
                .andExpect(jsonPath("$.data.distribution.5").value(1))
                .andExpect(jsonPath("$.data.distribution.3").value(1));

        var hidden = service.adminHideServiceReview("admin-1", r2.id(), EtagSupport.format(r2.version()), "Spam content");
        assertThat(service.providerRatingSummary(providerId).ratingAvg()).isEqualTo(5.0);
        assertThat(service.providerRatingSummary(providerId).reviewCount()).isEqualTo(1);
        assertThat(service.providerReviewsPage(providerId, 1, 10).items()).hasSize(1);

        service.adminRestoreServiceReview("admin-1", hidden.id(), EtagSupport.format(hidden.version()), "Verified ok");
        assertThat(service.providerRatingSummary(providerId).ratingAvg()).isEqualTo(4.0);
        assertThat(service.providerRatingSummary(providerId).reviewCount()).isEqualTo(2);

        var updated = service.updateServiceReview("cust-1", r1.id(), EtagSupport.format(r1.version()), new UpdateReviewRequest(4, "Tot"));
        assertThat(service.providerRatingSummary(providerId).ratingAvg()).isEqualTo(3.5);
        service.deleteServiceReview("cust-1", updated.id(), EtagSupport.format(updated.version()));
        assertThat(service.providerRatingSummary(providerId).ratingAvg()).isEqualTo(3.0);
        assertThat(service.providerRatingSummary(providerId).reviewCount()).isEqualTo(1);
    }

    @Test
    void concurrentReviewsSerializeUnderAggregateLockWithExactFinalSnapshot() throws Exception {
        UUID providerId = UUID.randomUUID();
        UUID b1 = UUID.randomUUID();
        UUID b2 = UUID.randomUUID();
        when(verificationClient.verifyBookingEligible(b1, "c-1"))
                .thenReturn(new BookingEligibility(true, providerId, "ACCEPTED", Instant.now().minusSeconds(60), false));
        when(verificationClient.verifyBookingEligible(b2, "c-2"))
                .thenReturn(new BookingEligibility(true, providerId, "ACCEPTED", Instant.now().minusSeconds(60), false));

        var pool = Executors.newFixedThreadPool(2);
        var startGate = new CountDownLatch(1);
        try {
            Future<?> f1 = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return service.createServiceReview("c-1", "A", new CreateServiceReviewRequest(b1, providerId, 5, "Great"));
            });
            Future<?> f2 = pool.submit(() -> {
                startGate.await(5, TimeUnit.SECONDS);
                return service.createServiceReview("c-2", "B", new CreateServiceReviewRequest(b2, providerId, 3, "Okay"));
            });
            startGate.countDown();
            f1.get(15, TimeUnit.SECONDS);
            f2.get(15, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        var agg = aggregateRepository.findById(new AggregateKey("SERVICE_BOOKING", providerId)).orElseThrow();
        assertThat(agg.getReviewCount()).isEqualTo(2);
        assertThat(agg.getRatingAvg()).isEqualTo(4.0);
        assertThat(agg.getRevision()).isEqualTo(2L);
    }

    @Test
    void productReviewLifecycleAndAdminProductResync() throws Exception {
        UUID productId = UUID.randomUUID();
        UUID lineId = UUID.randomUUID();
        when(verificationClient.verifyOrderLineEligibility(lineId, "buyer-1"))
                .thenReturn(new OrderLineEligibility(true, productId));

        var created = service.createProductReview("buyer-1", "Le Minh", productId,
                new CreateProductReviewRequest(lineId, 5, "Linh kien chinh hang"));
        var summary = service.productRatingSummary(productId);
        assertThat(summary.ratingAvg()).isEqualTo(5.0);
        assertThat(summary.reviewCount()).isEqualTo(1);

        service.updateProductReview("buyer-1", productId, created.id(), new UpdateReviewRequest(4, "Tot"));
        assertThat(service.productRatingSummary(productId).ratingAvg()).isEqualTo(4.0);

        mvc.perform(post("/api/v1/admin/service-reviews/resync-product-rating")
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                        .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN")))
                        .contentType("application/json")
                        .content("{\"productId\":\"" + productId + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resyncedProducts").value(1))
                .andExpect(jsonPath("$.data.snapshots[0].ratingAvg").value(4.0))
                .andExpect(jsonPath("$.data.deliveryStatus").value("ENQUEUED_FOR_ASYNC_SYNC"));

        service.deleteProductReview("buyer-1", productId, created.id());
        var afterDelete = service.adminResyncProductRatings(productId, null);
        assertThat(afterDelete.snapshots().getFirst().ratingAvg()).isEqualTo(0.0);
        assertThat(afterDelete.snapshots().getFirst().reviewCount()).isEqualTo(0);
    }

    @Test
    void orgReviewsEnforceMembershipOwnershipFailClosedAndEmptyCatalogDistinction() throws Exception {
        UUID orgA = UUID.randomUUID();
        UUID orgEmpty = UUID.randomUUID();
        UUID providerA = UUID.randomUUID();
        UUID providerB = UUID.randomUUID();
        UUID productA = UUID.randomUUID();
        UUID productB = UUID.randomUUID();

        when(membershipVerifier.verify(orgA, "owner-a"))
                .thenReturn(VerifiedMembership.of(orgA, "owner-a", "ORG_OWNER", true));
        when(membershipVerifier.verify(orgA, "outsider"))
                .thenReturn(VerifiedMembership.of(orgA, "outsider", null, false));
        when(membershipVerifier.verify(orgEmpty, "owner-empty"))
                .thenReturn(VerifiedMembership.of(orgEmpty, "owner-empty", "ORG_OWNER", true));

        when(ownershipClient.resolveOwnProviderId(orgA)).thenReturn(Optional.of(providerA));
        when(ownershipClient.isProductOwnedByOrganization(orgA, productA)).thenReturn(true);
        when(ownershipClient.isProductOwnedByOrganization(orgA, productB)).thenReturn(false);
        when(ownershipClient.listOwnProductIds(eq(orgA), anyInt())).thenReturn(List.of(productA));

        when(ownershipClient.resolveOwnProviderId(orgEmpty)).thenReturn(Optional.empty());
        when(ownershipClient.listOwnProductIds(eq(orgEmpty), anyInt())).thenReturn(List.of());

        var ownerJwt = jwt().jwt(j -> j.subject("owner-a").claim("role", "authenticated"));
        var outsiderJwt = jwt().jwt(j -> j.subject("outsider").claim("role", "authenticated"));
        var emptyOrgJwt = jwt().jwt(j -> j.subject("owner-empty").claim("role", "authenticated"));

        // 1. Unauthorized direct HTTP access without JWT -> 401
        mvc.perform(get("/api/v1/org/reviews/service")
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isUnauthorized());

        // 2. Invalid organization membership -> 403
        mvc.perform(get("/api/v1/org/reviews/service")
                        .with(outsiderJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isForbidden());

        // 3. Valid org membership & own provider -> 200
        mvc.perform(get("/api/v1/org/reviews/service")
                        .with(ownerJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isOk());

        // 4. Cross-org provider -> 403
        mvc.perform(get("/api/v1/org/reviews/service")
                        .param("providerId", providerB.toString())
                        .with(ownerJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isForbidden());

        // 5. Own single product -> 200 without fetching full product catalog
        mvc.perform(get("/api/v1/org/reviews/products")
                        .param("productId", productA.toString())
                        .with(ownerJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isOk());
        verify(ownershipClient).isProductOwnedByOrganization(orgA, productA);
        verify(ownershipClient, never()).listOwnProductIds(eq(orgA), anyInt());

        // 6. Cross-org product -> 403
        mvc.perform(get("/api/v1/org/reviews/products")
                        .param("productId", productB.toString())
                        .with(ownerJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isForbidden());

        // 7. Missing X-Organization-Id -> 403
        mvc.perform(get("/api/v1/org/reviews/service").with(ownerJwt))
                .andExpect(status().isForbidden());

        // 8. Legitimate empty catalog & no provider -> 200 with 0 summary
        mvc.perform(get("/api/v1/org/reviews/service/summary")
                        .with(emptyOrgJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgEmpty.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetType").value("SERVICE_BOOKING"))
                .andExpect(jsonPath("$.data.reviewCount").value(0));

        mvc.perform(get("/api/v1/org/reviews/products")
                        .with(emptyOrgJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgEmpty.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));

        // 9. Downstream gRPC failure -> fail closed (500, NOT empty 200)
        when(ownershipClient.resolveOwnProviderId(orgA))
                .thenThrow(new DomainException(CommonErrorCode.INTERNAL_ERROR, "gRPC timeout"));
        mvc.perform(get("/api/v1/org/reviews/service")
                        .with(ownerJwt)
                        .header(RbacConstants.HEADER_ORGANIZATION_ID, orgA.toString()))
                .andExpect(status().isInternalServerError());
    }
}
