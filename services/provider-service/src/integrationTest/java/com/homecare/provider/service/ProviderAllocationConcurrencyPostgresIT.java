package com.homecare.provider.service;

import static java.time.temporal.ChronoUnit.DAYS;
import static java.time.temporal.ChronoUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;

import com.homecare.common.domain.EntityStatus;
import com.homecare.provider.entity.ProviderEntity;
import com.homecare.provider.entity.PublicationStatus;
import com.homecare.provider.entity.ScheduleWindow;
import com.homecare.provider.entity.ServiceCategoryEntity;
import com.homecare.provider.entity.ServiceOffering;
import com.homecare.provider.entity.Technician;
import com.homecare.provider.organization.entity.LegalEntityType;
import com.homecare.provider.organization.entity.OrganizationEntity;
import com.homecare.provider.organization.entity.OrganizationStatus;
import com.homecare.provider.organization.entity.OrganizationType;
import com.homecare.provider.organization.repository.OrganizationRepository;
import com.homecare.provider.repository.ProviderRepository;
import com.homecare.provider.repository.ScheduleWindowRepository;
import com.homecare.provider.repository.ServiceCategoryRepository;
import com.homecare.provider.repository.ServiceOfferingRepository;
import com.homecare.provider.repository.TechnicianAllocationRepository;
import com.homecare.provider.repository.TechnicianRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(properties = {
        "spring.task.scheduling.enabled=false",
        "spring.rabbitmq.listener.simple.auto-startup=false"
})
@Testcontainers
class ProviderAllocationConcurrencyPostgresIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    @Autowired ProviderDomainService service;
    @Autowired ProviderRepository providers;
    @Autowired OrganizationRepository organizations;
    @Autowired ServiceCategoryRepository categories;
    @Autowired ServiceOfferingRepository offerings;
    @Autowired TechnicianRepository technicians;
    @Autowired ScheduleWindowRepository windows;
    @Autowired TechnicianAllocationRepository allocations;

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
    void advisoryLockSerializesEightConcurrentBookingsWithoutDeadlockOrOverbooking() throws Exception {
        Instant now = Instant.now();
        String cat = "IT_LOCK_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT);
        categories.saveAndFlush(ServiceCategoryEntity.builder()
                .id(UUID.randomUUID()).code(cat).name("IT Lock").active(true).build());
        UUID orgId = UUID.randomUUID();
        organizations.saveAndFlush(OrganizationEntity.builder()
                .id(orgId).name("IT Org").type(OrganizationType.SERVICE)
                .legalEntityType(LegalEntityType.COMPANY).status(OrganizationStatus.APPROVED)
                .phone("0900000124").city("TP. Hồ Chí Minh").ownerUserId("owner-" + orgId)
                .createdAt(now).updatedAt(now).build());
        ProviderEntity provider = providers.saveAndFlush(ProviderEntity.builder()
                .id(orgId).organizationId(orgId).ownerProfileId("owner-" + orgId)
                .name("IT Org").city("TP. Hồ Chí Minh").phone("0900000124")
                .ratingAvg(5.0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());
        ServiceOffering offering = offerings.saveAndFlush(ServiceOffering.builder()
                .id(UUID.randomUUID()).providerId(provider.getId()).name("IT Service").category(cat)
                .basePrice(120_000L).estimatedDurationMinutes(60)
                .publicationStatus(PublicationStatus.PUBLISHED).active(true).createdAt(now).build());
        Technician tech = technicians.saveAndFlush(Technician.builder()
                .id(UUID.randomUUID()).profileId("it-tech-" + orgId).providerId(provider.getId())
                .fullName("IT Tech").specialties(cat).experienceYears(2).ratingAvg(5.0)
                .activeAllocations(0).status(EntityStatus.ACTIVE.name()).createdAt(now).build());

        LocalDate d = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh")).plusDays(30);
        Instant start = ZonedDateTime.of(d.getYear(), d.getMonthValue(), d.getDayOfMonth(), 9, 0, 0, 0,
                ZoneId.of("Asia/Ho_Chi_Minh")).toInstant();
        Instant end = start.plus(60, MINUTES);
        windows.saveAndFlush(ScheduleWindow.builder()
                .id(UUID.randomUUID()).technicianId(tech.getId())
                .startsAt(start.minus(60, MINUTES)).endsAt(end.plus(60, MINUTES)).status("AVAILABLE").createdAt(now).build());

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch fire = new CountDownLatch(1);
        List<Future<ProviderDomainService.AllocationOutcome>> futures = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            UUID bId = UUID.randomUUID();
            UUID opId = UUID.randomUUID();
            futures.add(pool.submit(() -> {
                ready.countDown();
                fire.await();
                return service.allocateTechnicianForBooking(
                        opId, "it-" + opId, bId, offering.getId(), cat,
                        start, end, provider.getId(), true, null,
                        null, Set.of(), now.plus(1, DAYS), false);
            }));
        }
        ready.await();
        fire.countDown();

        int allocatedCount = 0;
        int infeasibleCount = 0;
        for (var f : futures) {
            var res = f.get(30, TimeUnit.SECONDS);
            if (res.allocated()) {
                allocatedCount++;
            } else {
                infeasibleCount++;
            }
        }
        pool.shutdown();

        assertThat(allocatedCount).isEqualTo(1);
        assertThat(infeasibleCount).isEqualTo(threads - 1);
        assertThat(allocations.findAll().stream()
                .filter(a -> tech.getId().equals(a.getTechnicianId()) && "ALLOCATED".equals(a.getStatus()))
                .count()).isEqualTo(1);

        var winner = allocations.findAll().stream()
                .filter(a -> tech.getId().equals(a.getTechnicianId()) && "ALLOCATED".equals(a.getStatus()))
                .findFirst().orElseThrow();
        winner.setOfferExpiresAt(Instant.now().minusSeconds(1));
        allocations.saveAndFlush(winner);
        assertThat(service.commitBookingAllocation(winner.getBookingId(), tech.getId(), winner.getGeneration()).allocated()).isFalse();
        winner.setOfferExpiresAt(Instant.now().plusSeconds(3600));
        allocations.saveAndFlush(winner);
        // Provider serialization settles accept/release without a stale commit resurrecting capacity.
        try (var race = Executors.newFixedThreadPool(2)) {
            CountDownLatch fireRace = new CountDownLatch(1);
            var accept = race.submit(() -> {
                fireRace.await();
                return service.commitBookingAllocation(winner.getBookingId(), tech.getId(), winner.getGeneration());
            });
            var release = race.submit(() -> {
                fireRace.await();
                return service.releaseBookingThroughGeneration(winner.getBookingId(), winner.getGeneration());
            });
            fireRace.countDown();
            accept.get(15, TimeUnit.SECONDS);
            assertThat(release.get(15, TimeUnit.SECONDS).released()).isTrue();
        }
        assertThat(service.getBookingAllocation(winner.getBookingId()).found()).isFalse();
        assertThat(service.commitBookingAllocation(winner.getBookingId(), tech.getId(), winner.getGeneration()).allocated()).isFalse();
        long targetGeneration = winner.getGeneration() + 1;
        UUID pendingOperation = UUID.nameUUIDFromBytes(("auto-reassign:" + winner.getBookingId() + ":" + targetGeneration)
                .getBytes(StandardCharsets.UTF_8));
        service.releaseBookingByOperation(winner.getBookingId(), pendingOperation, "cancelled before dispatch");
        var stale = service.reassignBookingAuto(winner.getBookingId(), offering.getId(), cat, start, end,
                provider.getId(), null, Set.of(tech.getId()), "retry", now.plus(1, DAYS), targetGeneration);
        assertThat(stale.allocated()).isFalse();
        assertThat(stale.failureReason()).isEqualTo("OPERATION_ALREADY_RELEASED");
    }
}
