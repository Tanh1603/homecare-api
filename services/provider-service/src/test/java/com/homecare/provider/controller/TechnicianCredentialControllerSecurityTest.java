package com.homecare.provider.controller;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@ActiveProfiles("test")
class TechnicianCredentialControllerSecurityTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private TechnicianRepository technicianRepository;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void rejectsUnauthenticatedAndAllowsAuthenticatedTechnicianPersonalJwt() throws Exception {
        mvc.perform(get("/api/v1/technicians/me/credentials"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/v1/technicians/me/eligibility"))
                .andExpect(status().isUnauthorized());

        UUID providerId = UUID.randomUUID();
        UUID techId = UUID.randomUUID();
        String techSub = "tech-sec-" + techId;
        Instant now = Instant.now();

        providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(providerId)
                .organizationId(providerId)
                .ownerProfileId("owner-" + providerId)
                .name("Security Test Org")
                .phone("0901234567")
                .city("Hồ Chí Minh")
                .status(EntityStatus.ACTIVE.name())
                .ratingAvg(5.0)
                .reviewCount(0)
                .createdAt(now)
                .build());

        technicianRepository.saveAndFlush(Technician.builder()
                .id(techId)
                .profileId(techSub)
                .providerId(providerId)
                .fullName("KTV Bảo Mật")
                .specialties("PLUMBING")
                .experienceYears(2)
                .ratingAvg(5.0)
                .activeAllocations(0)
                .status(EntityStatus.ACTIVE.name())
                .isOnline(true)
                .createdAt(now)
                .build());

        try {
            // Personal-only routes reject X-Organization-Id header with 403
            mvc.perform(get("/api/v1/technicians/me/credentials")
                            .header(RbacConstants.HEADER_ORGANIZATION_ID, UUID.randomUUID().toString())
                            .with(jwt().jwt(j -> j.subject(techSub)
                                            .claim("user_roles", List.of(RbacConstants.ROLE_TECHNICIAN)))
                                    .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_TECHNICIAN))))
                    .andExpect(status().isForbidden());

            // Valid personal JWT without X-Organization-Id returns 200 OK
            mvc.perform(get("/api/v1/technicians/me/credentials")
                            .with(jwt().jwt(j -> j.subject(techSub)
                                            .claim("user_roles", List.of(RbacConstants.ROLE_TECHNICIAN)))
                                    .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_TECHNICIAN))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data").isArray());

            mvc.perform(get("/api/v1/technicians/me/eligibility")
                            .with(jwt().jwt(j -> j.subject(techSub)
                                            .claim("user_roles", List.of(RbacConstants.ROLE_TECHNICIAN)))
                                    .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_TECHNICIAN))))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data").isArray());
        } finally {
            technicianRepository.deleteById(techId);
            providerRepository.deleteById(providerId);
        }
    }
}
