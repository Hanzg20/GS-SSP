-- Arke: "you were not charged" only after Nuvei's own final answer (2026-11-30).
--
-- Nuvei's card form lets the customer try another card in the same session. A decline notification (DMN) marks the
-- attempt FAILED; when the next card was approved, confirm answered FAILED without asking Nuvei, so the phone could
-- say "You were not charged" although the card was (probably order D3, not proven). FAILED alone (a DMN, or
-- cancelled_by_customer) is not final while the attempt has a Nuvei session.
--
--  * online_pay_get: a FAILED attempt can use its one Nuvei status check too (still once per attempt, OPEN or FAILED).
--  * declined_at: set only when that check said declined. arke-pay says FAILED only then, or when there never was
--    a session; otherwise PENDING (a late approved DMN still settles the attempt, as before).
-- Apply before deploying arke-pay. Roll back arke-pay first, then the functions; the column can stay.

ALTER TABLE online.payments ADD COLUMN IF NOT EXISTS declined_at TIMESTAMPTZ;
COMMENT ON COLUMN online.payments.declined_at IS
  'When Nuvei getPaymentStatus said this attempt was declined. FAILED without it can still turn out paid.';

CREATE OR REPLACE FUNCTION public.online_pay_get(p_id uuid, p_token text, p_claim_status_check boolean)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_p online.payments%ROWTYPE; v_claimed BOOLEAN := false;
BEGIN
  SELECT p.* INTO v_p FROM online.payments p
   WHERE p.id = p_id AND (p_token IS NULL OR EXISTS (SELECT 1 FROM online.orders o WHERE o.id = p.order_id AND o.public_token = p_token))
   FOR UPDATE;
  IF NOT FOUND THEN RETURN NULL; END IF;
  IF p_claim_status_check AND v_p.status IN ('OPEN', 'FAILED') AND v_p.status_checked_at IS NULL AND v_p.session_token IS NOT NULL THEN
    UPDATE online.payments SET status_checked_at = now() WHERE id = p_id;
    v_claimed := true;
  END IF;
  RETURN to_jsonb(v_p) || jsonb_build_object('claimed', v_claimed);
END $function$;

-- Nuvei's status check said declined. Returns the attempt's status afterwards: an approved DMN may have settled it meanwhile.
CREATE OR REPLACE FUNCTION public.online_pay_declined(p_id uuid, p_reason text)
 RETURNS text
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_status TEXT;
BEGIN
  UPDATE online.payments SET status = 'FAILED', reason = left(p_reason, 200), declined_at = now()
   WHERE id = p_id AND status IN ('OPEN', 'FAILED');
  SELECT status INTO v_status FROM online.payments WHERE id = p_id;
  RETURN v_status;
END $function$;

REVOKE ALL ON FUNCTION public.online_pay_declined(uuid, text) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_pay_declined(uuid, text) TO service_role;
