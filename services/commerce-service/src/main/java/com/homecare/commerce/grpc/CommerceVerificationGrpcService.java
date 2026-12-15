package com.homecare.commerce.grpc;

import java.util.UUID;

import com.homecare.commerce.service.CommerceDomainService;
import com.homecare.commerce.service.CommerceDomainService.ClaimPartsCommand;
import com.homecare.commerce.service.CommerceDomainService.ReleasePartsCommand;
import com.homecare.commerce.v1.ClaimInstallationEntitlementRequest;
import com.homecare.commerce.v1.ClaimInstallationEntitlementResponse;
import com.homecare.commerce.v1.ClaimPartsOrderLineRequest;
import com.homecare.commerce.v1.ClaimPartsOrderLineResponse;
import com.homecare.commerce.v1.CommerceVerificationServiceGrpc;
import com.homecare.commerce.v1.ListOrganizationProductIdsRequest;
import com.homecare.commerce.v1.ListOrganizationProductIdsResponse;
import com.homecare.commerce.v1.MarkInstallationLifecycleRequest;
import com.homecare.commerce.v1.MarkInstallationLifecycleResponse;
import com.homecare.commerce.v1.ReleaseInstallationEntitlementRequest;
import com.homecare.commerce.v1.ReleaseInstallationEntitlementResponse;
import com.homecare.commerce.v1.ReleasePartsOrderLineRequest;
import com.homecare.commerce.v1.ReleasePartsOrderLineResponse;
import com.homecare.commerce.v1.VerifyOrderLineEligibilityRequest;
import com.homecare.commerce.v1.VerifyOrderLineEligibilityResponse;
import com.homecare.commerce.v1.VerifyOrganizationProductOwnershipRequest;
import com.homecare.commerce.v1.VerifyOrganizationProductOwnershipResponse;

import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import net.devh.boot.grpc.server.service.GrpcService;

@GrpcService
@RequiredArgsConstructor
public class CommerceVerificationGrpcService extends CommerceVerificationServiceGrpc.CommerceVerificationServiceImplBase {

    private final CommerceDomainService domainService;

    @Override
    public void verifyOrderLineEligibility(
            VerifyOrderLineEligibilityRequest request,
            StreamObserver<VerifyOrderLineEligibilityResponse> responseObserver) {
        try {
            UUID lineId = UUID.fromString(request.getOrderLineId());
            var res = domainService.verifyOrderLineReviewEligibility(lineId, request.getRequesterProfileId());

            VerifyOrderLineEligibilityResponse response =
                    VerifyOrderLineEligibilityResponse.newBuilder()
                            .setEligible(res.eligible())
                            .setOrderLineId(res.orderLineId() != null ? res.orderLineId().toString() : request.getOrderLineId())
                            .setOrderId(res.orderId() != null ? res.orderId().toString() : "")
                            .setProductId(res.productId() != null ? res.productId().toString() : "")
                            .setFulfillmentStatus(res.fulfillmentStatus() != null ? res.fulfillmentStatus() : "")
                            .build();

            responseObserver.onNext(response);
            responseObserver.onCompleted();
        } catch (Exception e) {
            VerifyOrderLineEligibilityResponse response =
                    VerifyOrderLineEligibilityResponse.newBuilder()
                            .setEligible(false)
                            .setOrderLineId(request.getOrderLineId())
                            .setFulfillmentStatus("NOT_ELIGIBLE")
                            .build();
            responseObserver.onNext(response);
            responseObserver.onCompleted();
        }
    }

