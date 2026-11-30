-- Uber Eats step 5b (2026-11-29, docs/uber_eats_design.md): a merchant connects its own Uber stores from Cael.
--
-- Cael "Connect Uber Eats" -> the merchant signs in at Uber -> back on Cael's /uber/callback -> ubereats-connect
-- swaps the code for the merchant's token, lists its stores, and activates our app on the ones picked.
-- * state is one-time, 15 minutes, and only the Cael user who started may finish: a link started by one person
--   and approved by another merchant connects nothing.
-- * The merchant's token stays in online.uber_connects, at most 30 minutes, and never reaches a browser.
-- * What a store's integration is comes only from reading Uber's pos_data (uber_stores.integration), never from a
--   webhook's body (store.provisioned / store.deprovisioned have no published payload).
-- * Merchants see it once platform_settings 'uber_connect_live' is true (Uber must grant eats.pos_provisioning
--   first); until then sys admins only.

BEGIN;

ALTER TABLE online.uber_stores
  ADD COLUMN IF NOT EXISTS integration            TEXT CHECK (integration IN ('CONNECTING', 'PENDING', 'ACTIVE', 'NOT_MANAGER', 'OFF')),
  ADD COLUMN IF NOT EXISTS integration_checked_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS connected_at           TIMESTAMPTZ;
COMMENT ON COLUMN online.uber_stores.integration IS
  'Uber pos_data as last read. CONNECTING = asked, not confirmed by Uber yet; PENDING = on, Uber waits for a step of ours (a menu upload) before sending orders; ACTIVE = on and we take its orders; NOT_MANAGER = on, but another app takes its orders; OFF = not connected. NULL = linked by a sys admin, not read yet.';

CREATE TABLE IF NOT EXISTS online.uber_connects (
  id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  state_hash       TEXT NOT NULL UNIQUE,          -- SHA-256 of the state in the link; the state itself isn't kept
  user_id          UUID NOT NULL,
  org_id           UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
  env              TEXT NOT NULL CHECK (env IN ('sandbox', 'production')),
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  used_at          TIMESTAMPTZ,
  access_token     TEXT,                          -- the merchant's; gone when finished or after 30 minutes
  token_expires_at TIMESTAMPTZ,
  stores           JSONB                          -- the stores Uber listed for that merchant: only these can be activated
);
COMMENT ON TABLE online.uber_connects IS 'Uber Eats: a merchant connecting its stores from Cael, one row per try (service_role only, deleted after a day).';
ALTER TABLE online.uber_connects ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON online.uber_connects FROM public, anon, authenticated;

-- pg_cron, every 5 minutes: merchant tokens past their time, and old tries.
CREATE OR REPLACE FUNCTION online.uber_connects_clean() RETURNS VOID
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  DELETE FROM online.uber_connects WHERE created_at < now() - interval '1 day';
  UPDATE online.uber_connects SET access_token = NULL WHERE access_token IS NOT NULL AND token_expires_at < now();
$$;
REVOKE ALL ON FUNCTION online.uber_connects_clean() FROM public, anon, authenticated;
SELECT cron.schedule('uber-connects-clean', '*/5 * * * *', 'SELECT online.uber_connects_clean()');

-- ---------------------------------------------------------------- ubereats-connect (service_role)

CREATE OR REPLACE FUNCTION public.online_uber_connect_start(p_state_hash TEXT, p_user UUID, p_org UUID, p_env TEXT)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  INSERT INTO online.uber_connects (state_hash, user_id, org_id, env) VALUES (p_state_hash, p_user, p_org, p_env)
$$;

