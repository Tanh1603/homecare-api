# HomeCare — End-to-End Review & Rating Integration Design

**Date:** 2026-12-15  
**Branches:** `feat/review-rating-integration` across `homecare-api`, `homecare-mobile`, `homecare-web`  
**Approved Architecture:** Option A — Event-driven Transactional Outbox with DB-backed per-target revision serialization

## 1. Confirmed Phase 1 Root Causes

1. **Lost rating updates on broker failure (`review-service`):** `ReviewRatingEventPublisher` uses best-effort `TransactionSynchronization.afterCommit()` + `convertAndSend()` and swallows exceptions. `review-service/application.yml` lacks `publisher-confirm-type: correlated`, `publisher-returns: true`, and `template.mandatory: true`.
2. **Stale DEV projections verified (read-only):**
   - `provider 11111111-1111-1111-1111-111111111111`: 0 `PUBLISHED` reviews (2 `DELETED`) in `review_db`, yet `provider_db` shows `rating_avg=5, review_count=1`.
   - `provider 22222222-2222-2222-2222-222222222222`: 0 reviews in `review_db`, yet `provider_db` shows `rating_avg=4.8, review_count=0`.
3. **Missing Product Rating projection (`commerce-service` & `review-service`):** `ProductEntity` has no `rating_avg`/`review_count`/`rating_calculated_at`/`rating_revision`; product review mutations do not emit rating events.
4. **Missing Summary/Distribution & Rating Filter (`review-service` & `gateway-service`):** No `/summary` endpoints, no `?rating=1..5` filter on public list endpoints, and `gateway-service` only matched `/api/v1/providers/*/service-reviews` (without `/**`), which would misroute `/summary`.
5. **Public Review DTO privacy:** `ReviewResponse` currently exposes `authorProfileId` on public endpoints.
6. **Android Mobile defects:**
   - Wrong Retrofit paths `PATCH/DELETE product-reviews/{reviewId}` (backend is `/api/v1/products/{productId}/reviews/{reviewId}`).
   - `ProviderDetailScreen` and `ProductDetailScreen` swallow exceptions (`catch (_: Exception) {}`), show `"Chưa có đánh giá"` on network errors, use `reviews.size` instead of `pagination.total`, and do not reset state on target switch.
   - Missing rating display on product cards, Product Detail, Service Detail, and Home cards; no `"Chưa có đánh giá"` guard for `reviewCount == 0`.
7. **Web gap:** Admin Reviews + Resync exists; Customer Web does not exist (non-goal); Organization Portal lacks `/org/reviews` workspace.

## 2. Backend Architecture & Contracts

### 2.1 Serialized Aggregate & Transactional Outbox (`review-service`)
- **Migration `V20261215_01__review_outbox_and_rating_aggregates.sql`:**
  - `review_rating_aggregates (target_type, target_id PK, revision BIGINT, rating_avg DOUBLE PRECISION, review_count INT, calculated_at TIMESTAMPTZ)`
  - `review_outbox_events (id UUID PK, aggregate_type, aggregate_id, routing_key, payload_json, status, retry_count, next_attempt_at, created_at, published_at)` + pending index.
  - Composite index on `reviews (target_type, target_id, status, rating, created_at DESC)`.
- **Concurrency guarantee:** Inside the same DB transaction as every review mutation (`create`, `update`, `delete`, `hide`, `restore`) and resync:
  1. `INSERT INTO review_rating_aggregates (...) VALUES (...) ON CONFLICT DO NOTHING`
  2. `SELECT ... FROM review_rating_aggregates WHERE target_type = :type AND target_id = :id FOR UPDATE`
  3. Recompute `AVG(rating), COUNT(*)` for `status = 'PUBLISHED'`.
  4. Increment `revision = revision + 1`, update `rating_avg`, `review_count`, `calculated_at`.
  5. Insert `review_outbox_events` (`PENDING`) with `ratingRevision = revision` and `calculatedAt`.
- **Relay Worker (`ReviewOutboxRelayWorker`):** Reuses `CommerceOutboxRelayWorker` pattern (`CorrelationData` confirm + `confirmation.getReturned() != null` check, retry backoff `min(300s, retry * 15s)`, `MAX_RETRIES = 10` -> `DEAD`).
- **Events:**
  - Provider: `review.rating.updated.v1` (backward compatible, adds `ratingRevision`).
  - Product: `review.product.rating.updated.v1` (`productId`, `ratingAvg`, `reviewCount`, `ratingRevision`, `calculatedAt`).

