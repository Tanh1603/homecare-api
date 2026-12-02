-- ==============================================================================
-- Migration: Normalize Supabase Identity vs Customer Profiles
--
-- Goals:
--   1. Keep auth.users as the single identity source for all account types.
--   2. Restrict public.profiles and default CUSTOMER role creation in
--      handle_new_user() to public customer self-registrations only.
--   3. Skip public.profiles + CUSTOMER creation when raw_app_meta_data has
--      account_type = 'MANAGED' (server-provisioned org/tech/admin accounts).
--   4. Update custom_access_token_hook() to resolve user_status cleanly even
--      when a managed user has no public.profiles row (using auth.users ban
--      state and raw_app_meta_data.user_status fallback).
--   5. Provide idempotent activate_customer_profile() for explicit opt-in when
--      an existing managed user intentionally activates Customer capabilities.
-- ==============================================================================

CREATE OR REPLACE FUNCTION public.handle_new_user()
  RETURNS TRIGGER
  LANGUAGE plpgsql
  SECURITY DEFINER
  SET search_path TO 'public'
  AS $function$
DECLARE
    v_account_type TEXT;
    v_customer_role_id UUID;
BEGIN
    v_account_type := COALESCE(
        NULLIF(UPPER(BTRIM(new.raw_app_meta_data->>'account_type')), ''),
        'CUSTOMER'
    );

    -- Server-provisioned managed accounts (Org Owner/Staff, Technician, Admin)
    -- use domain tables in provider-service and must not auto-receive a
    -- customer profile or CUSTOMER role.
    IF v_account_type = 'MANAGED' THEN
        RETURN new;
    END IF;

    -- Public self-registration creates the customer profile and default CUSTOMER role.
    INSERT INTO public.profiles (id, full_name, avatar_url, phone_number)
    VALUES (
        new.id,
        COALESCE(new.raw_user_meta_data->>'full_name', new.raw_user_meta_data->>'name', ''),
        COALESCE(new.raw_user_meta_data->>'avatar_url', ''),
        COALESCE(new.raw_user_meta_data->>'phone_number', new.raw_user_meta_data->>'phone', '')
    )
    ON CONFLICT (id) DO NOTHING;

    SELECT id INTO v_customer_role_id FROM public.roles WHERE code = 'CUSTOMER';
    IF v_customer_role_id IS NOT NULL THEN
        INSERT INTO public.user_roles (user_id, role_id)
        VALUES (new.id, v_customer_role_id)
        ON CONFLICT (user_id, role_id) DO NOTHING;
    END IF;

    RETURN new;
END;
$function$;

CREATE OR REPLACE FUNCTION public.custom_access_token_hook(
  event jsonb
)
  RETURNS jsonb
  LANGUAGE plpgsql
  STABLE
  SECURITY DEFINER
  SET search_path TO 'public', 'auth'
  AS $function$
DECLARE
    v_user_id UUID;
    v_user_roles TEXT[];
    v_permissions TEXT[];
    v_profile_status TEXT;
    v_banned_until TIMESTAMPTZ;
    v_app_user_status TEXT;
    v_effective_status TEXT;
    v_claims JSONB;
BEGIN
    v_user_id := (event->>'user_id')::UUID;
    v_claims := event->'claims';

    -- 1. Optional customer profile status (absent for purely managed accounts)
    SELECT p.status
    INTO v_profile_status
    FROM public.profiles p
    WHERE p.id = v_user_id;

    -- 2. Auth-level suspension status (authoritative across all account types)
    SELECT u.banned_until, u.raw_app_meta_data->>'user_status'
    INTO v_banned_until, v_app_user_status
    FROM auth.users u
    WHERE u.id = v_user_id;

    IF UPPER(COALESCE(v_app_user_status, '')) = 'BANNED'
       OR UPPER(COALESCE(v_profile_status, '')) = 'BANNED' THEN
        v_effective_status := 'BANNED';
    ELSIF (v_banned_until IS NOT NULL AND v_banned_until > now())
       OR UPPER(COALESCE(v_app_user_status, '')) = 'SUSPENDED'
       OR UPPER(COALESCE(v_profile_status, '')) = 'SUSPENDED' THEN
        v_effective_status := 'SUSPENDED';
    ELSE
        v_effective_status := COALESCE(
            NULLIF(UPPER(BTRIM(v_profile_status)), ''),
            NULLIF(UPPER(BTRIM(v_app_user_status)), ''),
            'ACTIVE'
        );
    END IF;

    -- 3. Distinct role codes from public.user_roles
    SELECT array_agg(DISTINCT r.code)
    INTO v_user_roles
    FROM public.user_roles ur
    JOIN public.roles r ON ur.role_id = r.id
    WHERE ur.user_id = v_user_id;

    -- 4. Distinct permission codes via role_permissions
    SELECT array_agg(DISTINCT p.code)
    INTO v_permissions
    FROM public.user_roles ur
    JOIN public.role_permissions rp ON ur.role_id = rp.role_id
    JOIN public.permissions p ON rp.permission_id = p.id
    WHERE ur.user_id = v_user_id;

    IF v_user_roles IS NULL THEN
        v_user_roles := ARRAY[]::TEXT[];
    END IF;

    IF v_permissions IS NULL THEN
        v_permissions := ARRAY[]::TEXT[];
    END IF;

    -- 5. Inject claims into access token JWT
    v_claims := jsonb_set(v_claims, '{user_status}', to_jsonb(v_effective_status));
    v_claims := jsonb_set(v_claims, '{user_roles}', to_jsonb(v_user_roles));
    v_claims := jsonb_set(v_claims, '{permissions}', to_jsonb(v_permissions));

    event := jsonb_set(event, '{claims}', v_claims);
    RETURN event;
