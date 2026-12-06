package com.homecare.commerce.repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import com.homecare.commerce.entity.OrderLineEntity;

public interface OrderLineRepository extends JpaRepository<OrderLineEntity, UUID> {
    List<OrderLineEntity> findByOrderId(UUID orderId);
    List<OrderLineEntity> findByOrderIdIn(Collection<UUID> orderIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from OrderLineEntity l where l.id = :id")
    Optional<OrderLineEntity> lockById(@Param("id") UUID id);
}
