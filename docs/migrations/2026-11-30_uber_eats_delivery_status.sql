-- 2026-11-30 (2): the store's own driver takes Uber's merchant-delivered orders (DELIVERY_BY_RESTAURANT),
-- on top of 2026-11-30_uber_eats_live_fixes.sql (docs/uber_eats_design.md).
--
-- * These orders are OWN_DELIVERY now (were THIRD_PARTY): out with a driver -> delivered / brought back,
--   on the online orders and delivery screens, like the store's own deliveries. New orders only.
-- * Uber is told "started" and "delivered" (POST .../restaurantdelivery/status, its own scope
--   eats.store.orders.restaurantdelivery.status). Unlike accepting, OURS FIRST: the driver has left whether
--   or not Uber answers. Sent straight away by ubereats-action, again by ubereats-orders (cron) until Uber
--   takes it, refuses it for good, or 6 h have passed; meanwhile uber_not_told shows on the terminals.
-- * An order out with the driver can be cancelled / finished by Uber too.
-- * A scheduled order (orders.scheduled.notification) says to check its time on Uber: the booked-time field
--   isn't published. step_get tells ubereats-action, which then sends no ready time of its own.
-- The changed functions are the live ones plus these changes.

BEGIN;

ALTER TABLE online.orders
  ADD COLUMN IF NOT EXISTS external_delivery_sent     TEXT,
  ADD COLUMN IF NOT EXISTS external_delivery_result   TEXT,
  ADD COLUMN IF NOT EXISTS external_delivery_tries    INT NOT NULL DEFAULT 0,
  ADD COLUMN IF NOT EXISTS external_delivery_tried_at TIMESTAMPTZ;
ALTER TABLE online.orders DROP CONSTRAINT IF EXISTS orders_external_delivery_check;
ALTER TABLE online.orders ADD CONSTRAINT orders_external_delivery_check CHECK (external_delivery_sent IN ('started', 'delivered'));
COMMENT ON COLUMN online.orders.external_delivery_sent IS 'Uber Eats merchant delivery: the last delivery status Uber took';
COMMENT ON COLUMN online.orders.external_delivery_result IS 'Why Uber did not take the latest delivery status; NULL = not tried yet, or taken';
COMMENT ON COLUMN online.orders.external_delivery_tries IS 'Tries for the latest delivery status; 100 = Uber refused it, not sent again';

ALTER TABLE online.uber_tokens DROP CONSTRAINT uber_tokens_env_check;
ALTER TABLE online.uber_tokens ADD CONSTRAINT uber_tokens_env_check CHECK (env IN ('sandbox', 'production',
  'sandbox:status', 'production:status', 'sandbox:delivery', 'production:delivery'));

-- The delivery status Uber should get next; NULL = nothing to say.
CREATE OR REPLACE FUNCTION online.uber_delivery_wanted(o online.orders) RETURNS TEXT
LANGUAGE sql STABLE SET search_path = public, online AS $$
  SELECT CASE
    WHEN o.channel <> 'UBER_EATS' OR o.external_type IS DISTINCT FROM 'DELIVERY_BY_RESTAURANT' OR o.fulfilment <> 'OWN_DELIVERY'
         OR o.external_done_at IS NOT NULL THEN NULL
    WHEN o.status = 'DELIVERED' AND o.external_delivery_sent IS DISTINCT FROM 'delivered' THEN 'delivered'
    WHEN o.status = 'OUT_FOR_DELIVERY' AND o.external_delivery_sent IS NULL THEN 'started'
  END
$$;
REVOKE ALL ON FUNCTION online.uber_delivery_wanted(online.orders) FROM public, anon, authenticated;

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
       'external_done_at', o.external_done_at, 'cancel_alert', online.cancel_alert(o),
       'uber_not_told', online.uber_delivery_wanted(o) IS NOT NULL AND o.external_delivery_result IS NOT NULL)
     ELSE '{}'::jsonb END
$function$;

