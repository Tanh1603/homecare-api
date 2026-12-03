package com.homecare.provider.service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.common.domain.EntityStatus;
import com.homecare.provider.entity.CategoryRequirementEntity;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialDocumentEntity;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrgRole;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationMemberEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.repository.OrganizationMemberRepository;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.repository.CategoryRequirementRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianRepository;

import lombok.RequiredArgsConstructor;

@Component
@RequiredArgsConstructor
public class ProviderDataInitializer implements CommandLineRunner {

    public static final UUID PROVIDER_1_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    public static final UUID PROVIDER_2_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    public static final UUID SERVICE_AC_CLEAN_ID = UUID.fromString("33333333-3333-3333-3333-333333333301");
    public static final UUID SERVICE_AC_REPAIR_ID = UUID.fromString("33333333-3333-3333-3333-333333333302");
    public static final UUID SERVICE_WASHER_CLEAN_ID = UUID.fromString("33333333-3333-3333-3333-333333333303");
    public static final UUID SERVICE_FRIDGE_REPAIR_ID = UUID.fromString("33333333-3333-3333-3333-333333333304");
    public static final UUID SERVICE_WATER_PURIFIER_ID = UUID.fromString("33333333-3333-3333-3333-333333333305");
    public static final UUID SERVICE_ELECTRICAL_ID = UUID.fromString("33333333-3333-3333-3333-333333333306");
    public static final UUID DEMO_TECH_ID = UUID.fromString("44444444-4444-4444-4444-444444444401");

    private final ProviderRepository providerRepository;
    private final ServiceCategoryRepository serviceCategoryRepository;
    private final ServiceOfferingRepository offeringRepository;
    private final CredentialTypeRepository credentialTypeRepository;
    private final CategoryRequirementRepository categoryRequirementRepository;
    private final CredentialRepository credentialRepository;
    private final CredentialDocumentRepository credentialDocumentRepository;
    private final TechnicianRepository technicianRepository;
    private final ScheduleWindowRepository scheduleWindowRepository;
    private final OrganizationRepository organizationRepository;
    private final OrganizationMemberRepository organizationMemberRepository;

