package com.homecare.provider.dto;

import static org.assertj.core.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.homecare.provider.dto.ProviderDtos.CoverageAreaItem;
import com.homecare.provider.dto.ProviderDtos.OfferingInput;
import com.homecare.provider.dto.ProviderDtos.ProviderInput;
import com.homecare.provider.dto.ProviderDtos.ProviderResponse;
import com.homecare.provider.dto.ProviderDtos.ServiceOfferingResponse;
import com.homecare.provider.entity.CompatibilityMode;
import com.homecare.provider.entity.DeviceCompatibilitySpec;
import com.homecare.provider.entity.InspectionFeePolicy;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ServicePriceType;
import com.homecare.provider.organization.dto.OrganizationDtos.OrganizationResponse;
import com.homecare.provider.organization.dto.OrganizationDtos.RegisterOrganizationRequest;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;

import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class ProviderDtosValidationTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    @Test
    void preservesFlatJsonContractAndNullableSemanticsForProviderAndOrganizationDtos() throws Exception {
        UUID id = UUID.fromString("11111111-1111-4111-8111-111111111111");
        UUID providerId = UUID.fromString("22222222-2222-4222-8222-222222222222");
        Instant now = Instant.parse("2026-12-07T00:00:00Z");

        OfferingInput inputFromJson = OBJECT_MAPPER.readValue("""
                {
                  "providerId": "22222222-2222-4222-8222-222222222222",
                  "name": "Bảo dưỡng điều hòa",
                  "basePrice": 250000,
                  "active": true
                }
                """, OfferingInput.class);
        assertThat(inputFromJson.providerId()).isEqualTo(providerId);
        assertThat(inputFromJson.active()).isTrue();
        assertThat(inputFromJson.priceType()).isNull();
        assertThat(inputFromJson.galleryMediaIds()).isNull();

        ServiceOfferingResponse offering = ServiceOfferingResponse.builder()
                .id(id)
                .providerId(providerId)
                .providerName("Điện Lạnh An Tâm")
                .name("Bảo dưỡng điều hòa")
                .category("AC_CLEANING")
                .description("Mô tả")
                .basePrice(250_000L)
                .estimatedDurationMinutes(60)
                .active(true)
                .priceType(ServicePriceType.FIXED)
                .inspectionFeePolicy(InspectionFeePolicy.NO_FEE)
                .inspectionFeeAuditFlag(false)
                .workmanshipDurationDays(7)
                .priceVersion(1)
                .coverageAreas(List.of(new CoverageAreaItem("79", "PROVINCE", true)))
                .publicationStatus(PublicationStatus.PUBLISHED)
                .shortDescription("Tóm tắt")
                .galleryMedia(List.of())
                .attributes(Map.of())
                .attributeDetails(List.of())
                .compatibilityMode(CompatibilityMode.NOT_APPLICABLE)
                .deviceCompatibility(DeviceCompatibilitySpec.empty())
                .build();
        JsonNode offeringTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(offering));
        assertThat(offeringTree.get("id").asString()).isEqualTo(id.toString());
        assertThat(offeringTree.get("publicationStatus").asString()).isEqualTo("PUBLISHED");
        assertThat(offeringTree.get("galleryMedia").isArray()).isTrue();

        ProviderResponse provider = ProviderResponse.builder()
                .id(providerId)
                .name("Điện Lạnh An Tâm")
                .description("Mô tả")
                .city("TP.HCM")
                .ratingAvg(4.8)
                .reviewCount(12)
                .status("ACTIVE")
                .identityVerified(true)
                .verifiedCategories(List.of())
                .coverageAreas(List.of())
                .build();
        JsonNode providerTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(provider));
        assertThat(providerTree.get("identityVerified").asBoolean()).isTrue();
        assertThat(providerTree.get("phone").isNull()).isTrue();

        OrganizationResponse org = OrganizationResponse.builder()
                .id(id)
                .name("Org A")
                .type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY)
                .status(OrganizationStatus.APPROVED)
                .resubmitCount(0)
                .identityVerified(true)
                .identityVerifiedAt(now)
                .identityEvidenceRefs("[\"dkkd.pdf\"]")
                .taxCode("0312345678")
                .phone("0901234567")
                .city("HCM")
                .address("1 Lê Lợi")
                .ownerUserId("owner-1")
                .version(1L)
                .createdAt(now)
                .updatedAt(now)
                .build();
        JsonNode orgTree = OBJECT_MAPPER.readTree(OBJECT_MAPPER.writeValueAsString(org));
        assertThat(orgTree.get("legalEntityType").asString()).isEqualTo("COMPANY");
        assertThat(orgTree.get("resubmitCount").asInt()).isZero();
    }

    @Test
    void enforcesBeanValidationOnOfferingInputProviderInputAndRegisterOrganizationRequest() {
        var invalidOffering = OfferingInput.builder()
                .name("   ")
                .basePrice(-1L)
                .estimatedDurationMinutes(0)
                .build();
        assertThat(validator.validate(invalidOffering))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("name", "basePrice", "estimatedDurationMinutes");

        var invalidProvider = ProviderInput.builder()
                .name("   ")
                .build();
        assertThat(validator.validate(invalidProvider))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("name");

        var invalidOrg = RegisterOrganizationRequest.builder()
                .name("  ")
                .phone("")
                .city("")
                .identityEvidenceRefs(" ")
                .build();
        assertThat(validator.validate(invalidOrg))
                .extracting(v -> v.getPropertyPath().toString())
                .contains("name", "type", "legalEntityType", "phone", "city", "identityEvidenceRefs");
    }
}
