package com.homecare.booking.service;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.homecare.booking.entity.BookingEntity;
import com.homecare.booking.entity.BookingPaymentEntity;
import com.homecare.booking.entity.BookingPurpose;
import com.homecare.booking.exception.BookingErrorCode;
import com.homecare.booking.repository.BookingPaymentRepository;
import com.homecare.booking.repository.BookingRepository;
import com.homecare.booking.repository.QuotationRepository;
import com.homecare.booking.repository.ServiceRequestRepository;
import com.homecare.booking.security.BookingAccessPolicy;
import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;
import com.homecare.common.security.AccessMode;
import com.homecare.common.security.ActorContext;
import com.homecare.common.security.RbacConstants;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;

@Service
@RequiredArgsConstructor
public class BookingPaymentService {
    public enum Method { CASH, BANK_TRANSFER }

    public record RecordPayment(@NotNull UUID operationId, @Positive long amount,
                                @NotNull Method method, @Size(max = 160) String reference, UUID refundOf) {}

    public record Payment(UUID id, UUID serviceRequestId, UUID quotationId, long amount, String method,
                          String reference, UUID refundOf, Instant confirmedAt, String confirmedBy) {
        static Payment from(BookingPaymentEntity entry) {
            return new Payment(entry.getId(), entry.getServiceRequestId(), entry.getQuotationId(), entry.getAmount(),
                    entry.getMethod(), entry.getReference(), entry.getRefundOf(), entry.getConfirmedAt(),
                    entry.getConfirmedBy());
        }
    }

    public record PaymentSummary(UUID bookingId, String purpose, String currency, long expected,
                                 long collected, long refunded, long outstanding,
                                 boolean canRecord, List<Payment> entries) {}

    private final BookingRepository bookings;
    private final BookingPaymentRepository payments;
    private final ServiceRequestRepository requests;
    private final QuotationRepository quotations;
    private final BookingAccessPolicy accessPolicy;

    @Transactional(readOnly = true)
    public PaymentSummary get(ActorContext actor, UUID bookingId) {
        var booking = bookings.findById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!accessPolicy.isVisible(actor, booking)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        return summarize(actor, booking, entries(bookingId));
    }

    @Transactional
    public PaymentSummary record(ActorContext actor, UUID bookingId, RecordPayment input) {
        var booking = bookings.lockById(bookingId)
                .orElseThrow(() -> new DomainException(BookingErrorCode.BOOKING_NOT_FOUND));
        if (!canRecord(actor, booking)) {
            throw new DomainException(CommonErrorCode.RESOURCE_FORBIDDEN);
        }
        var entries = entries(bookingId);
        String reference = input.reference() == null || input.reference().isBlank() ? null : input.reference().trim();
        var existing = entries.stream().filter(e -> e.getOperationId().equals(input.operationId())).findFirst();
        if (existing.isPresent()) {
            var entry = existing.get();
            if (entry.getAmount() != input.amount() || !entry.getMethod().equals(input.method().name())
                    || !Objects.equals(entry.getReference(), reference) || !Objects.equals(entry.getRefundOf(), input.refundOf())) {
                throw new DomainException(CommonErrorCode.CONFLICT, "Mã thao tác đã được dùng cho khoản thanh toán khác.");
            }
            return summarize(actor, booking, entries);
        }

        UUID quoteId = booking.getServiceRequestId() == null ? null
                : requests.findById(booking.getServiceRequestId()).map(r -> r.getAcceptedQuotationId()).orElse(null);
        if (input.refundOf() == null) {
            long outstanding = summarize(actor, booking, entries).outstanding();
            if (input.amount() > outstanding || List.of("CANCELLED", "CUSTOMER_NO_SHOW", "CLOSED_UNRESOLVED")
                    .contains(booking.getStatus())) {
                throw new DomainException(CommonErrorCode.CONFLICT, "Khoản thu vượt số tiền còn lại hoặc lịch đã đóng.");
            }
        } else {
            var original = entries.stream().filter(e -> input.refundOf().equals(e.getId()) && e.getRefundOf() == null)
                    .findFirst().orElseThrow(() -> new DomainException(CommonErrorCode.VALIDATION_FAILED,
                            "Chọn khoản thu gốc của lịch này để ghi hoàn tiền."));
            long alreadyRefunded = entries.stream().filter(e -> original.getId().equals(e.getRefundOf()))
                    .mapToLong(BookingPaymentEntity::getAmount).sum();
            if (input.amount() > original.getAmount() - alreadyRefunded || reference == null) {
                throw new DomainException(CommonErrorCode.CONFLICT, "Kiểm tra số tiền hoàn và nhập lý do hoặc mã giao dịch.");
            }
            if (BookingPurpose.DIAGNOSTIC.name().equals(booking.getPurpose()) && quoteId != null) {
                long applied = quotations.findById(quoteId).map(q -> q.getInspectionFeeCredit()).orElse(0L);
                if (net(entries) - input.amount() < applied) {
                    throw new DomainException(CommonErrorCode.CONFLICT,
                            "Khoản hoàn sẽ giảm số tiền khảo sát đã dùng để khấu trừ trong báo giá được duyệt.");
                }
            }
            quoteId = original.getQuotationId();
        }
        payments.saveAndFlush(BookingPaymentEntity.builder().id(UUID.randomUUID()).bookingId(bookingId)
                .serviceRequestId(booking.getServiceRequestId()).quotationId(quoteId).refundOf(input.refundOf())
                .amount(input.amount()).method(input.method().name()).reference(reference).confirmedBy(actor.userId())
                .confirmedAt(Instant.now()).operationId(input.operationId()).build());
        return summarize(actor, booking, entries(bookingId));
    }

    long confirmedInspectionPayment(BookingEntity diagnostic) {
        return diagnostic == null ? 0 : net(entries(diagnostic.getId()));
    }

    static long expectedCharge(BookingEntity booking) {
        return List.of("CANCELLED", "CUSTOMER_NO_SHOW").contains(booking.getStatus()) ? 0 : booking.getQuotedPrice();
    }

    private List<BookingPaymentEntity> entries(UUID bookingId) {
        return payments.findByBookingIdOrderByConfirmedAtAscIdAsc(bookingId);
    }

    private PaymentSummary summarize(ActorContext actor, BookingEntity booking, List<BookingPaymentEntity> entries) {
        long collected = 0;
        long refunded = 0;
        for (var entry : entries) {
            if (entry.getRefundOf() == null) collected = Math.addExact(collected, entry.getAmount());
            else refunded = Math.addExact(refunded, entry.getAmount());
        }
        long expected = expectedCharge(booking);
        return new PaymentSummary(booking.getId(), booking.getPurpose(), "VND", expected, collected,
                refunded, Math.max(0, expected - (collected - refunded)),
                canRecord(actor, booking), entries.stream().map(Payment::from).toList());
    }

    private static long net(List<BookingPaymentEntity> entries) {
        long net = 0;
        for (var entry : entries) {
            net = Math.addExact(net, entry.getRefundOf() == null ? entry.getAmount() : -entry.getAmount());
        }
        return net;
    }

    private static boolean canRecord(ActorContext actor, BookingEntity booking) {
        return actor.mode() == AccessMode.ORGANIZATION
                && Objects.equals(actor.organizationId(), booking.getProviderId())
                && actor.hasOrgRole("ORG_OWNER", "ORG_ADMIN")
                && actor.hasOrgPermission(RbacConstants.PERM_BOOKING_DISPATCH);
    }
}
