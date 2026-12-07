package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.provider.dto.ProviderDtos.ProviderInput;
import com.homecare.provider.dto.ProviderDtos.ProviderManageProfileResponse;
import com.homecare.provider.dto.ProviderDtos.ProviderResponse;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.dto.OrganizationDtos.RegisterOrganizationRequest;
import com.homecare.provider.organization.dto.OrganizationDtos.UpdateOrganizationRequest;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@ActiveProfiles("test")
class ProviderPublicProfileTest {

    @Autowired
    private ProviderDomainService providerDomainService;

    @Autowired
    private OrganizationDomainService organizationDomainService;

    @Autowired
    private WebApplicationContext context;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

    @MockitoBean
    private SupabaseRoleClient supabaseRoleClient;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void publicProfileIsolatesPrivatePhonePreservesLegalSyncAndManagesMedia() throws Exception {
        when(mediaAdapter.reserveMediaIdsWithMetadata(anyString(), any(), any(), anyString(), any(), anyList(), anyList(), any()))
                .thenAnswer(inv -> {
                    MediaPurpose purpose = inv.getArgument(2);
                    List<UUID> ids = inv.getArgument(5);
                    UUID orgId = inv.getArgument(1);
                    String entityType = inv.getArgument(3);
                    String entityId = inv.getArgument(4).toString();
                    return ids.stream().map(mid -> new AuthoritativeMediaItem(
                            mid,
                            "public-catalog",
                            "public/" + entityType.toLowerCase() + "/" + mid + ".jpg",
                            "image.jpg",
                            "image/jpeg",
                            1024L,
                            "/api/v1/media/" + mid + "/public",
                            purpose.name(),
                            "RESERVED",
                            ProviderMediaAdapter.SERVICE_NAME,
                            entityType,
                            entityId,
                            inv.getArgument(0),
                            orgId)).toList();
                });

        String ownerId = "owner-pub-" + UUID.randomUUID();
        var org = organizationDomainService.registerOrganization(ownerId, new RegisterOrganizationRequest(
                "Công ty Điện Lạnh Minh Tâm",
                OrganizationType.SERVICE,
                LegalEntityType.COMPANY,
                "0312345678",
                "0909111222",
                "TP. Hồ Chí Minh",
                "12 Nguyễn Huệ",
                "Mô tả pháp lý nội bộ",
                "evidence/doc.pdf"));
        organizationDomainService.approveOrganization(org.id(), "admin-reviewer");

        // Before public profile configuration: private legal phone MUST NEVER leak in public DTO
        ProviderResponse publicBefore = providerDomainService.getProvider(org.id());
        assertThat(publicBefore.phone()).isNull();
        assertThat(publicBefore.publicPhone()).isNull();
        assertThat(publicBefore.identityVerified()).isTrue();

        ActorContext orgOwner = new ActorContext(
                ownerId, AccessMode.ORGANIZATION, org.id(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));

        UUID logoId1 = UUID.randomUUID();
        UUID coverId1 = UUID.randomUUID();
        ProviderResponse updated = providerDomainService.updateProvider(org.id(), ProviderInput.builder()
                .name("Attempted Spoof Name")
                .city("Spoof City")
                .phone("0999888777")
                .logoMediaId(logoId1)
                .clearLogo(false)
                .coverMediaId(coverId1)
                .clearCover(false)
                .shortIntro("Chuyên bảo dưỡng điều hòa dân dụng tại TP.HCM")
                .detailedDescription("Đội ngũ kỹ thuật viên có chứng chỉ an toàn điện và bảo hành 30 ngày.")
                .publicPhone("02838221100")
                .publicEmail("support@minhtam.vn")
                .build(), orgOwner, null);

        // Legal identity remains governed by OrganizationEntity
        assertThat(updated.name()).isEqualTo("Công ty Điện Lạnh Minh Tâm");
        assertThat(updated.city()).isEqualTo("TP. Hồ Chí Minh");
        assertThat(updated.phone()).isNull();
        assertThat(updated.publicPhone()).isEqualTo("02838221100");
        assertThat(updated.publicEmail()).isEqualTo("support@minhtam.vn");
        assertThat(updated.logoUrl()).isEqualTo("/api/v1/media/" + logoId1 + "/public");
        assertThat(updated.coverUrl()).isEqualTo("/api/v1/media/" + coverId1 + "/public");
        assertThat(updated.shortIntro()).isEqualTo("Chuyên bảo dưỡng điều hòa dân dụng tại TP.HCM");

        // One-way legal sync updates name/city without overwriting marketplace-owned fields
        organizationDomainService.updateCurrentOrganization(org.id(), null, new UpdateOrganizationRequest(
                "Công ty Điện Lạnh Minh Tâm Pro",
                "0909333444",
                "Hà Nội",
                "10 Trần Hưng Đạo",
                "Cập nhật pháp lý mới"));
        ProviderManageProfileResponse manage = providerDomainService.getCurrentProviderManageProfile(orgOwner);
        assertThat(manage.name()).isEqualTo("Công ty Điện Lạnh Minh Tâm Pro");
        assertThat(manage.city()).isEqualTo("Hà Nội");
        assertThat(manage.logoMediaId()).isEqualTo(logoId1);
        assertThat(manage.coverMediaId()).isEqualTo(coverId1);
        assertThat(manage.publicPhone()).isEqualTo("02838221100");
        assertThat(manage.shortIntro()).isEqualTo("Chuyên bảo dưỡng điều hòa dân dụng tại TP.HCM");
        assertThat(manage.completenessPercent()).isEqualTo(100);
        assertThat(manage.missingProfileFields()).isEmpty();

        // Replacing logo & clearing cover detaches old media assets
        UUID logoId2 = UUID.randomUUID();
        ProviderResponse replaced = providerDomainService.updateProvider(org.id(), ProviderInput.builder()
                .logoMediaId(logoId2)
                .clearLogo(false)
                .clearCover(true)
                .publicPhone("")
                .build(), orgOwner, null);
        assertThat(replaced.logoUrl()).isEqualTo("/api/v1/media/" + logoId2 + "/public");
        assertThat(replaced.coverUrl()).isNull();
        assertThat(replaced.publicPhone()).isNull();
        verify(mediaAdapter).reserveMediaIdsWithMetadata(
                eq(ownerId), eq(org.id()), eq(MediaPurpose.PUBLIC_AVATAR),
                eq("PROVIDER_LOGO"), eq(org.id()), eq(List.of(logoId2)), eq(List.of(logoId1)), any(Instant.class));
        verify(mediaAdapter).enqueueDetached(eq("PROVIDER_COVER"), eq(org.id()), eq(List.of(coverId1)), any(Instant.class));

        // Cross-org mutation & unauthenticated manage-profile GET are rejected
        ActorContext otherOrg = new ActorContext(
                "intruder-1", AccessMode.ORGANIZATION, UUID.randomUUID(),
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(),
                Set.of(RbacConstants.ORG_ROLE_OWNER), Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        assertThatThrownBy(() -> providerDomainService.getProviderManageProfile(org.id(), otherOrg))
                .isInstanceOf(DomainException.class)
                .satisfies(ex -> assertThat(((DomainException) ex).errorCode())
                        .isEqualTo(CommonErrorCode.RESOURCE_FORBIDDEN.name()));

        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        mvc.perform(get("/api/v1/providers/current/public-profile"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/providers/{id}", org.id()))
                .andExpect(status().isOk());
    }
}
