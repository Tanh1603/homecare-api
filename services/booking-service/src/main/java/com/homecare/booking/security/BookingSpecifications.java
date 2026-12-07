package com.homecare.booking.security;

import com.homecare.booking.entity.BookingEntity;
import jakarta.persistence.criteria.Predicate;
import java.util.ArrayList;
import java.util.List;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.springframework.data.jpa.domain.Specification;

/**
 * JPA Specifications enforcing {@link BookingReadScope} at the database query level.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class BookingSpecifications {

    public static Specification<BookingEntity> withScope(BookingReadScope scope, String status, String purpose, Boolean historical) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            if (!scope.globalAdmin()) {
                List<Predicate> visibilityOr = new ArrayList<>();
                if (scope.requesterProfileId() != null) {
                    visibilityOr.add(cb.equal(root.get("requesterProfileId"), scope.requesterProfileId()));
                }
                if (scope.assignedTechnicianProfileId() != null) {
                    Predicate techMatch = cb.equal(
                            root.get("assignedTechnicianProfileId"), scope.assignedTechnicianProfileId());
                    if (scope.organizationId() != null) {
                        visibilityOr.add(cb.and(
                                techMatch, cb.equal(root.get("providerId"), scope.organizationId())));
                    } else {
                        visibilityOr.add(techMatch);
                    }
                }
                if (scope.includeOrganizationBookings() && scope.organizationId() != null) {
                    visibilityOr.add(cb.equal(root.get("providerId"), scope.organizationId()));
                }
                if (visibilityOr.isEmpty()) {
                    predicates.add(cb.disjunction());
                } else {
                    predicates.add(cb.or(visibilityOr.toArray(Predicate[]::new)));
                }
            } else if (scope.organizationId() != null) {
                predicates.add(cb.equal(root.get("providerId"), scope.organizationId()));
            }

            if (status != null && !status.isBlank()) {
                predicates.add(cb.equal(root.get("status"), status));
            }

            if (purpose != null) predicates.add(cb.equal(root.get("purpose"), purpose));
            if (historical != null) {
                Predicate terminal = root.get("status").in(
                        "COMPLETED", "ACCEPTED", "CANCELLED", "CUSTOMER_NO_SHOW", "CLOSED_UNRESOLVED");
                predicates.add(historical ? terminal : cb.not(terminal));
            }
            return cb.and(predicates.toArray(Predicate[]::new));
        };
    }
}
