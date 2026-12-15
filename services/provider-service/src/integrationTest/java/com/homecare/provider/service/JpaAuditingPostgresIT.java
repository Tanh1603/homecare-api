package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;
import com.homecare.common.storage.MediaPurpose;
import com.homecare.persistence.audit.SystemAuditScope;
import com.homecare.provider.entity.CategoryRiskLevel;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.grpc.ProviderAllocationGrpcService;
import com.homecare.provider.media.ProviderMediaAdapter;
import com.homecare.provider.media.ProviderMediaAdapter.AuthoritativeMediaItem;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.repository.CredentialDocumentRepository;
import com.homecare.provider.repository.CredentialHistoryRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.service.CredentialService.CredentialDocumentInput;
import com.homecare.provider.service.CredentialService.CredentialResponse;
import com.homecare.provider.service.CredentialService.SaveCredentialTypeRequest;
import com.homecare.provider.service.CredentialService.UpsertCredentialRequest;
import com.homecare.provider.v1.VerifyOfferingRequest;
import com.homecare.provider.v1.VerifyOfferingResponse;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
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
class JpaAuditingPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    private WebApplicationContext context;

    @Autowired
    private ServiceCategoryRepository categoryRepository;

    @Autowired
    private CredentialTypeRepository credentialTypeRepository;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialDocumentRepository documentRepository;

    @Autowired
    private CredentialHistoryRepository historyRepository;

    @Autowired
    private ProviderOutboxEventRepository outboxRepository;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private CredentialService credentialService;

    @Autowired
    private CredentialExpiryWorker expiryWorker;

    @Autowired
    private ProviderAllocationGrpcService grpcService;

    @Autowired
    private ProviderBookingConsumer bookingConsumer;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoSpyBean
    private Clock clock;

    @MockitoBean
    private ProviderMediaAdapter mediaAdapter;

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
    void tearDown() {
        SecurityContextHolder.clearContext();
        reset(clock);
    }

    @Test
    void populatesImmutableCreationAndModificationAuditsAcrossRestScheduledAndSystemSeed() throws Exception {
        // 1. Seeded Flyway and ProviderDataInitializer rows retain system-seed attribution
        ServiceCategoryEntity seededCategory = categoryRepository.findByCodeIgnoreCase("AC_REPAIR_INSTALL").orElseThrow();
        assertThat(seededCategory.getCreatedBy()).isEqualTo("system-seed");
        assertThat(seededCategory.getUpdatedBy()).isEqualTo("system-seed");
        assertThat(seededCategory.getCreatedAt()).isNotNull();

        CredentialTypeEntity refrigType = credentialTypeRepository.findByCodeIgnoreCase("REFRIGERATION_LICENSE").orElseThrow();
        CredentialEntity seededCred = credentialRepository.findByOwnerTypeAndOwnerIdAndCredentialTypeId(
                CredentialTargetScope.ORGANIZATION, ProviderDataInitializer.PROVIDER_1_ID, refrigType.getId())
                .orElseThrow();
        assertThat(seededCred.getCreatedBy()).isEqualTo("system-seed");
        assertThat(seededCred.getCreatedAt()).isNotNull();

        Instant t1 = Instant.parse("2026-12-04T08:00:00Z");
        Instant t2 = Instant.parse("2026-12-04T09:30:00Z");
        Instant t3 = Instant.parse("2026-12-04T11:00:00Z");
        doReturn(t1).when(clock).instant();

        // 2. REST creation populates createdAt/updatedAt from Clock and createdBy/updatedBy from JWT subject
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        String code = "AUDIT_CAT_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        String createBody = """
                {
                  "code": "%s",
                  "name": "Kiểm tra auditing REST",
                  "riskLevel": "LOW",
                  "minWorkmanshipDays": 7,
                  "maxWorkmanshipDays": 60,
                  "defaultWorkmanshipDays": 14
                }
                """.formatted(code);
        mvc.perform(post("/api/v1/admin/service-categories")
                        .with(jwt().jwt(j -> j.subject("admin-creator")
                                .claim("user_roles", List.of(RbacConstants.ROLE_ADMIN)))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody))
                .andExpect(status().isCreated());

        ServiceCategoryEntity createdCat = categoryRepository.findByCodeIgnoreCase(code).orElseThrow();
        assertThat(createdCat.getCreatedAt()).isEqualTo(t1);
        assertThat(createdCat.getUpdatedAt()).isEqualTo(t1);
        assertThat(createdCat.getCreatedBy()).isEqualTo("admin-creator");
        assertThat(createdCat.getUpdatedBy()).isEqualTo("admin-creator");

        // 3. REST status update advances updatedAt & updatedBy while preserving immutable createdAt & createdBy
        doReturn(t2).when(clock).instant();
        mvc.perform(patch("/api/v1/admin/service-categories/{id}/status", createdCat.getId())
                        .with(jwt().jwt(j -> j.subject("admin-modifier")
                                .claim("user_roles", List.of(RbacConstants.ROLE_ADMIN)))
                                .authorities(new SimpleGrantedAuthority("ROLE_" + RbacConstants.ROLE_ADMIN)))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"active": false, "version": %d}
                                """.formatted(createdCat.getVersion())))
                .andExpect(status().isOk());

        ServiceCategoryEntity updatedCat = categoryRepository.findById(createdCat.getId()).orElseThrow();
        assertThat(updatedCat.isActive()).isFalse();
        assertThat(updatedCat.getCreatedAt()).isEqualTo(t1);
        assertThat(updatedCat.getCreatedBy()).isEqualTo("admin-creator");
        assertThat(updatedCat.getUpdatedAt()).isEqualTo(t2);
        assertThat(updatedCat.getUpdatedBy()).isEqualTo("admin-modifier");

        // 4. Credential lifecycle + CredentialExpiryWorker explicit "SYSTEM" scope + rollback + business actor preservation
        when(mediaAdapter.reserveMediaIdsWithMetadata(anyString(), any(), any(), anyString(), any(), anyList(), anyList(), any()))
                .thenAnswer(inv -> {
                    List<UUID> ids = inv.getArgument(5);
                    UUID expectedOrgId = inv.getArgument(1);
                    return ids.stream().map(mid -> new AuthoritativeMediaItem(
                            mid, "organization-evidence", "organizations/audit/" + mid + ".pdf",
                            "license.pdf", "application/pdf", 2048L, null,
                            MediaPurpose.PRIVATE_DOCUMENT.name(), "RESERVED",
                            ProviderMediaAdapter.SERVICE_NAME, "CREDENTIAL",
                            inv.getArgument(4).toString(), inv.getArgument(0), expectedOrgId)).toList();
                });

        doReturn(t1).when(clock).instant();
        authenticateJwt("admin-type-creator", RbacConstants.ROLE_ADMIN);
        var createdType = credentialService.createCredentialType(new SaveCredentialTypeRequest(
                "AUDIT_TYPE_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase(),
                "Chứng chỉ auditing", null, CredentialTargetScope.ORGANIZATION, true, true));
        CredentialTypeEntity typeEntity = credentialTypeRepository.findById(createdType.id()).orElseThrow();
        assertThat(typeEntity.getCreatedBy()).isEqualTo("admin-type-creator");
        assertThat(typeEntity.getCreatedAt()).isEqualTo(t1);

        UUID orgId = UUID.randomUUID();
        providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(orgId).organizationId(orgId).ownerProfileId("org-submitter")
                .name("Audit Org").phone("0907778889").city("TP. HCM")
                .status(EntityStatus.ACTIVE.name()).ratingAvg(4.5).reviewCount(1).createdAt(t1).build());

        authenticateJwt("org-submitter", RbacConstants.ROLE_ORGANIZATION);
        ActorContext orgActor = new ActorContext(
                "org-submitter", AccessMode.ORGANIZATION, orgId,
                Set.of(RbacConstants.ROLE_ORGANIZATION), Set.of(), Set.of(RbacConstants.ORG_ROLE_OWNER),
                Set.of(RbacConstants.PERM_SERVICE_MANAGE));
        UUID mediaId = UUID.randomUUID();
        Instant expiresAt = t2.plus(3, ChronoUnit.DAYS);
        CredentialResponse submitted = credentialService.submitOrgCredential(
                createdType.id(),
                new UpsertCredentialRequest(
                        expiresAt, "LIC-AUDIT-01", "Bộ Xây Dựng", null,
                        List.of(new CredentialDocumentInput(mediaId, null, null, null, null, null)), null),
                orgActor);
        assertThat(submitted.createdAt()).isEqualTo(t1);
        CredentialEntity submittedEntity = credentialRepository.findById(submitted.id()).orElseThrow();
        assertThat(submittedEntity.getCreatedBy()).isEqualTo("org-submitter");
        assertThat(submittedEntity.getUpdatedBy()).isEqualTo("org-submitter");
        assertThat(documentRepository.findByCredentialIdOrderByCreatedAtAsc(submitted.id()))
                .singleElement()
                .satisfies(doc -> {
                    assertThat(doc.getCreatedAt()).isEqualTo(t1);
                    assertThat(doc.getUploadedBy()).isEqualTo("org-submitter");
                });

        doReturn(t2).when(clock).instant();
        authenticateJwt("admin-verifier", RbacConstants.ROLE_ADMIN);
        CredentialResponse verified = credentialService.verifyCredential(
                submitted.id(), CredentialStatus.VERIFIED, null, "admin-verifier");
        assertThat(verified.createdAt()).isEqualTo(t1);
        assertThat(verified.updatedAt()).isEqualTo(t2);
        assertThat(verified.verifiedBy()).isEqualTo("admin-verifier");
        assertThat(verified.verifiedAt()).isEqualTo(t2);
        CredentialEntity verifiedEntity = credentialRepository.findById(submitted.id()).orElseThrow();
        assertThat(verifiedEntity.getCreatedBy()).isEqualTo("org-submitter");
        assertThat(verifiedEntity.getCreatedAt()).isEqualTo(t1);
        assertThat(verifiedEntity.getUpdatedBy()).isEqualTo("admin-verifier");
        assertThat(verifiedEntity.getUpdatedAt()).isEqualTo(t2);
        assertThat(historyRepository.findByCredentialIdOrderByOccurredAtDesc(submitted.id()))
                .anySatisfy(h -> {
                    assertThat(h.getActorId()).isEqualTo("admin-verifier");
                    assertThat(h.getOccurredAt()).isEqualTo(t2);
                });

        // Scheduled sweep without SecurityContext sets updatedBy = "SYSTEM" across flush + commit
        SecurityContextHolder.clearContext();
        doReturn(t3).when(clock).instant();
        var summary = expiryWorker.processCredentialExpirationsAndReminders(t3);
        assertThat(summary.remindersSent()).isGreaterThanOrEqualTo(1);
        CredentialEntity afterWorker = credentialRepository.findById(submitted.id()).orElseThrow();
        assertThat(afterWorker.getCreatedBy()).isEqualTo("org-submitter");
        assertThat(afterWorker.getCreatedAt()).isEqualTo(t1);
        assertThat(afterWorker.getUpdatedBy()).isEqualTo("SYSTEM");
        assertThat(afterWorker.getUpdatedAt()).isEqualTo(t3);
        assertThat(outboxRepository.findAll()).anyMatch(e ->
                DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER.equals(e.getEventType())
                        && submitted.id().equals(e.getAggregateId()));

        // Existing gRPC & RabbitMQ paths work normally alongside JPA auditing
        final VerifyOfferingResponse[] grpcResp = new VerifyOfferingResponse[1];
        grpcService.verifyOffering(
                VerifyOfferingRequest.newBuilder().setServiceId(ProviderDataInitializer.SERVICE_AC_CLEAN_ID.toString()).build(),
                new StreamObserver<>() {
                    @Override public void onNext(VerifyOfferingResponse value) { grpcResp[0] = value; }
                    @Override public void onError(Throwable t) {}
                    @Override public void onCompleted() {}
                });
        assertThat(grpcResp[0]).isNotNull();
        assertThat(grpcResp[0].getActive()).isTrue();
        bookingConsumer.onEvent("{\"eventType\":\"booking.completed.v1\",\"data\":{\"bookingId\":\"\"}}");
    }

    @Test
    void enforcesMissingAnonymousRollbackNativeUpdateAndHumanPrecedenceRules() throws Exception {
        Instant t1 = Instant.parse("2026-12-04T12:00:00Z");
        Instant t2 = Instant.parse("2026-12-04T12:10:00Z");
        doReturn(t1).when(clock).instant();

        // Missing auth -> createdBy stays null (NEVER silently becomes SYSTEM)
        SecurityContextHolder.clearContext();
        UUID unauthCatId = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                categoryRepository.saveAndFlush(ServiceCategoryEntity.builder()
                        .id(unauthCatId)
                        .code("NO_AUTH_" + unauthCatId.toString().substring(0, 6).toUpperCase())
                        .name("No Auth Cat")
                        .riskLevel(CategoryRiskLevel.LOW)
                        .build()));
        ServiceCategoryEntity savedUnauth = categoryRepository.findById(unauthCatId).orElseThrow();
        assertThat(savedUnauth.getCreatedAt()).isEqualTo(t1);
        assertThat(savedUnauth.getCreatedBy()).isNull();
        assertThat(savedUnauth.getUpdatedBy()).isNull();

        // Anonymous auth -> updatedBy stays null
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "anon", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        doReturn(t2).when(clock).instant();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            ServiceCategoryEntity cat = categoryRepository.findById(unauthCatId).orElseThrow();
            cat.setName("Updated Anon");
            categoryRepository.saveAndFlush(cat);
        });
        ServiceCategoryEntity afterAnon = categoryRepository.findById(unauthCatId).orElseThrow();
        assertThat(afterAnon.getUpdatedAt()).isEqualTo(t2);
        assertThat(afterAnon.getUpdatedBy()).isNull();

        // Rollback preserves prior updatedBy/updatedAt and clears SystemAuditScope even on exception
        assertThatThrownBy(() -> SystemAuditScope.runAs("SYSTEM", () ->
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    ServiceCategoryEntity cat = categoryRepository.findById(unauthCatId).orElseThrow();
                    cat.setName("Should Rollback");
                    categoryRepository.saveAndFlush(cat);
                    throw new IllegalStateException("force rollback");
                }))).isInstanceOf(IllegalStateException.class);
        assertThat(SystemAuditScope.currentActor()).isEmpty();
        assertThat(categoryRepository.findById(unauthCatId).orElseThrow().getName()).isEqualTo("Updated Anon");

        // Authenticated human principal is NOT overridden accidentally by SystemAuditScope
        authenticateJwt("human-admin-1", RbacConstants.ROLE_ADMIN);
        SystemAuditScope.runAs("SYSTEM", () ->
                new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                    ServiceCategoryEntity cat = categoryRepository.findById(unauthCatId).orElseThrow();
                    cat.setName("Human Wins");
                    categoryRepository.saveAndFlush(cat);
                }));
        assertThat(categoryRepository.findById(unauthCatId).orElseThrow().getUpdatedBy()).isEqualTo("human-admin-1");
        SecurityContextHolder.clearContext();

        // Native SQL @Modifying bulk updates stay functional without triggering JPA lifecycle callbacks
        UUID provId = UUID.randomUUID();
        providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(provId).organizationId(provId).ownerProfileId("owner-native")
                .name("Native Prov").phone("0905556667").city("Đà Nẵng")
                .status(EntityStatus.ACTIVE.name()).ratingAvg(4.0).reviewCount(0).createdAt(t1).build());
        Integer updatedRows = new TransactionTemplate(transactionManager).execute(status ->
                providerRepository.updateRatingIfNewer(provId, 4.9, 5, 1L, t2));
        assertThat(updatedRows).isEqualTo(1);
        ProviderEntity updatedProv = providerRepository.findById(provId).orElseThrow();
        assertThat(updatedProv.getRatingAvg()).isEqualTo(4.9);
        assertThat(updatedProv.getRatingRevision()).isEqualTo(1L);

        // Joining an outer transaction (PROPAGATION_REQUIRED) must NOT attribute prior caller changes to SYSTEM
        UUID pendingCatId = UUID.randomUUID();
        UUID nestedCredId = UUID.randomUUID();
        CredentialTypeEntity certType = credentialTypeRepository.findByCodeIgnoreCase("REFRIGERATION_LICENSE").orElseThrow();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            categoryRepository.saveAndFlush(ServiceCategoryEntity.builder()
                    .id(pendingCatId)
                    .code("OUTER_TX_" + pendingCatId.toString().substring(0, 6).toUpperCase())
                    .name("Before Outer Tx")
                    .riskLevel(CategoryRiskLevel.LOW)
                    .build());
            credentialRepository.saveAndFlush(CredentialEntity.builder()
                    .id(nestedCredId)
                    .ownerType(CredentialTargetScope.ORGANIZATION)
                    .ownerId(provId)
                    .credentialType(certType)
                    .status(CredentialStatus.VERIFIED)
                    .expiresAt(t2.plus(4, ChronoUnit.DAYS))
                    .renewalReminderStage(0)
                    .build());
        });

        Instant t3 = Instant.parse("2026-12-04T12:20:00Z");
        doReturn(t3).when(clock).instant();
        SecurityContextHolder.clearContext();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            ServiceCategoryEntity pendingCat = categoryRepository.findById(pendingCatId).orElseThrow();
            pendingCat.setName("Outer Unflushed Edit");
            categoryRepository.save(pendingCat);
            expiryWorker.processCredentialExpirationsAndReminders(t3);
        });
        ServiceCategoryEntity pendingAfter = categoryRepository.findById(pendingCatId).orElseThrow();
        assertThat(pendingAfter.getName()).isEqualTo("Outer Unflushed Edit");
        assertThat(pendingAfter.getUpdatedBy()).isNull();
        CredentialEntity sweptInOuterTx = credentialRepository.findById(nestedCredId).orElseThrow();
        assertThat(sweptInOuterTx.getUpdatedBy()).isEqualTo("SYSTEM");
        assertThat(sweptInOuterTx.getUpdatedAt()).isEqualTo(t3);
        assertThat(SystemAuditScope.currentActor()).isEmpty();

        // Worker thread isolation check
        try (var pool = Executors.newSingleThreadExecutor()) {
            Future<Boolean> emptyBefore = pool.submit(() -> SystemAuditScope.currentActor().isPresent());
            assertThat(emptyBefore.get()).isFalse();
        }
    }

    private static void authenticateJwt(String subject, String role) {
        Jwt jwt = new Jwt("test-token", Instant.now(), Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"), Map.of("sub", subject));
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }
}
