package com.homecare.provider.controller;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.ActorContextResolver;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.EtagSupport;
import com.homecare.common.web.PageResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.CreateScheduleWindowRequest;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckRequest;
import com.homecare.provider.dto.ProviderDtos.DeviceCompatibilityCheckResponse;
import com.homecare.provider.dto.ProviderDtos.ProviderResponse;
import com.homecare.provider.dto.ProviderDtos.ScheduleWindowResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceAvailabilityResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.dto.ProviderDtos.TechnicianResponse;
import com.homecare.provider.dto.ProviderDtos.UpdateScheduleWindowRequest;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.security.ProviderAccessPolicy;
import com.homecare.provider.service.ProviderAvailabilityService;
import com.homecare.provider.service.ProviderDomainService;
import com.homecare.provider.service.ServiceCatalogSearchService;
import com.homecare.provider.service.ServiceCatalogSearchService.CatalogSearchCriteria;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
@Validated
@RequiredArgsConstructor
public class ProviderPublicAndTechController {

    private final ProviderDomainService service;
    private final ProviderAvailabilityService availabilityService;
    private final ServiceCatalogSearchService catalogSearchService;
    private final ProviderAccessPolicy accessPolicy;
    private final ServletApiResponseFactory responseFactory;

    @GetMapping("/services")
    public ResponseEntity<ApiResponse<PageResponse<ServiceOfferingResponse>>> listServices(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) UUID providerId,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) ServicePriceType priceType,
            @RequestParam(required = false) Long minPrice,
            @RequestParam(required = false) Long maxPrice,
            @RequestParam(required = false) String provinceCode,
            @RequestParam(required = false) String wardCode,
            @RequestParam(required = false) Double minRating,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "false") boolean includeInactive,
            @RequestParam(required = false) Map<String, String> allQueryParams,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        if (includeInactive) {
            UUID effectiveProviderId = resolveAuthorizedInactiveScope(
                    jwt, rawOrgId, providerId, RbacConstants.PERM_SERVICE_MANAGE);
            return ResponseEntity.ok(responseFactory.ok(
                    ApiMessages.RETRIEVED,
                    service.offeringsPage(category, effectiveProviderId, q, true, page, size),
                    httpRequest));
        }
        Map<String, String> attrFilters = new LinkedHashMap<>();
        if (allQueryParams != null) {
            allQueryParams.forEach((key, value) -> {
                if (key != null && key.startsWith("attr.") && value != null && !value.isBlank()) {
                    attrFilters.put(key.substring("attr.".length()), value);
                }
            });
        }
        var criteria = new CatalogSearchCriteria(
                q, category, providerId, priceType, minPrice, maxPrice,
                provinceCode, wardCode, minRating, attrFilters, sort, page, size);
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                catalogSearchService.searchPublicCatalog(criteria),
                httpRequest));
    }

    @GetMapping("/services/eligible")
    public ResponseEntity<ApiResponse<List<ServiceOfferingResponse>>> listEligibleServices(
            @RequestParam(required = false) String category,
            @RequestParam(required = false) String provinceCode,
            @RequestParam(required = false) String wardCode,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.listEligibleOfferings(category, provinceCode, wardCode),
                httpRequest));
    }

    @GetMapping("/services/affiliated")
    public ResponseEntity<ApiResponse<List<ServiceOfferingResponse>>> listAffiliatedServices(
            @RequestParam UUID merchantOrgId,
            @RequestParam(required = false) String category,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.listAffiliatedInstallationOfferings(merchantOrgId, category),
                httpRequest));
    }

    @GetMapping("/services/{serviceId}/coverage")
    public ResponseEntity<ApiResponse<List<CoverageAreaItem>>> getServiceCoverage(
            @PathVariable UUID serviceId,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.getOfferingCoverage(serviceId),
                httpRequest));
    }

    @GetMapping("/services/{serviceId}/availability")
    public ResponseEntity<ApiResponse<ServiceAvailabilityResponse>> getServiceAvailability(
            @PathVariable UUID serviceId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime startsAt,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime endsAt,
            @RequestParam(required = false) String provinceCode,
            @RequestParam(required = false) String wardCode,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                availabilityService.getServiceAvailability(
                        serviceId, date, startsAt, endsAt, provinceCode, wardCode),
                httpRequest));
    }

    @GetMapping("/services/{serviceId}")
    public ResponseEntity<ApiResponse<ServiceOfferingResponse>> getService(
            @PathVariable UUID serviceId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest httpRequest) {
        ActorContext optionalActor = jwt != null
                ? ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy)
                : null;
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.getPublicOrOwnedOffering(serviceId, optionalActor),
                httpRequest));
    }

    @PostMapping("/services/{serviceId}/compatibility-check")
    public ResponseEntity<ApiResponse<DeviceCompatibilityCheckResponse>> checkServiceCompatibility(
            @PathVariable UUID serviceId,
            @RequestBody DeviceCompatibilityCheckRequest body,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            HttpServletRequest httpRequest) {
        ActorContext optionalActor = jwt != null
                ? ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy)
                : null;
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.checkOfferingCompatibility(serviceId, body, optionalActor),
                httpRequest));
    }

    @GetMapping("/providers")
    public ResponseEntity<ApiResponse<PageResponse<ProviderResponse>>> listProviders(
            @RequestParam(required = false) String city,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.providersPage(city, q, page, size),
                httpRequest));
    }

    @GetMapping("/providers/{providerId}")
    public ResponseEntity<ApiResponse<ProviderResponse>> getProvider(
            @PathVariable UUID providerId,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.getProvider(providerId),
                httpRequest));
    }

    @GetMapping("/technicians")
    public ResponseEntity<ApiResponse<PageResponse<TechnicianResponse>>> listTechnicians(
            @RequestParam(required = false) UUID providerId,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "false") boolean includeInactive,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        UUID effectiveProviderId = includeInactive
                ? resolveAuthorizedInactiveScope(jwt, rawOrgId, providerId, RbacConstants.PERM_TECHNICIAN_MANAGE)
                : providerId;
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.techniciansPage(effectiveProviderId, q, includeInactive, page, size),
                httpRequest));
    }

    private UUID resolveAuthorizedInactiveScope(Jwt jwt, String rawOrgId, UUID requestedProviderId, String orgPermission) {
        if (jwt == null) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        ActorContext actor = ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy);
        return accessPolicy.resolveAuthorizedInactiveScope(actor, requestedProviderId, orgPermission);
    }

    @GetMapping("/technicians/{technicianId}")
    public ResponseEntity<ApiResponse<TechnicianResponse>> getTechnician(
            @PathVariable UUID technicianId,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.getTechnician(technicianId),
                httpRequest));
    }

    @GetMapping("/technicians/{technicianId}/schedules")
    public ResponseEntity<ApiResponse<PageResponse<ScheduleWindowResponse>>> listSchedules(
            @PathVariable String technicianId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestParam(defaultValue = PageResponse.DEFAULT_PAGE_STRING) int page,
            @RequestParam(defaultValue = PageResponse.DEFAULT_SIZE_STRING) int size,
            HttpServletRequest httpRequest) {
        PageResponse.validate(page, size);
        ActorContext actor = jwt != null
                ? ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy)
                : null;
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                service.listScheduleWindowsPage(technicianId, actor, page, size),
                httpRequest));
    }

    @PostMapping("/technicians/{technicianId}/schedules")
    public ResponseEntity<ApiResponse<ScheduleWindowResponse>> createSchedule(
            @PathVariable String technicianId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @Valid @RequestBody CreateScheduleWindowRequest request,
            HttpServletRequest httpRequest) {
        ActorContext actor = ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy);
        ScheduleWindowResponse created = service.createScheduleWindow(technicianId, actor, request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.ETAG, EtagSupport.format(created.version()))
                .body(responseFactory.created(ApiMessages.CREATED, created, httpRequest));
    }

    @PatchMapping("/technicians/{technicianId}/schedules/{windowId}")
    public ResponseEntity<ApiResponse<ScheduleWindowResponse>> updateSchedule(
            @PathVariable String technicianId,
            @PathVariable UUID windowId,
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(value = RbacConstants.HEADER_ORGANIZATION_ID, required = false) String rawOrgId,
            @RequestHeader(value = HttpHeaders.IF_MATCH, required = false) String ifMatch,
            @RequestBody UpdateScheduleWindowRequest request,
            HttpServletRequest httpRequest) {
        ActorContext actor = ActorContextResolver.resolve(jwt, ActorContextResolver.parseOrganizationId(rawOrgId), accessPolicy);
        ScheduleWindowResponse updated = service.updateScheduleWindow(technicianId, actor, windowId, ifMatch, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.ETAG, EtagSupport.format(updated.version()))
                .body(responseFactory.ok(ApiMessages.UPDATED, updated, httpRequest));
    }
}