-- The state is used up by its own user only (somebody else's try doesn't burn it); NULL = not valid.
CREATE OR REPLACE FUNCTION public.online_uber_connect_take(p_state_hash TEXT, p_user UUID, p_env TEXT)
RETURNS JSONB LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  UPDATE online.uber_connects c SET used_at = now()
   WHERE c.state_hash = p_state_hash AND c.user_id = p_user AND c.env = p_env AND c.used_at IS NULL
     AND c.created_at > now() - interval '15 minutes'
  RETURNING jsonb_build_object('id', c.id, 'org_id', c.org_id,
                               'org_name', (SELECT o.name FROM organizations o WHERE o.id = c.org_id))
$$;

CREATE OR REPLACE FUNCTION public.online_uber_connect_save(p_id UUID, p_token TEXT, p_expires_in INT, p_stores JSONB)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  UPDATE online.uber_connects
     SET access_token = p_token, stores = p_stores,
         token_expires_at = now() + make_interval(secs => least(greatest(coalesce(p_expires_in, 0), 0), 1800))
   WHERE id = p_id
$$;

CREATE OR REPLACE FUNCTION public.online_uber_connect_get(p_id UUID, p_user UUID, p_env TEXT)
RETURNS JSONB LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT jsonb_build_object('org_id', org_id, 'access_token', access_token, 'stores', stores)
    FROM online.uber_connects
   WHERE id = p_id AND user_id = p_user AND env = p_env AND access_token IS NOT NULL AND token_expires_at > now()
$$;

CREATE OR REPLACE FUNCTION public.online_uber_connect_finish(p_id UUID, p_user UUID)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  UPDATE online.uber_connects SET access_token = NULL WHERE id = p_id AND user_id = p_user
$$;

-- Which of these Uber stores are linked already: {uber id: org id}.
CREATE OR REPLACE FUNCTION public.online_uber_links_of(p_ids TEXT[])
RETURNS JSONB LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT coalesce(jsonb_object_agg(uber_store_id, org_id), '{}'::jsonb) FROM online.uber_stores WHERE uber_store_id = ANY (p_ids)
$$;

-- Linked BEFORE Uber is asked, so an order sent the moment Uber says yes isn't an unknown store's.
CREATE OR REPLACE FUNCTION public.online_uber_connect_link(p_org UUID, p_uber_store_id TEXT, p_name TEXT, p_user UUID)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_n INT; v_org UUID;
BEGIN
  INSERT INTO online.uber_stores (uber_store_id, org_id, name, created_by, integration)
  VALUES (p_uber_store_id, p_org, nullif(left(trim(coalesce(p_name, '')), 80), ''), p_user, 'CONNECTING')
  ON CONFLICT (uber_store_id) DO NOTHING;
  GET DIAGNOSTICS v_n = ROW_COUNT;
  SELECT org_id INTO v_org FROM online.uber_stores WHERE uber_store_id = p_uber_store_id;
  IF v_org IS DISTINCT FROM p_org THEN RETURN jsonb_build_object('success', false, 'message', 'linked_elsewhere'); END IF;
  RETURN jsonb_build_object('success', true, 'created', v_n > 0);
END $$;

-- Uber said no: a link made just for this goes away again (never one that was there before, or got confirmed).
CREATE OR REPLACE FUNCTION public.online_uber_connect_unlink(p_org UUID, p_uber_store_id TEXT)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  DELETE FROM online.uber_stores WHERE uber_store_id = p_uber_store_id AND org_id = p_org AND integration = 'CONNECTING'
$$;

-- What Uber's pos_data says now.
CREATE OR REPLACE FUNCTION public.online_uber_integration_set(p_uber_store_id TEXT, p_integration TEXT)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  UPDATE online.uber_stores
     SET integration = p_integration, integration_checked_at = now(),
         connected_at = CASE WHEN p_integration = 'OFF' THEN NULL
                             WHEN p_integration IN ('PENDING', 'ACTIVE', 'NOT_MANAGER') THEN coalesce(connected_at, now())
                             ELSE connected_at END
   WHERE uber_store_id = p_uber_store_id
$$;

