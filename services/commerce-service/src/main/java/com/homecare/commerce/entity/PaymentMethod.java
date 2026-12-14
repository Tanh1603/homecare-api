package com.homecare.commerce.entity;

import com.homecare.common.error.CommonErrorCode;
import com.homecare.common.error.DomainException;

public enum PaymentMethod {
    VNPAY,
    COD;

    public static PaymentMethod fromNullable(String raw) {
        if (raw == null || raw.isBlank()) {
            return VNPAY;
        }
        String normalized = raw.trim().toUpperCase();
        for (PaymentMethod method : values()) {
            if (method.name().equals(normalized)) {
                return method;
            }
        }
        throw new DomainException(CommonErrorCode.VALIDATION_FAILED, "Unsupported paymentMethod: " + raw);
    }
}
