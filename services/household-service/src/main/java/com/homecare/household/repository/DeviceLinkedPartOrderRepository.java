package com.homecare.household.repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.homecare.household.entity.DeviceLinkedPartOrderEntity;

public interface DeviceLinkedPartOrderRepository extends JpaRepository<DeviceLinkedPartOrderEntity, UUID> {
    Optional<DeviceLinkedPartOrderEntity> findByDeviceIdAndOrderLineId(UUID deviceId, UUID orderLineId);

    List<DeviceLinkedPartOrderEntity> findByDeviceIdOrderByDeliveredAtDesc(UUID deviceId);
}