-- Uber orders this store still has to handle: once disconnected we couldn't accept or cancel them any more.
CREATE OR REPLACE FUNCTION public.online_uber_open_orders(p_org UUID)
RETURNS INT LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT count(*)::int FROM online.orders
   WHERE org_id = p_org AND channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY')
     AND (created_at > now() - interval '24 hours' OR scheduled_for > now() - interval '4 hours')
$$;

CREATE OR REPLACE FUNCTION public.online_uber_connect_audit(p_user UUID, p_org UUID, p_action TEXT, p_uber_store_id TEXT, p_details JSONB)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  INSERT INTO audit_logs (actor_profile_id, org_id, action, target_table, target_id, details)
  VALUES (p_user, p_org, p_action, 'online.uber_stores', p_uber_store_id, p_details)
$$;

CREATE OR REPLACE FUNCTION public.online_uber_connect_live()
RETURNS BOOLEAN LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT coalesce((SELECT value = 'true'::jsonb FROM platform_settings WHERE key = 'uber_connect_live'), false)
$$;

DO $$
DECLARE f TEXT;
BEGIN
  FOREACH f IN ARRAY ARRAY[
    'online_uber_connect_start(TEXT, UUID, UUID, TEXT)', 'online_uber_connect_take(TEXT, UUID, TEXT)',
    'online_uber_connect_save(UUID, TEXT, INT, JSONB)', 'online_uber_connect_get(UUID, UUID, TEXT)',
    'online_uber_connect_finish(UUID, UUID)', 'online_uber_links_of(TEXT[])',
    'online_uber_connect_link(UUID, TEXT, TEXT, UUID)', 'online_uber_connect_unlink(UUID, TEXT)',
    'online_uber_integration_set(TEXT, TEXT)', 'online_uber_open_orders(UUID)',
    'online_uber_connect_audit(UUID, UUID, TEXT, TEXT, JSONB)', 'online_uber_connect_live()'] LOOP
    EXECUTE 'REVOKE ALL ON FUNCTION public.' || f || ' FROM public, anon, authenticated';
    EXECUTE 'GRANT EXECUTE ON FUNCTION public.' || f || ' TO service_role';
  END LOOP;
END $$;

-- ---------------------------------------------------------------- a disconnected store is left alone

-- Ourea's pause button, menu uploads and sold-out updates: Uber refuses them for a store that is OFF.
CREATE OR REPLACE FUNCTION public.online_uber_org_stores(p_org UUID)
RETURNS JSONB LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT coalesce(jsonb_agg(jsonb_build_object('id', uber_store_id, 'name', name) ORDER BY created_at, uber_store_id), '[]'::jsonb)
    FROM online.uber_stores WHERE org_id = p_org AND coalesce(integration, '') NOT IN ('OFF', 'CONNECTING')
$$;

CREATE OR REPLACE VIEW online.uber_menu_due_v AS
  SELECT s.uber_store_id, s.org_id FROM online.uber_stores s
   WHERE s.menu_sync AND s.menu_dirty_at IS NOT NULL AND s.menu_dirty_at < now() - interval '1 minute'
     AND coalesce(s.integration, '') NOT IN ('OFF', 'CONNECTING')
     AND (s.menu_claimed_at IS NULL OR s.menu_claimed_at < now() - interval '3 minutes')
     AND online.uber_retry_ok(s.menu_tries, s.menu_last_try_at);
CREATE OR REPLACE VIEW online.uber_items_due_v AS
  SELECT i.uber_store_id, i.product_id, i.sold_out, i.queued_at FROM online.uber_item_sync i
    JOIN online.uber_stores s ON s.uber_store_id = i.uber_store_id
   WHERE s.menu_sync AND s.menu_pushed_at IS NOT NULL
     AND coalesce(s.integration, '') NOT IN ('OFF', 'CONNECTING')
     AND (s.menu_claimed_at IS NULL OR s.menu_claimed_at < now() - interval '3 minutes')   -- an upload in flight carries it
     AND (i.claimed_at IS NULL OR i.claimed_at < now() - interval '3 minutes')
     AND online.uber_retry_ok(i.tries, i.last_try_at);
