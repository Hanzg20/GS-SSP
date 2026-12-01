-- Pay at the table: no false "you were not charged", no share paid twice unnoticed (2026-11-30).
-- The Arke fix (2026-11-30_arke_pay_confirm.sql) for dine.online_payments, plus what only a shared check has.
--
-- Nuvei's card form lets the customer try another card after a decline, so a decline notification (DMN) doesn't end
-- the attempt. It used to mark it FAILED, which (1) made confirm answer "not charged" without asking Nuvei, and
-- (2) freed the amount for another phone while the first form could still take it.
--
--  * dine_online_pay_note: scan-pay-dmn now only writes a decline down; the attempt stays OPEN and its amount
--    reserved (15 minutes at most, as before) until it is paid, cancelled, or Nuvei's status check says declined.
--  * dine_online_pay_declined / declined_at: that check's answer; scan-pay says FAILED only then, or when there
--    never was a session. dine_online_pay_get: a FAILED (cancelled) attempt can use its one check too.
--  * dine_online_pay_settle: locks the check (two payments settling at once each missed the other, so the check could
--    stay open) and records what this payment took beyond the check's total in overpaid_cents. The money is still in
--    dine.payments, so Ourea can refund it; scan-pay answers REVIEW and the phone says to show staff the screen.
--  * scan_pay_status: one attempt's state from our own records, for the phone to look at while the form is open
--    (never asks Nuvei). Needs the table's QR secret and the attempt's id.
-- Apply before deploying scan-pay and scan-pay-dmn. To roll back: the two functions first, then the SQL
-- functions; the columns can stay.

ALTER TABLE dine.online_payments
  ADD COLUMN IF NOT EXISTS declined_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS overpaid_cents INT NOT NULL DEFAULT 0;
COMMENT ON COLUMN dine.online_payments.declined_at IS
  'When Nuvei getPaymentStatus said this attempt was declined. FAILED without it can still turn out paid.';
COMMENT ON COLUMN dine.online_payments.overpaid_cents IS
  'What this payment took beyond the check''s total when it was recorded (tip not counted): staff refund it.';

CREATE OR REPLACE FUNCTION public.dine_online_pay_get(p_id uuid, p_token text, p_claim_status_check boolean)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
DECLARE v_p dine.online_payments%ROWTYPE; v_claimed BOOLEAN := false;
BEGIN
  SELECT o.* INTO v_p FROM dine.online_payments o
   WHERE o.id = p_id
     AND (p_token IS NULL OR EXISTS (SELECT 1 FROM dine.checks c JOIN dine.tables t ON t.id = c.table_id
                                      WHERE c.id = o.check_id AND t.qr_token = p_token))
   FOR UPDATE;
  IF NOT FOUND THEN RETURN NULL; END IF;
  IF p_claim_status_check AND v_p.status IN ('OPEN', 'FAILED') AND v_p.status_checked_at IS NULL AND v_p.session_token IS NOT NULL THEN
    UPDATE dine.online_payments SET status_checked_at = now() WHERE id = p_id;
    v_claimed := true;
  END IF;
  RETURN to_jsonb(v_p) || jsonb_build_object('claimed', v_claimed,
    'balance_cents', greatest(dine_check_total(v_p.check_id) - (SELECT coalesce(sum(amount_cents), 0) FROM dine.payments WHERE check_id = v_p.check_id AND refund_status IS NULL), 0));
END $function$;

-- A card was declined in the form (DMN): written down, the attempt stays OPEN -- the customer may try another card.
CREATE OR REPLACE FUNCTION public.dine_online_pay_note(p_id uuid, p_reason text)
 RETURNS void
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
  UPDATE dine.online_payments SET reason = left(p_reason, 200)
   WHERE id = p_id AND status = 'OPEN' AND coalesce(reason, '') NOT LIKE 'amount_mismatch%';
$function$;

-- Nuvei's status check said declined. Returns the attempt's status afterwards: an approved DMN may have settled it meanwhile.
CREATE OR REPLACE FUNCTION public.dine_online_pay_declined(p_id uuid, p_reason text)
 RETURNS text
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
DECLARE v_status TEXT;
BEGIN
  UPDATE dine.online_payments SET status = 'FAILED', reason = left(p_reason, 200), declined_at = now()
   WHERE id = p_id AND status IN ('OPEN', 'FAILED');
  SELECT status INTO v_status FROM dine.online_payments WHERE id = p_id;
  RETURN v_status;
END $function$;

