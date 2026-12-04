package com.homecare.provider.controller;

import com.homecare.common.web.ApiMessages;
import com.homecare.common.web.ApiResponse;
import com.homecare.common.web.servlet.ServletApiResponseFactory;
import com.homecare.provider.service.ServiceCategoryFieldService;
import com.homecare.provider.service.ServiceCategoryFieldService.ServiceCategoryFieldResponse;
import com.homecare.provider.service.ServiceCategoryService;
import com.homecare.provider.service.ServiceCategoryService.ServiceCategoryResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/service-categories")
@RequiredArgsConstructor
public class ServiceCategoryController {

    private final ServiceCategoryService categoryService;
    private final ServiceCategoryFieldService fieldService;
    private final ServletApiResponseFactory responseFactory;

    @GetMapping
    public ResponseEntity<ApiResponse<List<ServiceCategoryResponse>>> listActive(HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                categoryService.listActiveCategories(),
                request));
    }

    @GetMapping("/{code}")
    public ResponseEntity<ApiResponse<ServiceCategoryResponse>> getByCode(
            @PathVariable String code,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                categoryService.getActiveCategoryByCode(code),
                request));
    }

    @GetMapping("/{code}/fields")
    public ResponseEntity<ApiResponse<List<ServiceCategoryFieldResponse>>> listActiveFields(
            @PathVariable String code,
            HttpServletRequest request) {
        return ResponseEntity.ok(responseFactory.ok(
                ApiMessages.RETRIEVED,
                fieldService.listPublicFieldsByCategoryCode(code),
                request));
    }
}