CREATE OR REPLACE FUNCTION public.online_uber_order_in(p_event_id text, p_order jsonb, p_raw jsonb)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_e online.uber_events%ROWTYPE; v_id UUID; v_type TEXT := upper(coalesce(p_order->>'type', ''));
        v_placed TIMESTAMPTZ; v_items JSONB; v_to JSONB; v_note TEXT;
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

  -- Last, so an allergy stays first. Which field holds the booked time isn't published.
  v_note := concat_ws(' | ', nullif(left(trim(coalesce(p_order->>'note', '')), 1500), ''),
                      CASE WHEN v_e.event_type = 'orders.scheduled.notification' THEN 'SCHEDULED: check the time on Uber Eats' END);
  v_note := nullif(v_note, '');

  INSERT INTO online.orders (org_id, client_ref, channel, external_id, external_code, external_type, fulfilment, status,
                             customer_name, customer_phone, note, items, subtotal_cents, tax_cents, tip_cents, paid_at, delivery_address)
  VALUES (v_e.org_id, 'uber:' || (p_order->>'id'), 'UBER_EATS', p_order->>'id',
          left(coalesce(nullif(trim(p_order->>'display_id'), ''), left(p_order->>'id', 5)), 20), left(v_type, 40),
          CASE WHEN v_type IN ('PICK_UP', 'DINE_IN') THEN 'PICKUP' WHEN v_type = 'DELIVERY_BY_RESTAURANT' THEN 'OWN_DELIVERY' ELSE 'THIRD_PARTY' END, 'NEW',
          left(coalesce(nullif(trim(p_order->>'customer_name'), ''), 'Uber Eats'), 60),
          left(coalesce(nullif(trim(p_order->>'customer_phone'), ''), '-'), 40),
          v_note, v_items,
          greatest(0, coalesce((p_order->>'subtotal_cents')::INT, 0)), greatest(0, coalesce((p_order->>'tax_cents')::INT, 0)), 0,
          coalesce(v_placed, now()),
          -- The store delivers it even when Uber sent no address (the card says so).
          CASE WHEN v_type = 'DELIVERY_BY_RESTAURANT' THEN coalesce(v_to, '{}'::jsonb) END)
  ON CONFLICT (channel, external_id) WHERE external_id IS NOT NULL DO NOTHING
  RETURNING id INTO v_id;
  PERFORM online_uber_event_done(p_event_id, CASE WHEN v_id IS NULL THEN 'duplicate_order' ELSE 'taken' END);
  RETURN jsonb_build_object('success', true, 'order_id', v_id, 'duplicate', v_id IS NULL);
END $function$;

