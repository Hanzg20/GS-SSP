-- Arke: customers can sign in with a code texted to their phone, to see their orders on any device (2026-12-01,
-- step 2 of "customer accounts" in docs/online_ordering_design.md). Guest ordering stays. Off until a store's
-- login_enabled is set AND the Twilio secrets are there (supabase/functions/arke-login).
--
-- Not Supabase Auth's phone login: that is one setting for the whole project, which the terminals' anonymous
-- sign-in and Cael share (so is its CAPTCHA). These customers never become auth users and get no RLS rights:
-- their session only works in the functions below, and only for the store it was made at.
--
--  * online.customers: a phone number somebody proved, per store. customer_sessions / login_codes keep hashes only.
--  * A phone number on an order is only what was typed, so it alone never shows an order to whoever signs in with
--    that number. An order joins an account when the browser holding its link says so AND its number matches.
--  * Numbers get new owners: a session shows orders from at most 90 days before that sign-in (and everything after).
--  * Codes: 10 minutes, 5 tries, used once. Sending limits: see online_login_start (each text costs money).
-- Roll back: drop the functions, then the tables / columns.

ALTER TABLE online.stores ADD COLUMN IF NOT EXISTS login_enabled BOOLEAN NOT NULL DEFAULT false;

CREATE TABLE IF NOT EXISTS online.customers (
  id            UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  org_id        UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
  phone         TEXT NOT NULL,                -- member_phone() form: 10 digits
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_login_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (org_id, phone)
);

CREATE TABLE IF NOT EXISTS online.customer_sessions (
  id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  customer_id  UUID NOT NULL REFERENCES online.customers(id) ON DELETE CASCADE,
  token_hash   TEXT NOT NULL UNIQUE,          -- sha256 of the browser's random token
  created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_seen_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at   TIMESTAMPTZ NOT NULL DEFAULT now() + interval '180 days'
);
CREATE INDEX IF NOT EXISTS customer_sessions_customer_idx ON online.customer_sessions (customer_id);

CREATE TABLE IF NOT EXISTS online.login_codes (
  id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  org_id      UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
  phone       TEXT NOT NULL,
  code_hash   TEXT NOT NULL,                  -- HMAC, keyed by a server secret: 6 digits alone are quickly guessed
  ip_hash     TEXT,
  tries       SMALLINT NOT NULL DEFAULT 0,
  sms_result  TEXT,                           -- sent | unknown | failed: why
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  expires_at  TIMESTAMPTZ NOT NULL DEFAULT now() + interval '10 minutes',
  closed_at   TIMESTAMPTZ                     -- used, tried too often, or never sent
);
CREATE INDEX IF NOT EXISTS login_codes_created_idx ON online.login_codes (created_at);

ALTER TABLE online.orders ADD COLUMN IF NOT EXISTS customer_id UUID REFERENCES online.customers(id) ON DELETE SET NULL;
CREATE INDEX IF NOT EXISTS online_orders_customer_idx ON online.orders (customer_id, created_at DESC) WHERE customer_id IS NOT NULL;

ALTER TABLE online.customers ENABLE ROW LEVEL SECURITY;
ALTER TABLE online.customer_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE online.login_codes ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON online.customers, online.customer_sessions, online.login_codes FROM anon, authenticated;

-- ---------------------------------------------------------------- for arke-login (service_role) only

CREATE OR REPLACE FUNCTION public.online_login_on(p_slug text)
 RETURNS boolean
 LANGUAGE sql
 STABLE
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT coalesce((SELECT login_enabled FROM online.stores WHERE slug = lower(trim(p_slug))), false);
$function$;

