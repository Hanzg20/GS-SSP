-- Arke step 4 (2026-12-01): a signed-in customer pays an order with the store's VIP balance, sees "my coupons", and
-- spends store points online.
--
-- Needs 2026-12-01_arke_login.sql and 2026-12-01_arke_vip_online.sql first. Each part has its own store switch, all
-- off: online.stores.vip_pay_enabled, points_online_enabled (my coupons follows login_enabled). With them off, and
-- for every call that doesn't pass the new arguments, the live functions changed here behave exactly as before:
-- online_place_order (+ p_session, p_rewards), online_pay_settle (+ points spent), online_refund_begin (+ VIP refund),
-- online_refund_done (+ points given back), online_order_status (+ paid_with / points_redeemed).
--
-- Rules:
--   * Only a signed-in customer (verified phone): the 6-character member code alone never spends anything online.
--   * VIP: the whole order (with tip) from the account's own card, only when the balance covers it. The deduction,
--     the payment row (online.payments, method VIP, no Nuvei) and the order going to the store are one transaction:
--     either all happen or none. A rejected order gives the money back to the card (online_refund_begin, through the
--     same desk / sweep refund path), with no "refunded to your card" email.
--   * Points: whole rewards (member.settings reward_points -> reward_cents) as a discount on the food, not with a
--     coupon, never more than the food. The member is the one with the account's verified phone; points are taken
--     when the order is paid (ledger REDEEM 'ARKE:<order>', once) and given back if it is refunded (RESTORE). If
--     the points were spent elsewhere between placing and paying, the balance can go below zero (rare; noted).
--   * My coupons: the store's coupons Cael "gave to" this phone number (coupons.given_to), still usable online.

ALTER TABLE online.stores ADD COLUMN IF NOT EXISTS vip_pay_enabled BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE online.stores ADD COLUMN IF NOT EXISTS points_online_enabled BOOLEAN NOT NULL DEFAULT false;
COMMENT ON COLUMN online.stores.vip_pay_enabled IS 'Signed-in customers can pay Arke orders with their VIP balance.';
COMMENT ON COLUMN online.stores.points_online_enabled IS 'Signed-in customers can spend store points on Arke orders.';

ALTER TABLE online.payments ADD COLUMN IF NOT EXISTS method TEXT NOT NULL DEFAULT 'CARD';
ALTER TABLE online.payments DROP CONSTRAINT IF EXISTS payments_method_check;
ALTER TABLE online.payments ADD CONSTRAINT payments_method_check CHECK (method IN ('CARD', 'VIP'));
ALTER TABLE online.payments ADD COLUMN IF NOT EXISTS vip_card_uid TEXT REFERENCES public.vip_cards(card_uid) ON DELETE SET NULL;

ALTER TABLE online.orders ADD COLUMN IF NOT EXISTS points_redeemed INTEGER NOT NULL DEFAULT 0;
ALTER TABLE online.orders DROP CONSTRAINT IF EXISTS orders_points_redeemed_check;
ALTER TABLE online.orders ADD CONSTRAINT orders_points_redeemed_check CHECK (points_redeemed >= 0);
ALTER TABLE online.orders ADD COLUMN IF NOT EXISTS redeem_member_id UUID REFERENCES member.members(id) ON DELETE SET NULL;

-- The items' tax after a discount spread over every line (coupon_quote's rule: each rate rounded once).
CREATE OR REPLACE FUNCTION online.tax_after_discount(p_lines jsonb, p_disc integer)
 RETURNS integer
 LANGUAGE sql
 IMMUTABLE
AS $function$
  WITH b AS (SELECT coalesce(sum((l->>'quantity')::INT * (l->>'unit_price_cents')::INT), 0) base FROM jsonb_array_elements(p_lines) l)
  SELECT coalesce(sum(round(t * r / 10000.0)), 0)::INT FROM (
    SELECT (l->>'tax_rate_bps')::INT r,
           sum((l->>'quantity')::INT * (l->>'unit_price_cents')::INT
               - CASE WHEN b.base > 0 THEN (l->>'quantity')::INT * (l->>'unit_price_cents')::INT * p_disc / b.base::NUMERIC ELSE 0 END) t
      FROM jsonb_array_elements(p_lines) l, b GROUP BY 1) x;
$function$;

