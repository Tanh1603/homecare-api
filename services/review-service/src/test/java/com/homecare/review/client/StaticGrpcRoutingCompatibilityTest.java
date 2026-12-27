package com.homecare.review.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.booking.v1.BookingVerificationServiceGrpc;
import com.homecare.booking.v1.VerifyBookingEligibilityRequest;
import com.homecare.booking.v1.VerifyBookingEligibilityResponse;
import com.homecare.grpc.interceptor.WorkloadAuthServerInterceptor;
import io.grpc.Server;
import io.grpc.ServerBuilder;
import io.grpc.ServerInterceptors;
import io.grpc.stub.StreamObserver;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
@ActiveProfiles("test")
class StaticGrpcRoutingCompatibilityTest {

    private static Server bookingServer;
    private static final AtomicInteger hits = new AtomicInteger();

    @Autowired
    private EvidenceVerificationClient verificationClient;

    @DynamicPropertySource
    static void registerGrpcServers(DynamicPropertyRegistry registry) throws Exception {
        bookingServer = startGrpcServer(hits, "test-internal-token");
        registry.add(
                "grpc.client.bookingService.address",
                () -> "static://127.0.0.1:" + bookingServer.getPort());
        registry.add("grpc.client.bookingService.negotiationType", () -> "PLAINTEXT");
        registry.add("grpc.client.bookingService.defaultLoadBalancingPolicy", () -> "round_robin");
    }

    @AfterAll
    static void shutdownGrpcServers() {
        if (bookingServer != null) {
            bookingServer.shutdownNow();
        }
    }

    @Test
    void staticGrpcAddressRoutesDirectlyWithWorkloadAuthWithoutEureka() {
        hits.set(0);
        UUID bookingId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();

        for (int i = 0; i < 3; i++) {
            var eligibility = verificationClient.verifyBookingEligible(bookingId, "customer-" + providerId);
            assertThat(eligibility.eligible()).isTrue();
            assertThat(eligibility.status()).isEqualTo("ACCEPTED");
        }

        assertThat(hits.get()).isEqualTo(3);
    }

    private static Server startGrpcServer(AtomicInteger counter, String expectedWorkloadToken) throws Exception {
        var impl = new BookingVerificationServiceGrpc.BookingVerificationServiceImplBase() {
            @Override
            public void verifyBookingEligibility(
                    VerifyBookingEligibilityRequest request,
                    StreamObserver<VerifyBookingEligibilityResponse> responseObserver) {
                counter.incrementAndGet();
                responseObserver.onNext(VerifyBookingEligibilityResponse.newBuilder()
                        .setEligible(true)
                        .setBookingId(request.getBookingId())
                        .setProviderId(UUID.randomUUID().toString())
                        .setStatus("ACCEPTED")
                        .build());
                responseObserver.onCompleted();
            }
        };
        return ServerBuilder.forPort(0)
                .addService(ServerInterceptors.intercept(impl, new WorkloadAuthServerInterceptor(expectedWorkloadToken)))
                .build()
                .start();
    }
}
