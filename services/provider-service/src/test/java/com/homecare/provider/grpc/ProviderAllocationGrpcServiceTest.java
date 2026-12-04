package com.homecare.provider.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.homecare.grpc.interceptor.WorkloadAuthClientInterceptor;
import com.homecare.grpc.interceptor.WorkloadAuthServerInterceptor;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.service.CredentialService;
import com.homecare.provider.service.CredentialService.CredentialDocumentInput;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationMemberEntity;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.service.ProviderDataInitializer;
import com.homecare.provider.v1.AllocateTechnicianRequest;
import com.homecare.provider.v1.AllocateTechnicianResponse;
import com.homecare.provider.v1.ListProviderNotificationRecipientsRequest;
import com.homecare.provider.v1.ListProviderNotificationRecipientsResponse;
import com.homecare.provider.v1.VerifyOfferingRequest;
import com.homecare.provider.v1.VerifyOfferingResponse;
import com.homecare.provider.v1.VerifyOrganizationMembershipRequest;
import com.homecare.provider.v1.VerifyOrganizationMembershipResponse;

import io.grpc.stub.StreamObserver;

@SpringBootTest
@ActiveProfiles("test")
class ProviderAllocationGrpcServiceTest {

    @Autowired
    private ProviderAllocationGrpcService grpcService;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private com.homecare.provider.service.ProviderDomainService providerDomainService;

    @Autowired
    private com.homecare.provider.repository.CredentialTypeRepository credentialTypeRepository;

    @Autowired
    private WorkloadAuthServerInterceptor workloadAuthServerInterceptor;

    @Autowired
    private OrganizationMemberRepository organizationMemberRepository;

    @Test
    void rejectsMissingOrInvalidWorkloadTokenAndAcceptsValidToken() {
        assertThatThrownBy(() -> workloadAuthServerInterceptor.verifyMetadata(new Metadata()))
                .isInstanceOf(StatusRuntimeException.class)
                .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                .isEqualTo(Status.Code.UNAUTHENTICATED);

        Metadata invalid = new Metadata();
        invalid.put(WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY, "wrong-token");
        assertThatThrownBy(() -> workloadAuthServerInterceptor.verifyMetadata(invalid))
                .isInstanceOf(StatusRuntimeException.class)
                .extracting(e -> ((StatusRuntimeException) e).getStatus().getCode())
                .isEqualTo(Status.Code.UNAUTHENTICATED);

        Metadata valid = new Metadata();
        valid.put(WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY, "test-internal-token");
        workloadAuthServerInterceptor.verifyMetadata(valid);
        assertThat(valid.get(WorkloadAuthClientInterceptor.WORKLOAD_TOKEN_KEY)).isEqualTo("test-internal-token");
    }

    @Test
    void verifyOfferingAndAllocateTechnicianRespondWithCompleteFields() {
        final VerifyOfferingResponse[] verifyHolder = new VerifyOfferingResponse[1];
        grpcService.verifyOffering(
                VerifyOfferingRequest.newBuilder()
                        .setServiceId(ProviderDataInitializer.SERVICE_AC_CLEAN_ID.toString())
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(VerifyOfferingResponse value) {
                        verifyHolder[0] = value;
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });

        assertThat(verifyHolder[0]).isNotNull();
        assertThat(verifyHolder[0].getActive()).isTrue();
        assertThat(verifyHolder[0].getCategory()).isEqualTo("AC_CLEANING_MAINTENANCE");
        assertThat(verifyHolder[0].getHasCategoryBounds()).isTrue();
        assertThat(verifyHolder[0].getMinWorkmanshipDays()).isEqualTo(0);
        assertThat(verifyHolder[0].getMaxWorkmanshipDays()).isEqualTo(30);
        assertThat(verifyHolder[0].getDefaultWorkmanshipDays()).isEqualTo(14);
        assertThat(verifyHolder[0].getBasePrice()).isEqualTo(250_000L);
        assertThat(verifyHolder[0].getInspectionFee()).isEqualTo(0L);

        final com.homecare.provider.v1.GetServiceCategoryResponse[] catHolder =
                new com.homecare.provider.v1.GetServiceCategoryResponse[1];
        grpcService.getServiceCategory(
                com.homecare.provider.v1.GetServiceCategoryRequest.newBuilder()
                        .setCode("AC_REPAIR_INSTALL")
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(com.homecare.provider.v1.GetServiceCategoryResponse value) {
                        catHolder[0] = value;
                    }

                    @Override
                    public void onError(Throwable t) {}

                    @Override
                    public void onCompleted() {}
                });
        assertThat(catHolder[0]).isNotNull();
        assertThat(catHolder[0].getFound()).isTrue();
        assertThat(catHolder[0].getActive()).isTrue();
        assertThat(catHolder[0].getRequiresQualification()).isTrue();
        assertThat(catHolder[0].getMinWorkmanshipDays()).isEqualTo(7);
        assertThat(catHolder[0].getMaxWorkmanshipDays()).isEqualTo(90);

