package com.homecare.provider.entity;

import java.util.UUID;

public record OfferingMediaItem(
        UUID mediaId,
        String url,
        int displayOrder) {}
