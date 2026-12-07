-- 2026-12-07: Aegis QR -- payments the phone left behind. Nuvei's server notification (DMN) never
-- reached us in the sandbox (no qrbox / dine payment was ever settled by it alone), so a customer
-- who closes the page right after paying would leave an OPEN payment Nuvei actually charged, with
-- no machine start and no void. qrbox-sweep now asks Nuvei about every OPEN payment with a session
-- that is 6 minutes old (once, sweep_checked_at): approved -> recorded, and since it is past the
-- 5-minute start window, qrbox_pay_settle makes it VOID_DUE -> voided like any other; anything else
-- -> FAILED. docs/migrations/2026-12-07_aegis_qr.sql.
BEGIN;
ALTER TABLE qrbox.payments ADD COLUMN IF NOT EXISTS sweep_checked_at TIMESTAMPTZ;

CREATE OR REPLACE FUNCTION public.qrbox_sweep_open_claim() RETURNS TABLE (id UUID, acquirer_account_id UUID, session_token TEXT)
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
  WITH c AS (
    SELECT p.id FROM qrbox.payments p
     WHERE p.status = 'OPEN' AND p.session_token IS NOT NULL AND p.sweep_checked_at IS NULL
       AND p.created_at < now() - interval '6 minutes'
     ORDER BY p.created_at LIMIT 20 FOR UPDATE SKIP LOCKED)
  UPDATE qrbox.payments p SET sweep_checked_at = now() FROM c WHERE p.id = c.id
  RETURNING p.id, p.acquirer_account_id, p.session_token;
$$;
REVOKE ALL ON FUNCTION public.qrbox_sweep_open_claim() FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.qrbox_sweep_open_claim() TO service_role;

CREATE OR REPLACE FUNCTION qrbox.sweep_kick() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, qrbox, extensions AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM qrbox.payments
              WHERE (status IN ('PAID', 'SENT') AND paid_at < now() - interval '20 seconds')
                 OR (status = 'VOID_DUE' AND void_tries < 5 AND (void_tried_at IS NULL OR void_tried_at < now() - interval '30 seconds'))
                 OR (status = 'OPEN' AND session_token IS NOT NULL AND sweep_checked_at IS NULL AND created_at < now() - interval '6 minutes')) THEN
    PERFORM net.http_post(url := 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/qrbox-sweep',
                          headers := '{"Content-Type": "application/json"}'::jsonb, body := '{}'::jsonb,
                          timeout_milliseconds := 30000);
    RETURN jsonb_build_object('woke', true);
  END IF;
  RETURN jsonb_build_object('woke', false);
END $$;
REVOKE ALL ON FUNCTION qrbox.sweep_kick() FROM public;
COMMIT;
