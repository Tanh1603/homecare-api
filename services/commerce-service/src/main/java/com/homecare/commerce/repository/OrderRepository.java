package com.homecare.commerce.repository;

import static jakarta.persistence.LockModeType.PESSIMISTIC_WRITE;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import com.homecare.commerce.entity.OrderEntity;

public interface OrderRepository extends JpaRepository<OrderEntity, UUID>, JpaSpecificationExecutor<OrderEntity> {
    Optional<OrderEntity> findByBuyerProfileIdAndIdempotencyKey(String buyer, String key);

    @Lock(PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.id = :id")
    Optional<OrderEntity> lockById(UUID id);

    Page<OrderEntity> findByStatusAndQuoteExpiresAtBefore(String status, Instant now, Pageable pageable);

    Page<OrderEntity> findByStatusAndPaymentMethodAndQuoteExpiresAtBefore(
            String status, String paymentMethod, Instant now, Pageable pageable);
}
