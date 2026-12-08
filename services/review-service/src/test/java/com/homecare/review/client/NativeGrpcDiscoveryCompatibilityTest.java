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
class NativeGrpcDiscoveryCompatibilityTest {

    private static Server serverOne;
    private static Server serverTwo;
    private static final AtomicInteger hitsOne = new AtomicInteger();
    private static final AtomicInteger hitsTwo = new AtomicInteger();

    @Autowired
    private EvidenceVerificationClient verificationClient;

    @DynamicPropertySource
    static void registerGrpcServers(DynamicPropertyRegistry registry) throws Exception {
        serverOne = startGrpcServer(hitsOne, "test-internal-token");
        serverTwo = startGrpcServer(hitsTwo, "test-internal-token");
        registry.add("grpc.client.bookingService.address", () -> "discovery:///booking-service");
        registry.add("grpc.client.bookingService.negotiationType", () -> "PLAINTEXT");
        registry.add("grpc.client.bookingService.defaultLoadBalancingPolicy", () -> "round_robin");
        // Use unreachable HTTP port 1 to prove gRPC resolves gRPC_port metadata via Spring Cloud DiscoveryClient.
        registry.add("spring.cloud.discovery.client.simple.instances.booking-service[0].instanceId", () -> "booking-1");
        registry.add("spring.cloud.discovery.client.simple.instances.booking-service[0].uri", () -> "http://127.0.0.1:1");
        registry.add("spring.cloud.discovery.client.simple.instances.booking-service[0].metadata.gRPC_port",
                () -> String.valueOf(serverOne.getPort()));
        registry.add("spring.cloud.discovery.client.simple.instances.booking-service[1].instanceId", () -> "booking-2");
        registry.add("spring.cloud.discovery.client.simple.instances.booking-service[1].uri", () -> "http://127.0.0.1:1");
        registry.add("spring.cloud.discovery.client.simple.instances.booking-service[1].metadata.gRPC_port",
                () -> String.valueOf(serverTwo.getPort()));
    }

    @AfterAll
    static void shutdownGrpcServers() {
        if (serverOne != null) {
            serverOne.shutdownNow();
        }
        if (serverTwo != null) {
            serverTwo.shutdownNow();
        }
    }

    @Test
    void nativeNetDevhDiscoveryClientResolvesGrpcPortMetadataAndRoundRobinsAcrossInstances() {
        hitsOne.set(0);
        hitsTwo.set(0);
        UUID bookingId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();

        for (int i = 0; i < 6; i++) {
            var eligibility = verificationClient.verifyBookingEligible(bookingId, "customer-" + providerId);
            assertThat(eligibility.eligible()).isTrue();
            assertThat(eligibility.status()).isEqualTo("ACCEPTED");
        }

        assertThat(hitsOne.get()).isGreaterThan(0);
        assertThat(hitsTwo.get()).isGreaterThan(0);
        assertThat(hitsOne.get() + hitsTwo.get()).isEqualTo(6);
    }

    private static Server startGrpcServer(AtomicInteger hits, String expectedWorkloadToken) throws Exception {
        var impl = new BookingVerificationServiceGrpc.BookingVerificationServiceImplBase() {
            @Override
            public void verifyBookingEligibility(
                    VerifyBookingEligibilityRequest request,
                    StreamObserver<VerifyBookingEligibilityResponse> responseObserver) {
                hits.incrementAndGet();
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