-- The signed-in customer at this store (NULL when signed out or another store's session).
CREATE OR REPLACE FUNCTION online.customer_at(p_org uuid, p_session text)
 RETURNS online.customers
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  SELECT c.* FROM online.customers c WHERE c.org_id = p_org AND c.id = (online.session_of(p_session)).customer_id;
$function$;

-- For checkout (anon, the session token is the credential): what this customer can use on an order here. NULL = signed out.
CREATE OR REPLACE FUNCTION public.online_my_wallet(p_slug text, p_session text)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online', 'member'
AS $function$
DECLARE v_s online.stores%ROWTYPE; v_c online.customers%ROWTYPE; v_card vip_cards%ROWTYPE; v_set member.settings%ROWTYPE; v_pts INT;
BEGIN
  SELECT * INTO v_s FROM online.stores WHERE slug = lower(trim(p_slug)) AND login_enabled;
  IF NOT FOUND THEN RETURN NULL; END IF;
  SELECT * INTO v_c FROM online.customer_at(v_s.org_id, p_session);
  IF v_c.id IS NULL THEN RETURN NULL; END IF;
  IF v_s.vip_pay_enabled THEN
    SELECT * INTO v_card FROM vip_cards WHERE card_uid = v_c.vip_card_uid AND org_id = v_s.org_id AND is_active
       AND (card_expiration_date IS NULL OR card_expiration_date >= CURRENT_DATE);
  END IF;
  IF v_s.points_online_enabled THEN
    SELECT * INTO v_set FROM member.settings WHERE org_id = v_s.org_id AND enabled AND reward_points > 0 AND reward_cents > 0;
    IF v_set.org_id IS NOT NULL THEN
      v_pts := coalesce((SELECT points FROM member.members WHERE org_id = v_s.org_id AND phone = v_c.phone), 0);
    END IF;
  END IF;
  RETURN jsonb_build_object(
    'vip', CASE WHEN v_card.card_uid IS NOT NULL THEN jsonb_build_object('balance_cents', v_card.balance_cents) END,
    'points', CASE WHEN v_set.org_id IS NOT NULL THEN jsonb_build_object('balance', v_pts, 'reward_points', v_set.reward_points,
                'reward_cents', v_set.reward_cents) END,
    'coupons', coalesce((
      SELECT jsonb_agg(jsonb_build_object('code', k.code, 'type', k.type, 'value', k.value, 'expires_at', k.expires_at,
               'product', (SELECT p.name FROM products p WHERE p.id = k.applicable_product_id)) ORDER BY k.expires_at NULLS LAST, k.code)
        FROM coupons k
       WHERE k.org_id = v_s.org_id AND k.given_to IS NOT NULL AND member_phone(k.given_to) = v_c.phone
         AND coalesce(k.is_active, false) AND (k.expires_at IS NULL OR k.expires_at > now()) AND k.uses_count < k.max_uses
         AND k.type IN ('PERCENT_OFF', 'FIXED_OFF')), '[]'::jsonb));
END $function$;

-- Placing an order: the live function plus spending points (p_session + p_rewards). Same answers otherwise.
DROP FUNCTION IF EXISTS public.online_place_order(text, jsonb, text, text, text, text, text, jsonb, timestamp with time zone, text, boolean);
CREATE OR REPLACE FUNCTION public.online_place_order(p_slug text, p_items jsonb, p_name text, p_phone text, p_note text, p_client_ref text, p_fulfilment text DEFAULT 'PICKUP'::text, p_address jsonb DEFAULT NULL::jsonb, p_scheduled_for timestamp with time zone DEFAULT NULL::timestamp with time zone, p_coupon text DEFAULT NULL::text, p_points boolean DEFAULT false, p_session text DEFAULT NULL::text, p_rewards integer DEFAULT 0)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_s online.stores%ROWTYPE; v_existing online.orders%ROWTYPE; v_priced JSONB; v_phone TEXT; v_id UUID; v_token TEXT;
        v_ful TEXT := upper(coalesce(nullif(trim(p_fulfilment), ''), 'PICKUP')); v_dp JSONB; v_addr JSONB;
        v_sub INT; v_fee INT := 0; v_tax INT; v_cq JSONB; v_coupon TEXT; v_disc INT := 0;
        v_c online.customers%ROWTYPE; v_set member.settings%ROWTYPE; v_member member.members%ROWTYPE; v_redeem INT := 0;
BEGIN
  SELECT * INTO v_s FROM online.stores WHERE slug = lower(trim(p_slug));
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_store'); END IF;
  IF coalesce(trim(p_client_ref), '') = '' OR length(p_client_ref) > 64 OR v_ful NOT IN ('PICKUP', 'OWN_DELIVERY') THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_request');
  END IF;
  SELECT * INTO v_existing FROM online.orders WHERE org_id = v_s.org_id AND client_ref = p_client_ref;
  IF FOUND THEN
    RETURN jsonb_build_object('success', true, 'duplicate', true, 'id', v_existing.id, 'token', v_existing.public_token,
      'subtotal_cents', v_existing.subtotal_cents, 'tax_cents', v_existing.tax_cents, 'delivery_fee_cents', v_existing.delivery_fee_cents,
      'discount_cents', v_existing.discount_cents);
  END IF;
  IF p_scheduled_for IS NULL THEN
    IF NOT online.open_now(v_s) THEN RETURN jsonb_build_object('success', false, 'message', 'store_closed'); END IF;
  ELSIF NOT (p_scheduled_for = ANY (online.slot_times(v_s, v_ful))) THEN
    RETURN jsonb_build_object('success', false, 'message', 'slot_gone');
  END IF;
  IF NOT EXISTS (SELECT 1 FROM merchant_acquirer_accounts a WHERE a.org_id = v_s.org_id AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE') THEN
    RETURN jsonb_build_object('success', false, 'message', 'online_pay_off');
  END IF;

  IF coalesce(trim(p_name), '') = '' THEN RETURN jsonb_build_object('success', false, 'message', 'name_required'); END IF;
  v_phone := regexp_replace(coalesce(p_phone, ''), '[^0-9+]', '', 'g');
  IF length(regexp_replace(v_phone, '[^0-9]', '', 'g')) NOT BETWEEN 10 AND 15 THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_phone');
  END IF;

  -- Abuse limits: one phone number, and the store as a whole, can't flood it with unpaid orders.
  IF (SELECT count(*) FROM online.orders WHERE org_id = v_s.org_id AND customer_phone = v_phone AND created_at > now() - interval '10 minutes') >= 5
     OR (SELECT count(*) FROM online.orders WHERE org_id = v_s.org_id AND status = 'AWAITING_PAYMENT' AND created_at > now() - interval '10 minutes') >= 40 THEN
    RETURN jsonb_build_object('success', false, 'message', 'too_many_orders');
  END IF;

  v_priced := online.price_lines(v_s.org_id, p_items);
  IF NOT (v_priced->>'success')::BOOLEAN THEN RETURN v_priced; END IF;
  v_sub := (v_priced->>'subtotal_cents')::INT;
  v_tax := (v_priced->>'tax_cents')::INT;
  IF coalesce(trim(p_coupon), '') <> '' THEN
    v_cq := online.coupon_quote(v_s.org_id, p_coupon, v_priced->'lines');
    IF NOT (v_cq->>'success')::BOOLEAN THEN RETURN v_cq; END IF;
    v_coupon := v_cq->>'code';
    v_disc := (v_cq->>'discount_cents')::INT;
    v_tax := (v_cq->>'tax_cents')::INT;
  END IF;

  -- Store points, signed in only (2026-12-01_arke_wallet.sql): whole rewards off the food, not with a coupon.
  IF coalesce(p_rewards, 0) <> 0 THEN
    IF p_rewards < 0 OR p_rewards > 100 THEN RETURN jsonb_build_object('success', false, 'message', 'bad_request'); END IF;
    IF v_coupon IS NOT NULL THEN RETURN jsonb_build_object('success', false, 'message', 'points_with_coupon'); END IF;
    IF NOT (v_s.points_online_enabled AND v_s.login_enabled) THEN RETURN jsonb_build_object('success', false, 'message', 'points_off'); END IF;
    SELECT * INTO v_c FROM online.customer_at(v_s.org_id, p_session);
    IF v_c.id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'signed_out'); END IF;
    SELECT * INTO v_set FROM member.settings WHERE org_id = v_s.org_id AND enabled AND reward_points > 0 AND reward_cents > 0;
    IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'points_off'); END IF;
    SELECT * INTO v_member FROM member.members WHERE org_id = v_s.org_id AND phone = v_c.phone;
    v_redeem := p_rewards * v_set.reward_points;
    IF coalesce(v_member.points, 0) < v_redeem THEN RETURN jsonb_build_object('success', false, 'message', 'points_short'); END IF;
    IF p_rewards * v_set.reward_cents > v_sub THEN RETURN jsonb_build_object('success', false, 'message', 'points_too_many'); END IF;
    v_disc := p_rewards * v_set.reward_cents;
    v_tax := online.tax_after_discount(v_priced->'lines', v_disc);
  END IF;

  IF v_ful = 'OWN_DELIVERY' THEN
    IF p_address IS NULL OR jsonb_typeof(p_address) <> 'object' OR length(trim(coalesce(p_address->>'line1', ''))) < 3 THEN
      RETURN jsonb_build_object('success', false, 'message', 'address_required');
    END IF;
    v_dp := online.delivery_price(v_s, p_address->>'postal', v_sub);
    IF NOT (v_dp->>'success')::BOOLEAN THEN RETURN v_dp; END IF;
    v_fee := (v_dp->>'fee_cents')::INT;
    v_tax := v_tax + (v_dp->>'fee_tax_cents')::INT;
    v_addr := jsonb_strip_nulls(jsonb_build_object(
      'line1', left(trim(p_address->>'line1'), 120),
      'unit', nullif(left(trim(coalesce(p_address->>'unit', '')), 20), ''),
      'city', nullif(left(trim(coalesce(p_address->>'city', '')), 60), ''),
      'postal', substr(v_dp->>'postal', 1, 3) || ' ' || substr(v_dp->>'postal', 4, 3),
      'instructions', nullif(left(trim(coalesce(p_address->>'instructions', '')), 200), '')));
  END IF;

  INSERT INTO online.orders (org_id, client_ref, fulfilment, customer_name, customer_phone, note, items, subtotal_cents, tax_cents,
                             delivery_address, delivery_zone, delivery_fee_cents, scheduled_for, coupon_code, discount_cents, earn_points,
                             points_redeemed, redeem_member_id)
  VALUES (v_s.org_id, p_client_ref, v_ful, left(trim(p_name), 40), v_phone, nullif(left(trim(coalesce(p_note, '')), 200), ''),
          v_priced->'lines', v_sub, v_tax, v_addr, v_dp->>'zone', v_fee, p_scheduled_for, v_coupon, v_disc, coalesce(p_points, false),
          v_redeem, CASE WHEN v_redeem > 0 THEN v_member.id END)
  RETURNING id, public_token INTO v_id, v_token;
  RETURN jsonb_build_object('success', true, 'id', v_id, 'token', v_token,
    'subtotal_cents', v_sub, 'tax_cents', v_tax, 'delivery_fee_cents', v_fee, 'discount_cents', v_disc)
    || CASE WHEN v_redeem > 0 THEN jsonb_build_object('points_redeemed', v_redeem) ELSE '{}'::jsonb END;
