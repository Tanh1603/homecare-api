package com.homecare.household.repository;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.homecare.household.entity.WarrantyRefundReceipt;
import jakarta.persistence.LockModeType;

public interface WarrantyRefundReceiptRepository extends JpaRepository<WarrantyRefundReceipt, UUID> {
    @Modifying
    @Query(value = "insert into warranty_refund_receipts (order_line_id, order_id) values (:line, :order) on conflict do nothing",
            nativeQuery = true)
    void ensureLine(@Param("line") UUID line, @Param("order") UUID order);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    WarrantyRefundReceipt findByOrderLineId(UUID orderLineId);
}