END;
$function$;

GRANT EXECUTE ON FUNCTION "public"."custom_access_token_hook"(jsonb) TO "supabase_auth_admin", "service_role";
REVOKE ALL ON FUNCTION "public"."custom_access_token_hook"(jsonb) FROM PUBLIC, "anon", "authenticated";

-- Explicit, idempotent opt-in activation when an existing managed user
-- intentionally activates a Customer profile and CUSTOMER role.
CREATE OR REPLACE FUNCTION public.activate_customer_profile(
  p_user_id UUID DEFAULT NULL,
  p_full_name TEXT DEFAULT NULL,
  p_phone_number TEXT DEFAULT NULL,
  p_avatar_url TEXT DEFAULT NULL
)
  RETURNS UUID
  LANGUAGE plpgsql
  SECURITY DEFINER
  SET search_path TO 'public', 'auth'
  AS $function$
DECLARE
    v_target_user_id UUID;
    v_meta JSONB;
    v_banned_until TIMESTAMPTZ;
    v_app_user_status TEXT;
    v_customer_role_id UUID;
BEGIN
    v_target_user_id := COALESCE(p_user_id, auth.uid());
    IF v_target_user_id IS NULL THEN
        RAISE EXCEPTION 'Target user ID is required' USING ERRCODE = '22023';
    END IF;

    SELECT u.raw_user_meta_data, u.banned_until, u.raw_app_meta_data->>'user_status'
    INTO v_meta, v_banned_until, v_app_user_status
    FROM auth.users u
    WHERE u.id = v_target_user_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'Auth user % not found', v_target_user_id USING ERRCODE = 'P0002';
    END IF;

    IF (v_banned_until IS NOT NULL AND v_banned_until > now())
       OR UPPER(COALESCE(v_app_user_status, '')) IN ('SUSPENDED', 'BANNED') THEN
        RAISE EXCEPTION 'Cannot activate customer profile for suspended or banned user' USING ERRCODE = '42501';
    END IF;

    INSERT INTO public.profiles (id, full_name, avatar_url, phone_number, status)
    VALUES (
        v_target_user_id,
        COALESCE(NULLIF(BTRIM(p_full_name), ''), v_meta->>'full_name', v_meta->>'name', ''),
        COALESCE(NULLIF(BTRIM(p_avatar_url), ''), v_meta->>'avatar_url', ''),
        COALESCE(NULLIF(BTRIM(p_phone_number), ''), v_meta->>'phone_number', v_meta->>'phone', ''),
        'ACTIVE'
    )
    ON CONFLICT (id) DO NOTHING;

    SELECT id INTO v_customer_role_id FROM public.roles WHERE code = 'CUSTOMER';
    IF v_customer_role_id IS NOT NULL THEN
        INSERT INTO public.user_roles (user_id, role_id)
        VALUES (v_target_user_id, v_customer_role_id)
        ON CONFLICT (user_id, role_id) DO NOTHING;
    END IF;

    RETURN v_target_user_id;
END;
$function$;

REVOKE ALL ON FUNCTION "public"."activate_customer_profile"(UUID, TEXT, TEXT, TEXT) FROM PUBLIC, "anon", "authenticated";
GRANT EXECUTE ON FUNCTION "public"."activate_customer_profile"(UUID, TEXT, TEXT, TEXT) TO "service_role";