### 2.2 Projections & Consumers (`provider-service`, `commerce-service`)
- **`provider-service`:** Add `rating_revision BIGINT NOT NULL DEFAULT 0` (`V20261215_01__provider_rating_revision.sql`). Update `updateRatingIfNewer` to fence by `rating_revision` (falling back to `rating_calculated_at` for legacy `revision == 0`).
- **`commerce-service`:** Add `rating_avg`, `review_count`, `rating_calculated_at`, `rating_revision` to `products` (`V20261215_01__product_rating_projection.sql`). Add `ProductReviewRatingConsumer` on `commerce.review.product.rating.q` bound to `review.product.rating.updated.v1` with DLQ. Expose `ratingAvg` and `reviewCount` in `ProductResponse` (catalog & detail DTOs).

### 2.3 Backfill & Reconciliation (`review-service`)
- Keep `POST /api/v1/admin/service-reviews/resync-rating` backward compatible (optional `providerId`, optional `providerIds` to also reset stale projections with 0 reviews). Enqueues durable outbox events via the same serialized lock and triggers immediate best-effort relay flush.
- Add `POST /api/v1/admin/service-reviews/resync-product-rating` (optional `productId`, optional `productIds`) returning `resyncedProducts`, `outboxEnqueued`, `snapshots`.

### 2.4 Summary, Filtering, Privacy & Organization Scope
- `GET /api/v1/providers/{providerId}/service-reviews/summary` (public) -> `{ targetType, targetId, ratingAvg, reviewCount, distribution: {"1":..,"5":..} }`
- `GET /api/v1/products/{productId}/reviews/summary` (public) -> same schema.
- Existing `GET /api/v1/providers/{providerId}/service-reviews` and `GET /api/v1/products/{productId}/reviews` accept optional `@RequestParam Integer rating` (validated `1..5`) and optional `q` search; summary stays independent of list filters.
- **Privacy:** Public `PublicReviewResponse` omits `authorProfileId` and admin metadata (`hiddenBy`, `hiddenReason`, etc.), showing masked/display `authorName` (`"Khách hàng"` if blank) + `verified: true` (backed by real booking/order-line eligibility). Customer-owned endpoints (`create`, `update`, `by-booking`, `eligibility`) keep `ReviewResponse` compatibility.
- **Organization Reviews (`GET /api/v1/org/reviews/service`, `GET /api/v1/org/reviews/products`, plus summaries):** Validates `ActorContext` org membership/RBAC (never trusts `X-Organization-Id` alone), resolves authorized org's `providerId` / verifies product ownership via existing gRPC/service client, returns `PUBLISHED` reviews only without `authorProfileId` or admin metadata, rejects cross-org access with `403`.

## 3. Android Mobile & Web Scope
- **Mobile (`homecare-mobile`):**
  - Fix `ReviewApiService.kt` product review `PATCH/DELETE` paths to `products/{productId}/reviews/{reviewId}`.
  - Centralize `listProviderReviews`, `getProviderReviewSummary`, `listProductReviews`, `getProductReviewSummary`, `create/update/deleteProductReview` in `ReviewRepository`.
  - Add `ratingAvg` & `reviewCount` to `ProductDto`.
  - Reusable `HcRatingSummaryCard`, `HcInlineRatingBadge` (`4,8 (120)` vs `"Chưa có đánh giá"` when `reviewCount == 0`), explicit loading/error+retry/empty/pagination states in `ProviderDetailScreen` & `ProductDetailScreen`, keyed by `targetId` so switching targets never shows stale reviews.
  - Display accurate ratings on Home service cards, Service Catalog, Service Detail (`"Đánh giá đơn vị cung cấp"`), Provider Detail, Product cards (`"Đánh giá sản phẩm"`), Product Detail, and refresh after review mutations.
- **Web (`homecare-web`):**
  - Extend `reviewsHttpApi` with org review list/summary + admin product resync.
  - Add `/org/reviews` (`app/(org)/org/reviews/page.tsx`) + sidebar nav link, with 2 tabs (**Đánh giá dịch vụ** / **Đánh giá sản phẩm**), rating summary + 5-star distribution bar, star filter, search, pagination, product selector, loading/empty/error+retry states. No reply/hide/resync actions for Org.
  - Verify `AdminReviewsPanel` + add Product Rating Resync button alongside Provider Resync.