-- A new code (its hash) about to be texted, or why not. Limits: per number 1 a minute and 5 a day (all stores
-- together), per IP 10 an hour (best effort: an IP can be changed), per store 100 and for everybody 300 a day.
CREATE OR REPLACE FUNCTION public.online_login_start(p_slug text, p_phone text, p_code_hash text, p_ip_hash text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_org UUID; v_on BOOLEAN; v_phone TEXT := member_phone(p_phone); v_last TIMESTAMPTZ; v_id UUID;
BEGIN
  SELECT org_id, login_enabled INTO v_org, v_on FROM online.stores WHERE slug = lower(trim(p_slug));
  IF NOT coalesce(v_on, false) THEN RETURN jsonb_build_object('success', false, 'message', 'login_off'); END IF;
  IF v_phone !~ '^[2-9]\d{2}[2-9]\d{6}$' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_phone'); END IF;
  -- One at a time, or requests sent together would all pass the limits.
  PERFORM pg_advisory_xact_lock(hashtext('online_login_start'));
  DELETE FROM online.login_codes WHERE created_at < now() - interval '2 days';
  DELETE FROM online.customer_sessions WHERE expires_at < now();
  SELECT max(created_at) INTO v_last FROM online.login_codes WHERE phone = v_phone;
  IF v_last > now() - interval '1 minute' THEN
    RETURN jsonb_build_object('success', false, 'message', 'wait',
      'seconds', greatest(ceil(extract(epoch FROM v_last + interval '1 minute' - now()))::INT, 1));
  END IF;
  IF (SELECT count(*) FROM online.login_codes WHERE phone = v_phone AND created_at > now() - interval '1 day') >= 5
     OR (p_ip_hash IS NOT NULL AND
         (SELECT count(*) FROM online.login_codes WHERE ip_hash = p_ip_hash AND created_at > now() - interval '1 hour') >= 10) THEN
    RETURN jsonb_build_object('success', false, 'message', 'too_many');
  END IF;
  IF (SELECT count(*) FROM online.login_codes WHERE org_id = v_org AND created_at > now() - interval '1 day') >= 100
     OR (SELECT count(*) FROM online.login_codes WHERE created_at > now() - interval '1 day') >= 300 THEN
    RETURN jsonb_build_object('success', false, 'message', 'busy');
  END IF;
  INSERT INTO online.login_codes (org_id, phone, code_hash, ip_hash)
  VALUES (v_org, v_phone, p_code_hash, p_ip_hash) RETURNING id INTO v_id;
  RETURN jsonb_build_object('success', true, 'id', v_id,
    'store', (SELECT coalesce(nullif(trim(brand_name), ''), name) FROM organizations WHERE id = v_org));
END $function$;

-- What the text's sending came to; a text surely not sent closes its code.
CREATE OR REPLACE FUNCTION public.online_login_sms_result(p_id uuid, p_result text)
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  UPDATE online.login_codes SET sms_result = left(p_result, 200),
         closed_at = CASE WHEN p_result LIKE 'failed%' THEN coalesce(closed_at, now()) ELSE closed_at END
   WHERE id = p_id;
$function$;

-- This browser's orders into [p_customer]'s account: it holds their links, and their number is the proven one.
CREATE OR REPLACE FUNCTION online.claim_orders(p_customer uuid, p_tokens text[])
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  UPDATE online.orders o SET customer_id = c.id
    FROM online.customers c
   WHERE c.id = p_customer AND o.org_id = c.org_id AND o.channel = 'ARKE' AND o.customer_id IS NULL
     AND o.public_token = ANY (p_tokens[1:20]) AND member_phone(o.customer_phone) = c.phone;
$function$;

-- The code's hash matches: the account, and a session whose token (hash given) only the browser has.
CREATE OR REPLACE FUNCTION public.online_login_check(p_id uuid, p_code_hash text, p_token_hash text, p_tokens text[])
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_c online.login_codes%ROWTYPE; v_customer UUID;
BEGIN
  SELECT * INTO v_c FROM online.login_codes WHERE id = p_id FOR UPDATE;
  IF NOT FOUND OR v_c.closed_at IS NOT NULL OR v_c.expires_at <= now() THEN
    RETURN jsonb_build_object('success', false, 'message', 'code_expired');
  END IF;
  IF v_c.code_hash IS DISTINCT FROM p_code_hash THEN
    UPDATE online.login_codes SET tries = tries + 1, closed_at = CASE WHEN tries + 1 >= 5 THEN now() END WHERE id = p_id;
    RETURN jsonb_build_object('success', false, 'message', CASE WHEN v_c.tries + 1 >= 5 THEN 'code_expired' ELSE 'wrong_code' END);
  END IF;
  UPDATE online.login_codes SET closed_at = now() WHERE id = p_id;
  INSERT INTO online.customers (org_id, phone) VALUES (v_c.org_id, v_c.phone)
  ON CONFLICT (org_id, phone) DO UPDATE SET last_login_at = now() RETURNING id INTO v_customer;
  INSERT INTO online.customer_sessions (customer_id, token_hash) VALUES (v_customer, p_token_hash);
  PERFORM online.claim_orders(v_customer, p_tokens);
  RETURN jsonb_build_object('success', true);
END $function$;

-- The phone number a code was sent to (its hash covers the number too).
CREATE OR REPLACE FUNCTION public.online_login_phone(p_id uuid)
 RETURNS text
 LANGUAGE sql
 STABLE
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT phone FROM online.login_codes WHERE id = p_id;
$function$;

-- ---------------------------------------------------------------- for the page (the session token is the credential)

CREATE OR REPLACE FUNCTION online.session_of(p_session text)
 RETURNS online.customer_sessions
 LANGUAGE sql
 STABLE
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT s.* FROM online.customer_sessions s
   WHERE length(p_session) BETWEEN 32 AND 100 AND s.expires_at > now()
     AND s.token_hash = encode(sha256(convert_to(p_session, 'UTF8')), 'hex');
$function$;

CREATE OR REPLACE FUNCTION public.online_claim_orders(p_session text, p_tokens text[])
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT online.claim_orders((online.session_of(p_session)).customer_id, p_tokens);
$function$;

-- The account at this store: its paid orders (like online_order_status, newest first) and points. NULL = signed out.
CREATE OR REPLACE FUNCTION public.online_my_account(p_slug text, p_session text, p_tokens text[] DEFAULT NULL)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online', 'member'
AS $function$
DECLARE v_s online.customer_sessions%ROWTYPE; v_c online.customers%ROWTYPE;
BEGIN
  SELECT * INTO v_s FROM online.session_of(p_session);
  IF v_s.id IS NULL THEN RETURN NULL; END IF;
  SELECT c.* INTO v_c FROM online.customers c JOIN online.stores st ON st.org_id = c.org_id
   WHERE c.id = v_s.customer_id AND st.slug = lower(trim(p_slug));
  IF NOT FOUND THEN RETURN NULL; END IF;
  IF v_s.last_seen_at < now() - interval '1 day' THEN   -- used: kept for another 180 days
    UPDATE online.customer_sessions SET last_seen_at = now(), expires_at = now() + interval '180 days' WHERE id = v_s.id;
  END IF;
  PERFORM online.claim_orders(v_c.id, p_tokens);
  RETURN jsonb_build_object(
    'phone_end', right(v_c.phone, 4),
    'points', (SELECT coalesce((SELECT m.points FROM member.members m WHERE m.org_id = v_c.org_id AND m.phone = v_c.phone), 0)
                 FROM member.settings ms WHERE ms.org_id = v_c.org_id AND ms.enabled),
    'orders', coalesce((
      SELECT jsonb_agg(online_order_status(o.public_token) ORDER BY o.created_at DESC)
        FROM (SELECT x.public_token, x.created_at FROM online.orders x
               WHERE x.customer_id = v_c.id AND x.paid_at IS NOT NULL AND x.created_at > v_s.created_at - interval '90 days'
               ORDER BY x.created_at DESC LIMIT 50) o), '[]'::jsonb));
END $function$;

CREATE OR REPLACE FUNCTION public.online_logout(p_session text)
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  DELETE FROM online.customer_sessions WHERE id = (online.session_of(p_session)).id;
$function$;

-- The menu says whether the store offers it (the live function plus one line; grants stay).
CREATE OR REPLACE FUNCTION public.online_menu(p_slug text)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT jsonb_build_object(
    'store', jsonb_build_object('name', coalesce(nullif(trim(o.brand_name), ''), o.name), 'logo_url', o.logo_url, 'slug', s.slug,
      'open_now', online.open_now(s), 'is_open', s.is_open, 'hours', s.hours, 'timezone', s.timezone,
      'pickup_minutes', s.pickup_minutes, 'address', s.address, 'phone', coalesce(s.phone, o.support_phone),
      'notice', s.notice,
      -- Signing in with a texted code (My orders); arke-login also needs the texting secrets.
      'login', s.login_enabled,
      -- A paid order nobody accepts in this many minutes is cancelled and refunded (refund policy page).
      'accept_minutes', s.accept_minutes,
      -- Store rewards (loyalty points by phone number), when the store has them on.
      'points', (SELECT jsonb_build_object('per_dollar', ms.points_per_dollar, 'reward_points', ms.reward_points, 'reward_cents', ms.reward_cents)
                   FROM member.settings ms WHERE ms.org_id = s.org_id AND ms.enabled),
      'online_pay', EXISTS (SELECT 1 FROM merchant_acquirer_accounts a
                             WHERE a.org_id = s.org_id AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE'),
      -- Ordering ahead: the bookable slots per way of getting the order (empty = none).
      'schedule_days', s.schedule_days,
      'slots', jsonb_build_object('PICKUP', to_jsonb(online.slot_times(s, 'PICKUP')),
                                  'OWN_DELIVERY', to_jsonb(online.slot_times(s, 'OWN_DELIVERY'))),
      -- Delivery: on only with at least one zone; the cheapest fee / lowest minimum for "from $x".
      'delivery', CASE WHEN s.delivery_enabled AND EXISTS (SELECT 1 FROM online.delivery_zones z WHERE z.org_id = s.org_id)
        THEN jsonb_build_object('minutes', s.delivery_minutes,
          'fee_from_cents', (SELECT min(fee_cents) FROM online.delivery_zones z WHERE z.org_id = s.org_id),
          'min_order_from_cents', (SELECT min(min_order_cents) FROM online.delivery_zones z WHERE z.org_id = s.org_id),
          'tax_bps', s.delivery_tax_bps) END),
    'products', coalesce((
      SELECT jsonb_agg(jsonb_build_object(
               'id', p.id, 'name', p.name, 'price_cents', p.price_cents,
               'names', CASE WHEN jsonb_typeof(p.attributes->'name_i18n') = 'object' THEN p.attributes->'name_i18n' END,
               'image_url', p.attributes->>'image_url',
               'category', p.attributes->>'category',
               'description', p.attributes->>'description',
               'ingredients', p.attributes->>'ingredients',
               'allergens', p.attributes->'allergens',
               'dietary', coalesce(p.attributes->'dietary', '[]'::jsonb),
               'spice_level', (p.attributes->>'spice_level')::INT,
               'guide', p.attributes->>'guide',
               'tax_rate_bps', coalesce((p.attributes->>'tax_rate_bps')::INT, 1300),
               'modifier_groups', coalesce(p.attributes->'modifier_groups', '[]'::jsonb),
               'sold_out', coalesce((p.attributes->>'stock_qty')::INT, 1) <= 0)
             ORDER BY p.attributes->>'category' NULLS LAST, p.name)
        FROM products p
       WHERE p.org_id = s.org_id AND p.is_active AND p.vertical_type = 'RETAIL'
         AND coalesce((p.attributes->>'online_hidden')::BOOLEAN, false) = false), '[]'::jsonb))
    FROM online.stores s JOIN organizations o ON o.id = s.org_id
   WHERE s.slug = lower(trim(p_slug))
$function$;

REVOKE ALL ON FUNCTION online.claim_orders(uuid, text[]) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION online.session_of(text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_login_on(text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_login_start(text, text, text, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_login_sms_result(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_login_check(uuid, text, text, text[]) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_login_phone(uuid) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_login_on(text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_login_start(text, text, text, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_login_sms_result(uuid, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_login_check(uuid, text, text, text[]) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_login_phone(uuid) TO service_role;
REVOKE ALL ON FUNCTION public.online_claim_orders(text, text[]) FROM public;
REVOKE ALL ON FUNCTION public.online_my_account(text, text, text[]) FROM public;
REVOKE ALL ON FUNCTION public.online_logout(text) FROM public;
GRANT EXECUTE ON FUNCTION public.online_claim_orders(text, text[]) TO anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_my_account(text, text, text[]) TO anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_logout(text) TO anon, authenticated;