END $function$;
REVOKE ALL ON FUNCTION public.online_place_order(text, jsonb, text, text, text, text, text, jsonb, timestamp with time zone, text, boolean, text, integer) FROM public;
GRANT EXECUTE ON FUNCTION public.online_place_order(text, jsonb, text, text, text, text, text, jsonb, timestamp with time zone, text, boolean, text, integer) TO anon, authenticated, service_role;

-- Paid: the live function plus taking the points the order spent (once, never stopping the order).
CREATE OR REPLACE FUNCTION public.online_pay_settle(p_id uuid, p_transaction_id text, p_paid_cents integer, p_auth_code text, p_card text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_p online.payments%ROWTYPE; v_o online.orders%ROWTYPE; v_s online.stores%ROWTYPE; v_day DATE; v_no INT; v_code TEXT;
BEGIN
  SELECT * INTO v_p FROM online.payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'payment_not_found'); END IF;
  IF v_p.status IN ('PAID', 'REFUNDING', 'VOIDED', 'REFUNDED') THEN RETURN jsonb_build_object('success', true, 'duplicate', true); END IF;
  IF coalesce(trim(p_transaction_id), '') = '' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_transaction'); END IF;
  IF p_paid_cents IS DISTINCT FROM v_p.amount_cents + v_p.tip_cents THEN
    UPDATE online.payments SET reason = 'amount_mismatch: charged ' || coalesce(p_paid_cents::TEXT, '?') || ' tx ' || trim(p_transaction_id)
     WHERE id = p_id;
    RETURN jsonb_build_object('success', false, 'message', 'amount_mismatch');
  END IF;
  SELECT * INTO v_o FROM online.orders WHERE id = v_p.order_id FOR UPDATE;
  IF v_o.status NOT IN ('AWAITING_PAYMENT', 'EXPIRED') THEN
    -- The order was already paid by another attempt: this money is extra -- a person refunds it.
    UPDATE online.payments SET status = 'PAID', paid_at = now(), transaction_id = trim(p_transaction_id),
           auth_code = nullif(trim(p_auth_code), ''), card = nullif(trim(p_card), ''), reason = 'second_payment'
     WHERE id = p_id;
    RETURN jsonb_build_object('success', false, 'message', 'second_payment');
  END IF;

  UPDATE online.payments SET status = 'PAID', paid_at = now(), transaction_id = trim(p_transaction_id),
         auth_code = nullif(trim(p_auth_code), ''), card = nullif(trim(p_card), ''), reason = NULL
   WHERE id = p_id;

  SELECT * INTO v_s FROM online.stores WHERE org_id = v_o.org_id FOR UPDATE;
  -- Numbered within the day the order is collected: a booked order takes its booked day's next number, so
  -- tomorrow's first walk-up order is A2, not a second A1. The store row lock above keeps two payments apart.
  v_day := (coalesce(v_o.scheduled_for, now()) AT TIME ZONE v_s.timezone)::DATE;
  SELECT coalesce(max(pickup_no), 0) + 1 INTO v_no FROM online.orders
   WHERE org_id = v_o.org_id AND pickup_day = v_day AND pickup_no IS NOT NULL;
  IF v_day = (now() AT TIME ZONE v_s.timezone)::DATE THEN
    UPDATE online.stores SET last_pickup_day = v_day, last_pickup_no = v_no WHERE org_id = v_s.org_id;
  END IF;
  UPDATE online.orders SET status = 'NEW', paid_at = now(), tip_cents = v_p.tip_cents, pickup_no = v_no, pickup_day = v_day
   WHERE id = v_o.id;
  IF v_o.coupon_code IS NOT NULL THEN
    -- Counted even if the last use went to someone else meanwhile: this customer already paid the discounted price.
    UPDATE coupons SET uses_count = uses_count + 1 WHERE code = v_o.coupon_code;
    INSERT INTO coupon_redemptions (coupon_code, device_sn, ecr_ref_num) VALUES (v_o.coupon_code, NULL, 'ARKE:' || v_o.id);
  END IF;
  IF v_o.points_redeemed > 0 AND v_o.redeem_member_id IS NOT NULL THEN
    -- Taken now, once; the customer already paid the lower price, so this never stops the order (2026-12-01_arke_wallet.sql).
    BEGIN
      PERFORM member_points_apply(v_o.redeem_member_id, 'REDEEM', -v_o.points_redeemed, 'ARKE:' || v_o.id, 'online order', 'Arke online', NULL);
    EXCEPTION WHEN OTHERS THEN
      RAISE WARNING 'arke points redeem failed for %: %', v_o.id, SQLERRM;
    END;
  END IF;
  IF v_o.earn_points THEN
    PERFORM online.order_earn(v_o.id);
  END IF;
  v_code := CASE WHEN v_o.fulfilment = 'PICKUP' THEN 'A' ELSE 'D' END || v_no;
  RETURN jsonb_build_object('success', true, 'pickup_code', v_code,
    'mail', jsonb_build_object('email', v_p.email, 'lang', v_p.lang, 'token', v_o.public_token, 'code', v_code,
      'fulfilment', v_o.fulfilment, 'store', (SELECT coalesce(nullif(trim(brand_name), ''), name) FROM organizations WHERE id = v_o.org_id),
      'total_cents', v_p.amount_cents + v_p.tip_cents));