    @Override
    @Transactional
    public void run(String... args) {
        Instant now = Instant.now();
        seedServiceCategoriesIfEmpty(now);
        seedOrganizationsIfEmpty(now);

        if (providerRepository.count() > 0) {
            return;
        }

        ProviderEntity p1 = providerRepository.save(ProviderEntity.builder()
                .id(PROVIDER_1_ID)
                .organizationId(PROVIDER_1_ID)
                .ownerProfileId("demo-organization")
                .name("Điện Lạnh Bách Khoa Sài Gòn")
                .description("Chuyên bảo dưỡng, vệ sinh và sửa chữa máy lạnh, tủ lạnh, máy giặt chính hãng")
                .city("TP. Hồ Chí Minh")
                .phone("0901234567")
                .ratingAvg(4.9)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());

        ProviderEntity p2 = providerRepository.save(ProviderEntity.builder()
                .id(PROVIDER_2_ID)
                .organizationId(PROVIDER_2_ID)
                .ownerProfileId("demo-organization")
                .name("HomeCare Pro Kỹ Thuật Số")
                .description("Dịch vụ chăm sóc thiết bị gia dụng thông minh, lọc nước, điện dân dụng")
                .city("TP. Hồ Chí Minh")
                .phone("0909888777")
                .ratingAvg(4.8)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());

        offeringRepository.saveAll(List.of(
                ServiceOffering.builder()
                        .id(SERVICE_AC_CLEAN_ID)
                        .providerId(p1.getId())
                        .name("Vệ sinh & Bơm gas Máy lạnh treo tường")
                        .category("AC_CLEANING_MAINTENANCE")
                        .description("Vệ sinh dàn nóng/lạnh, thông ống thoát nước, kiểm tra áp suất gas")
                        .basePrice(250_000L)
                        .workmanshipDurationDays(14)
                        .estimatedDurationMinutes(60)
                        .active(true)
                        .createdAt(now)
                        .build(),
                ServiceOffering.builder()
                        .id(SERVICE_AC_REPAIR_ID)
                        .providerId(p1.getId())
                        .name("Chẩn đoán & Sửa chữa Máy lạnh Inverter")
                        .category("AC_REPAIR_INSTALL")
                        .description("Khắc phục lỗi bo mạch, rò gas, máy lạnh không lạnh")
                        .basePrice(450_000L)
                        .workmanshipDurationDays(30)
                        .estimatedDurationMinutes(90)
                        .active(true)
                        .createdAt(now)
                        .build(),
                ServiceOffering.builder()
                        .id(SERVICE_WASHER_CLEAN_ID)
                        .providerId(p1.getId())
                        .name("Vệ sinh lồng giặt Máy giặt cửa ngang/cửa trên")
                        .category("APPLIANCE_REPAIR")
                        .description("Tháo lồng giặt, khử khuẩn cặn bẩn và kiểm tra dây curoa")
                        .basePrice(350_000L)
                        .workmanshipDurationDays(30)
                        .estimatedDurationMinutes(90)
                        .active(true)
                        .createdAt(now)
                        .build(),
                ServiceOffering.builder()
                        .id(SERVICE_FRIDGE_REPAIR_ID)
                        .providerId(p1.getId())
                        .name("Bảo dưỡng & Sửa Tủ lạnh Side-by-Side")
                        .category("APPLIANCE_REPAIR")
                        .description("Kiểm tra block, cảm biến nhiệt độ, quạt dàn lạnh")
                        .basePrice(500_000L)
                        .workmanshipDurationDays(30)
                        .estimatedDurationMinutes(90)
                        .active(true)
                        .createdAt(now)
                        .build(),
                ServiceOffering.builder()
                        .id(SERVICE_WATER_PURIFIER_ID)
                        .providerId(p2.getId())
                        .name("Thay lõi & Bảo dưỡng Máy lọc nước RO")
                        .category("PLUMBING")
                        .description("Đo TDS, sục rửa màng RO và kiểm tra bình áp")
                        .basePrice(200_000L)
                        .workmanshipDurationDays(30)
                        .estimatedDurationMinutes(45)
                        .active(true)
                        .createdAt(now)
                        .build(),
                ServiceOffering.builder()
                        .id(SERVICE_ELECTRICAL_ID)
                        .providerId(p2.getId())
                        .name("Kiểm tra an toàn điện & bình nóng lạnh")
                        .category("ELECTRICAL_REPAIR")
                        .description("Chống giật ELCB, xả cặn bình nước nóng, đo dòng rò")
                        .basePrice(300_000L)
                        .workmanshipDurationDays(30)
                        .estimatedDurationMinutes(60)
                        .active(true)
                        .createdAt(now)
                        .build()));

        CredentialTypeEntity refrigCert = ensureSeededCredentialType(
                "22222222-2222-4222-8222-222222222201", "REFRIGERATION_LICENSE",
                "Chứng chỉ hành nghề điện lạnh",
                "Giấy phép / chứng chỉ hành nghề lắp đặt, sửa chữa và xử lý môi chất lạnh", now);
        CredentialTypeEntity elecCert = ensureSeededCredentialType(
                "22222222-2222-4222-8222-222222222202", "ELECTRICAL_SAFETY_CERT",
                "Chứng chỉ an toàn điện",
                "Thẻ an toàn điện / chứng nhận đủ điều kiện thi công sửa chữa điện dân dụng", now);
        CredentialTypeEntity gasCert = ensureSeededCredentialType(
                "22222222-2222-4222-8222-222222222203", "GAS_APPLIANCE_SAFETY_CERT",
                "Chứng nhận an toàn thiết bị gas & nhiệt",
                "Chứng nhận kiểm định và an toàn lắp đặt bảo trì bình nóng lạnh, thiết bị gas", now);

        seedRequirementIfMissing("33333333-3333-4333-8333-333333333301", "AC_REPAIR_INSTALL", refrigCert, now);
        seedRequirementIfMissing("33333333-3333-4333-8333-333333333302", "ELECTRICAL_REPAIR", elecCert, now);
        seedRequirementIfMissing("33333333-3333-4333-8333-333333333303", "WATER_HEATER_GAS", gasCert, now);

        seedDemoVerifiedCredential(p1.getId(), refrigCert, "seed/demo-refrig-license.pdf", now);
        seedDemoVerifiedCredential(p2.getId(), elecCert, "seed/demo-electrical-cert.pdf", now);

        Technician tech1 = technicianRepository.save(Technician.builder()
                .id(DEMO_TECH_ID)
                .profileId("demo-technician")
                .providerId(p1.getId())
                .fullName("Trần Văn Kỹ Thuật (Demo Technician)")
                .specialties("AC_CLEANING_MAINTENANCE,AC_REPAIR_INSTALL,APPLIANCE_REPAIR,PLUMBING,ELECTRICAL_REPAIR")
                .experienceYears(7)
                .ratingAvg(4.95)
                .activeAllocations(0)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());

        Technician tech2 = technicianRepository.save(Technician.builder()
                .id(UUID.fromString("44444444-4444-4444-4444-444444444402"))
                .profileId("tech-2-profile")
                .providerId(p1.getId())
                .fullName("Lê Hoàng Minh")
                .specialties("AC_CLEANING_MAINTENANCE,AC_REPAIR_INSTALL,APPLIANCE_REPAIR")
                .experienceYears(4)
                .ratingAvg(4.7)
                .activeAllocations(1)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());

        Technician tech3 = technicianRepository.save(Technician.builder()
                .id(UUID.fromString("44444444-4444-4444-4444-444444444403"))
                .profileId("tech-3-profile")
                .providerId(p2.getId())
                .fullName("Nguyễn Quốc Bảo")
                .specialties("PLUMBING,ELECTRICAL_REPAIR,AC_CLEANING_MAINTENANCE,AC_REPAIR_INSTALL")
                .experienceYears(6)
                .ratingAvg(4.85)
                .activeAllocations(0)
                .status(EntityStatus.ACTIVE.name())
                .createdAt(now)
                .build());

        Instant windowStart = now.minus(1, ChronoUnit.DAYS);
        Instant windowEnd = now.plus(30, ChronoUnit.DAYS);
        for (Technician tech : List.of(tech1, tech2, tech3)) {
            scheduleWindowRepository.save(ScheduleWindow.builder()
                    .id(UUID.randomUUID())
                    .technicianId(tech.getId())
                    .startsAt(windowStart)
                    .endsAt(windowEnd)
                    .status("AVAILABLE")
                    .createdAt(now)
                    .build());
        }
    }

