package com.homecare.commerce.repository;

import java.util.Optional;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.homecare.commerce.entity.PartsClaimOperationEntity;

import jakarta.persistence.LockModeType;

public interface PartsClaimOperationRepository extends JpaRepository<PartsClaimOperationEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from PartsClaimOperationEntity o where o.operationId = :operationId")
    Optional<PartsClaimOperationEntity> lockByOperationId(@Param("operationId") String operationId);
}