    @Override
    public void claimInstallationEntitlement(
            ClaimInstallationEntitlementRequest request,
            StreamObserver<ClaimInstallationEntitlementResponse> responseObserver) {
        try {
            var res = domainService.claimInstallationEntitlement(
                    parseUuidOrNull(request.getOrderLineId()),
                    request.getCustomerProfileId(),
                    parseUuidOrNull(request.getBookingId()),
                    parseUuidOrNull(request.getProviderId()),
                    parseUuidOrNull(request.getServiceOfferingId()));
            responseObserver.onNext(ClaimInstallationEntitlementResponse.newBuilder()
                    .setClaimed(res.claimed())
                    .setReason(nonNull(res.reason()))
                    .setOrderId(uuidStr(res.orderId()))
                    .setInstallAmount(res.installAmount())
                    .setTargetDeviceId(uuidStr(res.targetDeviceId()))
                    .setServiceAddressId(uuidStr(res.serviceAddressId()))
                    .setProductReady(res.productReady())
                    .setInstallProviderId(uuidStr(res.installProviderId()))
                    .setInstallOfferingId(uuidStr(res.installOfferingId()))
                    .setConsentAccepted(res.consentAccepted())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onNext(ClaimInstallationEntitlementResponse.newBuilder()
                    .setClaimed(false)
                    .setReason(e.getMessage() != null ? e.getMessage() : "Claim failed")
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void releaseInstallationEntitlement(
            ReleaseInstallationEntitlementRequest request,
            StreamObserver<ReleaseInstallationEntitlementResponse> responseObserver) {
        try {
            var res = domainService.releaseInstallationEntitlement(
                    parseUuidOrNull(request.getOrderLineId()),
                    parseUuidOrNull(request.getBookingId()),
                    request.getReason());
            responseObserver.onNext(ReleaseInstallationEntitlementResponse.newBuilder()
                    .setReleased(res.updated())
                    .setReason(nonNull(res.reason()))
                    .setEntitlementStatus(nonNull(res.entitlementStatus()))
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onNext(ReleaseInstallationEntitlementResponse.newBuilder()
                    .setReleased(false)
                    .setReason(e.getMessage() != null ? e.getMessage() : "Release failed")
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void markInstallationLifecycle(
            MarkInstallationLifecycleRequest request,
            StreamObserver<MarkInstallationLifecycleResponse> responseObserver) {
        try {
            var res = domainService.markInstallationLifecycle(
                    parseUuidOrNull(request.getOrderLineId()),
                    parseUuidOrNull(request.getBookingId()),
                    request.getLifecycleStatus(),
                    request.getReason());
            responseObserver.onNext(MarkInstallationLifecycleResponse.newBuilder()
                    .setUpdated(res.updated())
                    .setReason(nonNull(res.reason()))
                    .setEntitlementStatus(nonNull(res.entitlementStatus()))
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onNext(MarkInstallationLifecycleResponse.newBuilder()
                    .setUpdated(false)
                    .setReason(e.getMessage() != null ? e.getMessage() : "Lifecycle update failed")
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void claimPartsOrderLine(
            ClaimPartsOrderLineRequest request,
            StreamObserver<ClaimPartsOrderLineResponse> responseObserver) {
        try {
            var res = domainService.claimPartsOrderLine(ClaimPartsCommand.builder()
                    .orderLineId(parseUuidOrNull(request.getOrderLineId()))
                    .customerProfileId(request.getCustomerProfileId())
                    .targetDeviceId(parseUuidOrNull(request.getTargetDeviceId()))
                    .quantity(request.getQuantity())
                    .bookingId(parseUuidOrNull(request.getBookingId()))
                    .claimOperationId(request.getClaimOperationId())
                    .expectedProductId(parseUuidOrNull(request.getExpectedProductId()))
                    .attemptToken(request.getAttemptToken())
                    .build());
            responseObserver.onNext(ClaimPartsOrderLineResponse.newBuilder()
                    .setClaimed(res.claimed())
                    .setReason(nonNull(res.reason()))
                    .setProductId(uuidStr(res.productId()))
                    .setProductName(nonNull(res.productName()))
                    .setProductSku(nonNull(res.productSku()))
                    .setRemainingQuantity(res.remainingQuantity())
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onNext(ClaimPartsOrderLineResponse.newBuilder()
                    .setClaimed(false)
                    .setReason(e.getMessage() != null ? e.getMessage() : "Claim parts failed")
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void releasePartsOrderLine(
            ReleasePartsOrderLineRequest request,
            StreamObserver<ReleasePartsOrderLineResponse> responseObserver) {
        try {
            var res = domainService.releasePartsOrderLine(ReleasePartsCommand.builder()
                    .orderLineId(parseUuidOrNull(request.getOrderLineId()))
                    .claimOperationId(request.getClaimOperationId())
                    .reason(request.getReason())
                    .expectedAttemptToken(request.getExpectedAttemptToken())
                    .build());
            responseObserver.onNext(ReleasePartsOrderLineResponse.newBuilder()
                    .setReleased(res.released())
                    .setReason(nonNull(res.reason()))
                    .setRemainingQuantity(res.remainingQuantity())
                    .setOutcome(res.outcome() != null ? res.outcome().name() : "")
                    .build());
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onNext(ReleasePartsOrderLineResponse.newBuilder()
                    .setReleased(false)
                    .setReason(e.getMessage() != null ? e.getMessage() : "Release parts failed")
                    .build());
            responseObserver.onCompleted();
        }
    }

    @Override
    public void verifyOrganizationProductOwnership(
            VerifyOrganizationProductOwnershipRequest request,
            StreamObserver<VerifyOrganizationProductOwnershipResponse> responseObserver) {
        UUID orgId = parseUuidOrNull(request.getOrganizationId());
        UUID productId = parseUuidOrNull(request.getProductId());
        boolean owned = domainService.isProductOwnedByOrganization(orgId, productId);
        responseObserver.onNext(VerifyOrganizationProductOwnershipResponse.newBuilder()
                .setOwned(owned)
                .build());
        responseObserver.onCompleted();
    }

    @Override
    public void listOrganizationProductIds(
            ListOrganizationProductIdsRequest request,
            StreamObserver<ListOrganizationProductIdsResponse> responseObserver) {
        UUID orgId = parseUuidOrNull(request.getOrganizationId());
        int page = request.getPage() > 0 ? request.getPage() : 1;
        var result = domainService.listProductIdsForOrganization(orgId, page, request.getLimit());
        ListOrganizationProductIdsResponse.Builder builder = ListOrganizationProductIdsResponse.newBuilder()
                .setTruncated(result.truncated());
        for (UUID id : result.productIds()) {
            builder.addProductIds(id.toString());
        }
        responseObserver.onNext(builder.build());
        responseObserver.onCompleted();
    }

    private static UUID parseUuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return UUID.fromString(raw.trim());
    }

    private static String uuidStr(UUID id) {
        return id != null ? id.toString() : "";
    }

    private static String nonNull(String value) {
        return value != null ? value : "";
    }
}
