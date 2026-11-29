-- Uber Eats step 5a (2026-11-28, docs/uber_eats_design.md): pause / resume a store on Uber from Ourea, and
-- allergy text that is never cut short.
-- Uber is the only truth for "open or paused" (ubereats-store reads it there each time); we only keep who
-- asked for what (online.uber_status_log).

-- Changing a store's status needs its own scope (eats.store.status.write). Uber refuses a token request that
-- names a scope the app wasn't given, so it is asked for and cached apart: orders and menus never depend on it.
ALTER TABLE online.uber_tokens DROP CONSTRAINT IF EXISTS uber_tokens_env_check;
ALTER TABLE online.uber_tokens ADD CONSTRAINT uber_tokens_env_check
  CHECK (env IN ('sandbox', 'production', 'sandbox:status', 'production:status'));

CREATE TABLE IF NOT EXISTS online.uber_status_log (
  id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  org_id        UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
  uber_store_id TEXT NOT NULL,
  status        TEXT NOT NULL CHECK (status IN ('ONLINE', 'PAUSED')),
  paused_until  TIMESTAMPTZ,
  ok            BOOLEAN NOT NULL,
  result        TEXT,
  staff_name    TEXT,
  device_sn     TEXT,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
COMMENT ON TABLE online.uber_status_log IS 'Who paused / resumed a store on Uber Eats from a terminal, and what Uber answered.';
CREATE INDEX IF NOT EXISTS uber_status_log_org ON online.uber_status_log (org_id, created_at DESC);
ALTER TABLE online.uber_status_log ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON online.uber_status_log FROM public, anon, authenticated;

-- ubereats-store: the Uber stores linked to a terminal's store.
CREATE OR REPLACE FUNCTION public.online_uber_org_stores(p_org UUID)
RETURNS JSONB LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT coalesce(jsonb_agg(jsonb_build_object('id', uber_store_id, 'name', name) ORDER BY created_at, uber_store_id), '[]'::jsonb)
    FROM online.uber_stores WHERE org_id = p_org
$$;

CREATE OR REPLACE FUNCTION public.online_uber_status_logged(p_org UUID, p_uber_store_id TEXT, p_status TEXT, p_until TIMESTAMPTZ,
                                                            p_ok BOOLEAN, p_result TEXT, p_staff_name TEXT, p_device_sn TEXT)
RETURNS VOID LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
  INSERT INTO online.uber_status_log (org_id, uber_store_id, status, paused_until, ok, result, staff_name, device_sn)
  VALUES (p_org, p_uber_store_id, p_status, p_until, p_ok, left(p_result, 300), left(p_staff_name, 40), left(p_device_sn, 64))
$$;

REVOKE ALL ON FUNCTION public.online_uber_org_stores(UUID) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_status_logged(UUID, TEXT, TEXT, TIMESTAMPTZ, BOOLEAN, TEXT, TEXT, TEXT) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_uber_org_stores(UUID) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_status_logged(UUID, TEXT, TEXT, TIMESTAMPTZ, BOOLEAN, TEXT, TEXT, TEXT) TO service_role;

-- The same as 2026-11-28_uber_eats_menu.sql, with longer notes (dish 300 -> 1000, order 500 -> 1500): an allergy
-- is put first in the note (uber.ts) and must reach the kitchen whole.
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
           'note', nullif(left(trim(coalesce(i->>'note', '')), 1000), '')))
    INTO v_items FROM jsonb_array_elements(p_order->'items') i;

  INSERT INTO online.orders (org_id, client_ref, channel, external_id, external_code, external_type, fulfilment, status,
                             customer_name, customer_phone, note, items, subtotal_cents, tax_cents, tip_cents, paid_at)
  VALUES (v_e.org_id, 'uber:' || (p_order->>'id'), 'UBER_EATS', p_order->>'id',
          left(coalesce(nullif(trim(p_order->>'display_id'), ''), left(p_order->>'id', 5)), 20), left(v_type, 40),
          CASE WHEN v_type IN ('PICK_UP', 'DINE_IN') THEN 'PICKUP' ELSE 'THIRD_PARTY' END, 'NEW',
          left(coalesce(nullif(trim(p_order->>'customer_name'), ''), 'Uber Eats'), 60),
          left(coalesce(nullif(trim(p_order->>'customer_phone'), ''), '-'), 40),
          nullif(left(trim(coalesce(p_order->>'note', '')), 1500), ''), v_items,
          greatest(0, coalesce((p_order->>'subtotal_cents')::INT, 0)), greatest(0, coalesce((p_order->>'tax_cents')::INT, 0)), 0,
          coalesce(v_placed, now()))
  ON CONFLICT (channel, external_id) WHERE external_id IS NOT NULL DO NOTHING
  RETURNING id INTO v_id;
  PERFORM online_uber_event_done(p_event_id, CASE WHEN v_id IS NULL THEN 'duplicate_order' ELSE 'taken' END);
  RETURN jsonb_build_object('success', true, 'order_id', v_id, 'duplicate', v_id IS NULL);
END $$;

NOTIFY pgrst, 'reload schema';
