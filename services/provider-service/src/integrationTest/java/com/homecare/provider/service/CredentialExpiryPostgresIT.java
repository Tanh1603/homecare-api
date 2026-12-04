package com.homecare.provider.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import com.homecare.common.domain.EntityStatus;
import com.homecare.common.event.DomainEventContracts;
import com.homecare.provider.config.ProviderCredentialProperties;
import com.homecare.provider.entity.CredentialEntity;
import com.homecare.provider.entity.CredentialStatus;
import com.homecare.provider.entity.CredentialTargetScope;
import com.homecare.provider.entity.CredentialTypeEntity;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.organization.entity.ProviderOutboxEventEntity;
import com.homecare.provider.organization.repository.ProviderOutboxEventRepository;
import com.homecare.provider.repository.CredentialRepository;
import com.homecare.provider.repository.CredentialTypeRepository;
import com.homecare.provider.repository.ProviderRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
@Testcontainers
class CredentialExpiryPostgresIT {

    private static final UUID CERT_TYPE_ID = UUID.fromString("22222222-2222-4222-8222-222222222202");

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired
    private CredentialExpiryWorker credentialExpiryWorker;

    @Autowired
    private CredentialRepository credentialRepository;

    @Autowired
    private CredentialTypeRepository credentialTypeRepository;

    @Autowired
    private ProviderRepository providerRepository;

    @Autowired
    private ProviderOutboxEventRepository outboxEventRepository;

    @Autowired
    private ProviderCredentialProperties credentialProperties;

    @MockitoSpyBean
    private ProviderOutboxPublisher outboxPublisher;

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

    @Test
    void scheduledRunExecutesAtomicallyInsideTransactionAndHoldsSkipLockedAcrossConcurrentRuns()
            throws Exception {
        List<Integer> originalThresholds = List.copyOf(credentialProperties.getReminderThresholdsDays());
        int originalBatchSize = credentialProperties.getBatchSize();
        List<UUID> createdCredIds = new ArrayList<>();
        List<UUID> createdProviderIds = new ArrayList<>();

        try {
            credentialProperties.setReminderThresholdsDays(List.of(30, 7));
            credentialProperties.setBatchSize(50);

            CredentialTypeEntity credType = credentialTypeRepository.findById(CERT_TYPE_ID).orElseThrow();
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

            // 1. Rollback proof: invoke @Scheduled scheduledRun() directly (no @Transactional on test).
            // Outbox failure occurs AFTER saveAndFlush(cred); without @Transactional on scheduledRun(),
            // stage=30 would persist cleanly even though outbox enqueue fails.
            CredentialEntity rollbackCred = createVerifiedCredential(
                    credType, now.plus(10, ChronoUnit.DAYS), 0, now, createdProviderIds, createdCredIds);

            doThrow(new IllegalStateException("Simulated outbox failure"))
                    .when(outboxPublisher)
                    .enqueueProviderEvent(anyString(), org.mockito.ArgumentMatchers.eq(rollbackCred.getId()), anyString(), any(), any());

            assertThatThrownBy(() -> credentialExpiryWorker.scheduledRun())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Simulated outbox failure");

            CredentialEntity rolledBack = credentialRepository.findById(rollbackCred.getId()).orElseThrow();
            assertThat(rolledBack.getRenewalReminderStage()).isZero();
            assertThat(outboxEventsFor(Set.of(rollbackCred.getId()))).isEmpty();

            // Recovery run succeeds atomically
            reset(outboxPublisher);
            credentialExpiryWorker.scheduledRun();

            CredentialEntity recovered = credentialRepository.findById(rollbackCred.getId()).orElseThrow();
            assertThat(recovered.getRenewalReminderStage()).isEqualTo(30);
            assertThat(outboxEventsFor(Set.of(rollbackCred.getId()))).hasSize(1);

            // 2. Concurrent SKIP LOCKED proof: Worker 1 pauses inside scheduledRun()'s transaction;
            // Worker 2 calls scheduledRun() concurrently and skips the locked row instead of double-notifying.
            CredentialEntity concurrentCred = createVerifiedCredential(
                    credType, now.plus(5, ChronoUnit.DAYS), 0, now, createdProviderIds, createdCredIds);

            CountDownLatch worker1Locked = new CountDownLatch(1);
            CountDownLatch releaseWorker1 = new CountDownLatch(1);
            doAnswer(invocation -> {
                UUID aggregateId = invocation.getArgument(1, UUID.class);
                if (concurrentCred.getId().equals(aggregateId)) {
                    worker1Locked.countDown();
                    releaseWorker1.await(10, TimeUnit.SECONDS);
                }
                return invocation.callRealMethod();
            }).when(outboxPublisher).enqueueProviderEvent(anyString(), any(), anyString(), any(), any());

            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                Future<?> worker1 = executor.submit(() -> credentialExpiryWorker.scheduledRun());
                assertThat(worker1Locked.await(10, TimeUnit.SECONDS)).isTrue();

                Future<?> worker2 = executor.submit(() -> credentialExpiryWorker.scheduledRun());
                worker2.get(10, TimeUnit.SECONDS);

                releaseWorker1.countDown();
                worker1.get(10, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
            }

            CredentialEntity finishedConcurrent = credentialRepository.findById(concurrentCred.getId()).orElseThrow();
            assertThat(finishedConcurrent.getRenewalReminderStage()).isEqualTo(7);
            assertThat(outboxEventsFor(Set.of(concurrentCred.getId())))
                    .hasSize(1)
                    .allSatisfy(event -> assertThat(event.getPayloadJson()).contains("\"7_DAYS\""));
        } finally {
            reset(outboxPublisher);
            cleanupTestData(createdCredIds, createdProviderIds);
            credentialProperties.setReminderThresholdsDays(originalThresholds);
            credentialProperties.setBatchSize(originalBatchSize);
        }
    }

