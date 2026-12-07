package com.homecare.booking.client;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import com.homecare.commerce.v1.ClaimInstallationEntitlementRequest;
import com.homecare.commerce.v1.ClaimInstallationEntitlementResponse;
import com.homecare.commerce.v1.ClaimPartsOrderLineRequest;
import com.homecare.commerce.v1.ClaimPartsOrderLineResponse;
import com.homecare.commerce.v1.CommerceVerificationServiceGrpc;
import com.homecare.commerce.v1.MarkInstallationLifecycleRequest;
import com.homecare.commerce.v1.MarkInstallationLifecycleResponse;
import com.homecare.commerce.v1.ReleaseInstallationEntitlementRequest;
import com.homecare.commerce.v1.ReleaseInstallationEntitlementResponse;
import com.homecare.commerce.v1.ReleasePartsOrderLineRequest;
import com.homecare.commerce.v1.ReleasePartsOrderLineResponse;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;

import io.grpc.Metadata;
import io.grpc.stub.MetadataUtils;
import net.devh.boot.grpc.client.inject.GrpcClient;

@Component
public class CommerceGrpcClientAdapter {

    private static final Metadata.Key<String> WORKLOAD_TOKEN_KEY =
            WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY;

    @GrpcClient("commerceService")
    private CommerceVerificationServiceGrpc.CommerceVerificationServiceBlockingStub commerceStub;

    private final String workloadToken;

    public CommerceGrpcClientAdapter(HomecareSecurityProperties securityProperties) {
        this.workloadToken = securityProperties.getInternal().getWorkloadToken();
    }

    public ClaimInstallationEntitlementResponse claimInstallationEntitlement(
            UUID orderLineId,
            String customerProfileId,
            UUID bookingId,
            UUID providerId,
            UUID serviceOfferingId) {
        ClaimInstallationEntitlementRequest.Builder builder = ClaimInstallationEntitlementRequest.newBuilder()
                .setOrderLineId(orderLineId != null ? orderLineId.toString() : "")
                .setCustomerProfileId(customerProfileId != null ? customerProfileId : "")
                .setBookingId(bookingId != null ? bookingId.toString() : "");
        if (providerId != null) {
            builder.setProviderId(providerId.toString());
        }
        if (serviceOfferingId != null) {
            builder.setServiceOfferingId(serviceOfferingId.toString());
        }
        return withInternalMetadata(commerceStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .claimInstallationEntitlement(builder.build());
    }

    public ReleaseInstallationEntitlementResponse releaseInstallationEntitlement(
            UUID orderLineId,
            UUID bookingId,
            String reason) {
        return withInternalMetadata(commerceStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .releaseInstallationEntitlement(ReleaseInstallationEntitlementRequest.newBuilder()
                        .setOrderLineId(orderLineId != null ? orderLineId.toString() : "")
                        .setBookingId(bookingId != null ? bookingId.toString() : "")
                        .setReason(reason != null ? reason : "")
                        .build());
    }

    public MarkInstallationLifecycleResponse markInstallationLifecycle(
            UUID orderLineId,
            UUID bookingId,
            String lifecycleStatus,
            String reason) {
        return withInternalMetadata(commerceStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .markInstallationLifecycle(MarkInstallationLifecycleRequest.newBuilder()
                        .setOrderLineId(orderLineId != null ? orderLineId.toString() : "")
                        .setBookingId(bookingId != null ? bookingId.toString() : "")
                        .setLifecycleStatus(lifecycleStatus != null ? lifecycleStatus : "")
                        .setReason(reason != null ? reason : "")
                        .build());
    }

    public ClaimPartsOrderLineResponse claimPartsOrderLine(
            UUID orderLineId,
            String customerProfileId,
            UUID targetDeviceId,
            int quantity,
            UUID bookingId) {
        return claimPartsOrderLine(orderLineId, customerProfileId, targetDeviceId, quantity, bookingId, null);
    }

    public ClaimPartsOrderLineResponse claimPartsOrderLine(
            UUID orderLineId,
            String customerProfileId,
            UUID targetDeviceId,
            int quantity,
            UUID bookingId,
            String claimOperationId) {
        ClaimPartsOrderLineRequest.Builder builder = ClaimPartsOrderLineRequest.newBuilder()
                .setOrderLineId(orderLineId != null ? orderLineId.toString() : "")
                .setCustomerProfileId(customerProfileId != null ? customerProfileId : "")
                .setQuantity(quantity)
                .setBookingId(bookingId != null ? bookingId.toString() : "");
        if (targetDeviceId != null) {
            builder.setTargetDeviceId(targetDeviceId.toString());
        }
        if (claimOperationId != null && !claimOperationId.isBlank()) {
            builder.setClaimOperationId(claimOperationId);
        }
        return withInternalMetadata(commerceStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .claimPartsOrderLine(builder.build());
    }

    public ReleasePartsOrderLineResponse releasePartsOrderLine(
            UUID orderLineId,
            String claimOperationId,
            String reason) {
        return withInternalMetadata(commerceStub)
                .withDeadlineAfter(3, TimeUnit.SECONDS)
                .releasePartsOrderLine(ReleasePartsOrderLineRequest.newBuilder()
                        .setOrderLineId(orderLineId != null ? orderLineId.toString() : "")
                        .setClaimOperationId(claimOperationId != null ? claimOperationId : "")
                        .setReason(reason != null ? reason : "")
                        .build());
    }

    private CommerceVerificationServiceGrpc.CommerceVerificationServiceBlockingStub withInternalMetadata(
            CommerceVerificationServiceGrpc.CommerceVerificationServiceBlockingStub stub) {
        Metadata metadata = new Metadata();
        metadata.put(WORKLOAD_TOKEN_KEY, workloadToken == null ? "" : workloadToken);
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }
}
