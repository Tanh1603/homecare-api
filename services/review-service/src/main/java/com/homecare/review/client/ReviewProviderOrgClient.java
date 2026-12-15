package com.homecare.review.client;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.OrganizationMembershipVerifier;
import com.homecare.common.security.VerifiedMembership;
import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;
import com.homecare.provider.v1.ProviderAllocationServiceGrpc;
import com.homecare.provider.v1.VerifyOrganizationMembershipRequest;

import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.MetadataUtils;
import net.devh.boot.grpc.client.inject.GrpcClient;

@Component
public class ReviewProviderOrgClient implements OrganizationMembershipVerifier {

    @GrpcClient("providerService")
    private ProviderAllocationServiceGrpc.ProviderAllocationServiceBlockingStub stub;
    private String workloadToken;

    public ReviewProviderOrgClient() {
    }

    @Autowired
    public ReviewProviderOrgClient(HomecareSecurityProperties securityProperties) {
        this.workloadToken = securityProperties.getInternal().getWorkloadToken();
    }

    @Override
    public VerifiedMembership verify(UUID organizationId, String userId) {
        if (organizationId == null || userId == null || userId.isBlank()) {
            return VerifiedMembership.of(organizationId, userId, null, false);
        }
        Metadata metadata = new Metadata();
        metadata.put(WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY, workloadToken);
        try {
            var result = stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata))
                    .withDeadlineAfter(3, TimeUnit.SECONDS)
                    .verifyOrganizationMembership(VerifyOrganizationMembershipRequest.newBuilder()
                            .setOrganizationId(organizationId.toString())
                            .setUserId(userId)
                            .build());
            return VerifiedMembership.of(organizationId, userId, result.getRole(), result.getValid());
        } catch (StatusRuntimeException ex) {
            throw new DomainException(CommonErrorCode.MEMBERSHIP_UNAVAILABLE);
        }
    }
}