        UUID bookingId = UUID.randomUUID();
        Instant start = Instant.now().plus(5, ChronoUnit.HOURS);
        Instant end = start.plus(60, ChronoUnit.MINUTES);
        final AllocateTechnicianResponse[] allocHolder = new AllocateTechnicianResponse[1];

        grpcService.allocateTechnician(
                AllocateTechnicianRequest.newBuilder()
                        .setIntentId("grpc-intent-" + bookingId)
                        .setBookingId(bookingId.toString())
                        .setServiceId(ProviderDataInitializer.SERVICE_AC_CLEAN_ID.toString())
                        .setDeviceType("AC")
                        .setPreferredStartIso(start.toString())
                        .setPreferredEndIso(end.toString())
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(AllocateTechnicianResponse value) {
                        allocHolder[0] = value;
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });

        assertThat(allocHolder[0]).isNotNull();
        assertThat(allocHolder[0].getAllocated()).isTrue();
        assertThat(allocHolder[0].getTechnicianId()).isEqualTo(ProviderDataInitializer.DEMO_TECH_ID.toString());
        assertThat(allocHolder[0].getTechnicianProfileId()).isEqualTo("demo-technician");

        VerifyOrganizationMembershipResponse okOrgMember = invokeMembership(
                ProviderDataInitializer.PROVIDER_1_ID.toString(), "a0000000-0000-0000-0000-000000000002");
        assertThat(okOrgMember.getValid()).isTrue();

        VerifyOrganizationMembershipResponse okTech = invokeMembership(
                ProviderDataInitializer.PROVIDER_1_ID.toString(), "demo-technician");
        assertThat(okTech.getValid()).isTrue();