CREATE OR REPLACE FUNCTION public.online_uber_order_cancel(p_event_id text, p_order_id text, p_reason text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_id UUID;
BEGIN
  UPDATE online.orders SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = nullif(left(trim(coalesce(p_reason, '')), 200), '')
   WHERE channel = 'UBER_EATS' AND external_id = p_order_id AND status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY')
  RETURNING id INTO v_id;
  PERFORM online_uber_event_done(p_event_id, CASE WHEN v_id IS NULL THEN 'cancel_nothing_open' ELSE 'cancelled' END);
  RETURN jsonb_build_object('success', true, 'order_id', v_id);
END $function$;

CREATE OR REPLACE FUNCTION public.online_uber_order_state(p_id uuid, p_state text)
 RETURNS text
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_state TEXT := upper(trim(coalesce(p_state, '')));
BEGIN
  IF v_state IN ('CANCELED', 'CANCELLED', 'DENIED') THEN
    UPDATE online.orders SET status = 'CANCELLED', cancelled_at = now(), cancel_reason = 'Uber: ' || lower(v_state) || ' (seen when checking)'
     WHERE id = p_id AND channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY');
    IF FOUND THEN RETURN 'cancelled'; END IF;
  ELSIF v_state = 'FINISHED' THEN
    UPDATE online.orders SET external_done_at = now()
     WHERE id = p_id AND channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY') AND external_done_at IS NULL;
    IF FOUND THEN RETURN 'done'; END IF;
  END IF;
  RETURN 'none';
END $function$;

CREATE OR REPLACE FUNCTION public.online_uber_step_get(p_org uuid, p_id uuid)
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT jsonb_build_object('status', o.status, 'external_id', o.external_id, 'fulfilment', o.fulfilment, 'code', o.external_code,
    'scheduled', EXISTS (SELECT 1 FROM online.uber_events e
                          WHERE e.resource_id = o.external_id AND e.event_type = 'orders.scheduled.notification'))
    FROM online.orders o WHERE o.id = p_id AND o.org_id = p_org AND o.channel = 'UBER_EATS';
$function$;

CREATE OR REPLACE FUNCTION public.online_uber_step_apply(p_org uuid, p_id uuid, p_step text, p_minutes integer, p_reason text, p_staff_name text, p_device_sn text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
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
  -- "Close order" on one Uber finished, for the store's own delivery.
  IF p_step = 'PICKED_UP' AND v_o.fulfilment = 'OWN_DELIVERY' AND v_o.external_done_at IS NOT NULL
     AND v_o.status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY') THEN
    UPDATE online.orders SET status = 'OUT_FOR_DELIVERY', accepted_at = coalesce(accepted_at, now()) WHERE id = p_id;
    RETURN online.order_step_core(p_org, p_id, 'DELIVERED', NULL, NULL, p_staff_name, p_device_sn, true);
  END IF;
  -- Something new to tell Uber: straight away, whatever happened to the one before.
  IF p_step IN ('OUT', 'DELIVERED') THEN
    UPDATE online.orders SET external_delivery_tries = 0, external_delivery_tried_at = NULL, external_delivery_result = NULL WHERE id = p_id;
  END IF;
  IF p_step = 'PICKED_UP' AND v_o.status = 'NEW' AND v_o.external_done_at IS NOT NULL THEN
    UPDATE online.orders SET status = 'ACCEPTED', accepted_at = now() WHERE id = p_id;
  END IF;
  RETURN online.order_step_core(p_org, p_id, p_step, p_minutes, p_reason, p_staff_name, p_device_sn, true);
END $function$;

-- Again after 1, 2, 3 ... at most 30 min, for 6 h.
CREATE OR REPLACE VIEW online.uber_delivery_due_v AS
  SELECT o.id FROM online.orders o
   WHERE o.channel = 'UBER_EATS' AND o.status IN ('OUT_FOR_DELIVERY', 'DELIVERED')
     AND coalesce(o.delivered_at, o.out_at) > now() - interval '6 hours'
     AND o.external_delivery_tries < 100
     AND (o.external_delivery_tried_at IS NULL
          OR o.external_delivery_tried_at < now() - make_interval(mins => greatest(1, least(o.external_delivery_tries, 30))))
     AND online.uber_delivery_wanted(o) IS NOT NULL;
REVOKE ALL ON online.uber_delivery_due_v FROM public, anon, authenticated;

CREATE OR REPLACE FUNCTION public.online_uber_delivery_claim() RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_out JSONB;
BEGIN
  WITH due AS (
    SELECT o.id FROM online.orders o WHERE o.id IN (SELECT d.id FROM online.uber_delivery_due_v d)
     ORDER BY o.external_delivery_tried_at NULLS FIRST LIMIT 20 FOR UPDATE SKIP LOCKED
  ), taken AS (
    UPDATE online.orders o SET external_delivery_tried_at = now(), external_delivery_tries = o.external_delivery_tries + 1
      FROM due WHERE o.id = due.id
    RETURNING o.id, o.external_id, o.external_code, online.uber_delivery_wanted(o) AS status
  )
  SELECT coalesce(jsonb_agg(to_jsonb(taken)), '[]'::jsonb) INTO v_out FROM taken WHERE status IS NOT NULL;
  RETURN v_out;
END $$;

-- What Uber answered to p_status. A late answer to "started" never undoes or blocks "delivered".
CREATE OR REPLACE FUNCTION public.online_uber_delivery_done(p_id UUID, p_status TEXT, p_ok BOOLEAN, p_final BOOLEAN, p_result TEXT)
RETURNS VOID LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
DECLARE v_o online.orders%ROWTYPE;
BEGIN
  SELECT * INTO v_o FROM online.orders WHERE id = p_id AND channel = 'UBER_EATS' FOR UPDATE;
  IF NOT FOUND THEN RETURN; END IF;
  IF p_ok THEN
    UPDATE online.orders SET
           external_delivery_result = CASE WHEN online.uber_delivery_wanted(v_o) IS NOT DISTINCT FROM p_status THEN NULL ELSE external_delivery_result END,
           external_delivery_sent = CASE WHEN external_delivery_sent = 'delivered' THEN 'delivered' ELSE p_status END
     WHERE id = p_id;
  ELSIF online.uber_delivery_wanted(v_o) = p_status THEN
    UPDATE online.orders SET external_delivery_result = left(coalesce(nullif(trim(p_result), ''), 'failed'), 200),
           external_delivery_tries = CASE WHEN p_final THEN 100 ELSE external_delivery_tries END
     WHERE id = p_id;
  END IF;
END $$;

-- Open orders to ask about: also the ones out with the driver.
CREATE OR REPLACE VIEW online.uber_orders_due_v AS
  SELECT id FROM online.orders
   WHERE channel = 'UBER_EATS' AND status IN ('NEW', 'ACCEPTED', 'READY', 'OUT_FOR_DELIVERY') AND external_done_at IS NULL
     AND created_at BETWEEN now() - interval '3 days' AND now() - interval '2 minutes'
     AND (external_checked_at IS NULL
          OR external_checked_at < now() - CASE WHEN status = 'NEW' THEN interval '2 minutes' ELSE interval '5 minutes' END);
REVOKE ALL ON online.uber_orders_due_v FROM public, anon, authenticated;

CREATE OR REPLACE FUNCTION online.uber_orders_kick() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, online, extensions AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM online.uber_orders_due_v) OR EXISTS (SELECT 1 FROM online.uber_delivery_due_v) THEN
    PERFORM net.http_post(url := 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/ubereats-orders',
                          headers := '{"Content-Type": "application/json"}'::jsonb, body := '{}'::jsonb,
                          timeout_milliseconds := 55000);
    RETURN jsonb_build_object('woke', true);
  END IF;
  RETURN jsonb_build_object('woke', false);
END $$;

REVOKE ALL ON FUNCTION online.uber_orders_kick() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_delivery_claim() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_uber_delivery_done(UUID, TEXT, BOOLEAN, BOOLEAN, TEXT) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_uber_delivery_claim() TO service_role;
GRANT EXECUTE ON FUNCTION public.online_uber_delivery_done(UUID, TEXT, BOOLEAN, BOOLEAN, TEXT) TO service_role;

COMMIT;
