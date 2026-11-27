-- Uber Eats webhook: every call as it arrived, refused ones too (2026-11-27).
--
-- Why: Supabase keeps Edge Function logs 24 hours on our plan, so when Uber's push is refused
-- (signature) or never comes, nothing is left to look at the next day. online.uber_events only
-- ever holds calls that passed the signature. This keeps one row per call for 30 days: whether
-- the signature passed and why not, the header names (no values), the signature's first chars,
-- the body size and the body itself (capped) -- never any secret.
-- Written only by ubereats-webhook (service_role). Read in the SQL editor:
--   select * from online.uber_webhook_hits order by received_at desc limit 20;

BEGIN;

CREATE TABLE IF NOT EXISTS online.uber_webhook_hits (
  id            BIGSERIAL PRIMARY KEY,
  received_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
  sig_ok        BOOLEAN NOT NULL,
  why           TEXT,          -- which key matched, or why none did
  sig_head      TEXT,          -- the first 8 chars of X-Uber-Signature, to tell hex / base64 / prefixed apart
  header_names  TEXT,          -- names only, comma separated
  user_agent    TEXT,
  body_bytes    INT,
  body          TEXT           -- capped at 20000 chars
);
CREATE INDEX IF NOT EXISTS online_uber_webhook_hits_received_idx ON online.uber_webhook_hits (received_at DESC);
COMMENT ON TABLE online.uber_webhook_hits IS 'Every call to ubereats-webhook (refused ones too) for 30 days, so a refused or missing Uber push can be looked at after the 24-hour log window.';
ALTER TABLE online.uber_webhook_hits ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON online.uber_webhook_hits FROM public, anon, authenticated;
REVOKE ALL ON SEQUENCE online.uber_webhook_hits_id_seq FROM public, anon, authenticated;

-- One call. Keeps 30 days; stops recording past 500 calls in an hour (an unsigned flood can't fill the table).
CREATE OR REPLACE FUNCTION public.online_uber_webhook_hit(p_sig_ok BOOLEAN, p_why TEXT, p_sig_head TEXT, p_header_names TEXT,
                                                          p_user_agent TEXT, p_body_bytes INT, p_body TEXT)
RETURNS VOID LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, online AS $$
BEGIN
  DELETE FROM online.uber_webhook_hits WHERE received_at < now() - interval '30 days';
  IF (SELECT count(*) FROM online.uber_webhook_hits WHERE received_at > now() - interval '1 hour') >= 500 THEN RETURN; END IF;
  INSERT INTO online.uber_webhook_hits (sig_ok, why, sig_head, header_names, user_agent, body_bytes, body)
  VALUES (coalesce(p_sig_ok, false), left(p_why, 500), left(p_sig_head, 8), left(p_header_names, 1000),
          left(p_user_agent, 300), p_body_bytes, left(p_body, 20000));
END $$;

REVOKE ALL ON FUNCTION public.online_uber_webhook_hit(BOOLEAN, TEXT, TEXT, TEXT, TEXT, INT, TEXT) FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.online_uber_webhook_hit(BOOLEAN, TEXT, TEXT, TEXT, TEXT, INT, TEXT) TO service_role;

COMMIT;