    private void seedServiceCategoriesIfEmpty(Instant now) {
        if (serviceCategoryRepository.count() > 0) {
            return;
        }
        serviceCategoryRepository.saveAll(List.of(
                seedCategory("11111111-1111-4111-8111-111111111101", "AC_CLEANING_MAINTENANCE",
                        "Vệ sinh & Bảo dưỡng máy lạnh", "Vệ sinh, bảo dưỡng định kỳ máy lạnh dân dụng",
                        "wind", 1, false, 0, 30, 14, now),
                seedCategory("11111111-1111-4111-8111-111111111102", "AC_REPAIR_INSTALL",
                        "Sửa chữa & Lắp đặt máy lạnh", "Kiểm tra, sửa chữa, nạp gas và lắp đặt máy lạnh",
                        "wrench", 2, true, 7, 90, 30, now),
                seedCategory("11111111-1111-4111-8111-111111111103", "ELECTRICAL_REPAIR",
                        "Sửa chữa điện dân dụng", "Xử lý sự cố điện, ổ cắm, aptomat và chiếu sáng",
                        "zap", 3, true, 7, 90, 30, now),
                seedCategory("11111111-1111-4111-8111-111111111104", "PLUMBING",
                        "Sửa chữa ống nước", "Sửa chữa rò rỉ, thông tắc và thay thế thiết bị nước",
                        "droplets", 4, false, 7, 90, 30, now),
                seedCategory("11111111-1111-4111-8111-111111111105", "APPLIANCE_REPAIR",
                        "Sửa chữa thiết bị gia dụng", "Sửa chữa tủ lạnh, máy giặt, lò vi sóng và thiết bị gia dụng",
                        "refrigerator", 5, false, 7, 90, 30, now),
                seedCategory("11111111-1111-4111-8111-111111111106", "WATER_HEATER_GAS",
                        "Máy nước nóng & Thiết bị gas", "Lắp đặt, bảo trì và sửa chữa máy nước nóng, bếp gas",
                        "flame", 6, true, 7, 90, 30, now)));
    }

    private static ServiceCategoryEntity seedCategory(
            String id,
            String code,
            String name,
            String description,
            String iconName,
            int displayOrder,
            boolean requiresQualification,
            int minDays,
            int maxDays,
            int defaultDays,
            Instant now) {
        return ServiceCategoryEntity.builder()
                .id(UUID.fromString(id))
                .code(code)
                .name(name)
                .description(description)
                .iconName(iconName)
                .displayOrder(displayOrder)
                .active(true)
                .requiresQualification(requiresQualification)
                .riskLevel(requiresQualification ? CategoryRiskLevel.HIGH : CategoryRiskLevel.LOW)
                .minWorkmanshipDays(minDays)
                .maxWorkmanshipDays(maxDays)
                .defaultWorkmanshipDays(defaultDays)
                .createdAt(now)
                .updatedAt(now)
                .createdBy("system-seed")
                .updatedBy("system-seed")
                .build();
    }