    @Test
    void scheduledRunPreventsStarvationWhenNonDueCredentialsFillBatchLimit() {
        List<Integer> originalThresholds = List.copyOf(credentialProperties.getReminderThresholdsDays());
        int originalBatchSize = credentialProperties.getBatchSize();
        List<UUID> createdCredIds = new ArrayList<>();
        List<UUID> createdProviderIds = new ArrayList<>();

        try {
            credentialProperties.setReminderThresholdsDays(List.of(30, 7));
            credentialProperties.setBatchSize(50);

            CredentialTypeEntity credType = credentialTypeRepository.findById(CERT_TYPE_ID).orElseThrow();
            Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);

            // 55 non-due credentials at stage 30 (~15d remaining: > 7d cutoff, not yet due for 7d).
            // Before fix, these 55 rows filled batchSize=50 and starved B1..B10 indefinitely.
            List<UUID> nonDueIds = new ArrayList<>();
            for (int i = 0; i < 55; i++) {
                CredentialEntity nonDue = createVerifiedCredential(
                        credType,
                        now.plus(15, ChronoUnit.DAYS).plusSeconds(i),
                        30,
                        now,
                        createdProviderIds,
                        createdCredIds);
                nonDueIds.add(nonDue.getId());
            }

            // 10 genuinely due credentials at stage 0 (~20d remaining: due for 30d reminder).
            List<UUID> dueIds = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                CredentialEntity due = createVerifiedCredential(
                        credType,
                        now.plus(20, ChronoUnit.DAYS).plusSeconds(i),
                        0,
                        now,
                        createdProviderIds,
                        createdCredIds);
                dueIds.add(due.getId());
            }

            credentialExpiryWorker.scheduledRun();

            List<CredentialEntity> updatedDue = credentialRepository.findAllById(dueIds);
            assertThat(updatedDue)
                    .hasSize(10)
                    .allSatisfy(c -> assertThat(c.getRenewalReminderStage()).isEqualTo(30));
            assertThat(outboxEventsFor(Set.copyOf(dueIds)))
                    .hasSize(10)
                    .allSatisfy(e -> assertThat(e.getPayloadJson()).contains("\"30_DAYS\""));

            List<CredentialEntity> untouchedNonDue = credentialRepository.findAllById(nonDueIds);
            assertThat(untouchedNonDue)
                    .hasSize(55)
                    .allSatisfy(c -> assertThat(c.getRenewalReminderStage()).isEqualTo(30));
            assertThat(outboxEventsFor(Set.copyOf(nonDueIds))).isEmpty();

            // Verify custom [30, 14, 7] thresholds with tight batch size=5:
            // urgent 7d coalesced rows run first, then 14d rows, never starved by the 55 +15d rows.
            credentialProperties.setReminderThresholdsDays(List.of(30, 14, 7));
            credentialProperties.setBatchSize(5);

