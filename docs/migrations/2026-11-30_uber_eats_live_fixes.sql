-- 2026-11-30: what the Uber Eats live tests of 2026-11-29 showed (docs/uber_eats_design.md).
--
-- * Merchant-delivered orders (DELIVERY_BY_RESTAURANT) came in without where to deliver: Uber's
--   eater.delivery is kept in delivery_address (shown on Ourea's card and the kitchen ticket).
--   They stay THIRD_PARTY; Uber's delivery status API needs its own scope.
-- * An order the store had accepted and the platform then cancelled just left the list while the
--   kitchen cooked on: it now alerts (cancel_alert) on every terminal until staff confirm it.
-- * Uber finished an order by itself (no webhook) and ours stayed open for good; a cancel webhook can
--   be lost too. ubereats-orders, woken by pg_cron when something is due, asks Uber about open
--   orders: cancelled / denied there = CANCELLED here; finished there = external_done_at, and staff
--   close it (Uber's "finished" doesn't prove the customer has the food). Anything else changes nothing.
-- online.accept_by is left alone on purpose (Arke's automatic refusal runs on it): the time left to
-- accept an Uber order is worked out on the terminal.
-- The changed functions are the live ones (read 2026-11-30) plus these changes.

BEGIN;

ALTER TABLE online.orders
  ADD COLUMN IF NOT EXISTS external_checked_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS external_done_at    TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS cancel_seen_at      TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS cancel_seen_by      TEXT;
COMMENT ON COLUMN online.orders.external_checked_at IS 'Uber Eats: when ubereats-orders last took this open order to ask Uber about it';
COMMENT ON COLUMN online.orders.external_done_at IS 'Uber Eats says FINISHED while the order was still open here; staff close it';
COMMENT ON COLUMN online.orders.cancel_seen_at IS 'Staff confirmed on a terminal that an accepted order was cancelled by the platform';

-- Cancelled before this existed: nothing to alert about.
UPDATE online.orders SET cancel_seen_at = now() WHERE status = 'CANCELLED' AND cancel_seen_at IS NULL;

-- Accepted, then cancelled by the platform, and nobody has confirmed it yet (12 h at most).
CREATE OR REPLACE FUNCTION online.cancel_alert(o online.orders) RETURNS BOOLEAN
LANGUAGE sql STABLE SET search_path = public, online AS $$
  SELECT o.status = 'CANCELLED' AND o.accepted_at IS NOT NULL AND o.cancel_seen_at IS NULL
         AND coalesce(o.cancelled_at > now() - interval '12 hours', false)
$$;
REVOKE ALL ON FUNCTION online.cancel_alert(online.orders) FROM public, anon, authenticated;

CREATE OR REPLACE FUNCTION online.order_json(o online.orders, p_for_store boolean)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT jsonb_build_object(
    'id', o.id, 'token', o.public_token, 'status', o.status, 'fulfilment', o.fulfilment, 'channel', o.channel,
    'pickup_code', CASE WHEN o.channel = 'UBER_EATS' THEN o.external_code
                        WHEN o.pickup_no IS NOT NULL THEN (CASE WHEN o.fulfilment = 'PICKUP' THEN 'A' ELSE 'D' END) || o.pickup_no END,
    'customer_name', o.customer_name, 'note', o.note, 'items', o.items,
    'subtotal_cents', o.subtotal_cents, 'tax_cents', o.tax_cents, 'tip_cents', o.tip_cents,
    'delivery_fee_cents', o.delivery_fee_cents, 'delivery_address', o.delivery_address, 'delivery_zone', o.delivery_zone,
    'total_cents', o.subtotal_cents - o.discount_cents + o.delivery_fee_cents + o.tax_cents + o.tip_cents,
    'discount_cents', o.discount_cents, 'coupon_code', o.coupon_code,
    'points_earned', o.points_earned,
    'points_balance', (SELECT m.points FROM member.members m WHERE m.id = o.member_id),
    'scheduled_for', o.scheduled_for,
    'accept_by', online.accept_by(o), 'auto_rejected', o.auto_rejected,
    'created_at', o.created_at, 'paid_at', o.paid_at, 'accepted_at', o.accepted_at, 'ready_by', o.ready_by,
    'ready_at', o.ready_at, 'picked_up_at', o.picked_up_at, 'out_at', o.out_at, 'delivered_at', o.delivered_at,
    'rejected_at', o.rejected_at, 'reject_reason', o.reject_reason,
    'cancelled_at', o.cancelled_at, 'cancel_reason', o.cancel_reason)
  || CASE WHEN p_for_store THEN jsonb_build_object('customer_phone', o.customer_phone, 'handled_by', o.handled_by,
       'out_by', o.out_by, 'out_by_sn', o.out_by_sn, 'delivery_attempts', o.delivery_attempts, 'last_attempt_note', o.last_attempt_note,
       'external_id', o.external_id, 'external_type', o.external_type,
       'external_done_at', o.external_done_at, 'cancel_alert', online.cancel_alert(o))
     ELSE '{}'::jsonb END
$function$;

CREATE OR REPLACE FUNCTION public.online_store_orders()
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT coalesce(jsonb_agg(online.order_json(o, true) ORDER BY o.paid_at DESC), '[]'::jsonb)
    FROM online.orders o
   WHERE o.org_id = dine_device_org()
     AND (o.status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY')
          OR o.status IN ('PICKED_UP', 'DELIVERED', 'REJECTED', 'CANCELLED') AND o.paid_at > now() - interval '12 hours'
          OR online.cancel_alert(o))
$function$;

CREATE OR REPLACE FUNCTION public.online_uber_order_in(p_event_id text, p_order jsonb, p_raw jsonb)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_e online.uber_events%ROWTYPE; v_id UUID; v_type TEXT := upper(coalesce(p_order->>'type', ''));
        v_placed TIMESTAMPTZ; v_items JSONB; v_to JSONB;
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

  -- The store's own driver takes it: where to (Uber sends this for these orders only).
  IF v_type = 'DELIVERY_BY_RESTAURANT' AND jsonb_typeof(p_order->'delivery') = 'object' THEN
    SELECT jsonb_object_agg(k, left(trim(p_order->'delivery'->>k), n)) INTO v_to
      FROM (VALUES ('line1', 300), ('unit', 60), ('business', 120), ('instructions', 500), ('dropoff', 40),
                   ('place_id', 300), ('lat', 24), ('lng', 24)) f(k, n)
     WHERE coalesce(trim(p_order->'delivery'->>k), '') <> '';
  END IF;

  INSERT INTO online.orders (org_id, client_ref, channel, external_id, external_code, external_type, fulfilment, status,
                             customer_name, customer_phone, note, items, subtotal_cents, tax_cents, tip_cents, paid_at, delivery_address)
  VALUES (v_e.org_id, 'uber:' || (p_order->>'id'), 'UBER_EATS', p_order->>'id',
          left(coalesce(nullif(trim(p_order->>'display_id'), ''), left(p_order->>'id', 5)), 20), left(v_type, 40),
          CASE WHEN v_type IN ('PICK_UP', 'DINE_IN') THEN 'PICKUP' ELSE 'THIRD_PARTY' END, 'NEW',
          left(coalesce(nullif(trim(p_order->>'customer_name'), ''), 'Uber Eats'), 60),
          left(coalesce(nullif(trim(p_order->>'customer_phone'), ''), '-'), 40),
          nullif(left(trim(coalesce(p_order->>'note', '')), 1500), ''), v_items,
          greatest(0, coalesce((p_order->>'subtotal_cents')::INT, 0)), greatest(0, coalesce((p_order->>'tax_cents')::INT, 0)), 0,
          coalesce(v_placed, now()), v_to)
  ON CONFLICT (channel, external_id) WHERE external_id IS NOT NULL DO NOTHING
  RETURNING id INTO v_id;
  PERFORM online_uber_event_done(p_event_id, CASE WHEN v_id IS NULL THEN 'duplicate_order' ELSE 'taken' END);
  RETURN jsonb_build_object('success', true, 'order_id', v_id, 'duplicate', v_id IS NULL);
END $function$;

-- ---------------------------------------------------------------- the store's terminal

-- Staff know the order was cancelled: the alert stops on every terminal of the store.
CREATE OR REPLACE FUNCTION public.online_store_cancel_seen(p_id UUID, p_staff_name TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_org UUID := dine_device_org();
BEGIN
  UPDATE online.orders SET cancel_seen_at = coalesce(cancel_seen_at, now()),
         cancel_seen_by = coalesce(cancel_seen_by, nullif(left(trim(coalesce(p_staff_name, '')), 40), ''))
   WHERE id = p_id AND org_id = v_org AND status = 'CANCELLED';
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'order_not_found'); END IF;
  RETURN jsonb_build_object('success', true);
END $$;

-- Whether this store can get online orders at all (Arke or Uber Eats): Ourea then keeps watching in the background.
CREATE OR REPLACE FUNCTION public.online_store_takes_orders() RETURNS BOOLEAN
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, online AS $$
  SELECT EXISTS (SELECT 1 FROM online.stores WHERE org_id = dine_device_org())
      OR EXISTS (SELECT 1 FROM online.uber_stores WHERE org_id = dine_device_org() AND integration IS DISTINCT FROM 'OFF')
$$;
REVOKE ALL ON FUNCTION public.online_store_cancel_seen(UUID, TEXT) FROM public, anon;
REVOKE ALL ON FUNCTION public.online_store_takes_orders() FROM public, anon;
GRANT EXECUTE ON FUNCTION public.online_store_cancel_seen(UUID, TEXT) TO authenticated;
GRANT EXECUTE ON FUNCTION public.online_store_takes_orders() TO authenticated;

-- ubereats-action, after Uber said yes. Two cases the shared steps don't know:
--  * Uber's cancel webhook for OUR refusal can get here before this does: still the store's refusal;
--  * an order Uber already finished but never accepted here can be closed straight away.
CREATE OR REPLACE FUNCTION public.online_uber_step_apply(p_org UUID, p_id UUID, p_step TEXT, p_minutes INT, p_reason TEXT, p_staff_name TEXT, p_device_sn TEXT)
RETURNS JSONB LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_o online.orders%ROWTYPE;
BEGIN
  SELECT * INTO v_o FROM online.orders WHERE id = p_id AND org_id = p_org AND channel = 'UBER_EATS' FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'order_not_found'); END IF;
  IF p_step = 'REJECT' AND v_o.status = 'CANCELLED' AND v_o.cancelled_at > now() - interval '1 minute'
     AND coalesce(trim(p_reason), '') <> '' THEN
    UPDATE online.orders SET status = 'REJECTED', rejected_at = now(), reject_reason = left(trim(p_reason), 200),
           cancelled_at = NULL, cancel_reason = NULL, handled_by = nullif(left(trim(coalesce(p_staff_name, '')), 40), ''),
           handled_by_sn = nullif(trim(coalesce(p_device_sn, '')), '')
     WHERE id = p_id RETURNING * INTO v_o;
    RETURN jsonb_build_object('success', true, 'order', online.order_json(v_o, true));
  END IF;
  IF p_step = 'PICKED_UP' AND v_o.status = 'NEW' AND v_o.external_done_at IS NOT NULL THEN
    UPDATE online.orders SET status = 'ACCEPTED', accepted_at = now() WHERE id = p_id;
  END IF;
  RETURN online.order_step_core(p_org, p_id, p_step, p_minutes, p_reason, p_staff_name, p_device_sn, true);
END $$;

-- ---------------------------------------------------------------- ubereats-orders (service_role)

-- Open Uber orders to ask Uber about: every 5 min (2 while not accepted), for 3 days, until Uber says finished.
CREATE OR REPLACE VIEW online.uber_orders_due_v AS
  SELECT id FROM online.orders
   WHERE channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY') AND external_done_at IS NULL
     AND created_at BETWEEN now() - interval '3 days' AND now() - interval '2 minutes'
     AND (external_checked_at IS NULL
          OR external_checked_at < now() - CASE WHEN status = 'NEW' THEN interval '2 minutes' ELSE interval '5 minutes' END);
REVOKE ALL ON online.uber_orders_due_v FROM public, anon, authenticated;

-- Claimed as taken (two runs never ask about one order at once); the ones waiting longest first.
CREATE OR REPLACE FUNCTION public.online_uber_orders_claim() RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_out JSONB;
BEGIN
  WITH due AS (
    SELECT o.id FROM online.orders o WHERE o.id IN (SELECT d.id FROM online.uber_orders_due_v d)
     ORDER BY o.external_checked_at NULLS FIRST, o.created_at LIMIT 20 FOR UPDATE SKIP LOCKED
  ), taken AS (
    UPDATE online.orders o SET external_checked_at = now() FROM due WHERE o.id = due.id
    RETURNING o.id, o.external_id, o.external_code
  )
  SELECT coalesce(jsonb_agg(to_jsonb(taken)), '[]'::jsonb) INTO v_out FROM taken;
  RETURN v_out;
END $$;

-- Uber's current_state for an order still open here. Returns what changed: cancelled / done / none.
CREATE OR REPLACE FUNCTION public.online_uber_order_state(p_id UUID, p_state TEXT) RETURNS TEXT
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_state TEXT := upper(trim(coalesce(p_state, '')));
BEGIN
  IF v_state IN ('CANCELED', 'CANCELLED', 'DENIED') THEN
    UPDATE online.orders SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = 'Uber: ' || lower(v_state) || ' (seen when checking)'
     WHERE id = p_id AND channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY');
    IF FOUND THEN RETURN 'cancelled'; END IF;
  ELSIF v_state = 'FINISHED' THEN
    UPDATE online.orders SET external_done_at = now()
     WHERE id = p_id AND channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY') AND external_done_at IS NULL;
    IF FOUND THEN RETURN 'done'; END IF;
  END IF;
  RETURN 'none';
END $$;

CREATE OR REPLACE FUNCTION online.uber_orders_kick() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, online, extensions AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM online.uber_orders_due_v) THEN
    PERFORM net.http_post(url := 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/ubereats-orders',
                          headers := '{"Content-Type": "application/json"}'::jsonb, body := '{}'::jsonb,
                          timeout_milliseconds := 55000);
    RETURN jsonb_build_object('woke', true);
  END IF;
  RETURN jsonb_build_object('woke', false);
END $$;

REVOKE ALL ON FUNCTION online.uber_orders_kick() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_orders_claim() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_order_state(UUID, TEXT) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_step_apply(UUID, UUID, TEXT, INT, TEXT, TEXT, TEXT) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_uber_orders_claim() TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_order_state(UUID, TEXT) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_step_apply(UUID, UUID, TEXT, INT, TEXT, TEXT, TEXT) TO service_role;

SELECT cron.schedule('uber-orders', '* * * * *', 'SELECT online.uber_orders_kick()');

COMMIT;