CREATE OR REPLACE FUNCTION public.dine_online_pay_settle(p_id uuid, p_transaction_id text, p_paid_cents integer, p_auth_code text, p_card text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
DECLARE v_p dine.online_payments%ROWTYPE; v_check dine.checks%ROWTYPE; v_ref TEXT; v_total INT; v_paid INT; v_over INT; v_sn TEXT;
BEGIN
  SELECT * INTO v_p FROM dine.online_payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'payment_not_found'); END IF;
  IF v_p.status = 'PAID' THEN
    -- Already recorded (scan-pay's confirm and Nuvei's DMN both arrive): same answer as the first time.
    RETURN jsonb_build_object('success', true, 'duplicate', true, 'overpaid_cents', v_p.overpaid_cents, 'balance_cents',
      greatest(dine_check_total(v_p.check_id) - (SELECT coalesce(sum(amount_cents), 0) FROM dine.payments WHERE check_id = v_p.check_id AND refund_status IS NULL), 0));
  END IF;
  IF coalesce(trim(p_transaction_id), '') = '' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_transaction'); END IF;
  IF p_paid_cents IS DISTINCT FROM v_p.amount_cents + v_p.tip_cents THEN
    -- Never seen in a correct flow; left OPEN for a person to look at.
    UPDATE dine.online_payments SET reason = 'amount_mismatch: charged ' || coalesce(p_paid_cents::TEXT, '?') || ' tx ' || trim(p_transaction_id)
     WHERE id = p_id;
    RETURN jsonb_build_object('success', false, 'message', 'amount_mismatch');
  END IF;

  -- One payment at a time per check, like dine_record_payment: each must see the others before it adds up.
  SELECT * INTO v_check FROM dine.checks WHERE id = v_p.check_id FOR UPDATE;
  v_ref := 'NUVEI-' || trim(p_transaction_id);

  -- The store's Ourea: the one that opened the check, else the last seen;
  -- a store without an Ourea gets the terminal that opened the check.
  SELECT d.sn INTO v_sn FROM devices d
   WHERE d.org_id = v_p.org_id AND d.is_active AND d.app_version LIKE '%-ourea'
   ORDER BY (d.sn = v_check.opened_by_sn) DESC, d.last_seen DESC NULLS LAST LIMIT 1;
  IF v_sn IS NULL THEN
    SELECT sn INTO v_sn FROM devices WHERE sn = v_check.opened_by_sn;
  END IF;
  INSERT INTO dine.payments (check_id, ecr_ref_num, amount_cents, tax_cents, tip_cents, method, paid_by, device_sn)
  VALUES (v_p.check_id, v_ref, v_p.amount_cents, v_p.tax_cents, v_p.tip_cents, 'ONLINE', 'QR', v_sn)
  ON CONFLICT (ecr_ref_num) DO NOTHING;

  v_total := dine_check_total(v_p.check_id);
  SELECT coalesce(sum(amount_cents), 0) INTO v_paid FROM dine.payments WHERE check_id = v_p.check_id AND refund_status IS NULL;
  -- Someone else paid (another phone, the Ourea) or dishes were taken off while this card form was open.
  v_over := greatest(least(v_paid - v_total, v_p.amount_cents), 0);
  UPDATE dine.online_payments SET status = 'PAID', paid_at = now(), transaction_id = trim(p_transaction_id),
         auth_code = nullif(trim(p_auth_code), ''), card = nullif(trim(p_card), ''), overpaid_cents = v_over,
         reason = CASE WHEN v_over > 0 THEN 'overpaid' END
   WHERE id = p_id;
  UPDATE dine.checks SET status = CASE WHEN status IN ('OPEN', 'BILLED') AND v_paid >= v_total AND v_total > 0 THEN 'PAID' ELSE status END,
         closed_at = CASE WHEN status IN ('OPEN', 'BILLED') AND v_paid >= v_total AND v_total > 0 THEN now() ELSE closed_at END,
         updated_at = now()
   WHERE id = v_p.check_id;
  RETURN jsonb_build_object('success', true, 'overpaid_cents', v_over, 'balance_cents', greatest(v_total - v_paid, 0));
END $function$;

-- One payment attempt, from our own records: PAID, REVIEW (paid, but more than the check: staff look at it) or PENDING.
-- Never FAILED: that is scan-pay's to say, after Nuvei's answer.
CREATE OR REPLACE FUNCTION public.scan_pay_status(p_token text, p_id uuid)
 RETURNS jsonb
 LANGUAGE sql
 STABLE
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
  SELECT jsonb_build_object(
    'status', CASE WHEN o.status <> 'PAID' THEN 'PENDING' WHEN o.overpaid_cents > 0 THEN 'REVIEW' ELSE 'PAID' END,
    'balance_cents', greatest(dine_check_total(o.check_id) - (SELECT coalesce(sum(p.amount_cents), 0) FROM dine.payments p
                                                               WHERE p.check_id = o.check_id AND p.refund_status IS NULL), 0))
    FROM dine.online_payments o
    JOIN dine.checks c ON c.id = o.check_id
    JOIN dine.tables t ON t.id = c.table_id
   WHERE o.id = p_id AND t.qr_token = p_token;
$function$;

REVOKE ALL ON FUNCTION public.dine_online_pay_note(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.dine_online_pay_declined(uuid, text) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.scan_pay_status(text, uuid) FROM public;
GRANT EXECUTE ON FUNCTION public.dine_online_pay_note(uuid, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.dine_online_pay_declined(uuid, text) TO service_role;
GRANT EXECUTE ON FUNCTION public.scan_pay_status(text, uuid) TO anon, authenticated, service_role;
