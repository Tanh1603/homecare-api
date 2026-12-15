package com.homecare.commerce.repository;

import com.homecare.commerce.entity.ProductEntity;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ProductRepository extends JpaRepository<ProductEntity, UUID> {
    @Query("""
        select p from ProductEntity p where p.status = 'ACTIVE'
        and (:category is null or lower(p.category) = lower(cast(:category as string)))
        and (:q is null or lower(p.name) like lower(concat('%', cast(:q as string), '%')) or lower(p.sku) like lower(concat('%', cast(:q as string), '%')))
        and (:merchantId is null or p.merchantId = :merchantId)
        and (:minPrice is null or p.unitPrice >= :minPrice)
        and (:maxPrice is null or p.unitPrice <= :maxPrice)
        and (:inStock is null or :inStock = false or exists (select i.id from InventoryEntity i where i.productId = p.id and i.availableQty > 0))
        """)
    Page<ProductEntity> search(String category, String q, UUID merchantId,
            Long minPrice, Long maxPrice, Boolean inStock, Pageable pageable);

    @Query("""
        select p from ProductEntity p where (:category is null or lower(p.category) = lower(cast(:category as string)))
        and (:q is null or lower(p.name) like lower(concat('%', cast(:q as string), '%')) or lower(p.sku) like lower(concat('%', cast(:q as string), '%')))
        and (:merchantId is null or p.merchantId = :merchantId)
        and (:minPrice is null or p.unitPrice >= :minPrice)
        and (:maxPrice is null or p.unitPrice <= :maxPrice)
        and (:inStock is null or :inStock = false or exists (select i.id from InventoryEntity i where i.productId = p.id and i.availableQty > 0))
        """)
    Page<ProductEntity> searchIncludingInactive(String category, String q, UUID merchantId,
            Long minPrice, Long maxPrice, Boolean inStock, Pageable pageable);

    boolean existsByIdAndMerchantId(UUID id, UUID merchantId);

    @Query("select p.id from ProductEntity p where p.merchantId = :merchantId order by p.createdAt desc, p.id asc")
    List<UUID> findIdsByMerchantId(@Param("merchantId") UUID merchantId, Pageable pageable);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
        UPDATE products
        SET rating_avg = :ratingAvg,
            review_count = :reviewCount,
            rating_calculated_at = :calculatedAt,
            rating_revision = GREATEST(rating_revision, :ratingRevision)
        WHERE id = :productId
          AND (
            (:ratingRevision > 0 AND rating_revision < :ratingRevision)
            OR (:ratingRevision = 0 AND rating_revision = 0 AND (rating_calculated_at IS NULL OR rating_calculated_at < :calculatedAt))
          )
        """, nativeQuery = true)
    int updateRatingIfNewer(
            @Param("productId") UUID productId,
            @Param("ratingAvg") double ratingAvg,
            @Param("reviewCount") int reviewCount,
            @Param("ratingRevision") long ratingRevision,
            @Param("calculatedAt") Instant calculatedAt);
}