        VerifyOrganizationMembershipResponse denied = invokeMembership(
                ProviderDataInitializer.PROVIDER_1_ID.toString(), "stranger-user");
        assertThat(denied.getValid()).isFalse();
    }

    private VerifyOrganizationMembershipResponse invokeMembership(String orgId, String userId) {
        final VerifyOrganizationMembershipResponse[] holder = new VerifyOrganizationMembershipResponse[1];
        grpcService.verifyOrganizationMembership(
                VerifyOrganizationMembershipRequest.newBuilder()
                        .setOrganizationId(orgId)
                        .setUserId(userId)
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(VerifyOrganizationMembershipResponse value) {
                        holder[0] = value;
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });
        return holder[0];
    }

    @Test
    void listProviderNotificationRecipientsReturnsOnlyActiveNonTechnicianStaff() {
        Instant now = Instant.now();
        String staffUser = "staff-" + UUID.randomUUID();
        String techUser = "tech-" + UUID.randomUUID();
        String inactiveUser = "inactive-" + UUID.randomUUID();
        organizationMemberRepository.saveAll(java.util.List.of(
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(ProviderDataInitializer.PROVIDER_2_ID)
                        .userId(staffUser)
                        .role(OrgRole.ORG_STAFF)
                        .status("ACTIVE")
                        .joinedAt(now)
                        .createdAt(now)
                        .build(),
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(ProviderDataInitializer.PROVIDER_2_ID)
                        .userId(techUser)
                        .role(OrgRole.ORG_TECHNICIAN)
                        .status("ACTIVE")
                        .joinedAt(now)
                        .createdAt(now)
                        .build(),
                OrganizationMemberEntity.builder()
                        .id(UUID.randomUUID())
                        .organizationId(ProviderDataInitializer.PROVIDER_2_ID)
                        .userId(inactiveUser)
                        .role(OrgRole.ORG_ADMIN)
                        .status("INACTIVE")
                        .joinedAt(now)
                        .createdAt(now)
                        .build()));

        final ListProviderNotificationRecipientsResponse[] holder = new ListProviderNotificationRecipientsResponse[1];
        grpcService.listProviderNotificationRecipients(
                ListProviderNotificationRecipientsRequest.newBuilder()
                        .setProviderId(ProviderDataInitializer.PROVIDER_2_ID.toString())
                        .build(),
                new StreamObserver<>() {
                    @Override
                    public void onNext(ListProviderNotificationRecipientsResponse value) {
                        holder[0] = value;
                    }

                    @Override
                    public void onError(Throwable t) {
                    }

                    @Override
                    public void onCompleted() {
                    }
                });

        assertThat(holder[0]).isNotNull();
        assertThat(holder[0].getProfileIdsList())
                .contains("a0000000-0000-0000-0000-000000000002", staffUser)
                .doesNotContain(techUser, inactiveUser);
    }

    @Test
    void verifyOfferingRejectsAndDiscoveryHidesWhenCredentialExpiresAtRuntime() {
        var refrigType = credentialTypeRepository.findByCodeIgnoreCase("REFRIGERATION_LICENSE").orElseThrow();
        var cred = credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID, refrigType.getId())
                .orElseThrow();
        Instant originalExpiry = cred.getExpiresAt();
        try {
            // Confirm active & eligible before expiry
            assertThat(providerDomainService.listEligibleOfferings("AC_REPAIR_INSTALL", null, null))
                    .anyMatch(o -> o.id().equals(ProviderDataInitializer.SERVICE_AC_REPAIR_ID));

            // Simulate runtime expiration without any cron job mutating status
            cred.setExpiresAt(Instant.now().minus(1, ChronoUnit.HOURS));
            credentialRepository.saveAndFlush(cred);

            assertThat(providerDomainService.listEligibleOfferings("AC_REPAIR_INSTALL", null, null))
                    .noneMatch(o -> o.id().equals(ProviderDataInitializer.SERVICE_AC_REPAIR_ID));
            assertThat(providerDomainService.offeringsPage("AC_REPAIR_INSTALL", null, null, false, 1, 20).items())
                    .noneMatch(o -> o.id().equals(ProviderDataInitializer.SERVICE_AC_REPAIR_ID));

            final VerifyOfferingResponse[] expiredHolder = new VerifyOfferingResponse[1];
            grpcService.verifyOffering(
                    VerifyOfferingRequest.newBuilder()
                            .setServiceId(ProviderDataInitializer.SERVICE_AC_REPAIR_ID.toString())
                            .build(),
                    new StreamObserver<>() {
                        @Override
                        public void onNext(VerifyOfferingResponse value) {
                            expiredHolder[0] = value;
                        }

                        @Override
                        public void onError(Throwable t) {}

                        @Override
                        public void onCompleted() {}
                    });
            assertThat(expiredHolder[0]).isNotNull();
            assertThat(expiredHolder[0].getQualificationVerified()).isFalse();
            assertThat(expiredHolder[0].getActive()).isFalse();
        } finally {
            cred.setExpiresAt(originalExpiry);
            credentialRepository.saveAndFlush(cred);
        }
    }
}
