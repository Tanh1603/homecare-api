package com.homecare.provider.controller;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.security.RbacConstants;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@ActiveProfiles("test")
class AdminServiceCategoryControllerTest {

    @Autowired
    private WebApplicationContext context;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void publicActiveCategoriesAreReadableWithoutAuthAndAdminMutationsRequireAdminAuthority() throws Exception {
        mvc.perform(get("/api/v1/service-categories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(Matchers.greaterThanOrEqualTo(6)));

        mvc.perform(get("/api/v1/service-categories/PLUMBING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.code").value("PLUMBING"));

        // Unauthenticated -> 401
        mvc.perform(get("/api/v1/admin/service-categories"))
                .andExpect(status().isUnauthorized());

        // Customer -> 403
        mvc.perform(post("/api/v1/admin/service-categories")
                        .with(jwt().jwt(j -> j.subject("cust-1")
                                .claim("app_metadata", Map.of("roles", List.of("CUSTOMER"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_CUSTOMER)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"TEST_CAT\",\"name\":\"Test Category\"}"))
                .andExpect(status().isForbidden());

        // Admin creates, updates, deactivates, and reactivates category
        String uniqueCode = "SMART_LOCK_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String createBody = """
                {
                  "code": "%s",
                  "name": "Sửa khóa thông minh",
                  "description": "Khóa vân tay & thẻ từ",
                  "iconName": "lock",
                  "displayOrder": 10,
                  "active": true,
                  "requirements": [
                    {
                      "credentialTypeId": "22222222-2222-4222-8222-222222222202",
                      "targetScope": "ORGANIZATION",
                      "required": true,
                      "requiresExpiry": true
                    }
                  ],
                  "minWorkmanshipDays": 7,
                  "maxWorkmanshipDays": 60,
                  "defaultWorkmanshipDays": 30
                }
                """.formatted(uniqueCode);

        String responseBody = mvc.perform(post("/api/v1/admin/service-categories")
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.code").value(uniqueCode))
                .andExpect(jsonPath("$.data.active").value(true))
                .andReturn().getResponse().getContentAsString();

        String createdId = JsonMapper.builder().build()
                .readTree(responseBody).path("data").path("id").asString();

        mvc.perform(patch("/api/v1/admin/service-categories/{id}/status", createdId)
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));

        // Deactivated category disappears from public GET /{code}
        mvc.perform(get("/api/v1/service-categories/{code}", uniqueCode))
                .andExpect(status().isNotFound());

        // Reactivate restores original ID and code
        String reactivateBody = mvc.perform(patch("/api/v1/admin/service-categories/{id}/status", createdId)
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(createdId))
                .andExpect(jsonPath("$.data.active").value(true))
                .andReturn().getResponse().getContentAsString();

        var mapper = JsonMapper.builder().build();
        long currentVersion = mapper.readTree(reactivateBody).path("data").path("version").asLong();

        // Sequential update using matching technical version succeeds and advances version
        String updatedBody = mvc.perform(patch("/api/v1/admin/service-categories/{id}", createdId)
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Sửa khóa thông minh Pro\",\"version\":" + currentVersion + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value("Sửa khóa thông minh Pro"))
                .andExpect(jsonPath("$.data.policyVersion").value(1))
                .andReturn().getResponse().getContentAsString();
        long nextVersion = mapper.readTree(updatedBody).path("data").path("version").asLong();

        // Sequential stale update with earlier version returns 409 CONFLICT without overwriting
        mvc.perform(patch("/api/v1/admin/service-categories/{id}", createdId)
                        .with(jwt().jwt(j -> j.subject("admin-2")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Stale overwrite\",\"version\":" + currentVersion + "}"))
                .andExpect(status().isConflict());

        // Stale status toggle returns 409 CONFLICT, while matching version succeeds
        mvc.perform(patch("/api/v1/admin/service-categories/{id}/status", createdId)
                        .with(jwt().jwt(j -> j.subject("admin-2")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false,\"version\":" + currentVersion + "}"))
                .andExpect(status().isConflict());

        mvc.perform(patch("/api/v1/admin/service-categories/{id}/status", createdId)
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"active\":false,\"version\":" + nextVersion + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.active").value(false));
    }
}
