-- 2026-12-07: Aegis QR -- pay on the phone, no card terminal (docs/system_architecture.md §25,
-- docs/qr_box_design.md). An EdgeNexus box in the machine + a fixed QR sticker
-- (<scan site>/?q=<qr_token>). The customer pays through the store's Nuvei account
-- (Simply Connect); once Nuvei confirmed it to our server, the box is told to pulse
-- the machine; no "started" from the box within 20 s = the payment is voided.
--
-- * Schema qrbox, reached only through public.qrbox_* / cmp_qrbox_* RPCs
--   (docs/database_design.md §3). Payments stay in qrbox.payments: each vertical
--   keeps its own transaction table (owner 2026-10-28), nothing in public.transactions.
-- * A box is also a row in public.devices (vertical_type QRBOX) so Cael lists it; its
--   store is devices.org_id (never copied).
-- * The box talks only to the qrbox-link Edge Function, signing each request with its
--   own key (HMAC-SHA256); it holds no database credential. The key has to be readable
--   by the server to check a signature, so it lives in a table only service_role and
--   sys admins reach (like merchant_acquirer_accounts.shared_secret).
-- * Payment states: OPEN -> PAID (Nuvei's server-side word) -> SENT (handed to the box)
--   -> STARTED (the box pulsed: the money is kept). PAID / SENT without STARTED after
--   20 s, a box that answers FAILED / EXPIRED, a second payment while one is running,
--   or a payment approved too late -> VOID_DUE -> VOIDED (qrbox-sweep), or VOID_FAILED
--   after 5 tries (CRITICAL alert, refund by hand). OPEN -> FAILED: not paid.
BEGIN;

-- ---------------------------------------------------------------- vertical
ALTER TABLE public.devices DROP CONSTRAINT IF EXISTS devices_vertical_type_check;
ALTER TABLE public.devices ADD CONSTRAINT devices_vertical_type_check
  CHECK (vertical_type = ANY (ARRAY['WASH', 'LAUNDRY', 'EV', 'VEND', 'RETAIL', 'TIMER', 'FLEX', 'QRBOX']));
ALTER TABLE public.products DROP CONSTRAINT IF EXISTS products_vertical_type_check;
ALTER TABLE public.products ADD CONSTRAINT products_vertical_type_check
  CHECK (vertical_type = ANY (ARRAY['WASH', 'LAUNDRY', 'EV', 'VEND', 'RETAIL', 'TIMER', 'FLEX', 'QRBOX']));

CREATE SCHEMA IF NOT EXISTS qrbox;
REVOKE ALL ON SCHEMA qrbox FROM public, anon, authenticated;

-- ---------------------------------------------------------------- tables
CREATE TABLE IF NOT EXISTS qrbox.boxes (
  device_sn   TEXT PRIMARY KEY REFERENCES public.devices(sn) ON DELETE CASCADE,
  qr_token    TEXT NOT NULL UNIQUE DEFAULT encode(extensions.gen_random_bytes(16), 'hex'),
  link_key    TEXT NOT NULL DEFAULT encode(extensions.gen_random_bytes(32), 'hex'),
  pulse_ms    INT NOT NULL DEFAULT 500 CHECK (pulse_ms BETWEEN 50 AND 5000),
  gap_ms      INT NOT NULL DEFAULT 500 CHECK (gap_ms BETWEEN 50 AND 5000),
  product_ids UUID[],            -- the packages this box sells; null = every QRBOX product of the store
  firmware    TEXT,
  last_seen   TIMESTAMPTZ,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
COMMENT ON TABLE qrbox.boxes IS
  'Aegis QR boxes (EdgeNexus). qr_token = the sticker''s secret; link_key = the box''s HMAC key for qrbox-link.';

CREATE TABLE IF NOT EXISTS qrbox.payments (
  id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_sn           TEXT NOT NULL REFERENCES public.devices(sn),
  org_id              UUID NOT NULL REFERENCES public.organizations(id),
  product_id          UUID REFERENCES public.products(id) ON DELETE SET NULL,
  product_name        TEXT NOT NULL,
  amount_cents        INT NOT NULL CHECK (amount_cents > 0),
  output              SMALLINT NOT NULL DEFAULT 1 CHECK (output BETWEEN 1 AND 3),
  pulses              INT NOT NULL CHECK (pulses BETWEEN 1 AND 100),
  minutes             INT CHECK (minutes IS NULL OR minutes BETWEEN 1 AND 240),
  currency            TEXT NOT NULL DEFAULT 'CAD',
  status              TEXT NOT NULL DEFAULT 'OPEN'
                      CHECK (status IN ('OPEN', 'PAID', 'SENT', 'STARTED', 'VOID_DUE', 'VOIDED', 'VOID_FAILED', 'FAILED')),
  acquirer_account_id UUID REFERENCES public.merchant_acquirer_accounts(id),
  session_token       TEXT,
  order_id            TEXT,
  status_checked_at   TIMESTAMPTZ,   -- Nuvei's getPaymentStatus: once per session
  transaction_id      TEXT,
  auth_code           TEXT,
  card                TEXT,
  reason              TEXT,
  void_tries          INT NOT NULL DEFAULT 0,
  void_tried_at       TIMESTAMPTZ,
  void_kind           TEXT,          -- VOIDED / REFUNDED as Nuvei did it
  void_transaction_id TEXT,
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  paid_at             TIMESTAMPTZ,
  sent_at             TIMESTAMPTZ,
  started_at          TIMESTAMPTZ,
  voided_at           TIMESTAMPTZ
);
CREATE INDEX IF NOT EXISTS qrbox_payments_box_idx ON qrbox.payments (device_sn, created_at DESC);
CREATE INDEX IF NOT EXISTS qrbox_payments_org_idx ON qrbox.payments (org_id, created_at DESC);
CREATE INDEX IF NOT EXISTS qrbox_payments_live_idx ON qrbox.payments (status) WHERE status IN ('OPEN', 'PAID', 'SENT', 'VOID_DUE');
-- One machine start at a time: a second payment approved meanwhile is voided, never queued.
CREATE UNIQUE INDEX IF NOT EXISTS qrbox_payments_one_running ON qrbox.payments (device_sn) WHERE status IN ('PAID', 'SENT');
COMMENT ON TABLE qrbox.payments IS
  'Aegis QR payments (Nuvei online): OPEN -> PAID -> SENT -> STARTED, or VOID_DUE -> VOIDED / VOID_FAILED, or FAILED. Written only through qrbox_* RPCs.';

ALTER TABLE qrbox.boxes ENABLE ROW LEVEL SECURITY;
ALTER TABLE qrbox.payments ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON qrbox.boxes, qrbox.payments FROM public, anon, authenticated;

-- ---------------------------------------------------------------- helpers
-- A box answers when it polled in the last 60 s and nobody switched it off / locked it.
CREATE OR REPLACE FUNCTION qrbox.is_online(b qrbox.boxes) RETURNS BOOLEAN
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT coalesce(b.last_seen > now() - interval '60 seconds', false)
     AND EXISTS (SELECT 1 FROM devices d WHERE d.sn = b.device_sn AND d.is_active AND NOT coalesce(d.remote_locked, false)
                                          AND d.org_id IS NOT NULL);
$$;

-- The packages a box sells, cheapest first: QRBOX products of its store (or its own list).
CREATE OR REPLACE FUNCTION qrbox.box_products(b qrbox.boxes) RETURNS SETOF public.products
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT p.* FROM products p JOIN devices d ON d.sn = b.device_sn AND p.org_id = d.org_id
   WHERE p.vertical_type = 'QRBOX' AND p.is_active AND p.price_cents > 0
     AND (b.product_ids IS NULL OR p.id = ANY (b.product_ids))
   ORDER BY p.price_cents, p.name;
$$;

-- ---------------------------------------------------------------- customer page (anon)
-- What the sticker opens: the machine, whether it can take a payment now, its packages.
CREATE OR REPLACE FUNCTION public.qrbox_info(p_token TEXT) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE b qrbox.boxes%ROWTYPE; d devices%ROWTYPE;
BEGIN
  SELECT * INTO b FROM qrbox.boxes WHERE qr_token = p_token;
  IF NOT FOUND THEN RETURN NULL; END IF;
  SELECT * INTO d FROM devices WHERE sn = b.device_sn;
  RETURN jsonb_build_object(
    'name', coalesce(nullif(trim(d.alias), ''), 'Aegis QR'),
    'store', (SELECT o.name FROM organizations o WHERE o.id = d.org_id),
    'online', qrbox.is_online(b),
    'busy', EXISTS (SELECT 1 FROM qrbox.payments p WHERE p.device_sn = b.device_sn AND p.status IN ('PAID', 'SENT')),
    'online_pay', EXISTS (SELECT 1 FROM merchant_acquirer_accounts a WHERE a.org_id = d.org_id AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE'),
    'products', coalesce((SELECT jsonb_agg(jsonb_build_object('id', p.id, 'name', p.name, 'price_cents', p.price_cents,
                                                             'minutes', (p.attributes->>'minutes')::INT,
                                                             'name_i18n', p.attributes->'name_i18n'))
                            FROM qrbox.box_products(b) p), '[]'::jsonb));
END $$;

-- One payment, as the phone that holds the sticker's token sees it.
CREATE OR REPLACE FUNCTION public.qrbox_pay_status(p_token TEXT, p_id UUID) RETURNS JSONB
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT jsonb_build_object('status', p.status, 'minutes', p.minutes, 'product_name', p.product_name,
                            'amount_cents', p.amount_cents, 'started_at', p.started_at,
                            'paid_seconds', CASE WHEN p.paid_at IS NULL THEN NULL ELSE extract(epoch FROM now() - p.paid_at)::INT END)
    FROM qrbox.payments p JOIN qrbox.boxes b ON b.device_sn = p.device_sn
   WHERE p.id = p_id AND b.qr_token = p_token;
$$;

-- ---------------------------------------------------------------- qrbox-pay (service_role)
CREATE OR REPLACE FUNCTION public.qrbox_pay_open(p_token TEXT, p_product UUID) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE b qrbox.boxes%ROWTYPE; v_org UUID; v_account UUID; v_p products%ROWTYPE; v_pulses INT; v_output INT; v_id UUID;
BEGIN
  SELECT * INTO b FROM qrbox.boxes WHERE qr_token = p_token FOR UPDATE;   -- one open at a time per box
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_box'); END IF;
  SELECT org_id INTO v_org FROM devices WHERE sn = b.device_sn;
  IF NOT qrbox.is_online(b) THEN RETURN jsonb_build_object('success', false, 'message', 'offline'); END IF;
  IF EXISTS (SELECT 1 FROM qrbox.payments WHERE device_sn = b.device_sn
               AND (status IN ('PAID', 'SENT') OR (status = 'OPEN' AND created_at > now() - interval '3 minutes'))) THEN
    RETURN jsonb_build_object('success', false, 'message', 'busy');
  END IF;
  IF (SELECT count(*) FROM qrbox.payments WHERE device_sn = b.device_sn AND created_at > now() - interval '10 minutes') >= 10 THEN
    RETURN jsonb_build_object('success', false, 'message', 'too_many_attempts');
  END IF;
  SELECT id INTO v_account FROM merchant_acquirer_accounts WHERE org_id = v_org AND acquirer = 'nuvei' AND status = 'ACTIVE';
  IF v_account IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'online_pay_off'); END IF;
  SELECT * INTO v_p FROM qrbox.box_products(b) p WHERE p.id = p_product;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'bad_product'); END IF;
  v_pulses := coalesce((v_p.attributes->>'pulses')::INT, 1);
  v_output := coalesce((v_p.attributes->>'output')::INT, 1);
  IF v_pulses NOT BETWEEN 1 AND 100 OR v_output NOT BETWEEN 1 AND 3 THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_product');
  END IF;
  INSERT INTO qrbox.payments (device_sn, org_id, product_id, product_name, amount_cents, output, pulses, minutes, acquirer_account_id)
  VALUES (b.device_sn, v_org, v_p.id, v_p.name, v_p.price_cents, v_output, v_pulses, (v_p.attributes->>'minutes')::INT, v_account)
  RETURNING id INTO v_id;
  RETURN jsonb_build_object('success', true, 'id', v_id, 'acquirer_account_id', v_account, 'amount_cents', v_p.price_cents,
                            'product_name', v_p.name);
END $$;

CREATE OR REPLACE FUNCTION public.qrbox_pay_attach(p_id UUID, p_session_token TEXT, p_order_id TEXT) RETURNS JSONB
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
  UPDATE qrbox.payments SET session_token = p_session_token, order_id = p_order_id WHERE id = p_id AND status = 'OPEN';
  SELECT jsonb_build_object('success', true);
$$;

-- A payment (null when unknown, or p_token given and not its box's). p_claim_status_check: true
-- once per payment -- the caller may then ask Nuvei's getPaymentStatus (called once, never polled).
CREATE OR REPLACE FUNCTION public.qrbox_pay_get(p_id UUID, p_token TEXT, p_claim_status_check BOOLEAN) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v qrbox.payments%ROWTYPE; v_claimed BOOLEAN := false;
BEGIN
  SELECT p.* INTO v FROM qrbox.payments p
   WHERE p.id = p_id AND (p_token IS NULL OR EXISTS (SELECT 1 FROM qrbox.boxes b WHERE b.device_sn = p.device_sn AND b.qr_token = p_token))
   FOR UPDATE;
  IF NOT FOUND THEN RETURN NULL; END IF;
  IF p_claim_status_check AND v.status IN ('OPEN', 'FAILED') AND v.status_checked_at IS NULL AND v.session_token IS NOT NULL THEN
    UPDATE qrbox.payments SET status_checked_at = now() WHERE id = p_id;
    v_claimed := true;
  END IF;
  RETURN to_jsonb(v) - 'session_token' || jsonb_build_object('session_token', v.session_token, 'claimed', v_claimed,
    'paid_seconds', CASE WHEN v.paid_at IS NULL THEN NULL ELSE extract(epoch FROM now() - v.paid_at)::INT END);
END $$;

-- Nuvei confirmed the payment (p_paid_cents = what it charged). The money is taken, so it is always
-- recorded; whether the machine starts depends on the box: PAID only when it may still start now.
CREATE OR REPLACE FUNCTION public.qrbox_pay_settle(p_id UUID, p_transaction_id TEXT, p_paid_cents INT, p_auth_code TEXT, p_card TEXT)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v qrbox.payments%ROWTYPE; v_next TEXT; v_reason TEXT;
BEGIN
  SELECT * INTO v FROM qrbox.payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'payment_not_found'); END IF;
  IF v.status NOT IN ('OPEN', 'FAILED') THEN RETURN jsonb_build_object('success', true, 'duplicate', true, 'status', v.status); END IF;
  IF coalesce(trim(p_transaction_id), '') = '' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_transaction'); END IF;
  IF p_paid_cents IS DISTINCT FROM v.amount_cents THEN
    -- Never seen in a correct flow: a person looks at it (the CRITICAL log mails operations).
    UPDATE qrbox.payments SET reason = 'amount_mismatch: charged ' || coalesce(p_paid_cents::TEXT, '?') || ' tx ' || trim(p_transaction_id)
     WHERE id = p_id;
    INSERT INTO app_error_logs (device_sn, severity, error_code, stack_trace, context)
    VALUES (v.device_sn, 'CRITICAL', 'QRBOX_AMOUNT_MISMATCH', 'Aegis QR payment charged a different amount',
            jsonb_build_object('payment_id', p_id, 'charged_cents', p_paid_cents, 'amount_cents', v.amount_cents, 'transaction_id', trim(p_transaction_id)));
    RETURN jsonb_build_object('success', false, 'message', 'amount_mismatch');
  END IF;
  v_next := 'PAID';
  IF v.created_at < now() - interval '5 minutes' THEN
    v_next := 'VOID_DUE'; v_reason := 'paid_too_late';          -- the customer has walked away: don't start the machine now
  ELSIF EXISTS (SELECT 1 FROM qrbox.payments WHERE device_sn = v.device_sn AND status IN ('PAID', 'SENT') AND id <> p_id) THEN
    v_next := 'VOID_DUE'; v_reason := 'machine_busy';           -- another payment is starting it right now
  END IF;
  UPDATE qrbox.payments SET status = v_next, paid_at = now(), transaction_id = trim(p_transaction_id),
         auth_code = nullif(trim(p_auth_code), ''), card = nullif(trim(p_card), ''), reason = v_reason
   WHERE id = p_id;
  RETURN jsonb_build_object('success', true, 'status', v_next);
END $$;

CREATE OR REPLACE FUNCTION public.qrbox_pay_fail(p_id UUID, p_reason TEXT) RETURNS JSONB
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
  UPDATE qrbox.payments SET status = 'FAILED', reason = left(p_reason, 200) WHERE id = p_id AND status = 'OPEN';
  SELECT jsonb_build_object('success', true);
$$;

-- A decline noted (the customer may try another card in the same form).
CREATE OR REPLACE FUNCTION public.qrbox_pay_note(p_id UUID, p_reason TEXT) RETURNS JSONB
LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
  UPDATE qrbox.payments SET reason = left(p_reason, 200) WHERE id = p_id AND status = 'OPEN';
  SELECT jsonb_build_object('success', true);
$$;

-- ---------------------------------------------------------------- qrbox-link (service_role, after the HMAC check)
-- The box's key, for checking its signature. Null = no such box.
CREATE OR REPLACE FUNCTION public.qrbox_link_key(p_sn TEXT) RETURNS TEXT
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT link_key FROM qrbox.boxes WHERE device_sn = p_sn;
$$;

-- A poll: the box is alive; hands it the start commands it may still carry out (paid in the last
-- 15 s). A command stays SENT and is handed again until the box answers (it dedupes by id).
CREATE OR REPLACE FUNCTION public.qrbox_link_poll(p_sn TEXT, p_firmware TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE b qrbox.boxes%ROWTYPE; v_cmds JSONB;
BEGIN
  UPDATE qrbox.boxes SET last_seen = now(), firmware = coalesce(nullif(left(trim(p_firmware), 40), ''), firmware)
   WHERE device_sn = p_sn RETURNING * INTO b;
  IF NOT FOUND THEN RETURN NULL; END IF;
  UPDATE devices SET last_seen = now(), app_version = coalesce(b.firmware, app_version) WHERE sn = p_sn;
  IF NOT qrbox.is_online(b) THEN   -- switched off / locked / no store: alive, but starts nothing
    RETURN jsonb_build_object('commands', '[]'::jsonb, 'server_ms', (extract(epoch FROM now()) * 1000)::BIGINT, 'enabled', false);
  END IF;
  WITH due AS (
    UPDATE qrbox.payments SET status = 'SENT', sent_at = coalesce(sent_at, now())
     WHERE device_sn = p_sn AND status IN ('PAID', 'SENT') AND paid_at > now() - interval '15 seconds'
    RETURNING id, output, pulses, paid_at)
  SELECT coalesce(jsonb_agg(jsonb_build_object('id', id, 'output', output, 'pulses', pulses,
                                               'pulse_ms', b.pulse_ms, 'gap_ms', b.gap_ms,
                                               'expires_ms', (extract(epoch FROM paid_at + interval '15 seconds') * 1000)::BIGINT)), '[]'::jsonb)
    INTO v_cmds FROM due;
  RETURN jsonb_build_object('commands', v_cmds, 'server_ms', (extract(epoch FROM now()) * 1000)::BIGINT, 'enabled', true);
END $$;

-- The box's answer to a command: STARTED (pulses sent), FAILED, or EXPIRED (got it past its deadline).
CREATE OR REPLACE FUNCTION public.qrbox_link_ack(p_sn TEXT, p_id UUID, p_result TEXT, p_detail TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v qrbox.payments%ROWTYPE;
BEGIN
  SELECT * INTO v FROM qrbox.payments WHERE id = p_id AND device_sn = p_sn FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_command'); END IF;
  IF p_result = 'STARTED' THEN
    IF v.status IN ('PAID', 'SENT') THEN
      UPDATE qrbox.payments SET status = 'STARTED', started_at = now() WHERE id = p_id;
    ELSIF v.status IN ('VOID_DUE', 'VOIDED', 'VOID_FAILED') AND v.started_at IS NULL THEN
      -- Started after we gave the money back: the customer got the service free. Recorded, not undone.
      UPDATE qrbox.payments SET started_at = now(), reason = coalesce(reason || '; ', '') || 'started_after_void' WHERE id = p_id;
      INSERT INTO app_error_logs (device_sn, severity, error_code, stack_trace, context)
      VALUES (p_sn, 'WARNING', 'QRBOX_STARTED_AFTER_VOID', 'Aegis QR machine started after its payment was voided',
              jsonb_build_object('payment_id', p_id, 'status', v.status));
    END IF;
  ELSIF p_result IN ('FAILED', 'EXPIRED') THEN
    IF v.status IN ('PAID', 'SENT') THEN
      UPDATE qrbox.payments SET status = 'VOID_DUE', reason = left('box_' || lower(p_result) || coalesce(': ' || p_detail, ''), 200)
       WHERE id = p_id;
    END IF;
  ELSE
    RETURN jsonb_build_object('success', false, 'message', 'bad_result');
  END IF;
  RETURN jsonb_build_object('success', true);
END $$;

-- ---------------------------------------------------------------- qrbox-sweep (service_role)
-- Payments whose machine never started go VOID_DUE; then up to 5 tries each, 30 s apart, are claimed.
CREATE OR REPLACE FUNCTION public.qrbox_sweep_claim() RETURNS TABLE (id UUID, acquirer_account_id UUID, transaction_id TEXT, amount_cents INT, currency TEXT)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  UPDATE qrbox.payments p SET status = 'VOID_DUE', reason = coalesce(p.reason, 'no_start_ack')
   WHERE p.status IN ('PAID', 'SENT') AND p.paid_at < now() - interval '20 seconds';
  RETURN QUERY
  WITH c AS (
    SELECT p.id FROM qrbox.payments p
     WHERE p.status = 'VOID_DUE' AND p.void_tries < 5 AND (p.void_tried_at IS NULL OR p.void_tried_at < now() - interval '30 seconds')
     ORDER BY p.paid_at LIMIT 20 FOR UPDATE SKIP LOCKED)
  UPDATE qrbox.payments p SET void_tries = p.void_tries + 1, void_tried_at = now()
    FROM c WHERE p.id = c.id
  RETURNING p.id, p.acquirer_account_id, p.transaction_id, p.amount_cents, p.currency;
END $$;

-- The same for one payment (the customer's phone asking after it): claimed only when it is due.
CREATE OR REPLACE FUNCTION public.qrbox_void_claim_one(p_id UUID) RETURNS TABLE (id UUID, acquirer_account_id UUID, transaction_id TEXT, amount_cents INT, currency TEXT)
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  UPDATE qrbox.payments p SET status = 'VOID_DUE', reason = coalesce(p.reason, 'no_start_ack')
   WHERE p.id = p_id AND p.status IN ('PAID', 'SENT') AND p.paid_at < now() - interval '20 seconds';
  RETURN QUERY
  UPDATE qrbox.payments p SET void_tries = p.void_tries + 1, void_tried_at = now()
   WHERE p.id = (SELECT x.id FROM qrbox.payments x
                  WHERE x.id = p_id AND x.status = 'VOID_DUE' AND x.void_tries < 5
                    AND (x.void_tried_at IS NULL OR x.void_tried_at < now() - interval '30 seconds')
                  FOR UPDATE SKIP LOCKED)
  RETURNING p.id, p.acquirer_account_id, p.transaction_id, p.amount_cents, p.currency;
END $$;

CREATE OR REPLACE FUNCTION public.qrbox_void_result(p_id UUID, p_ok BOOLEAN, p_kind TEXT, p_transaction_id TEXT, p_reason TEXT)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v qrbox.payments%ROWTYPE;
BEGIN
  SELECT * INTO v FROM qrbox.payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND OR v.status <> 'VOID_DUE' THEN RETURN jsonb_build_object('success', false); END IF;
  IF p_ok THEN
    UPDATE qrbox.payments SET status = 'VOIDED', voided_at = now(), void_kind = p_kind, void_transaction_id = nullif(p_transaction_id, '')
     WHERE id = p_id;
  ELSE
    UPDATE qrbox.payments SET reason = left(coalesce(v.reason, '') || '; void: ' || coalesce(p_reason, '?'), 400),
           status = CASE WHEN v.void_tries >= 5 THEN 'VOID_FAILED' ELSE status END
     WHERE id = p_id;
    IF v.void_tries >= 5 THEN
      INSERT INTO app_error_logs (device_sn, severity, error_code, stack_trace, context)
      VALUES (v.device_sn, 'CRITICAL', 'QRBOX_VOID_FAILED',
              'Aegis QR: machine did not start and the automatic void/refund failed 5 times -- refund by hand in Nuvei',
              jsonb_build_object('payment_id', p_id, 'transaction_id', v.transaction_id, 'amount_cents', v.amount_cents, 'reason', p_reason));
    END IF;
  END IF;
  RETURN jsonb_build_object('success', true);
END $$;

-- pg_cron, every 10 s: wake qrbox-sweep only when something is due.
CREATE OR REPLACE FUNCTION qrbox.sweep_kick() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, qrbox, extensions AS $$
BEGIN
  IF EXISTS (SELECT 1 FROM qrbox.payments
              WHERE (status IN ('PAID', 'SENT') AND paid_at < now() - interval '20 seconds')
                 OR (status = 'VOID_DUE' AND void_tries < 5 AND (void_tried_at IS NULL OR void_tried_at < now() - interval '30 seconds'))) THEN
    PERFORM net.http_post(url := 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/qrbox-sweep',
                          headers := '{"Content-Type": "application/json"}'::jsonb, body := '{}'::jsonb,
                          timeout_milliseconds := 30000);
    RETURN jsonb_build_object('woke', true);
  END IF;
  RETURN jsonb_build_object('woke', false);
END $$;

-- ---------------------------------------------------------------- Cael
-- Register an EdgeNexus box as an Aegis QR of a store (sys admin): its device row, sticker token and key.
CREATE OR REPLACE FUNCTION public.cmp_qrbox_register(p_org UUID, p_sn TEXT, p_alias TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v_sn TEXT := upper(trim(p_sn)); b qrbox.boxes%ROWTYPE;
BEGIN
  IF NOT is_sys_admin() THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  IF v_sn !~ '^[A-Z0-9_-]{4,40}$' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_sn'); END IF;
  IF NOT EXISTS (SELECT 1 FROM organizations WHERE id = p_org) THEN RETURN jsonb_build_object('success', false, 'message', 'bad_org'); END IF;
  IF EXISTS (SELECT 1 FROM devices WHERE sn = v_sn AND coalesce(vertical_type, '') <> 'QRBOX') THEN
    RETURN jsonb_build_object('success', false, 'message', 'sn_in_use');
  END IF;
  INSERT INTO devices (sn, org_id, vertical_type, is_active, alias, status)
  VALUES (v_sn, p_org, 'QRBOX', true, nullif(left(trim(p_alias), 60), ''), 'OFFLINE')
  ON CONFLICT (sn) DO UPDATE SET org_id = EXCLUDED.org_id, alias = coalesce(EXCLUDED.alias, devices.alias);
  INSERT INTO qrbox.boxes (device_sn) VALUES (v_sn) ON CONFLICT (device_sn) DO NOTHING;
  SELECT * INTO b FROM qrbox.boxes WHERE device_sn = v_sn;
  RETURN jsonb_build_object('success', true, 'sn', v_sn, 'qr_token', b.qr_token, 'link_key', b.link_key);
END $$;

-- The store's boxes (members), with the key for sys admins only.
CREATE OR REPLACE FUNCTION public.cmp_qrbox_boxes(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object(
      'sn', b.device_sn, 'alias', d.alias, 'qr_token', b.qr_token, 'pulse_ms', b.pulse_ms, 'gap_ms', b.gap_ms,
      'product_ids', b.product_ids, 'firmware', b.firmware, 'last_seen', b.last_seen, 'online', qrbox.is_online(b),
      'is_active', d.is_active, 'link_key', CASE WHEN is_sys_admin() THEN b.link_key END) ORDER BY d.alias NULLS LAST, b.device_sn)
    FROM qrbox.boxes b JOIN devices d ON d.sn = b.device_sn WHERE d.org_id = p_org), '[]'::jsonb);
END $$;

CREATE OR REPLACE FUNCTION public.cmp_qrbox_save(p_sn TEXT, p_alias TEXT, p_pulse_ms INT, p_gap_ms INT, p_product_ids UUID[]) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v_org UUID;
BEGIN
  SELECT d.org_id INTO v_org FROM devices d JOIN qrbox.boxes b ON b.device_sn = d.sn WHERE d.sn = p_sn;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_box'); END IF;
  IF NOT (is_sys_admin() OR (v_org IN (SELECT member_org_ids()) AND has_permission('catalog.manage'))) THEN
    RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501';
  END IF;
  IF p_pulse_ms NOT BETWEEN 50 AND 5000 OR p_gap_ms NOT BETWEEN 50 AND 5000 THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_pulse');
  END IF;
  UPDATE qrbox.boxes SET pulse_ms = p_pulse_ms, gap_ms = p_gap_ms,
         product_ids = CASE WHEN p_product_ids IS NULL OR cardinality(p_product_ids) = 0 THEN NULL ELSE p_product_ids END
   WHERE device_sn = p_sn;
  UPDATE devices SET alias = nullif(left(trim(p_alias), 60), '') WHERE sn = p_sn;
  RETURN jsonb_build_object('success', true);
END $$;

CREATE OR REPLACE FUNCTION public.cmp_qrbox_payments(p_org UUID, p_limit INT DEFAULT 100) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN coalesce((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.created_at DESC) FROM (
      SELECT p.id, p.device_sn, d.alias, p.product_name, p.amount_cents, p.status, p.card, p.transaction_id, p.reason,
             p.void_kind, p.created_at, p.paid_at, p.started_at, p.voided_at
        FROM qrbox.payments p LEFT JOIN devices d ON d.sn = p.device_sn
       WHERE p.org_id = p_org AND p.status <> 'OPEN'
       ORDER BY p.created_at DESC LIMIT least(coalesce(p_limit, 100), 500)) x), '[]'::jsonb);
END $$;

-- ---------------------------------------------------------------- grants
REVOKE ALL ON FUNCTION qrbox.is_online(qrbox.boxes), qrbox.box_products(qrbox.boxes), qrbox.sweep_kick() FROM public;
REVOKE ALL ON FUNCTION public.qrbox_info(TEXT), public.qrbox_pay_status(TEXT, UUID) FROM public;
GRANT EXECUTE ON FUNCTION public.qrbox_info(TEXT), public.qrbox_pay_status(TEXT, UUID) TO anon, authenticated;

REVOKE ALL ON FUNCTION public.qrbox_pay_open(TEXT, UUID), public.qrbox_pay_attach(UUID, TEXT, TEXT),
  public.qrbox_pay_get(UUID, TEXT, BOOLEAN), public.qrbox_pay_settle(UUID, TEXT, INT, TEXT, TEXT),
  public.qrbox_pay_fail(UUID, TEXT), public.qrbox_pay_note(UUID, TEXT), public.qrbox_link_key(TEXT),
  public.qrbox_link_poll(TEXT, TEXT), public.qrbox_link_ack(TEXT, UUID, TEXT, TEXT), public.qrbox_sweep_claim(),
  public.qrbox_void_claim_one(UUID), public.qrbox_void_result(UUID, BOOLEAN, TEXT, TEXT, TEXT)
  FROM public, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.qrbox_pay_open(TEXT, UUID), public.qrbox_pay_attach(UUID, TEXT, TEXT),
  public.qrbox_pay_get(UUID, TEXT, BOOLEAN), public.qrbox_pay_settle(UUID, TEXT, INT, TEXT, TEXT),
  public.qrbox_pay_fail(UUID, TEXT), public.qrbox_pay_note(UUID, TEXT), public.qrbox_link_key(TEXT),
  public.qrbox_link_poll(TEXT, TEXT), public.qrbox_link_ack(TEXT, UUID, TEXT, TEXT), public.qrbox_sweep_claim(),
  public.qrbox_void_claim_one(UUID), public.qrbox_void_result(UUID, BOOLEAN, TEXT, TEXT, TEXT)
  TO service_role;

REVOKE ALL ON FUNCTION public.cmp_qrbox_register(UUID, TEXT, TEXT), public.cmp_qrbox_boxes(UUID),
  public.cmp_qrbox_save(TEXT, TEXT, INT, INT, UUID[]), public.cmp_qrbox_payments(UUID, INT) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.cmp_qrbox_register(UUID, TEXT, TEXT), public.cmp_qrbox_boxes(UUID),
  public.cmp_qrbox_save(TEXT, TEXT, INT, INT, UUID[]), public.cmp_qrbox_payments(UUID, INT) TO authenticated;

COMMIT;

-- Outside the transaction (cron.schedule is idempotent by job name).
SELECT cron.schedule('qrbox-sweep', '10 seconds', 'SELECT qrbox.sweep_kick()');