END $function$;

-- Paying with the VIP balance (arke-vip pay_order, service_role): deduction + payment + paid order, all or nothing.
CREATE OR REPLACE FUNCTION public.online_vip_pay_order(p_session text, p_token text, p_tip_cents integer, p_email text, p_lang text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_o online.orders%ROWTYPE; v_s online.stores%ROWTYPE; v_c online.customers%ROWTYPE; v_card vip_cards%ROWTYPE;
        v_amount INT; v_tip INT := coalesce(p_tip_cents, 0); v_total INT; v_daily INT; v_id UUID; v_ledger BIGINT; v_settled JSONB;
BEGIN
  SELECT * INTO v_o FROM online.orders WHERE public_token = p_token AND channel = 'ARKE' FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_order'); END IF;
  SELECT * INTO v_s FROM online.stores WHERE org_id = v_o.org_id;
  IF NOT (v_s.vip_pay_enabled AND v_s.login_enabled) THEN RETURN jsonb_build_object('success', false, 'message', 'vip_pay_off'); END IF;
  SELECT * INTO v_c FROM online.customer_at(v_o.org_id, p_session);
  IF v_c.id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'signed_out'); END IF;
  IF v_o.status <> 'AWAITING_PAYMENT' THEN RETURN jsonb_build_object('success', false, 'message', 'order_' || lower(v_o.status)); END IF;
  IF v_o.created_at < now() - interval '30 minutes' THEN RETURN jsonb_build_object('success', false, 'message', 'order_expired'); END IF;
  IF v_tip < 0 OR v_tip > greatest(v_o.subtotal_cents, 2000) THEN RETURN jsonb_build_object('success', false, 'message', 'bad_tip'); END IF;

  SELECT * INTO v_card FROM vip_cards WHERE card_uid = v_c.vip_card_uid FOR UPDATE;
  IF v_card.card_uid IS NULL OR v_card.org_id IS DISTINCT FROM v_o.org_id THEN RETURN jsonb_build_object('success', false, 'message', 'no_card'); END IF;
  IF NOT v_card.is_active OR (v_card.card_expiration_date IS NOT NULL AND v_card.card_expiration_date < CURRENT_DATE) THEN
    RETURN jsonb_build_object('success', false, 'message', 'card_inactive');
  END IF;
  v_amount := v_o.subtotal_cents - v_o.discount_cents + v_o.delivery_fee_cents + v_o.tax_cents;
  v_total := v_amount + v_tip;
  IF v_card.balance_cents < v_total THEN
    RETURN jsonb_build_object('success', false, 'message', 'insufficient_balance', 'balance_cents', v_card.balance_cents);
  END IF;
  v_daily := CASE WHEN v_card.daily_spent_date = CURRENT_DATE THEN coalesce(v_card.daily_spent_cents, 0) ELSE 0 END;
  IF v_card.max_daily_cents IS NOT NULL AND v_daily + v_total > v_card.max_daily_cents THEN
    RETURN jsonb_build_object('success', false, 'message', 'daily_limit_exceeded');
  END IF;

  INSERT INTO online.payments (org_id, order_id, amount_cents, tax_cents, tip_cents, method, vip_card_uid, email, lang)
  VALUES (v_o.org_id, v_o.id, v_amount, v_o.tax_cents, v_tip, 'VIP', v_card.card_uid,
          nullif(left(trim(coalesce(p_email, '')), 200), ''), CASE WHEN p_lang IN ('zh', 'en', 'fr', 'ar') THEN p_lang END)
  RETURNING id INTO v_id;
  UPDATE vip_cards SET balance_cents = balance_cents - v_total, daily_spent_cents = v_daily + v_total, daily_spent_date = CURRENT_DATE
   WHERE card_uid = v_card.card_uid;
  INSERT INTO vip_card_ledger (card_uid, org_id, kind, amount_cents, balance_before_cents, balance_after_cents, source_ref)
  VALUES (v_card.card_uid, v_o.org_id, 'DEDUCT', v_total, v_card.balance_cents, v_card.balance_cents - v_total, 'ARKE_ORDER:' || v_o.id)
  RETURNING id INTO v_ledger;
  v_settled := online_pay_settle(v_id, 'VIP:' || v_ledger, v_total, NULL, 'VIP ' || v_card.qr_code);
  IF NOT coalesce((v_settled->>'success')::BOOLEAN, false) OR (v_settled->>'duplicate')::BOOLEAN THEN
    RAISE EXCEPTION 'vip pay not settled: %', v_settled->>'message';   -- nothing taken, nothing paid
  END IF;
  PERFORM online.claim_orders(v_c.id, ARRAY[p_token]);
  RETURN v_settled || jsonb_build_object('balance_cents', v_card.balance_cents - v_total, 'payment_id', v_id);
