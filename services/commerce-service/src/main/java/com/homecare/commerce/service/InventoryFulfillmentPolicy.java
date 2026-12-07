package com.homecare.commerce.service;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE)
public final class InventoryFulfillmentPolicy {

    public static boolean shouldDecrement(String partSource) {
        return !"CUSTOMER_SUPPLIED".equalsIgnoreCase(partSource);
    }
}
