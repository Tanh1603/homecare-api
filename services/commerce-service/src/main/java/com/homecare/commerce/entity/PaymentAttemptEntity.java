package com.homecare.commerce.entity;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "payment_attempts", indexes = @Index(name = "uq_attempts_buyer_order_key",
        columnList = "buyer_profile_id, order_id, idempotency_key", unique = true))
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PaymentAttemptEntity {

    @Id
    private UUID id;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Column(name = "request_fingerprint", length = 64)
    private String requestFingerprint;

    @Column(name = "buyer_profile_id")
    private String buyerProfileId;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "txn_ref", nullable = false, unique = true)
    private String txnRef;

    @Column(nullable = false)
    private String provider;

    @Column(nullable = false)
    private long amount;

    @Column(nullable = false)
    private String status;

    @Column(name = "payment_url", length = 2000)
    private String paymentUrl;

    @Column(name = "response_code")
    private String responseCode;

    @Column(name = "vnp_transaction_no", length = 64)
    private String vnpTransactionNo;

    @Column(name = "vnp_bank_tran_no", length = 64)
    private String vnpBankTranNo;

    @Column(name = "vnp_bank_code", length = 32)
    private String vnpBankCode;

    @Column(name = "vnp_pay_date", length = 32)
    private String vnpPayDate;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