END $function$;

-- Giving back a rejected order: the live function plus a VIP payment, which goes back to the card right here.
CREATE OR REPLACE FUNCTION public.online_refund_begin(p_org uuid, p_order_id uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_p online.payments%ROWTYPE; v_d vip_card_ledger%ROWTYPE; v_card vip_cards%ROWTYPE;
BEGIN
  SELECT p.* INTO v_p FROM online.payments p JOIN online.orders o ON o.id = p.order_id
   WHERE p.order_id = p_order_id AND o.org_id = p_org AND o.status = 'REJECTED' AND p.status = 'PAID'
   ORDER BY p.paid_at LIMIT 1 FOR UPDATE OF p;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'nothing_to_refund'); END IF;
  UPDATE online.payments SET status = 'REFUNDING' WHERE id = v_p.id;
  IF v_p.method = 'VIP' THEN
    -- Back onto the card it came from, once (2026-12-01_arke_wallet.sql); no "back on your card" email.
    SELECT * INTO v_d FROM vip_card_ledger WHERE source_ref = 'ARKE_ORDER:' || v_p.order_id AND kind = 'DEDUCT';
    IF v_d.id IS NULL THEN
      UPDATE online.payments SET status = 'PAID', reason = 'refund failed: no vip deduction' WHERE id = v_p.id;
      RETURN jsonb_build_object('success', false, 'message', 'vip_refund_failed');
    END IF;
    IF NOT EXISTS (SELECT 1 FROM vip_card_ledger WHERE source_ref = v_d.source_ref AND kind = 'REFUND') THEN
      SELECT * INTO v_card FROM vip_cards WHERE card_uid = v_d.card_uid FOR UPDATE;
      UPDATE vip_cards SET balance_cents = balance_cents + v_d.amount_cents,
             daily_spent_cents = CASE WHEN daily_spent_date = CURRENT_DATE AND (v_d.created_at AT TIME ZONE 'America/Toronto')::date = CURRENT_DATE
                                      THEN greatest(daily_spent_cents - v_d.amount_cents, 0) ELSE daily_spent_cents END
       WHERE card_uid = v_d.card_uid;
      INSERT INTO vip_card_ledger (card_uid, org_id, kind, amount_cents, balance_before_cents, balance_after_cents, source_ref)
      VALUES (v_d.card_uid, v_d.org_id, 'REFUND', v_d.amount_cents, v_card.balance_cents, v_card.balance_cents + v_d.amount_cents, v_d.source_ref);
    END IF;
    PERFORM online_refund_done(v_p.id, 'REFUNDED', 'VIP');
    UPDATE online.orders SET refund_mail_status = coalesce(refund_mail_status, 'SKIPPED: vip') WHERE id = v_p.order_id;
    RETURN jsonb_build_object('success', true, 'done', true, 'id', v_p.id, 'status', 'REFUNDED', 'transaction_id', 'VIP');
  END IF;
  RETURN jsonb_build_object('success', true, 'id', v_p.id, 'acquirer_account_id', v_p.acquirer_account_id,
    'transaction_id', v_p.transaction_id, 'cents', v_p.amount_cents + v_p.tip_cents);
