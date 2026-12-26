package com.homecare.commerce.exception;

import org.springframework.http.HttpStatus;

import com.homecare.common.error.ApiErrorCodeContract;

public enum CommerceErrorCode implements ApiErrorCodeContract {
    ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "error.order.not-found", "Order not found."),
    ORDER_LINE_NOT_FOUND(HttpStatus.NOT_FOUND, "error.order-line.not-found", "Order line not found."),
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "error.product.not-found", "Product not found."),
    RETURN_REQUEST_NOT_FOUND(HttpStatus.NOT_FOUND, "error.return-request.not-found", "Return request not found."),
    MIXED_MERCHANT_ORDER(HttpStatus.CONFLICT, "error.order.mixed-merchant", "All order lines in a single order must belong to the same merchant."),
    STOCK_INSUFFICIENT(HttpStatus.CONFLICT, "error.order.insufficient-stock", "Insufficient stock for product."),
    ORDER_INVALID_STATE(HttpStatus.CONFLICT, "error.order.invalid-state", "Order is in an invalid state for this operation."),
    ORDER_QUOTE_EXPIRED(HttpStatus.CONFLICT, "error.order.quote-expired", "Order quote has expired."),
    ORDER_LINE_NOT_DELIVERED(HttpStatus.CONFLICT, "error.order-line.not-delivered", "Only DELIVERED order lines can request a return or exchange."),
    RETURN_QUANTITY_EXCEEDED(HttpStatus.CONFLICT, "error.return.quantity-exceeded", "Requested return quantity exceeds purchased line quantity."),
    RETURN_WINDOW_EXPIRED(HttpStatus.CONFLICT, "error.return.window-expired", "Return window has expired."),
    RETURN_ALREADY_RESOLVED(HttpStatus.CONFLICT, "error.return.already-resolved", "Return request is already resolved."),
    CART_ITEM_NOT_FOUND(HttpStatus.NOT_FOUND, "error.cart.item-not-found", "Cart item not found."),
    MIXED_MERCHANT_CART(HttpStatus.CONFLICT, "error.cart.mixed-merchant", "All items in a cart must belong to the same merchant."),
    CART_VERSION_CONFLICT(HttpStatus.CONFLICT, "error.cart.version-conflict", "Cart was modified by another session. Please refresh and try again."),
    CART_INSTALLATION_INVALID(HttpStatus.CONFLICT, "error.cart.installation-invalid", "Installation offering requires exactly one installable product in the cart."),
    HOUSEHOLD_SERVICE_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "error.commerce.household-unavailable", "Household service is unavailable.");

    private final HttpStatus status;
    private final String messageKey;
    private final String defaultMessage;

    CommerceErrorCode(HttpStatus status, String messageKey, String defaultMessage) {
        this.status = status;
        this.messageKey = messageKey;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public HttpStatus status() {
        return status;
    }

    @Override
    public String messageKey() {
        return messageKey;
    }

    @Override
    public String defaultMessage() {
        return defaultMessage;
    }
}
