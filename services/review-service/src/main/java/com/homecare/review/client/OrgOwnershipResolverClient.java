package com.homecare.review.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.homecare.commerce.v1.CommerceVerificationServiceGrpc;
import com.homecare.commerce.v1.ListOrganizationProductIdsRequest;
import com.homecare.commerce.v1.ListOrganizationProductIdsResponse;
import com.homecare.commerce.v1.VerifyOrganizationProductOwnershipRequest;
import com.homecare.commerce.v1.VerifyOrganizationProductOwnershipResponse;
import com.homecare.common.config.HomecareSecurityProperties;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;
import com.homecare.provider.v1.ProviderAllocationServiceGrpc;
import com.homecare.provider.v1.ResolveOrganizationProviderRequest;
import com.homecare.provider.v1.ResolveOrganizationProviderResponse;

import io.grpc.Metadata;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.AbstractStub;
import io.grpc.stub.MetadataUtils;
import net.devh.boot.grpc.client.inject.GrpcClient;

/**
 * Verifies organization ownership of Provider and Product targets via internal gRPC
 * authenticated with the HomeCare Workload Token (fail closed on downstream errors).
 */
@Component
public class OrgOwnershipResolverClient {

    private static final Logger log = LoggerFactory.getLogger(OrgOwnershipResolverClient.class);
    private static final Metadata.Key<String> WORKLOAD_TOKEN_KEY =
            WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY;
    private static final long DEADLINE_SECONDS = 3L;
    public static final int DEFAULT_PRODUCT_IDS_LIMIT = 200;

    @GrpcClient("providerService")
    private ProviderAllocationServiceGrpc.ProviderAllocationServiceBlockingStub providerStub;

    @GrpcClient("commerceService")
    private CommerceVerificationServiceGrpc.CommerceVerificationServiceBlockingStub commerceStub;

    private final String workloadToken;

    @Autowired
    public OrgOwnershipResolverClient(HomecareSecurityProperties securityProperties) {
        this.workloadToken = securityProperties.getInternal().getWorkloadToken();
    }

    OrgOwnershipResolverClient(
            ProviderAllocationServiceGrpc.ProviderAllocationServiceBlockingStub providerStub,
            CommerceVerificationServiceGrpc.CommerceVerificationServiceBlockingStub commerceStub,
            String workloadToken) {
        this.providerStub = providerStub;
        this.commerceStub = commerceStub;
        this.workloadToken = workloadToken;
    }

    public Optional<UUID> resolveOwnProviderId(UUID organizationId) {
        if (organizationId == null) {
            return Optional.empty();
        }
        try {
            ResolveOrganizationProviderResponse response = withInternalMetadata(providerStub)
                    .withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .resolveOrganizationProvider(ResolveOrganizationProviderRequest.newBuilder()
                            .setOrganizationId(organizationId.toString())
                            .build());
            if (!response.getFound() || response.getProviderId().isBlank()) {
                return Optional.empty();
            }
            return Optional.of(UUID.fromString(response.getProviderId()));
        } catch (StatusRuntimeException ex) {
            log.warn("Provider ownership gRPC check failed for org {}: {}", organizationId, ex.getStatus());
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                    "Unable to verify organization provider ownership.");
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid provider ID returned from provider-service for org {}: {}", organizationId, ex.getMessage());
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                    "Unable to verify organization provider ownership.");
        }
    }

    public boolean isProductOwnedByOrganization(UUID organizationId, UUID productId) {
        if (organizationId == null || productId == null) {
            return false;
        }
        try {
            VerifyOrganizationProductOwnershipResponse response = withInternalMetadata(commerceStub)
                    .withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
                    .verifyOrganizationProductOwnership(VerifyOrganizationProductOwnershipRequest.newBuilder()
                            .setOrganizationId(organizationId.toString())
                            .setProductId(productId.toString())
                            .build());
            return response.getOwned();
        } catch (StatusRuntimeException ex) {
            log.warn("Product ownership gRPC check failed for org {} / product {}: {}",
                    organizationId, productId, ex.getStatus());
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                    "Unable to verify organization product ownership.");
        }
    }

    public List<UUID> listOwnProductIds(UUID organizationId, int pageSize) {
        if (organizationId == null) {
            return List.of();
        }
        int boundedPageSize = Math.max(1, Math.min(pageSize > 0 ? pageSize : DEFAULT_PRODUCT_IDS_LIMIT, DEFAULT_PRODUCT_IDS_LIMIT));
        int maxPages = 25;
        List<UUID> ids = new ArrayList<>();
        try {
            int page = 1;
            boolean hasMore;
            do {
                ListOrganizationProductIdsResponse response = withInternalMetadata(commerceStub)
                        .withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS)
                        .listOrganizationProductIds(ListOrganizationProductIdsRequest.newBuilder()
                                .setOrganizationId(organizationId.toString())
                                .setLimit(boundedPageSize)
                                .setPage(page)
                                .build());
                for (String raw : response.getProductIdsList()) {
                    if (raw != null && !raw.isBlank()) {
                        ids.add(UUID.fromString(raw));
                    }
                }
                hasMore = response.getTruncated();
                page++;
            } while (hasMore && page <= maxPages);

            if (hasMore) {
                throw new DomainException(CommonErrorCode.VALIDATION_FAILED,
                        "Organization product catalog exceeds aggregate limit; please filter by a specific product.");
            }
            return ids;
        } catch (StatusRuntimeException ex) {
            log.warn("Organization product list gRPC call failed for org {}: {}", organizationId, ex.getStatus());
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                    "Unable to verify organization product ownership.");
        } catch (IllegalArgumentException ex) {
            log.warn("Invalid product ID returned from commerce-service for org {}: {}", organizationId, ex.getMessage());
            throw new DomainException(CommonErrorCode.INTERNAL_ERROR,
                    "Unable to verify organization product ownership.");
        }
    }

    private <T extends AbstractStub<T>> T withInternalMetadata(T stub) {
        Metadata metadata = new Metadata();
        metadata.put(WORKLOAD_TOKEN_KEY, workloadToken != null ? workloadToken : "");
        return stub.withInterceptors(MetadataUtils.newAttachHeadersInterceptor(metadata));
    }
}
