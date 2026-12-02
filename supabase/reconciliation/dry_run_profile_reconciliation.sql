-- ==============================================================================
-- Dry-Run Diagnostic: Historical Identity & Customer Profile Reconciliation
--
-- Read-only inspection script for the Supabase Postgres database.
-- Categorizes all users that currently have a public.profiles row so operators
-- can verify candidate managed accounts before removing redundant rows.
--
-- IMPORTANT: Customer activity (bookings, product orders, payments, warranty
-- claims, reviews) lives in dedicated microservice PostgreSQL databases
-- (booking_db, commerce_db, payment_db, warranty_db). Before executing
-- cleanup_redundant_managed_profiles.sql on a live environment, cross-check
-- every CANDIDATE_REDUNDANT_MANAGED user_id against those databases:
--   * booking-service:  SELECT DISTINCT customer_id FROM service_requests;
--   * commerce-service: SELECT DISTINCT customer_id FROM orders;
--   * commerce-service: SELECT DISTINCT user_id FROM carts;
--   * payment-service:  SELECT DISTINCT payer_id FROM payments;
-- ==============================================================================

WITH role_summary AS (
    SELECT
        ur.user_id,
        array_agg(DISTINCT r.code ORDER BY r.code) AS role_codes,
        bool_or(r.code = 'CUSTOMER') AS has_customer_role,
        bool_or(r.code IN ('ADMIN', 'ORGANIZATION', 'TECHNICIAN')) AS has_managed_role
    FROM public.user_roles ur
    JOIN public.roles r ON r.id = ur.role_id
    GROUP BY ur.user_id
)
SELECT
    u.id AS user_id,
    u.email,
    u.created_at AS auth_created_at,
    u.raw_app_meta_data->>'account_type' AS account_type,
    p.status AS profile_status,
    COALESCE(p.phone_number, '') AS profile_phone,
    COALESCE(rs.role_codes, ARRAY[]::TEXT[]) AS roles,
    CASE
        WHEN COALESCE(rs.has_managed_role, false) AND NOT COALESCE(rs.has_customer_role, false)
            THEN 'SAFE_MANAGED_ONLY_NO_CUSTOMER_ROLE'
        WHEN COALESCE(rs.has_managed_role, false) AND COALESCE(rs.has_customer_role, false)
            THEN 'CANDIDATE_MANAGED_WITH_AUTO_CUSTOMER_ROLE_VERIFY_ACTIVITY'
        WHEN COALESCE(rs.has_customer_role, false)
            THEN 'KEEP_CUSTOMER_ACCOUNT'
        ELSE 'UNASSIGNED_PROFILE_REVIEW_MANUALLY'
    END AS reconciliation_classification
FROM auth.users u
JOIN public.profiles p ON p.id = u.id
LEFT JOIN role_summary rs ON rs.user_id = u.id
ORDER BY reconciliation_classification, u.created_at ASC;

-- Summary counts by classification
WITH role_summary AS (
    SELECT
        ur.user_id,
        bool_or(r.code = 'CUSTOMER') AS has_customer_role,
        bool_or(r.code IN ('ADMIN', 'ORGANIZATION', 'TECHNICIAN')) AS has_managed_role
    FROM public.user_roles ur
    JOIN public.roles r ON r.id = ur.role_id
    GROUP BY ur.user_id
),
classified AS (
    SELECT
        CASE
            WHEN COALESCE(rs.has_managed_role, false) AND NOT COALESCE(rs.has_customer_role, false)
                THEN 'SAFE_MANAGED_ONLY_NO_CUSTOMER_ROLE'
            WHEN COALESCE(rs.has_managed_role, false) AND COALESCE(rs.has_customer_role, false)
                THEN 'CANDIDATE_MANAGED_WITH_AUTO_CUSTOMER_ROLE_VERIFY_ACTIVITY'
            WHEN COALESCE(rs.has_customer_role, false)
                THEN 'KEEP_CUSTOMER_ACCOUNT'
            ELSE 'UNASSIGNED_PROFILE_REVIEW_MANUALLY'
        END AS reconciliation_classification
    FROM auth.users u
    JOIN public.profiles p ON p.id = u.id
    LEFT JOIN role_summary rs ON rs.user_id = u.id
)
SELECT reconciliation_classification, COUNT(*) AS row_count
FROM classified
GROUP BY reconciliation_classification
ORDER BY row_count DESC;
