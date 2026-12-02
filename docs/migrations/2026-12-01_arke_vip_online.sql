-- Arke: buy or top up the store's VIP card on the phone (step 3 of the customer account plan, 2026-12-01).
--
-- Needs 2026-12-01_arke_login.sql first (online.customers / customer_sessions / session_of).
-- Off for every store until online.stores.vip_online_enabled is turned on (and login_enabled, and an ACTIVE
-- Nuvei account). Not applied yet: stored value needs a lawyer's word on Ontario gift card rules first.
--
-- How it works:
--   * Only a signed-in customer (verified phone, online.customer_sessions) can buy; the plans are the store's own
--     vip_load_plans (what the terminal sells), the price is the plan's amount, no tax, no tip.
--   * The payment is its own row in online.vip_payments (Arke's schema, separate from order payments), paid on the
--     store's own Nuvei account through the edge functions arke-vip / arke-vip-dmn. The plan's amount and bonus are
--     copied onto the row when it opens, so a plan changed meanwhile doesn't change what this payment buys.
--   * The card is credited ONLY in online_vip_settle, which only the server calls after Nuvei itself said approved
--     (getPaymentStatus once, or the signed DMN), only for the exact amount, and once per payment (the ledger's
--     unique source_ref 'ARKE_VIP:<payment id>'). Anything else approved -> REVIEW: a person refunds it.
--   * The account's card: the first purchase makes a new card (6-character member code, as at the terminal) and
--     ties it to the account; later purchases top it up. A card made at the terminal is NOT joined by phone number
--     (that number was typed, never verified) -- staff can join one later.
--   * Limits per account: 6 tries in 10 minutes, 3 paid loads in 24 hours.

ALTER TABLE online.stores ADD COLUMN IF NOT EXISTS vip_online_enabled BOOLEAN NOT NULL DEFAULT false;
COMMENT ON COLUMN online.stores.vip_online_enabled IS
  'Customers signed in on the Arke page can buy / top up the store''s VIP card (vip_load_plans) by card online.';

ALTER TABLE online.customers ADD COLUMN IF NOT EXISTS vip_card_uid TEXT REFERENCES public.vip_cards(card_uid) ON DELETE SET NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uq_online_customers_vip_card ON online.customers(vip_card_uid) WHERE vip_card_uid IS NOT NULL;

CREATE TABLE IF NOT EXISTS online.vip_payments (
  id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  org_id              UUID NOT NULL REFERENCES organizations(id) ON DELETE CASCADE,
  customer_id         UUID NOT NULL REFERENCES online.customers(id) ON DELETE RESTRICT,
  plan_id             UUID REFERENCES public.vip_load_plans(id) ON DELETE SET NULL,
  amount_cents        INTEGER NOT NULL CHECK (amount_cents > 0),      -- charged (the plan's amount when opened)
  bonus_cents         INTEGER NOT NULL DEFAULT 0 CHECK (bonus_cents >= 0),
  currency            TEXT NOT NULL DEFAULT 'CAD',
  status              TEXT NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'PAID', 'FAILED', 'REVIEW', 'REFUNDED')),
  acquirer_account_id UUID NOT NULL REFERENCES merchant_acquirer_accounts(id),
  session_token       TEXT,
  nuvei_order_id      TEXT,
  status_checked_at   TIMESTAMPTZ,       -- the one getPaymentStatus for this payment has been used
  transaction_id      TEXT,
  auth_code           TEXT,
  card                TEXT,              -- brand + last 4, never the number
  paid_cents          INTEGER,
  reason              TEXT,
  declined_at         TIMESTAMPTZ,       -- Nuvei's own status said declined
  card_uid            TEXT REFERENCES public.vip_cards(card_uid) ON DELETE SET NULL,   -- the card it loaded
  email               TEXT,
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  paid_at             TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS idx_online_vip_payments_customer ON online.vip_payments(customer_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_online_vip_payments_org ON online.vip_payments(org_id, created_at DESC);
ALTER TABLE online.vip_payments ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON online.vip_payments FROM anon, authenticated;

-- A 6-character member code / card uid like device_vip_load makes.
CREATE OR REPLACE FUNCTION online.new_vip_card(p_org uuid, p_phone text)
 RETURNS text
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_uid text; v_qr text;
BEGIN
  LOOP
    v_uid := 'VC' || upper(substr(replace(gen_random_uuid()::text, '-', ''), 1, 14));
    EXIT WHEN NOT EXISTS (SELECT 1 FROM vip_cards WHERE card_uid = v_uid);
  END LOOP;
  LOOP
    SELECT string_agg(substr('ABCDEFGHJKLMNPQRSTUVWXYZ23456789', floor(random() * 32)::int + 1, 1), '')
      INTO v_qr FROM generate_series(1, 6);
    EXIT WHEN NOT EXISTS (SELECT 1 FROM vip_cards WHERE qr_code = v_qr);
  END LOOP;
  INSERT INTO vip_cards (card_uid, org_id, balance_cents, is_active, qr_code, mobile_phone)
  VALUES (v_uid, p_org, 0, true, v_qr, p_phone);
  RETURN v_uid;
END $function$;

-- For the page (anon, the session token is the credential): the store's offer and the account's card. NULL = signed out / off.
CREATE OR REPLACE FUNCTION public.online_my_vip(p_slug text, p_session text)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_s online.customer_sessions%ROWTYPE; v_c online.customers%ROWTYPE; v_card vip_cards%ROWTYPE;
BEGIN
  SELECT * INTO v_s FROM online.session_of(p_session);
  IF v_s.id IS NULL THEN RETURN NULL; END IF;
  SELECT c.* INTO v_c FROM online.customers c JOIN online.stores st ON st.org_id = c.org_id
   WHERE c.id = v_s.customer_id AND st.slug = lower(trim(p_slug)) AND st.vip_online_enabled AND st.login_enabled;
  IF NOT FOUND THEN RETURN NULL; END IF;
  SELECT * INTO v_card FROM vip_cards WHERE card_uid = v_c.vip_card_uid AND org_id = v_c.org_id;
  RETURN jsonb_build_object(
    'can_buy', EXISTS (SELECT 1 FROM merchant_acquirer_accounts a WHERE a.org_id = v_c.org_id AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE')
               AND (v_card.card_uid IS NULL OR v_card.is_active),
    'card', CASE WHEN v_card.card_uid IS NOT NULL THEN jsonb_build_object(
              'code', v_card.qr_code, 'balance_cents', v_card.balance_cents, 'active', v_card.is_active) END,
    'plans', coalesce((SELECT jsonb_agg(jsonb_build_object('id', p.id, 'amount_cents', p.amount_cents, 'bonus_cents', p.bonus_cents,
                                                           'popular', coalesce(p.is_popular, false))
                                        ORDER BY p.sort_order, p.amount_cents)
                         FROM vip_load_plans p WHERE p.org_id = v_c.org_id AND p.is_active), '[]'::jsonb));
END $function$;

-- arke-vip open: a payment row for one plan. service_role only.
CREATE OR REPLACE FUNCTION public.online_vip_open(p_slug text, p_session text, p_plan_id uuid, p_email text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_s online.customer_sessions%ROWTYPE; v_c online.customers%ROWTYPE; v_plan vip_load_plans%ROWTYPE;
        v_account uuid; v_id uuid; v_active boolean;
BEGIN
  SELECT * INTO v_s FROM online.session_of(p_session);
  IF v_s.id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'signed_out'); END IF;
  SELECT c.* INTO v_c FROM online.customers c JOIN online.stores st ON st.org_id = c.org_id
   WHERE c.id = v_s.customer_id AND st.slug = lower(trim(p_slug)) AND st.vip_online_enabled AND st.login_enabled
   FOR UPDATE OF c;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'vip_off'); END IF;
  SELECT * INTO v_plan FROM vip_load_plans WHERE id = p_plan_id AND org_id = v_c.org_id AND is_active;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'plan_gone'); END IF;
  SELECT id INTO v_account FROM merchant_acquirer_accounts WHERE org_id = v_c.org_id AND acquirer = 'nuvei' AND status = 'ACTIVE';
  IF v_account IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'online_pay_off'); END IF;
  IF v_c.vip_card_uid IS NOT NULL THEN
    SELECT is_active INTO v_active FROM vip_cards WHERE card_uid = v_c.vip_card_uid;
    IF NOT coalesce(v_active, false) THEN RETURN jsonb_build_object('success', false, 'message', 'card_inactive'); END IF;
  END IF;
  IF (SELECT count(*) FROM online.vip_payments WHERE customer_id = v_c.id AND created_at > now() - interval '10 minutes') >= 6 THEN
    RETURN jsonb_build_object('success', false, 'message', 'too_many_attempts');
  END IF;
  IF (SELECT count(*) FROM online.vip_payments WHERE customer_id = v_c.id AND status IN ('PAID', 'REVIEW')
        AND paid_at > now() - interval '24 hours') >= 3 THEN
    RETURN jsonb_build_object('success', false, 'message', 'daily_limit');
  END IF;
  INSERT INTO online.vip_payments (org_id, customer_id, plan_id, amount_cents, bonus_cents, acquirer_account_id, email)
  VALUES (v_c.org_id, v_c.id, v_plan.id, v_plan.amount_cents, v_plan.bonus_cents, v_account,
          nullif(left(trim(coalesce(p_email, '')), 200), ''))
  RETURNING id INTO v_id;
  RETURN jsonb_build_object('success', true, 'id', v_id, 'acquirer_account_id', v_account,
                            'amount_cents', v_plan.amount_cents, 'bonus_cents', v_plan.bonus_cents);
