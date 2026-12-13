package com.homecare.booking.entity;

import java.util.Locale;

public enum AssignmentStatus {
    UNASSIGNED,
    PLANNED,
    OFFERED,
    COMMITTED,
    REASSIGNING,
    UNFULFILLABLE;

    public boolean isAcceptableOffer() {
        return this == OFFERED;
    }

    public boolean isDeclinable() {
        return this == OFFERED || this == COMMITTED;
    }

    public static AssignmentStatus fromNullable(String raw) {
        if (raw == null || raw.isBlank()) {
            return UNASSIGNED;
        }
        try {
            return valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            return UNASSIGNED;
        }
    }
}
