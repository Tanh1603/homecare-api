package com.homecare.media.repository;

import com.homecare.media.entity.MediaProcessedEventEntity;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MediaProcessedEventRepository extends JpaRepository<MediaProcessedEventEntity, UUID> {
}
