-- ==============================================================================
-- Reversible Cleanup: Remove Redundant public.profiles (and optional auto
-- CUSTOMER role) for Verified Managed-Only Accounts
--
-- Prerequisites:
--   1. Deploy migration 20261202103000_normalize_identity_and_customer_profiles.sql
--      plus backend/web/mobile application changes FIRST.
--   2. Run dry_run_profile_reconciliation.sql.
--   3. Cross-check CANDIDATE_MANAGED_WITH_AUTO_CUSTOMER_ROLE_VERIFY_ACTIVITY
--      IDs against microservice databases (booking, commerce, payment, warranty)
--      and exclude any user with real customer history (or convert their record
--      to genuine multi-role).
--
-- Behavior:
--   * Backfills raw_app_meta_data.account_type = 'MANAGED' on managed-only users.
--   * Archives every removed public.profiles row and CUSTOMER user_roles row
--     into public._reconciled_managed_profiles_archive and
--     public._reconciled_managed_customer_roles_archive before deletion.
--   * By default cleans ONLY accounts holding managed roles WITHOUT CUSTOMER
--     role (SAFE_MANAGED_ONLY_NO_CUSTOMER_ROLE). Confirmed non-customer-active
--     user IDs from step 3 can be passed in an allowlist CTE if needed.
-- ==============================================================================

BEGIN;

CREATE TABLE IF NOT EXISTS public._reconciled_managed_profiles_archive (
    id UUID PRIMARY KEY,
    full_name TEXT,
    avatar_url TEXT,
    phone_number TEXT,
    date_of_birth DATE,
    gender VARCHAR(20),
    address TEXT,
    status TEXT,
    created_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ,
    reconciled_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

ALTER TABLE public._reconciled_managed_profiles_archive ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public._reconciled_managed_profiles_archive FROM PUBLIC, anon, authenticated;

CREATE TABLE IF NOT EXISTS public._reconciled_managed_customer_roles_archive (
    user_id UUID NOT NULL,
    role_id UUID NOT NULL,
    assigned_at TIMESTAMPTZ,
    reconciled_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, role_id)
);

ALTER TABLE public._reconciled_managed_customer_roles_archive ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON TABLE public._reconciled_managed_customer_roles_archive FROM PUBLIC, anon, authenticated;

-- Explicitly verified non-customer-active multi-role IDs from dry-run + service DB
-- verification can be listed here (empty by default for maximum safety).
CREATE TEMP TABLE _verified_managed_only_with_legacy_customer (
    user_id UUID PRIMARY KEY
) ON COMMIT DROP;

WITH role_summary AS (
    SELECT
        ur.user_id,
        bool_or(r.code = 'CUSTOMER') AS has_customer_role,
        bool_or(r.code IN ('ADMIN', 'ORGANIZATION', 'TECHNICIAN')) AS has_managed_role
    FROM public.user_roles ur
    JOIN public.roles r ON r.id = ur.role_id
    GROUP BY ur.user_id
),
target_managed_users AS (
    SELECT rs.user_id
    FROM role_summary rs
    WHERE rs.has_managed_role
      AND (
          NOT rs.has_customer_role
          OR EXISTS (
              SELECT 1
              FROM _verified_managed_only_with_legacy_customer v
              WHERE v.user_id = rs.user_id
          )
      )
),
mark_managed AS (
    UPDATE auth.users u
    SET raw_app_meta_data = COALESCE(u.raw_app_meta_data, '{}'::jsonb)
            || '{"account_type":"MANAGED"}'::jsonb
            || CASE
                 WHEN UPPER(COALESCE(p.status, '')) IN ('SUSPENDED', 'BANNED')
                      AND COALESCE(u.raw_app_meta_data->>'user_status', '') = ''
                   THEN jsonb_build_object('user_status', UPPER(p.status))
                 ELSE '{}'::jsonb
               END,
        updated_at = now()
    FROM target_managed_users t
    LEFT JOIN public.profiles p ON p.id = t.user_id
    WHERE u.id = t.user_id
      AND (
          COALESCE(u.raw_app_meta_data->>'account_type', '') <> 'MANAGED'
          OR (
              UPPER(COALESCE(p.status, '')) IN ('SUSPENDED', 'BANNED')
              AND COALESCE(u.raw_app_meta_data->>'user_status', '') = ''
          )
      )
),
archive_profiles AS (
    INSERT INTO public._reconciled_managed_profiles_archive (
        id, full_name, avatar_url, phone_number, date_of_birth, gender, address, status, created_at, updated_at
    )
    SELECT p.id, p.full_name, p.avatar_url, p.phone_number, p.date_of_birth, p.gender, p.address, p.status, p.created_at, p.updated_at
    FROM public.profiles p
    JOIN target_managed_users t ON t.user_id = p.id
    ON CONFLICT (id) DO NOTHING
),
archive_customer_roles AS (
    INSERT INTO public._reconciled_managed_customer_roles_archive (
        user_id, role_id, assigned_at
    )
    SELECT ur.user_id, ur.role_id, ur.assigned_at
    FROM public.user_roles ur
    JOIN public.roles r ON r.id = ur.role_id
    JOIN target_managed_users t ON t.user_id = ur.user_id
    JOIN _verified_managed_only_with_legacy_customer v ON v.user_id = ur.user_id
    WHERE r.code = 'CUSTOMER'
    ON CONFLICT (user_id, role_id) DO NOTHING
),
delete_legacy_customer_roles AS (
    DELETE FROM public.user_roles ur
    USING public.roles r, target_managed_users t, _verified_managed_only_with_legacy_customer v
    WHERE ur.role_id = r.id
      AND ur.user_id = t.user_id
      AND ur.user_id = v.user_id
      AND r.code = 'CUSTOMER'
)
DELETE FROM public.profiles p
USING target_managed_users t
WHERE p.id = t.user_id;

COMMIT;

-- ==============================================================================
-- ROLLBACK PROCEDURE (run inside BEGIN; ... COMMIT; if restoration is needed):
--
-- INSERT INTO public.profiles (
--     id, full_name, avatar_url, phone_number, date_of_birth, gender, address, status, created_at, updated_at
-- )
-- SELECT id, full_name, avatar_url, phone_number, date_of_birth, gender, address, status, created_at, updated_at
-- FROM public._reconciled_managed_profiles_archive
-- ON CONFLICT (id) DO NOTHING;
--
-- INSERT INTO public.user_roles (user_id, role_id, assigned_at)
-- SELECT user_id, role_id, assigned_at
-- FROM public._reconciled_managed_customer_roles_archive
-- ON CONFLICT (user_id, role_id) DO NOTHING;
-- ==============================================================================
