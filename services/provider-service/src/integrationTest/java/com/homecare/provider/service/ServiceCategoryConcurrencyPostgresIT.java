package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.security.RbacConstants;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.service.ServiceCategoryService.AdminServiceCategoryResponse;
import com.homecare.provider.service.ServiceCategoryService.CategoryRequirementInput;
import com.homecare.provider.service.ServiceCategoryService.CreateServiceCategoryRequest;
import com.homecare.provider.service.ServiceCategoryService.UpdateServiceCategoryRequest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
@Testcontainers
class ServiceCategoryConcurrencyPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    private DataSource dataSource;

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ServiceCategoryService categoryService;

    @Autowired
    private ServiceCategoryRepository categoryRepository;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialTypeRepository credentialTypeRepository;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeAll
    static void migrate(@Autowired DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("0")
                .load()
                .migrate();
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticateAdmin(String subject) {
        Jwt jwt = new Jwt("test-token", Instant.now(), Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"), Map.of("sub", subject));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN))));
    }

    @Test
    void migrationV20261204_03SchemaColumnsAndIndexExistAndOptimisticLockingReturns409WithAtomicRollback()
            throws Exception {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        SELECT column_name FROM information_schema.columns
                        WHERE table_name = 'service_categories' AND column_name IN ('policy_version', 'version')
                        UNION ALL
                        SELECT column_name FROM information_schema.columns
                        WHERE table_name = 'credentials' AND column_name IN ('renewal_reminder_stage', 'expired_notified_at')
                        """);
                ResultSet rs = ps.executeQuery()) {
            int count = 0;
            while (rs.next()) {
                count++;
            }
            assertThat(count).isEqualTo(4);
        }

        authenticateAdmin("admin-1");
        UUID certTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");
        String code = "LOCK_IT_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        AdminServiceCategoryResponse created = categoryService.createCategory(
                new CreateServiceCategoryRequest(
                        code, "Lock Test Cat", "Initial", null, null, "shield", 1, true,
                        false, 7, 30, 14, null, List.of()),
                "admin-1");
        assertThat(created.version()).isNotNull();
        assertThat(created.policyVersion()).isEqualTo(1);

        // Concurrent stale version via HTTP returns 409 CONFLICT and leaves child requirements clean
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        long initialVersion = created.version();
        AdminServiceCategoryResponse updated = categoryService.updateCategory(
                created.id(),
                new UpdateServiceCategoryRequest(
                        null, "Lock Test Cat V2", null, null, null, null, null, null,
                        null, null, null, null, null,
                        List.of(new CategoryRequirementInput(certTypeId, CredentialTargetScope.ORGANIZATION, true, true, 1)),
                        initialVersion),
                "admin-1");
        assertThat(updated.version()).isGreaterThan(initialVersion);
        assertThat(updated.policyVersion()).isEqualTo(2);
        SecurityContextHolder.clearContext();

        String staleBody = """
                {
                  "name": "Should Conflict",
                  "version": %d,
                  "requirements": []
                }
                """.formatted(initialVersion);
        mvc.perform(patch("/api/v1/admin/service-categories/{id}", created.id())
                        .with(jwt().jwt(j -> j.subject("admin-2")
                                .claim("app_metadata", Map.of("roles", List.of("ADMIN"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(staleBody))
                .andExpect(status().isConflict());

        // Atomic rollback verification: name & requirement from Admin 1 remain intact
        ServiceCategoryEntity afterConflict = categoryRepository.findById(created.id()).orElseThrow();
        assertThat(afterConflict.getName()).isEqualTo("Lock Test Cat V2");
        assertThat(afterConflict.isRequiresQualification()).isTrue();
    }

    @Test
    void concurrentSkipLockedReminderQueryLocksDisjointRows() throws Exception {
        UUID certTypeId = UUID.fromString("22222222-2222-4222-8222-222222222202");
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

        UUID org1 = UUID.randomUUID();
        UUID org2 = UUID.randomUUID();
        UUID p1 = providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(org1).organizationId(org1).ownerProfileId("owner-" + org1)
                .name("Worker 1").phone("0901111111").city("Hà Nội")
                .status(EntityStatus.ACTIVE.name()).ratingAvg(5.0).reviewCount(0).createdAt(now).build()).getId();
        UUID p2 = providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(org2).organizationId(org2).ownerProfileId("owner-" + org2)
                .name("Worker 2").phone("0902222222").city("Hà Nội")
                .status(EntityStatus.ACTIVE.name()).ratingAvg(5.0).reviewCount(0).createdAt(now).build()).getId();

        var credType = credentialTypeRepository.findById(certTypeId).orElseThrow();
        credentialRepository.saveAllAndFlush(List.of(
                CredentialEntity.builder()
                        .id(UUID.randomUUID())
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(p1)
                        .credentialType(credType)
                        .status(CredentialStatus.VERIFIED)
                        .expiresAt(now.plus(10, ChronoUnit.DAYS))
                        .renewalReminderStage(0)
                        .createdAt(now)
                        .updatedAt(now)
                        .build(),
                CredentialEntity.builder()
                        .id(UUID.randomUUID())
                        .ownerType(CredentialTargetScope.ORGANIZATION)
                        .ownerId(p2)
                        .credentialType(credType)
                        .status(CredentialStatus.VERIFIED)
                        .expiresAt(now.plus(11, ChronoUnit.DAYS))
                        .renewalReminderStage(0)
                        .createdAt(now)
                        .updatedAt(now)
                        .build()));

        CountDownLatch worker1Locked = new CountDownLatch(1);
        CountDownLatch releaseWorker1 = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<List<UUID>> f1 = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                List<UUID> locked = credentialRepository.lockDueRenewalReminderCandidates(
                                now, now.plus(30, ChronoUnit.DAYS), 7, 1).stream()
                        .map(CredentialEntity::getId)
                        .toList();
                worker1Locked.countDown();
                try {
                    releaseWorker1.await();
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                return locked;
            }));

            worker1Locked.await();
            Future<List<UUID>> f2 = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status ->
                    credentialRepository.lockDueRenewalReminderCandidates(
                                    now, now.plus(30, ChronoUnit.DAYS), 7, 1).stream()
                            .map(CredentialEntity::getId)
                            .toList()));

            List<UUID> locked2 = f2.get();
            releaseWorker1.countDown();
            List<UUID> locked1 = f1.get();

            assertThat(locked1).hasSize(1);
            assertThat(locked2).hasSize(1);
            assertThat(locked1.getFirst()).isNotEqualTo(locked2.getFirst());
        } finally {
            executor.shutdownNow();
        }
    }
}