            List<UUID> due14Ids = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                due14Ids.add(createVerifiedCredential(
                        credType,
                        now.plus(12, ChronoUnit.DAYS).plusSeconds(i),
                        30,
                        now,
                        createdProviderIds,
                        createdCredIds).getId());
            }
            List<UUID> coalesce7Ids = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                coalesce7Ids.add(createVerifiedCredential(
                        credType,
                        now.plus(5, ChronoUnit.DAYS).plusSeconds(i),
                        0,
                        now,
                        createdProviderIds,
                        createdCredIds).getId());
            }

            // Sweep 1 (limit=5): 3 urgent 7d + 2 of 14d = 5 due processed, 0 non-due touched
            credentialExpiryWorker.scheduledRun();
            assertThat(credentialRepository.findAllById(coalesce7Ids))
                    .allSatisfy(c -> assertThat(c.getRenewalReminderStage()).isEqualTo(7));
            assertThat(credentialRepository.findAllById(due14Ids))
                    .filteredOn(c -> c.getRenewalReminderStage() == 14)
                    .hasSize(2);
            assertThat(outboxEventsFor(Set.copyOf(nonDueIds))).isEmpty();

            // Sweep 2: picks up final remaining 14d row cleanly
            credentialExpiryWorker.scheduledRun();
            assertThat(credentialRepository.findAllById(due14Ids))
                    .allSatisfy(c -> assertThat(c.getRenewalReminderStage()).isEqualTo(14));
            assertThat(outboxEventsFor(Set.copyOf(coalesce7Ids)))
                    .hasSize(3)
                    .allSatisfy(e -> assertThat(e.getPayloadJson()).contains("\"7_DAYS\""));
            assertThat(outboxEventsFor(Set.copyOf(due14Ids)))
                    .hasSize(3)
                    .allSatisfy(e -> assertThat(e.getPayloadJson()).contains("\"14_DAYS\""));
            assertThat(outboxEventsFor(Set.copyOf(nonDueIds))).isEmpty();
        } finally {
            cleanupTestData(createdCredIds, createdProviderIds);
            credentialProperties.setReminderThresholdsDays(originalThresholds);
            credentialProperties.setBatchSize(originalBatchSize);
        }
    }

    private CredentialEntity createVerifiedCredential(
            CredentialTypeEntity credType,
            Instant expiresAt,
            int reminderStage,
            Instant now,
            List<UUID> createdProviderIds,
            List<UUID> createdCredIds) {
        UUID orgId = UUID.randomUUID();
        ProviderEntity provider = providerRepository.saveAndFlush(ProviderEntity.builder()
                .id(orgId)
                .organizationId(orgId)
                .ownerProfileId("owner-" + orgId)
                .name("Expiry IT Org " + orgId.toString().substring(0, 6))
                .phone("0909" + Math.abs(orgId.hashCode() % 1000000))
                .city("Hà Nội")
                .status(EntityStatus.ACTIVE.name())
                .ratingAvg(5.0)
                .reviewCount(0)
                .createdAt(now)
                .build());
        createdProviderIds.add(provider.getId());

        CredentialEntity cred = credentialRepository.saveAndFlush(CredentialEntity.builder()
                .id(UUID.randomUUID())
                .ownerType(CredentialTargetScope.ORGANIZATION)
                .ownerId(provider.getId())
                .credentialType(credType)
                .status(CredentialStatus.VERIFIED)
                .expiresAt(expiresAt)
                .renewalReminderStage(reminderStage)
                .createdAt(now.minusSeconds(300))
                .updatedAt(now.minusSeconds(300))
                .build());
        createdCredIds.add(cred.getId());
        return cred;
    }

    private List<ProviderOutboxEventEntity> outboxEventsFor(Set<UUID> credIds) {
        return outboxEventRepository.findAll().stream()
                .filter(e -> DomainEventContracts.CREDENTIAL_RENEWAL_REMINDER.equals(e.getEventType()))
                .filter(e -> credIds.contains(e.getAggregateId()))
                .collect(Collectors.toList());
    }

    private void cleanupTestData(List<UUID> credIds, List<UUID> providerIds) {
        List<ProviderOutboxEventEntity> events = outboxEventsFor(Set.copyOf(credIds));
        if (!events.isEmpty()) {
            outboxEventRepository.deleteAll(events);
        }
        if (!credIds.isEmpty()) {
            credentialRepository.deleteAllById(credIds);
        }
        if (!providerIds.isEmpty()) {
            providerRepository.deleteAllById(providerIds);
        }
    }
}
