package com.homecare.provider.organization.controller;

import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.PageResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.config.ProviderAuthProperties;
import com.homecare.provider.organization.dto.OrganizationDtos.AdminUserResponse;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.organization.repository.UserEnforcementAuditRepository;
import com.homecare.provider.organization.service.OrganizationDomainService;
import com.homecare.provider.organization.service.SupabaseRoleClient;
import com.homecare.provider.organization.service.UserEnforcementService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.ObjectMapper;

@RestController
@RequestMapping("/api/v1/admin/users")
@PreAuthorize(RbacConstants.EXPR_ORG_REVIEW)
@Validated
public class AdminUserController {

    private final SupabaseRoleClient supabaseRoleClient;
    private final ServletApiResponseFactory responseFactory;
    private final UserEnforcementService enforcementService;

    @Autowired
    public AdminUserController(
            SupabaseRoleClient supabaseRoleClient,
            ServletApiResponseFactory responseFactory,
            UserEnforcementService enforcementService) {
        this.supabaseRoleClient = supabaseRoleClient;
        this.responseFactory = responseFactory;
        this.enforcementService = enforcementService;
    }

    public AdminUserController(
            SupabaseRoleClient supabaseRoleClient,
            ServletApiResponseFactory responseFactory,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ProviderAuthProperties authProperties,
            ObjectProvider<UserEnforcementAuditRepository> auditRepositoryProvider,
            ObjectProvider<OrganizationDomainService> organizationServiceProvider,
            ObjectProvider<ProviderOutboxEventRepository> outboxRepositoryProvider,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        this(supabaseRoleClient, responseFactory, new UserEnforcementService(
                supabaseRoleClient, redisTemplateProvider, authProperties,
                auditRepositoryProvider, organizationServiceProvider,
                outboxRepositoryProvider, objectMapperProvider));
    }

    public AdminUserController(
            SupabaseRoleClient supabaseRoleClient,
            ServletApiResponseFactory responseFactory,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider,
            ProviderAuthProperties authProperties) {
        this(supabaseRoleClient, responseFactory, redisTemplateProvider, authProperties, null, null, null, null);
    }

    public AdminUserController(
            SupabaseRoleClient supabaseRoleClient,
            ServletApiResponseFactory responseFactory,
            ObjectProvider<StringRedisTemplate> redisTemplateProvider) {
        this(supabaseRoleClient, responseFactory, redisTemplateProvider, new ProviderAuthProperties(), null, null, null, null);
    }

    public record StatusRequest(
            @NotNull @Pattern(regexp = "ACTIVE|SUSPENDED") String status,
            String reason) {
        public StatusRequest(String status) {
            this(status, null);
        }
    }

    public record UserStatusResponse(UUID id, String status) {}

    @PatchMapping("/{userId}/status")
    @PreAuthorize("hasRole('ADMIN') or hasAuthority('admin:all')")
    public ResponseEntity<ApiResponse<UserStatusResponse>> updateStatus(@PathVariable UUID userId,
            @Valid @RequestBody StatusRequest input,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest request) {
        enforcementService.updateUserStatus(userId, jwt.getSubject(), input.status(), input.reason());
        return ResponseEntity.ok(responseFactory.ok(ApiMessages.UPDATED, new UserStatusResponse(userId, input.status()), request));
    }

    @GetMapping
    public ResponseEntity<ApiResponse<PageResponse<AdminUserResponse>>> listUsers(
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String role,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String sortBy,
            @RequestParam(required = false) String sortDir,
            @RequestParam(defaultValue = "false") boolean excludeSelf,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        PageResponse.validate(page, size);
        String effectiveSearch = (q != null && !q.isBlank()) ? q : search;
        String excludeUserId = (excludeSelf && jwt != null) ? jwt.getSubject() : null;
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                supabaseRoleClient.listUsers(page, size, effectiveSearch, role, status, sortBy, sortDir, excludeUserId),
                httpRequest));
    }
}
