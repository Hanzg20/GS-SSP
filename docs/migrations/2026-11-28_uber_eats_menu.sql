-- 2026-11-28: Uber Eats step 4 (docs/uber_eats_design.md): the store's Cael menu on Uber, and sold-out dishes
-- suspended there. On top of 2026-11-17_uber_eats_orders.sql / 2026-11-20_uber_eats_actions.sql.
--
-- * Per Uber store, OFF until a sys admin turns it on in Cael (online.uber_stores.menu_sync): Uber's
--   menu upload replaces the whole menu, so a store whose menu was made in Uber's own Menu Maker must
--   never be overwritten by surprise.
-- * What goes up is what Arke sells: the store's active RETAIL products not hidden online, grouped by
--   attributes.category, with their options (attributes.modifier_groups), photo, description and tax
--   rate; prices + the store's Uber markup (price_markup_bps, default 0); hours = Arke's online hours
--   (online.stores.hours), else all day. A dish with stock_qty <= 0 goes up suspended ("sold out").
-- * When: a change to a dish (name, price, options, category, active, hidden...) or to the hours marks
--   the store's menu dirty; the whole menu goes up a minute after the last change (edits in a row go
--   up once). A dish that only runs out or comes back (stock_qty crossing 0, e.g. a sale or Ourea's
--   stock screen) is queued in online.uber_item_sync and goes up as one item update.
-- * Who: pg_cron every minute (online.uber_menu_kick) wakes the ubereats-menu Edge Function only when
--   something is due; the function needs no secret, like arke-sweep -- it only does what the database
--   says is due, so calling it early does nothing harmful. Failures retry with growing gaps (1, 2, 3 ...
--   up to 30 min); the last result is shown in Cael.
-- * Uber orders: a dish we sent carries our product id (Uber's external_data), so an order line from it
--   now keeps product_id (online_uber_order_in below) -- only if that product is the store's own.
-- The product triggers never make a sale or a product edit fail: an error is a WARNING.

BEGIN;

-- ---------------------------------------------------------------- tables

ALTER TABLE online.uber_stores
  ADD COLUMN IF NOT EXISTS menu_sync         BOOLEAN NOT NULL DEFAULT false,
  ADD COLUMN IF NOT EXISTS price_markup_bps  INTEGER NOT NULL DEFAULT 0 CHECK (price_markup_bps BETWEEN 0 AND 10000),
  ADD COLUMN IF NOT EXISTS menu_dirty_at     TIMESTAMPTZ,      -- the menu changed since it last went up (NULL = up to date)
  ADD COLUMN IF NOT EXISTS menu_claimed_at   TIMESTAMPTZ,      -- ubereats-menu is pushing it (a claim lasts 3 minutes)
  ADD COLUMN IF NOT EXISTS menu_tries        INTEGER NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS menu_last_try_at  TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS menu_pushed_at    TIMESTAMPTZ,      -- last upload Uber took (item updates need one first)
  ADD COLUMN IF NOT EXISTS menu_result       TEXT,             -- last outcome: "ok: 24 dishes" / "http 400: ..."
  ADD COLUMN IF NOT EXISTS menu_items        INTEGER;          -- dishes in the last upload Uber took
COMMENT ON COLUMN online.uber_stores.menu_sync IS 'Uber Eats: this store''s menu on Uber is Cael''s (uploaded and kept up to date by ubereats-menu). Off = Uber''s own Menu Maker.';
COMMENT ON COLUMN online.uber_stores.price_markup_bps IS 'Uber Eats: prices on Uber = Cael price + this (basis points, 1500 = +15%), rounded to the cent.';

CREATE TABLE IF NOT EXISTS online.uber_item_sync (
  uber_store_id  TEXT NOT NULL REFERENCES online.uber_stores(uber_store_id) ON DELETE CASCADE,
  product_id     UUID NOT NULL REFERENCES public.products(id) ON DELETE CASCADE,
  sold_out       BOOLEAN NOT NULL,        -- the state to send (latest wins)
  queued_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  claimed_at     TIMESTAMPTZ,
  tries          INTEGER NOT NULL DEFAULT 0,
  last_try_at    TIMESTAMPTZ,
  result         TEXT,
  PRIMARY KEY (uber_store_id, product_id)
);
COMMENT ON TABLE online.uber_item_sync IS 'Uber Eats: dishes that ran out / came back, waiting to be sent to Uber as an item update (ubereats-menu). Gone once Uber took it.';
ALTER TABLE online.uber_item_sync ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON online.uber_item_sync FROM public, anon, authenticated;

-- ---------------------------------------------------------------- marking changes

-- A store's menu changed: every Uber store of it with menu_sync goes dirty.
CREATE OR REPLACE FUNCTION online.uber_menu_touch(p_org UUID) RETURNS VOID
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  UPDATE online.uber_stores SET menu_dirty_at = now() WHERE org_id = p_org AND menu_sync;
$$;

-- Products: what Uber shows changed -> the whole menu; only out / back in stock -> one item update.
CREATE OR REPLACE FUNCTION online.uber_products_changed() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_org UUID := coalesce(NEW.org_id, OLD.org_id); v_out_old BOOLEAN; v_out_new BOOLEAN;
BEGIN
  IF v_org IS NULL OR NOT EXISTS (SELECT 1 FROM online.uber_stores WHERE org_id = v_org AND menu_sync) THEN RETURN NULL; END IF;
  IF TG_OP <> 'UPDATE' THEN
    IF coalesce(NEW.vertical_type, OLD.vertical_type) = 'RETAIL' THEN PERFORM online.uber_menu_touch(v_org); END IF;
    RETURN NULL;
  END IF;
  IF NEW.vertical_type IS DISTINCT FROM 'RETAIL' AND OLD.vertical_type IS DISTINCT FROM 'RETAIL' THEN RETURN NULL; END IF;
  IF NEW.org_id IS DISTINCT FROM OLD.org_id OR NEW.name IS DISTINCT FROM OLD.name OR NEW.price_cents IS DISTINCT FROM OLD.price_cents
     OR NEW.is_active IS DISTINCT FROM OLD.is_active OR NEW.vertical_type IS DISTINCT FROM OLD.vertical_type
     OR (coalesce(NEW.attributes, '{}'::jsonb) - 'stock_qty') IS DISTINCT FROM (coalesce(OLD.attributes, '{}'::jsonb) - 'stock_qty') THEN
    PERFORM online.uber_menu_touch(v_org);
    IF NEW.org_id IS DISTINCT FROM OLD.org_id AND OLD.org_id IS NOT NULL THEN PERFORM online.uber_menu_touch(OLD.org_id); END IF;
    RETURN NULL;
  END IF;
  v_out_old := coalesce(OLD.stock_qty, 1) <= 0;
  v_out_new := coalesce(NEW.stock_qty, 1) <= 0;
  IF v_out_old IS DISTINCT FROM v_out_new THEN
    -- Before the first upload Uber has no such item (its item update answers 404): the upload carries it.
    INSERT INTO online.uber_item_sync (uber_store_id, product_id, sold_out)
    SELECT s.uber_store_id, NEW.id, v_out_new FROM online.uber_stores s
     WHERE s.org_id = v_org AND s.menu_sync AND s.menu_pushed_at IS NOT NULL
    ON CONFLICT (uber_store_id, product_id) DO UPDATE
      SET sold_out = excluded.sold_out, queued_at = now(), claimed_at = NULL, tries = 0, result = NULL;
  END IF;
  RETURN NULL;
EXCEPTION WHEN others THEN
  RAISE WARNING 'uber_products_changed: %', SQLERRM;   -- never fail a sale or an edit over Uber
  RETURN NULL;
END $$;

DROP TRIGGER IF EXISTS uber_products_changed ON public.products;
CREATE TRIGGER uber_products_changed AFTER INSERT OR UPDATE OR DELETE ON public.products
  FOR EACH ROW EXECUTE FUNCTION online.uber_products_changed();

-- Arke's hours are Uber's menu hours.
CREATE OR REPLACE FUNCTION online.uber_hours_changed() RETURNS TRIGGER
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, online AS $$
BEGIN
  IF TG_OP = 'INSERT' OR NEW.hours IS DISTINCT FROM OLD.hours OR NEW.timezone IS DISTINCT FROM OLD.timezone THEN
    PERFORM online.uber_menu_touch(NEW.org_id);
  END IF;
  RETURN NULL;
EXCEPTION WHEN others THEN
  RAISE WARNING 'uber_hours_changed: %', SQLERRM;
  RETURN NULL;
END $$;

DROP TRIGGER IF EXISTS uber_hours_changed ON online.stores;
CREATE TRIGGER uber_hours_changed AFTER INSERT OR UPDATE ON online.stores
  FOR EACH ROW EXECUTE FUNCTION online.uber_hours_changed();

REVOKE ALL ON FUNCTION online.uber_menu_touch(UUID) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION online.uber_products_changed() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION online.uber_hours_changed() FROM public, anon, authenticated;

-- ---------------------------------------------------------------- due work (pg_cron -> ubereats-menu)

-- Retry gap after n failed tries: n minutes, at most 30.
CREATE OR REPLACE FUNCTION online.uber_retry_ok(p_tries INT, p_last TIMESTAMPTZ) RETURNS BOOLEAN
LANGUAGE sql IMMUTABLE AS $$
  SELECT p_tries = 0 OR p_last IS NULL OR p_last < now() - make_interval(mins => least(p_tries, 30))
$$;

CREATE OR REPLACE VIEW online.uber_menu_due_v AS
  SELECT s.uber_store_id, s.org_id FROM online.uber_stores s
   WHERE s.menu_sync AND s.menu_dirty_at IS NOT NULL AND s.menu_dirty_at < now() - interval '1 minute'
     AND (s.menu_claimed_at IS NULL OR s.menu_claimed_at < now() - interval '3 minutes')
     AND online.uber_retry_ok(s.menu_tries, s.menu_last_try_at);
CREATE OR REPLACE VIEW online.uber_items_due_v AS
  SELECT i.uber_store_id, i.product_id, i.sold_out, i.queued_at FROM online.uber_item_sync i
    JOIN online.uber_stores s ON s.uber_store_id = i.uber_store_id
   WHERE s.menu_sync AND s.menu_pushed_at IS NOT NULL
     AND (s.menu_claimed_at IS NULL OR s.menu_claimed_at < now() - interval '3 minutes')   -- an upload in flight carries it
     AND (i.claimed_at IS NULL OR i.claimed_at < now() - interval '3 minutes')
     AND online.uber_retry_ok(i.tries, i.last_try_at);
REVOKE ALL ON online.uber_menu_due_v, online.uber_items_due_v FROM public, anon, authenticated;

-- pg_cron, every minute (and Cael's "push now"): wakes ubereats-menu only when something is due.
CREATE OR REPLACE FUNCTION online.uber_menu_kick() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, online, extensions AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM online.uber_menu_due_v) OR EXISTS (SELECT 1 FROM online.uber_items_due_v) THEN
    PERFORM net.http_post(url := 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/ubereats-menu',
                          headers := '{"Content-Type": "application/json"}'::jsonb, body := '{}'::jsonb,
                          timeout_milliseconds := 55000);
    RETURN jsonb_build_object('woke', true);
  END IF;
  RETURN jsonb_build_object('woke', false);
END $$;
REVOKE ALL ON FUNCTION online.uber_menu_kick() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION online.uber_retry_ok(INT, TIMESTAMPTZ) FROM public, anon, authenticated;

-- ubereats-menu: the stores whose menu is due, claimed (two runs never push one store at once).
CREATE OR REPLACE FUNCTION public.online_uber_menu_claim() RETURNS JSONB
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  WITH d AS (SELECT uber_store_id FROM online.uber_menu_due_v LIMIT 10),
       c AS (UPDATE online.uber_stores s SET menu_claimed_at = now(), menu_last_try_at = now()
               FROM d WHERE s.uber_store_id = d.uber_store_id
                AND (s.menu_claimed_at IS NULL OR s.menu_claimed_at < now() - interval '3 minutes')   -- re-checked after a concurrent claim
             RETURNING s.uber_store_id, s.org_id, s.price_markup_bps, s.menu_claimed_at)
  SELECT coalesce(jsonb_agg(jsonb_build_object('uber_store_id', uber_store_id, 'org_id', org_id,
                                               'price_markup_bps', price_markup_bps, 'claimed_at', menu_claimed_at)), '[]'::jsonb)
    FROM c
$$;

-- What a store's menu is made of: its dishes as Arke sells them, and its online hours.
CREATE OR REPLACE FUNCTION public.online_uber_menu_source(p_org UUID) RETURNS JSONB
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT jsonb_build_object(
    'store_name', (SELECT name FROM organizations WHERE id = p_org),
    'hours', (SELECT s.hours FROM online.stores s WHERE s.org_id = p_org),
    'products', coalesce((
      SELECT jsonb_agg(jsonb_build_object(
               'id', p.id, 'name', p.name, 'price_cents', p.price_cents,
               'category', nullif(trim(p.attributes->>'category'), ''),
               'description', nullif(trim(p.attributes->>'description'), ''),
               'image_url', p.attributes->>'image_url',
               'tax_rate_bps', coalesce((p.attributes->>'tax_rate_bps')::INT, 1300),
               'modifier_groups', CASE WHEN jsonb_typeof(p.attributes->'modifier_groups') = 'array' THEN p.attributes->'modifier_groups' ELSE '[]'::jsonb END,
               'sold_out', coalesce(p.stock_qty, 1) <= 0)
             ORDER BY p.attributes->>'category' NULLS LAST, p.name)
        FROM products p
       WHERE p.org_id = p_org AND p.is_active AND p.vertical_type = 'RETAIL'
         AND coalesce((p.attributes->>'online_hidden')::BOOLEAN, false) = false), '[]'::jsonb))
$$;

-- The upload's outcome. Taken: up to date unless something changed meanwhile, and the item updates
-- queued before it are carried by it. Not taken: tried again later, with a growing gap.
CREATE OR REPLACE FUNCTION public.online_uber_menu_done(p_uber_store_id TEXT, p_claimed_at TIMESTAMPTZ, p_ok BOOLEAN,
                                                        p_result TEXT, p_items INT)
RETURNS VOID LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
BEGIN
  IF p_ok THEN
    UPDATE online.uber_stores
       SET menu_dirty_at = CASE WHEN menu_dirty_at <= p_claimed_at THEN NULL ELSE menu_dirty_at END,
           menu_claimed_at = NULL, menu_tries = 0, menu_pushed_at = now(), menu_result = left(p_result, 300), menu_items = p_items
     WHERE uber_store_id = p_uber_store_id;
    DELETE FROM online.uber_item_sync WHERE uber_store_id = p_uber_store_id AND queued_at <= p_claimed_at;
  ELSE
    UPDATE online.uber_stores SET menu_claimed_at = NULL, menu_tries = menu_tries + 1, menu_result = left(p_result, 300)
     WHERE uber_store_id = p_uber_store_id;
  END IF;
END $$;

-- ubereats-menu: the item updates due, claimed.
CREATE OR REPLACE FUNCTION public.online_uber_items_claim() RETURNS JSONB
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  WITH d AS (SELECT uber_store_id, product_id FROM online.uber_items_due_v ORDER BY queued_at LIMIT 50),
       c AS (UPDATE online.uber_item_sync i SET claimed_at = now(), last_try_at = now()
               FROM d WHERE i.uber_store_id = d.uber_store_id AND i.product_id = d.product_id
                AND (i.claimed_at IS NULL OR i.claimed_at < now() - interval '3 minutes')
             RETURNING i.uber_store_id, i.product_id, i.sold_out, i.queued_at)
  SELECT coalesce(jsonb_agg(jsonb_build_object('uber_store_id', uber_store_id, 'product_id', product_id,
                                               'sold_out', sold_out, 'queued_at', queued_at)), '[]'::jsonb)
    FROM c
$$;

-- An item update's outcome. Taken: gone, unless the dish changed again meanwhile (queued later).
-- Uber doesn't know the item (404: not in the last upload): the store's menu goes up again instead.
CREATE OR REPLACE FUNCTION public.online_uber_item_done(p_uber_store_id TEXT, p_product_id UUID, p_queued_at TIMESTAMPTZ,
                                                        p_ok BOOLEAN, p_http INT, p_result TEXT)
RETURNS VOID LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
BEGIN
  IF p_ok OR p_http = 404 THEN
    DELETE FROM online.uber_item_sync WHERE uber_store_id = p_uber_store_id AND product_id = p_product_id AND queued_at <= p_queued_at;
    IF p_http = 404 THEN
      UPDATE online.uber_stores SET menu_dirty_at = coalesce(menu_dirty_at, now() - interval '2 minutes')
       WHERE uber_store_id = p_uber_store_id AND menu_sync;
    END IF;
  ELSE
    UPDATE online.uber_item_sync SET claimed_at = NULL, tries = tries + 1, result = left(p_result, 300)
     WHERE uber_store_id = p_uber_store_id AND product_id = p_product_id;
  END IF;
END $$;

REVOKE ALL ON FUNCTION public.online_uber_menu_claim() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_menu_source(UUID) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_menu_done(TEXT, TIMESTAMPTZ, BOOLEAN, TEXT, INT) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_items_claim() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_item_done(TEXT, UUID, TIMESTAMPTZ, BOOLEAN, INT, TEXT) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_uber_menu_claim() TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_menu_source(UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_menu_done(TEXT, TIMESTAMPTZ, BOOLEAN, TEXT, INT) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_items_claim() TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_item_done(TEXT, UUID, TIMESTAMPTZ, BOOLEAN, INT, TEXT) TO service_role;

SELECT cron.unschedule('uber-menu') WHERE EXISTS (SELECT 1 FROM cron.job WHERE jobname = 'uber-menu');
SELECT cron.schedule('uber-menu', '* * * * *', 'SELECT online.uber_menu_kick()');

-- ---------------------------------------------------------------- Cael (sys admin)

-- Linked Uber stores now with their menu state.
CREATE OR REPLACE FUNCTION public.cmp_uber_stores(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, online AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN jsonb_build_object(
    'stores', coalesce((SELECT jsonb_agg(jsonb_build_object('uber_store_id', s.uber_store_id, 'name', s.name, 'created_at', s.created_at,
                                           'menu_sync', s.menu_sync, 'price_markup_bps', s.price_markup_bps,
                                           'menu_pending', s.menu_sync AND s.menu_dirty_at IS NOT NULL,
                                           'menu_pushed_at', s.menu_pushed_at, 'menu_result', s.menu_result, 'menu_items', s.menu_items,
                                           'menu_tries', s.menu_tries,
                                           'items_pending', (SELECT count(*) FROM online.uber_item_sync i WHERE i.uber_store_id = s.uber_store_id))
                                         ORDER BY s.created_at) FROM online.uber_stores s WHERE s.org_id = p_org), '[]'::jsonb),
    'last_event', (SELECT jsonb_build_object('type', e.event_type, 'received_at', e.received_at, 'result', e.result)
                     FROM online.uber_events e WHERE e.org_id = p_org ORDER BY e.received_at DESC LIMIT 1));
END $$;

-- Menu from Cael on / off, the markup, or (p_push_now) send it right away. Turning it on sends it at once.
CREATE OR REPLACE FUNCTION public.cmp_uber_menu_set(p_org UUID, p_uber_store_id TEXT, p_sync BOOLEAN, p_markup_bps INT, p_push_now BOOLEAN)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_s online.uber_stores%ROWTYPE; v_sync BOOLEAN; v_markup INT;
BEGIN
  IF NOT is_sys_admin() THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  SELECT * INTO v_s FROM online.uber_stores WHERE uber_store_id = lower(trim(coalesce(p_uber_store_id, ''))) AND org_id = p_org FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'not_linked'); END IF;
  v_sync := coalesce(p_sync, v_s.menu_sync);
  v_markup := coalesce(p_markup_bps, v_s.price_markup_bps);
  IF v_markup NOT BETWEEN 0 AND 10000 THEN RETURN jsonb_build_object('success', false, 'message', 'bad_markup'); END IF;
  IF coalesce(p_push_now, false) AND NOT v_sync THEN RETURN jsonb_build_object('success', false, 'message', 'sync_off'); END IF;
  UPDATE online.uber_stores
     SET menu_sync = v_sync, price_markup_bps = v_markup,
         menu_dirty_at = CASE WHEN NOT v_sync THEN NULL
                              WHEN coalesce(p_push_now, false) OR NOT v_s.menu_sync OR v_markup <> v_s.price_markup_bps THEN now() - interval '2 minutes'
                              ELSE menu_dirty_at END,
         menu_tries = CASE WHEN coalesce(p_push_now, false) OR NOT v_s.menu_sync THEN 0 ELSE menu_tries END
   WHERE uber_store_id = v_s.uber_store_id;
  IF NOT v_sync THEN DELETE FROM online.uber_item_sync WHERE uber_store_id = v_s.uber_store_id; END IF;
  IF v_sync THEN PERFORM online.uber_menu_kick(); END IF;
  RETURN jsonb_build_object('success', true, 'uber', cmp_uber_stores(p_org));
END $$;

REVOKE ALL ON FUNCTION public.cmp_uber_menu_set(UUID, TEXT, BOOLEAN, INT, BOOLEAN) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.cmp_uber_menu_set(UUID, TEXT, BOOLEAN, INT, BOOLEAN) TO authenticated;

-- ---------------------------------------------------------------- Uber orders keep our product id

CREATE OR REPLACE FUNCTION public.online_uber_order_in(p_event_id TEXT, p_order JSONB, p_raw JSONB)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_e online.uber_events%ROWTYPE; v_id UUID; v_type TEXT := upper(coalesce(p_order->>'type', ''));
        v_placed TIMESTAMPTZ; v_items JSONB;
BEGIN
  SELECT * INTO v_e FROM online.uber_events WHERE event_id = p_event_id;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'no_event'); END IF;
  IF v_e.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_store'); END IF;
  UPDATE online.uber_events SET order_body = p_raw WHERE event_id = p_event_id;
  IF coalesce(p_order->>'id', '') = '' OR p_order->>'id' <> v_e.resource_id THEN
    PERFORM online_uber_event_done(p_event_id, 'order_mismatch');
    RETURN jsonb_build_object('success', false, 'message', 'order_mismatch');
  END IF;
  IF jsonb_typeof(p_order->'items') <> 'array' OR jsonb_array_length(p_order->'items') = 0 THEN
    PERFORM online_uber_event_done(p_event_id, 'no_items');
    RETURN jsonb_build_object('success', false, 'message', 'no_items');
  END IF;
  BEGIN v_placed := (p_order->>'placed_at')::timestamptz; EXCEPTION WHEN others THEN v_placed := NULL; END;
  -- product_id: the dish's external_data from our upload, kept only if it is one of this store's products.
  SELECT jsonb_agg(jsonb_build_object(
           'product_id', (SELECT p.id FROM products p
                           WHERE (i->>'product_id') ~* '^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'
                             AND p.id = (i->>'product_id')::UUID AND p.org_id = v_e.org_id),
           'name', left(coalesce(nullif(trim(i->>'name'), ''), '?'), 120),
           'options', coalesce((SELECT jsonb_agg(left(x, 120)) FROM jsonb_array_elements_text(coalesce(i->'options', '[]'::jsonb)) x), '[]'::jsonb),
           'quantity', greatest(1, coalesce((i->>'quantity')::INT, 1)),
           'unit_price_cents', coalesce((i->>'unit_price_cents')::INT, 0), 'tax_rate_bps', 0,
           'note', nullif(left(trim(coalesce(i->>'note', '')), 300), '')))
    INTO v_items FROM jsonb_array_elements(p_order->'items') i;

  INSERT INTO online.orders (org_id, client_ref, channel, external_id, external_code, external_type, fulfilment, status,
                             customer_name, customer_phone, note, items, subtotal_cents, tax_cents, tip_cents, paid_at)
  VALUES (v_e.org_id, 'uber:' || (p_order->>'id'), 'UBER_EATS', p_order->>'id',
          left(coalesce(nullif(trim(p_order->>'display_id'), ''), left(p_order->>'id', 5)), 20), left(v_type, 40),
          CASE WHEN v_type IN ('PICK_UP', 'DINE_IN') THEN 'PICKUP' ELSE 'THIRD_PARTY' END, 'NEW',
          left(coalesce(nullif(trim(p_order->>'customer_name'), ''), 'Uber Eats'), 60),
          left(coalesce(nullif(trim(p_order->>'customer_phone'), ''), '-'), 40),
          nullif(left(trim(coalesce(p_order->>'note', '')), 500), ''), v_items,
          greatest(0, coalesce((p_order->>'subtotal_cents')::INT, 0)), greatest(0, coalesce((p_order->>'tax_cents')::INT, 0)), 0,
          coalesce(v_placed, now()))
  ON CONFLICT (channel, external_id) WHERE external_id IS NOT NULL DO NOTHING
  RETURNING id INTO v_id;
  PERFORM online_uber_event_done(p_event_id, CASE WHEN v_id IS NULL THEN 'duplicate_order' ELSE 'taken' END);
  RETURN jsonb_build_object('success', true, 'order_id', v_id, 'duplicate', v_id IS NULL);
END $$;

COMMIT;