    private void seedOrganizationsIfEmpty(Instant now) {
        if (organizationRepository.count() > 0) {
            return;
        }
        String supabaseOrgOwnerId = "a0000000-0000-0000-0000-000000000002";

        organizationRepository.save(OrganizationEntity.builder()
                .id(PROVIDER_1_ID)
                .name("Điện Lạnh Bách Khoa Sài Gòn")
                .type(OrganizationType.BOTH)
                .legalEntityType(LegalEntityType.COMPANY)
                .status(OrganizationStatus.APPROVED)
                .taxCode("0312345678")
                .phone("0901234567")
                .city("TP. Hồ Chí Minh")
                .address("123 Lý Thường Kiệt, Quận 10, TP. Hồ Chí Minh")
                .description("Chuyên bảo dưỡng, vệ sinh và sửa chữa máy lạnh, tủ lạnh, máy giặt chính hãng")
                .ownerUserId(supabaseOrgOwnerId)
                .createdAt(now)
                .updatedAt(now)
                .build());

        organizationRepository.save(OrganizationEntity.builder()
                .id(PROVIDER_2_ID)
                .name("HomeCare Pro Kỹ Thuật Số")
                .type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY)
                .status(OrganizationStatus.APPROVED)
                .taxCode("0387654321")
                .phone("0909888777")
                .city("TP. Hồ Chí Minh")
                .address("456 Nguyễn Thị Minh Khai, Quận 3, TP. Hồ Chí Minh")
                .description("Dịch vụ chăm sóc thiết bị gia dụng thông minh, lọc nước, điện dân dụng")
                .ownerUserId(supabaseOrgOwnerId)
                .createdAt(now)
                .updatedAt(now)
                .build());

        organizationMemberRepository.save(OrganizationMemberEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(PROVIDER_1_ID)
                .userId(supabaseOrgOwnerId)
                .role(OrgRole.ORG_OWNER)
                .status(EntityStatus.ACTIVE.name())
                .joinedAt(now)
                .createdAt(now)
                .build());

        organizationMemberRepository.save(OrganizationMemberEntity.builder()
                .id(UUID.randomUUID())
                .organizationId(PROVIDER_2_ID)
                .userId(supabaseOrgOwnerId)
                .role(OrgRole.ORG_ADMIN)
                .status(EntityStatus.ACTIVE.name())
                .joinedAt(now)
                .createdAt(now)
                .build());
    }

    private CredentialTypeEntity ensureSeededCredentialType(
            String id, String code, String name, String description, Instant now) {
        return credentialTypeRepository.findByCodeIgnoreCase(code)
                .orElseGet(() -> credentialTypeRepository.save(CredentialTypeEntity.builder()
                        .id(UUID.fromString(id))
                        .code(code)
                        .name(name)
                        .description(description)
                        .defaultTargetScope(CredentialTargetScope.ORGANIZATION)
                        .defaultRequiresExpiry(true)
                        .active(true)
                        .createdAt(now)
                        .updatedAt(now)
                        .createdBy("system-seed")
                        .updatedBy("system-seed")
                        .build()));
    }

    private void seedRequirementIfMissing(
            String reqId, String categoryCode, CredentialTypeEntity credType, Instant now) {
        serviceCategoryRepository.findByCodeIgnoreCase(categoryCode).ifPresent(cat -> {
            if (categoryRequirementRepository
                    .findByCategoryIdOrderByDisplayOrderAscCreatedAtAsc(cat.getId()).isEmpty()) {
                categoryRequirementRepository.save(CategoryRequirementEntity.builder()
                        .id(UUID.fromString(reqId))
                        .categoryId(cat.getId())
                        .credentialType(credType)
                        .targetScope(CredentialTargetScope.ORGANIZATION)
                        .required(true)
                        .requiresExpiry(true)
                        .displayOrder(1)
                        .createdAt(now)
                        .updatedAt(now)
                        .build());
            }
        });
    }

    private void seedDemoVerifiedCredential(
            UUID providerId, CredentialTypeEntity credType, String objectKey, Instant now) {
        if (credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, providerId, credType.getId()).isPresent()) {
            return;
        }
        CredentialEntity cred = credentialRepository.save(CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(providerId)
                .credentialType(credType)
                .expiresAt(now.plus(365, ChronoUnit.DAYS))
                .status(CredentialStatus.VERIFIED)
                .verifiedBy("system-seed")
                .verifiedAt(now)
                .createdAt(now)
                .updatedAt(now)
                .createdBy("system-seed")
                .updatedBy("system-seed")
                .build());
        credentialDocumentRepository.save(CredentialDocumentEntity.builder()
                .id(UUID.randomUUID())
                .credentialId(cred.getId())
                .objectKey(objectKey)
                .bucket("private-docs")
                .fileName("demo-certificate.pdf")
                .uploadedBy("system-seed")
                .createdAt(now)
                .build());
    }
}
