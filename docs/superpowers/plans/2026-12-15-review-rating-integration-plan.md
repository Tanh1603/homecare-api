# HomeCare — Review & Rating Integration Implementation Plan

**Design Spec:** `docs/superpowers/specs/2026-12-15-review-rating-integration-design.md`  
**Constraint:** Do NOT commit, push, or create PRs (`không commit + PR`). Keep all edits cleanly on `feat/review-rating-integration`.

## Task Order

1. **Common Event Contract (`homecare-api/libs/common-web`)**
   - Add `REVIEW_PRODUCT_RATING_UPDATED = "review.product.rating.updated.v1"` to `DomainEventContracts`.
2. **`review-service` Durable Outbox + Serialized Revision + Product Sync + Summary + Privacy + Org Read**
   - Flyway `V20261215_01__review_outbox_and_rating_aggregates.sql`.
   - `ReviewRatingAggregateEntity`, `ReviewRatingAggregateRepository` (upsert + `SELECT ... FOR UPDATE`).
   - `ReviewOutboxEventEntity`, `ReviewOutboxEventRepository`, `ReviewOutboxRelayWorker` (publisher confirm + mandatory returns + backoff + `DEAD`).
   - Update `ReviewRatingEventPublisher` to enqueue durable outbox events atomically in the active transaction for both `SERVICE_BOOKING` and `PRODUCT_ORDER_LINE`, plus resync for both.
   - Update `ReviewDomainService` so all service & product review mutations enqueue outbox events; add `ratingSummary`, `?rating=1..5` filter, `PublicReviewResponse` (omitting `authorProfileId`), org-scoped endpoints with server-side ownership checks.
   - Update `ReviewController`, `AdminReviewController`, `ReviewSecurityConfig`, `review-service/application.yml`, and `gateway-service/application.yml` (`/**` for provider reviews + `/api/v1/org/reviews/**`).
3. **`provider-service` Revision Fencing**
   - Flyway `V20261215_01__provider_rating_revision.sql`.
   - Update `ProviderEntity`, `ProviderRepository.updateRatingIfNewer`, `ProviderReviewRatingConsumer` to honor `ratingRevision` with fallback to `rating_calculated_at`.
4. **`commerce-service` Product Rating Projection & Consumer**
   - Flyway `V20261215_01__product_rating_projection.sql`.
   - Update `ProductEntity`, `ProductRepository.updateRatingIfNewer`, `CommerceDtos.ProductResponse`, `CommerceDomainService` mapping.
   - Add `ProductReviewRatingConsumer` + queue/DLQ/binding in `CommerceSecurityAndRabbitConfig`.
   - Add gRPC/internal product ownership lookup if needed for Org product review verification (or reuse existing `CommerceService` gRPC!).
5. **Android Mobile (`homecare-mobile`)**
   - Fix `ReviewApiService.kt` product review `PATCH/DELETE` paths + add summary & rating filter params.
   - Expand `ReviewRepository.kt` with read/summary/product-review methods (no swallowed exceptions).
   - Add `ratingAvg`/`reviewCount` to `ProductDto`.
   - Add shared `HcRatingComponents.kt` (`HcInlineRatingBadge`, `HcRatingSummaryCard`).
   - Update `ProviderDetailScreen`, `ProductDetailScreen`, `ServiceDetailScreen`, `ServiceCatalogScreen`, `SuperAppHomeScreen` (featured service & product cards), `ReviewSubmitScreen` / `CustomerActivityViewModel` (refresh on mutation).
6. **Web (`homecare-web`)**
   - Extend `features/reviews/api/reviews.http.ts` for org reviews, summaries, and admin product resync.
   - Add `features/reviews/components/org-reviews-panel.tsx` and `app/(org)/org/reviews/page.tsx` + Org navigation link.
   - Update `AdminReviewsPanel` to also support Product rating resync and clear status feedback.
7. **Regression Tests & Verification**
   - Backend unit + integration tests (`review-service`, `provider-service`, `commerce-service`, including concurrent review test, outbox retry/outage test, duplicate/stale event test, privacy & org authz test).
   - Web Vitest + ESLint + Next.js build.
   - Android unit tests (`.\gradlew.bat test`) + debug APK builds (`assembleCustomerDebug assembleTechnicianDebug`).
   - Run `graphify update .` and report all 12 checklist items with exact evidence.
