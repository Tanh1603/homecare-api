package com.homecare.review.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.homecare.commerce.v1.CommerceVerificationServiceGrpc;
import com.homecare.commerce.v1.ListOrganizationProductIdsRequest;
import com.homecare.commerce.v1.ListOrganizationProductIdsResponse;
import com.homecare.commerce.v1.VerifyOrganizationProductOwnershipRequest;
import com.homecare.commerce.v1.VerifyOrganizationProductOwnershipResponse;
import com.homecare.common.error.DomainException;
import com.homecare.grpc.interceptor.WorkloadAuthServerInterceptor;
import com.homecare.provider.v1.ProviderAllocationServiceGrpc;
import com.homecare.provider.v1.ResolveOrganizationProviderRequest;
import com.homecare.provider.v1.ResolveOrganizationProviderResponse;

import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;

class OrgOwnershipResolverClientTest {

    private static final String VALID_TOKEN = "test-workload-token-2026";
    private Server server;
    private ManagedChannel channel;

    @AfterEach
    void tearDown() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (server != null) {
            server.shutdownNow();
        }
    }

    @Test
    void authenticatesWithWorkloadTokenResolvesOwnershipAndHandlesEmptyCatalog() throws Exception {
        UUID orgId = UUID.randomUUID();
        UUID emptyOrgId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID ownedProductId = UUID.randomUUID();
        UUID foreignProductId = UUID.randomUUID();

        String serverName = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .intercept(new WorkloadAuthServerInterceptor(VALID_TOKEN))
                .addService(new ProviderAllocationServiceGrpc.ProviderAllocationServiceImplBase() {
                    @Override
                    public void resolveOrganizationProvider(
                            ResolveOrganizationProviderRequest request,
                            StreamObserver<ResolveOrganizationProviderResponse> responseObserver) {
                        boolean match = orgId.toString().equals(request.getOrganizationId());
                        responseObserver.onNext(ResolveOrganizationProviderResponse.newBuilder()
                                .setFound(match)
                                .setProviderId(match ? providerId.toString() : "")
                                .build());
                        responseObserver.onCompleted();
                    }
                })
                .addService(new CommerceVerificationServiceGrpc.CommerceVerificationServiceImplBase() {
                    @Override
                    public void verifyOrganizationProductOwnership(
                            VerifyOrganizationProductOwnershipRequest request,
                            StreamObserver<VerifyOrganizationProductOwnershipResponse> responseObserver) {
                        boolean owned = orgId.toString().equals(request.getOrganizationId())
                                && ownedProductId.toString().equals(request.getProductId());
                        responseObserver.onNext(VerifyOrganizationProductOwnershipResponse.newBuilder()
                                .setOwned(owned)
                                .build());
                        responseObserver.onCompleted();
                    }

                    @Override
                    public void listOrganizationProductIds(
                            ListOrganizationProductIdsRequest request,
                            StreamObserver<ListOrganizationProductIdsResponse> responseObserver) {
                        ListOrganizationProductIdsResponse.Builder builder =
                                ListOrganizationProductIdsResponse.newBuilder().setTruncated(false);
                        if (orgId.toString().equals(request.getOrganizationId())) {
                            builder.addProductIds(ownedProductId.toString());
                        }
                        responseObserver.onNext(builder.build());
                        responseObserver.onCompleted();
                    }
                })
                .build()
                .start();

        channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
        var providerStub = ProviderAllocationServiceGrpc.newBlockingStub(channel);
        var commerceStub = CommerceVerificationServiceGrpc.newBlockingStub(channel);

        // 1. Valid workload token resolves provider, owned/foreign product, and empty catalog
        var validClient = new OrgOwnershipResolverClient(providerStub, commerceStub, VALID_TOKEN);
        assertThat(validClient.resolveOwnProviderId(orgId)).contains(providerId);
        assertThat(validClient.resolveOwnProviderId(emptyOrgId)).isEmpty();
        assertThat(validClient.isProductOwnedByOrganization(orgId, ownedProductId)).isTrue();
        assertThat(validClient.isProductOwnedByOrganization(orgId, foreignProductId)).isFalse();
        assertThat(validClient.listOwnProductIds(orgId, 50)).containsExactly(ownedProductId);
        assertThat(validClient.listOwnProductIds(emptyOrgId, 50)).isEmpty();

        // 2. Invalid workload token fails closed (UNAUTHENTICATED -> DomainException)
        var invalidTokenClient = new OrgOwnershipResolverClient(providerStub, commerceStub, "wrong-token");
        assertThatThrownBy(() -> invalidTokenClient.resolveOwnProviderId(orgId))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> invalidTokenClient.isProductOwnedByOrganization(orgId, ownedProductId))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> invalidTokenClient.listOwnProductIds(orgId, 50))
                .isInstanceOf(DomainException.class);
    }

    @Test
    void downstreamGrpcFailureFailsClosedInsteadOfReturningEmptyOwnership() throws Exception {
        UUID orgId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();

        String serverName = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .intercept(new WorkloadAuthServerInterceptor(VALID_TOKEN))
                .addService(new ProviderAllocationServiceGrpc.ProviderAllocationServiceImplBase() {
                    @Override
                    public void resolveOrganizationProvider(
                            ResolveOrganizationProviderRequest request,
                            StreamObserver<ResolveOrganizationProviderResponse> responseObserver) {
                        responseObserver.onError(Status.DEADLINE_EXCEEDED.withDescription("timeout").asRuntimeException());
                    }
                })
                .addService(new CommerceVerificationServiceGrpc.CommerceVerificationServiceImplBase() {
                    @Override
                    public void listOrganizationProductIds(
                            ListOrganizationProductIdsRequest request,
                            StreamObserver<ListOrganizationProductIdsResponse> responseObserver) {
                        responseObserver.onError(Status.UNAVAILABLE.withDescription("commerce down").asRuntimeException());
                    }
                })
                .build()
                .start();

        channel = InProcessChannelBuilder.forName(serverName).directExecutor().build();
        var client = new OrgOwnershipResolverClient(
                ProviderAllocationServiceGrpc.newBlockingStub(channel),
                CommerceVerificationServiceGrpc.newBlockingStub(channel),
                VALID_TOKEN);

        assertThatThrownBy(() -> client.resolveOwnProviderId(orgId))
                .isInstanceOf(DomainException.class);
        assertThatThrownBy(() -> client.listOwnProductIds(orgId, 50))
                .isInstanceOf(DomainException.class);
    }
}