REVOKE ALL ON online.uber_menu_due_v, online.uber_items_due_v FROM public, anon, authenticated;

-- ---------------------------------------------------------------- Cael

-- As 2026-11-28_uber_eats_menu.sql, with the integration and whether merchants may connect by themselves.
CREATE OR REPLACE FUNCTION public.cmp_uber_stores(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, online AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN jsonb_build_object(
    'stores', coalesce((SELECT jsonb_agg(jsonb_build_object('uber_store_id', s.uber_store_id, 'name', s.name, 'created_at', s.created_at,
                                           'integration', s.integration, 'integration_checked_at', s.integration_checked_at,
                                           'connected_at', s.connected_at,
                                           'menu_sync', s.menu_sync, 'price_markup_bps', s.price_markup_bps,
                                           'menu_pending', s.menu_sync AND s.menu_dirty_at IS NOT NULL,
                                           'menu_pushed_at', s.menu_pushed_at, 'menu_result', s.menu_result, 'menu_items', s.menu_items,
                                           'menu_tries', s.menu_tries,
                                           'items_pending', (SELECT count(*) FROM online.uber_item_sync i WHERE i.uber_store_id = s.uber_store_id))
                                         ORDER BY s.created_at) FROM online.uber_stores s WHERE s.org_id = p_org), '[]'::jsonb),
    'connect_live', online_uber_connect_live(),
    'last_event', (SELECT jsonb_build_object('type', e.event_type, 'received_at', e.received_at, 'result', e.result)
                     FROM online.uber_events e WHERE e.org_id = p_org ORDER BY e.received_at DESC LIMIT 1));
END $$;

-- As 2026-11-17_uber_eats_orders.sql, but a store still connected on Uber can't just be unlinked here: Uber would
-- go on sending it orders that nobody sees. Disconnect it (ubereats-connect) first. One that Uber never confirmed
-- can be unlinked after 10 minutes.
CREATE OR REPLACE FUNCTION public.cmp_uber_store_link(p_org UUID, p_uber_store_id TEXT, p_name TEXT, p_link BOOLEAN)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_id TEXT := lower(trim(coalesce(p_uber_store_id, ''))); v_other UUID; v_s online.uber_stores%ROWTYPE;
BEGIN
  IF NOT is_sys_admin() THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  IF NOT coalesce(p_link, true) THEN
    SELECT * INTO v_s FROM online.uber_stores WHERE uber_store_id = v_id AND org_id = p_org FOR UPDATE;
    IF v_s.integration IN ('PENDING', 'ACTIVE')
       OR (v_s.integration = 'CONNECTING' AND v_s.created_at > now() - interval '10 minutes') THEN
      RETURN jsonb_build_object('success', false, 'message', 'disconnect_first');
    END IF;
    DELETE FROM online.uber_stores WHERE uber_store_id = v_id AND org_id = p_org;
    RETURN jsonb_build_object('success', true, 'uber', cmp_uber_stores(p_org));
  END IF;
  IF v_id !~ '^[0-9a-z-]{8,64}$' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_store_id'); END IF;
  SELECT org_id INTO v_other FROM online.uber_stores WHERE uber_store_id = v_id;
  IF v_other IS NOT NULL AND v_other <> p_org THEN RETURN jsonb_build_object('success', false, 'message', 'linked_elsewhere'); END IF;
  INSERT INTO online.uber_stores (uber_store_id, org_id, name, created_by)
  VALUES (v_id, p_org, nullif(left(trim(coalesce(p_name, '')), 80), ''), auth.uid())
  ON CONFLICT (uber_store_id) DO UPDATE SET name = excluded.name;
  RETURN jsonb_build_object('success', true, 'uber', cmp_uber_stores(p_org));
END $$;

COMMIT;

NOTIFY pgrst, 'reload schema';
