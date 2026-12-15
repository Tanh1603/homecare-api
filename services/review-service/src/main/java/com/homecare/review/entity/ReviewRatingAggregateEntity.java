package com.homecare.review.entity;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EmbeddedId;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(name = "review_rating_aggregates")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class ReviewRatingAggregateEntity {

    @EmbeddedId
    private AggregateKey id;

    @Column(name = "revision", nullable = false)
    private long revision;

    @Column(name = "rating_avg", nullable = false)
    private double ratingAvg;

    @Column(name = "review_count", nullable = false)
    private int reviewCount;

    @Column(name = "calculated_at", nullable = false)
    private Instant calculatedAt;

    @Embeddable
    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class AggregateKey implements Serializable {
        @Column(name = "target_type", nullable = false, length = 40)
        private String targetType;

        @Column(name = "target_id", nullable = false)
        private UUID targetId;
    }
}
