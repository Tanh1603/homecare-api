package com.homecare.booking.service;

import com.homecare.booking.repository.BookingRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@RequiredArgsConstructor
public class BookingAssignmentOfferWorker {

    private static final Logger log = LoggerFactory.getLogger(BookingAssignmentOfferWorker.class);
    private static final int BATCH_SIZE = 20;

    private final BookingRepository bookingRepository;
    private final BookingLifecycleService lifecycleService;
    private final PlatformTransactionManager transactionManager;

    @Scheduled(fixedDelayString = "${homecare.booking.assignment.offer-sweep-poll-ms:15000}")
    public void sweepExpiredOffers() {
        Instant now = Instant.now();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        List<ExpiredOfferCandidate> due = tx.execute(status -> bookingRepository.lockExpiredOfferedBookings(now, BATCH_SIZE)
                .stream()
                .map(b -> new ExpiredOfferCandidate(b.getId(), b.getAssignmentGeneration()))
                .toList());
        for (ExpiredOfferCandidate candidate : due == null ? List.<ExpiredOfferCandidate>of() : due) {
            try {
                lifecycleService.handleExpiredOffer(candidate.bookingId(), candidate.generation());
            } catch (Exception ex) {
                log.warn("Failed to process expired offer for booking {} gen {}: {}",
                        candidate.bookingId(), candidate.generation(), ex.getMessage());
            }
        }
        List<ExpiredOfferCandidate> recovery = tx.execute(status ->
                bookingRepository.lockRecoverableAssignments(now.minusSeconds(30), BATCH_SIZE).stream().map(b -> {
                    b.setUpdatedAt(now); // bounded retry/backoff and fair rotation across worker passes
                    bookingRepository.save(b);
                    return new ExpiredOfferCandidate(b.getId(), b.getAssignmentGeneration());
                }).toList());
        for (ExpiredOfferCandidate candidate : recovery == null ? List.<ExpiredOfferCandidate>of() : recovery) {
            try {
                lifecycleService.recoverAssignment(candidate.bookingId(), candidate.generation());
            } catch (Exception ex) {
                log.warn("Assignment recovery deferred booking {} gen {}: {}",
                        candidate.bookingId(), candidate.generation(), ex.getMessage());
            }
        }
    }

    private record ExpiredOfferCandidate(UUID bookingId, long generation) {}
}