END $function$;

-- Refunded: the live function plus giving back the points the order spent.
CREATE OR REPLACE FUNCTION public.online_refund_done(p_id uuid, p_status text, p_refund_tx_id text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_p online.payments%ROWTYPE; v_o online.orders%ROWTYPE; l member.points_ledger%ROWTYPE;
BEGIN
  UPDATE online.payments SET status = CASE WHEN p_status = 'VOIDED' THEN 'VOIDED' ELSE 'REFUNDED' END,
         refund_tx_id = nullif(trim(p_refund_tx_id), ''), refunded_at = now()
   WHERE id = p_id AND status = 'REFUNDING'
  RETURNING * INTO v_p;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', true); END IF;
  SELECT * INTO v_o FROM online.orders WHERE id = v_p.order_id;
  IF v_o.status NOT IN ('REJECTED', 'CANCELLED') THEN RETURN jsonb_build_object('success', true); END IF;
  -- The order's money went back: so does its coupon use.
  WITH r AS (
    UPDATE coupon_redemptions cr SET released_at = now(), release_reason = 'arke_refund'
      FROM online.payments p
     WHERE p.id = p_id AND cr.ecr_ref_num = 'ARKE:' || p.order_id AND cr.released_at IS NULL
    RETURNING cr.coupon_code)
  UPDATE coupons c SET uses_count = greatest(c.uses_count - 1, 0) FROM r WHERE c.code = r.coupon_code;
  -- ... and its points: earned taken back (like a voided sale at the counter).
  IF v_o.member_id IS NOT NULL THEN
    BEGIN
      FOR l IN SELECT * FROM member.points_ledger WHERE member_id = v_o.member_id AND ecr_ref_num = 'ARKE:' || v_o.id AND reason = 'EARN' LOOP
        PERFORM member_points_apply(v_o.member_id, 'REVERSE', -l.delta, l.ecr_ref_num, 'online order refunded', 'Arke online', NULL);
      END LOOP;
    EXCEPTION WHEN OTHERS THEN
      RAISE WARNING 'arke points reversal failed for %: %', v_o.id, SQLERRM;
    END;
  END IF;
  -- ... and the points it spent come back (2026-12-01_arke_wallet.sql).
  IF v_o.redeem_member_id IS NOT NULL THEN
    BEGIN
      FOR l IN SELECT * FROM member.points_ledger WHERE member_id = v_o.redeem_member_id AND ecr_ref_num = 'ARKE:' || v_o.id AND reason = 'REDEEM' LOOP
        PERFORM member_points_apply(v_o.redeem_member_id, 'RESTORE', -l.delta, l.ecr_ref_num, 'online order refunded', 'Arke online', NULL);
      END LOOP;
    EXCEPTION WHEN OTHERS THEN
      RAISE WARNING 'arke points restore failed for %: %', v_o.id, SQLERRM;
    END;
  END IF;
  RETURN jsonb_build_object('success', true);
END $function$;

-- The order page: the live function plus how it was paid and the points it spent; a VIP refund says where it went.
CREATE OR REPLACE FUNCTION public.online_order_status(p_token text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_o online.orders%ROWTYPE; v_s online.stores%ROWTYPE; v_method TEXT;
BEGIN
  UPDATE online.orders SET status = 'EXPIRED'
   WHERE public_token = p_token AND status = 'AWAITING_PAYMENT' AND created_at < now() - interval '30 minutes'
     AND NOT EXISTS (SELECT 1 FROM online.payments p WHERE p.order_id = orders.id AND p.status = 'OPEN' AND p.created_at > now() - interval '15 minutes');
  SELECT * INTO v_o FROM online.orders WHERE public_token = p_token AND channel = 'ARKE';
  IF NOT FOUND THEN RETURN NULL; END IF;
  SELECT * INTO v_s FROM online.stores WHERE org_id = v_o.org_id;
  SELECT p.method INTO v_method FROM online.payments p
   WHERE p.order_id = v_o.id AND p.status IN ('PAID', 'REFUNDING', 'VOIDED', 'REFUNDED') ORDER BY p.paid_at NULLS LAST LIMIT 1;
  RETURN online.order_json(v_o, false) || jsonb_build_object(
    'store', jsonb_build_object('name', (SELECT coalesce(nullif(trim(brand_name), ''), name) FROM organizations WHERE id = v_o.org_id),
                                'logo_url', (SELECT logo_url FROM organizations WHERE id = v_o.org_id),
                                'slug', v_s.slug, 'address', v_s.address,
                                'phone', coalesce(v_s.phone, (SELECT support_phone FROM organizations WHERE id = v_o.org_id)),
                                'pickup_minutes', v_s.pickup_minutes, 'delivery_minutes', v_s.delivery_minutes, 'timezone', v_s.timezone,
                                'review_url', v_s.review_url),
    'refund', (SELECT CASE WHEN p.method = 'VIP' AND p.status = 'REFUNDED' THEN 'VIP_REFUNDED' ELSE p.status END
                 FROM online.payments p WHERE p.order_id = v_o.id AND p.status IN ('REFUNDING', 'VOIDED', 'REFUNDED')
                ORDER BY p.created_at DESC LIMIT 1),
    'paid_with', v_method,
    'points_redeemed', nullif(v_o.points_redeemed, 0));
END $function$;

REVOKE ALL ON FUNCTION online.customer_at(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION online.tax_after_discount(jsonb, integer) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_my_wallet(text, text) FROM public;
GRANT EXECUTE ON FUNCTION public.online_my_wallet(text, text) TO anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_pay_order(text, text, integer, text, text) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_vip_pay_order(text, text, integer, text, text) TO service_role;
