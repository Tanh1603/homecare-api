package com.homecare.media.controller;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.security.RbacConstants;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@SpringBootTest
@ActiveProfiles("test")
class MediaUploadControllerWebTest {

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ObjectMapper objectMapper;

    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @Test
    void fullLocalUploadLifecycleAndAuthorizationBoundariesWork() throws Exception {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        byte[] png = out.toByteArray();

        // 1. Unauthenticated init rejected
        mvc.perform(post("/api/v1/media/uploads/init")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"purpose\":\"BOOKING_WORK_EVIDENCE\",\"fileName\":\"a.png\",\"contentType\":\"image/png\"}"))
                .andExpect(status().isUnauthorized());

        // 2. Owner initializes PRIVATE upload
        MvcResult initResult = mvc.perform(post("/api/v1/media/uploads/init")
                        .with(jwt().jwt(j -> j.subject("user-a")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "purpose": "BOOKING_WORK_EVIDENCE",
                                  "fileName": "evidence.png",
                                  "contentType": "image/png",
                                  "expectedSizeBytes": %d
                                }
                                """.formatted(png.length)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.mediaId").isNotEmpty())
                .andExpect(jsonPath("$.data.localFallback").value(true))
                .andReturn();

        JsonNode data = objectMapper.readTree(initResult.getResponse().getContentAsString()).get("data");
        String mediaId = data.get("mediaId").asString();
        String uploadUrl = data.get("uploadUrl").asString();

        // 3. PUT bytes to local fallback URL, then confirm
        mvc.perform(put(uploadUrl).with(jwt().jwt(j -> j.subject("user-a"))).content(png))
                .andExpect(status().isOk());

        mvc.perform(post("/api/v1/media/uploads/{mediaId}/confirm", mediaId)
                        .with(jwt().jwt(j -> j.subject("user-a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("VERIFIED"))
                .andExpect(jsonPath("$.data.visibility").value("PRIVATE"));

        // 4. Private read rules: uploader=200, stranger=403, admin=200
        MvcResult readUrlResult = mvc.perform(get("/api/v1/media/{mediaId}/read-url", mediaId)
                        .with(jwt().jwt(j -> j.subject("user-a"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.readUrl").isNotEmpty())
                .andReturn();
        String localReadUrl = objectMapper.readTree(readUrlResult.getResponse().getContentAsString())
                .get("data").get("readUrl").asString();

        mvc.perform(get(localReadUrl).with(jwt().jwt(j -> j.subject("user-a"))))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .contentType(MediaType.IMAGE_PNG))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(png));

        mvc.perform(get(localReadUrl).with(jwt().jwt(j -> j.subject("user-other"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/media/{mediaId}/read-url", mediaId)
                        .with(jwt().jwt(j -> j.subject("user-other"))))
                .andExpect(status().isForbidden());

        mvc.perform(get("/api/v1/media/{mediaId}/read-url", mediaId)
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                        .claim("roles", java.util.List.of(RbacConstants.ROLE_ADMIN))
                                        .claim("permissions", java.util.List.of(RbacConstants.PERM_ADMIN_ALL)))
                                .authorities(new SimpleGrantedAuthority(RbacConstants.PERM_ADMIN_ALL))))
                .andExpect(status().isOk());

        mvc.perform(get(localReadUrl)
                        .with(jwt().jwt(j -> j.subject("admin-1")
                                        .claim("roles", java.util.List.of(RbacConstants.ROLE_ADMIN))
                                        .claim("permissions", java.util.List.of(RbacConstants.PERM_ADMIN_ALL)))
                                .authorities(new SimpleGrantedAuthority(RbacConstants.PERM_ADMIN_ALL))))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content().bytes(png));

        // 5. Non-admin blocked from admin reconcile; admin allowed
        mvc.perform(post("/api/v1/admin/media/reconcile-orphans?dryRun=true")
                        .with(jwt().jwt(j -> j.subject("user-a"))))
                .andExpect(status().isForbidden());

        mvc.perform(post("/api/v1/admin/media/reconcile-orphans?dryRun=true")
                        .with(jwt().jwt(j -> j.subject("admin-1"))
                                .authorities(new SimpleGrantedAuthority(RbacConstants.PERM_ADMIN_ALL))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dryRun").value(true));

        // 6. Owner cancels unattached upload -> 204
        mvc.perform(delete("/api/v1/media/uploads/{mediaId}", mediaId)
                        .with(jwt().jwt(j -> j.subject("user-a"))))
                .andExpect(status().isNoContent());
    }
}
