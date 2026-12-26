package com.homecare.commerce.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.homecare.commerce.entity.CartItemEntity;

public interface CartItemRepository extends JpaRepository<CartItemEntity, UUID> {
    List<CartItemEntity> findByCartIdOrderByCreatedAtAscIdAsc(UUID cartId);

    Optional<CartItemEntity> findByIdAndCartId(UUID id, UUID cartId);

    void deleteByCartId(UUID cartId);
}