END $function$;

CREATE OR REPLACE FUNCTION public.online_vip_attach(p_id uuid, p_session_token text, p_order_id text)
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  UPDATE online.vip_payments SET session_token = p_session_token, nuvei_order_id = p_order_id WHERE id = p_id AND status = 'OPEN';
$function$;

-- The payment for arke-vip (p_session must be the buyer's) or for the DMN (p_session NULL, service_role only anyway).
-- p_claim: take the one getPaymentStatus allowed for this payment ('claimed' says whether this call got it).
CREATE OR REPLACE FUNCTION public.online_vip_get(p_id uuid, p_session text, p_claim boolean)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_p online.vip_payments%ROWTYPE; v_claimed boolean := false;
BEGIN
  SELECT * INTO v_p FROM online.vip_payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN NULL; END IF;
  IF p_session IS NOT NULL AND v_p.customer_id IS DISTINCT FROM (online.session_of(p_session)).customer_id THEN RETURN NULL; END IF;
  IF p_claim AND v_p.status_checked_at IS NULL AND v_p.session_token IS NOT NULL AND v_p.status IN ('OPEN', 'FAILED') THEN
    UPDATE online.vip_payments SET status_checked_at = now() WHERE id = p_id;
    v_claimed := true;
  END IF;
  RETURN jsonb_build_object('id', v_p.id, 'status', v_p.status, 'acquirer_account_id', v_p.acquirer_account_id,
    'session_token', v_p.session_token, 'declined_at', v_p.declined_at, 'claimed', v_claimed,
    'amount_cents', v_p.amount_cents, 'bonus_cents', v_p.bonus_cents,
    'balance_cents', (SELECT balance_cents FROM vip_cards WHERE card_uid = v_p.card_uid));
END $function$;

-- Not paid: closed by the customer, a gateway error, or a declined DMN. Only an OPEN payment changes.
CREATE OR REPLACE FUNCTION public.online_vip_fail(p_id uuid, p_reason text)
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  UPDATE online.vip_payments SET status = 'FAILED', reason = left(p_reason, 200) WHERE id = p_id AND status = 'OPEN';
$function$;

-- Nuvei's own status said declined: final unless an approval already settled it. Returns the status now.
CREATE OR REPLACE FUNCTION public.online_vip_declined(p_id uuid, p_reason text)
 RETURNS text
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
  UPDATE online.vip_payments
     SET declined_at = coalesce(declined_at, now()),
         status = CASE WHEN status = 'OPEN' THEN 'FAILED' ELSE status END,
         reason = CASE WHEN status IN ('OPEN', 'FAILED') THEN left(p_reason, 200) ELSE reason END
   WHERE id = p_id
  RETURNING status;
$function$;

-- Nuvei approved (getPaymentStatus or the signed DMN): credit the account's card once. Only the server calls this.
CREATE OR REPLACE FUNCTION public.online_vip_settle(p_id uuid, p_transaction_id text, p_paid_cents integer, p_auth_code text, p_card text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_p online.vip_payments%ROWTYPE; v_c online.customers%ROWTYPE; v_card vip_cards%ROWTYPE; v_uid text;
        v_ref text; v_review text;
BEGIN
  SELECT * INTO v_p FROM online.vip_payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_payment'); END IF;
  IF v_p.status = 'PAID' THEN
    RETURN jsonb_build_object('success', true, 'already', true,
      'balance_cents', (SELECT balance_cents FROM vip_cards WHERE card_uid = v_p.card_uid));
  END IF;
  IF v_p.status NOT IN ('OPEN', 'FAILED') THEN
    RETURN jsonb_build_object('success', false, 'message', 'payment_' || lower(v_p.status));
  END IF;
  v_ref := 'ARKE_VIP:' || v_p.id;

  SELECT * INTO v_c FROM online.customers WHERE id = v_p.customer_id FOR UPDATE;
  IF p_paid_cents IS DISTINCT FROM v_p.amount_cents THEN
    v_review := 'amount_mismatch';
  ELSIF v_c.vip_card_uid IS NOT NULL THEN
    SELECT * INTO v_card FROM vip_cards WHERE card_uid = v_c.vip_card_uid FOR UPDATE;
    IF NOT coalesce(v_card.is_active, false) OR v_card.org_id IS DISTINCT FROM v_p.org_id THEN v_review := 'card_inactive'; END IF;
  END IF;
  IF v_review IS NOT NULL THEN
    -- Charged but not credited: a person refunds it (Nuvei) -- never credit a wrong amount or a stopped card.
    UPDATE online.vip_payments SET status = 'REVIEW', reason = v_review, transaction_id = p_transaction_id, auth_code = p_auth_code,
           card = left(p_card, 40), paid_cents = p_paid_cents, paid_at = now() WHERE id = p_id;
    RETURN jsonb_build_object('success', false, 'message', v_review);
  END IF;

  IF v_c.vip_card_uid IS NULL THEN
    v_uid := online.new_vip_card(v_p.org_id, v_c.phone);
    UPDATE online.customers SET vip_card_uid = v_uid WHERE id = v_c.id;
    SELECT * INTO v_card FROM vip_cards WHERE card_uid = v_uid FOR UPDATE;
  END IF;

  UPDATE vip_cards SET balance_cents = balance_cents + v_p.amount_cents + v_p.bonus_cents WHERE card_uid = v_card.card_uid;
  INSERT INTO vip_card_ledger (card_uid, org_id, kind, amount_cents, balance_before_cents, balance_after_cents, source_ref)
  VALUES (v_card.card_uid, v_p.org_id, 'LOAD', v_p.amount_cents, v_card.balance_cents, v_card.balance_cents + v_p.amount_cents, v_ref);
  IF v_p.bonus_cents > 0 THEN
    INSERT INTO vip_card_ledger (card_uid, org_id, kind, amount_cents, balance_before_cents, balance_after_cents, source_ref)
    VALUES (v_card.card_uid, v_p.org_id, 'BONUS', v_p.bonus_cents, v_card.balance_cents + v_p.amount_cents,
            v_card.balance_cents + v_p.amount_cents + v_p.bonus_cents, v_ref);
  END IF;
  UPDATE online.vip_payments SET status = 'PAID', reason = NULL, transaction_id = p_transaction_id, auth_code = p_auth_code,
         card = left(p_card, 40), paid_cents = p_paid_cents, paid_at = now(), card_uid = v_card.card_uid WHERE id = p_id;
  RETURN jsonb_build_object('success', true, 'code', v_card.qr_code,
    'balance_cents', v_card.balance_cents + v_p.amount_cents + v_p.bonus_cents);
END $function$;

REVOKE ALL ON FUNCTION online.new_vip_card(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_my_vip(text, text) FROM public;
GRANT EXECUTE ON FUNCTION public.online_my_vip(text, text) TO anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_open(text, text, uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_attach(uuid, text, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_get(uuid, text, boolean) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_fail(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_declined(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.online_vip_settle(uuid, text, integer, text, text) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_vip_open(text, text, uuid, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_vip_attach(uuid, text, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_vip_get(uuid, text, boolean) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_vip_fail(uuid, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_vip_declined(uuid, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.online_vip_settle(uuid, text, integer, text, text) TO service_role;
