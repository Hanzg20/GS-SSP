-- Aegis QR: one box, up to three machines (2026-12-07, owner "继续完善", after StreamPay's laundromat post).
--
-- An EdgeNexus has three outputs; in a laundromat or a row of vacuums one box can start three machines
-- that stand side by side. Each machine is its own row with its OWN sticker token, name, photo, model
-- line, pulse timing and packages; the box only carries the link (key, last_seen, firmware).
--   * Existing stickers keep working: every box's token moves to its output-1 machine (same token).
--   * "One start at a time" is now per machine, not per box: two machines of a box start side by side.
--   * The output a payment pulses comes from the machine (products' attributes.output no longer used).
--   * Photos: Cael uploads to the public ad-media bucket (<org>/qr-machines/); only URLs of that bucket
--     are accepted, so the customer page never shows an image from elsewhere.
-- Protocol to the box unchanged (commands already carry output / pulse_ms / gap_ms per command).

BEGIN;

CREATE TABLE IF NOT EXISTS qrbox.machines (
  id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_sn   TEXT NOT NULL REFERENCES qrbox.boxes(device_sn) ON DELETE CASCADE,
  output      SMALLINT NOT NULL CHECK (output BETWEEN 1 AND 3),
  qr_token    TEXT NOT NULL UNIQUE DEFAULT encode(extensions.gen_random_bytes(16), 'hex'),
  name        TEXT,
  info        TEXT,                -- model / size line under the name, e.g. "T-450 · 30 lb"
  image_url   TEXT,
  pulse_ms    INT NOT NULL DEFAULT 500 CHECK (pulse_ms BETWEEN 50 AND 5000),
  gap_ms      INT NOT NULL DEFAULT 500 CHECK (gap_ms BETWEEN 50 AND 5000),
  product_ids UUID[],              -- null = every QRBOX package of the store
  is_active   BOOLEAN NOT NULL DEFAULT true,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (device_sn, output)
);
ALTER TABLE qrbox.machines ENABLE ROW LEVEL SECURITY;
REVOKE ALL ON qrbox.machines FROM public, anon, authenticated;
COMMENT ON TABLE qrbox.machines IS
  'Aegis QR machines: one per box output (1-3), each with its own sticker token. Written only through cmp_qrbox_* RPCs.';

-- Every box gets its output-1 machine, with the box's token / name / pulses / packages.
INSERT INTO qrbox.machines (device_sn, output, qr_token, name, pulse_ms, gap_ms, product_ids)
SELECT b.device_sn, 1, b.qr_token, d.alias, b.pulse_ms, b.gap_ms, b.product_ids
  FROM qrbox.boxes b LEFT JOIN devices d ON d.sn = b.device_sn
ON CONFLICT (device_sn, output) DO NOTHING;
-- The box's own token is no longer a sticker (kept as an unguessable id; nothing reads it).
UPDATE qrbox.boxes SET qr_token = encode(extensions.gen_random_bytes(16), 'hex')
 WHERE qr_token IN (SELECT qr_token FROM qrbox.machines);
COMMENT ON COLUMN qrbox.boxes.qr_token IS 'Unused since 2026-12-07 (stickers are qrbox.machines.qr_token).';
COMMENT ON COLUMN qrbox.boxes.pulse_ms IS 'Unused since 2026-12-07 (qrbox.machines.pulse_ms).';
COMMENT ON COLUMN qrbox.boxes.gap_ms IS 'Unused since 2026-12-07 (qrbox.machines.gap_ms).';
COMMENT ON COLUMN qrbox.boxes.product_ids IS 'Unused since 2026-12-07 (qrbox.machines.product_ids).';

ALTER TABLE qrbox.payments ADD COLUMN IF NOT EXISTS machine_id UUID REFERENCES qrbox.machines(id);
UPDATE qrbox.payments p SET machine_id = m.id FROM qrbox.machines m
 WHERE p.machine_id IS NULL AND m.device_sn = p.device_sn AND m.output = p.output;
UPDATE qrbox.payments p SET machine_id = m.id FROM qrbox.machines m
 WHERE p.machine_id IS NULL AND m.device_sn = p.device_sn AND m.output = 1;
ALTER TABLE qrbox.payments ALTER COLUMN machine_id SET NOT NULL;

DROP INDEX IF EXISTS qrbox.qrbox_payments_one_running;
CREATE UNIQUE INDEX IF NOT EXISTS qrbox_payments_one_running_machine ON qrbox.payments (machine_id) WHERE status IN ('PAID', 'SENT');
CREATE INDEX IF NOT EXISTS qrbox_payments_machine_idx ON qrbox.payments (machine_id, created_at DESC);

-- ---------------------------------------------------------------- helpers
DROP FUNCTION IF EXISTS qrbox.box_products(qrbox.boxes);
CREATE OR REPLACE FUNCTION qrbox.machine_products(m qrbox.machines) RETURNS SETOF public.products
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT p.* FROM products p JOIN devices d ON d.sn = m.device_sn AND p.org_id = d.org_id
   WHERE p.vertical_type = 'QRBOX' AND p.is_active AND p.price_cents > 0
     AND (m.product_ids IS NULL OR p.id = ANY (m.product_ids))
   ORDER BY p.price_cents, p.name;
$$;

CREATE OR REPLACE FUNCTION qrbox.photo_ok(p_url TEXT) RETURNS BOOLEAN
LANGUAGE sql IMMUTABLE AS $$
  SELECT p_url IS NULL
      OR p_url LIKE 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/storage/v1/object/public/ad-media/%' AND length(p_url) < 500;
$$;

-- ---------------------------------------------------------------- customer page (anon)
CREATE OR REPLACE FUNCTION public.qrbox_info(p_token TEXT) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE m qrbox.machines%ROWTYPE; b qrbox.boxes%ROWTYPE; d devices%ROWTYPE;
BEGIN
  SELECT * INTO m FROM qrbox.machines WHERE qr_token = p_token AND is_active;
  IF NOT FOUND THEN RETURN NULL; END IF;
  SELECT * INTO b FROM qrbox.boxes WHERE device_sn = m.device_sn;
  SELECT * INTO d FROM devices WHERE sn = m.device_sn;
  RETURN jsonb_build_object(
    'name', coalesce(nullif(trim(m.name), ''), nullif(trim(d.alias), ''), 'Aegis QR'),
    'info', nullif(trim(m.info), ''),
    'image_url', m.image_url,
    'store', (SELECT o.name FROM organizations o WHERE o.id = d.org_id),
    'online', qrbox.is_online(b),
    'busy', EXISTS (SELECT 1 FROM qrbox.payments p WHERE p.machine_id = m.id AND p.status IN ('PAID', 'SENT')),
    'online_pay', EXISTS (SELECT 1 FROM merchant_acquirer_accounts a WHERE a.org_id = d.org_id AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE'),
    'products', coalesce((SELECT jsonb_agg(jsonb_build_object('id', p.id, 'name', p.name, 'price_cents', p.price_cents,
                                                             'minutes', (p.attributes->>'minutes')::INT,
                                                             'name_i18n', p.attributes->'name_i18n'))
                            FROM qrbox.machine_products(m) p), '[]'::jsonb));
END $$;

CREATE OR REPLACE FUNCTION public.qrbox_pay_status(p_token TEXT, p_id UUID) RETURNS JSONB
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT jsonb_build_object('status', p.status, 'minutes', p.minutes, 'product_name', p.product_name,
                            'amount_cents', p.amount_cents, 'started_at', p.started_at,
                            'paid_seconds', CASE WHEN p.paid_at IS NULL THEN NULL ELSE extract(epoch FROM now() - p.paid_at)::INT END)
    FROM qrbox.payments p JOIN qrbox.machines m ON m.id = p.machine_id
   WHERE p.id = p_id AND m.qr_token = p_token;
$$;

-- ---------------------------------------------------------------- qrbox-pay (service_role)
CREATE OR REPLACE FUNCTION public.qrbox_pay_open(p_token TEXT, p_product UUID) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE m qrbox.machines%ROWTYPE; b qrbox.boxes%ROWTYPE; v_org UUID; v_account UUID; v_p products%ROWTYPE; v_pulses INT; v_id UUID;
BEGIN
  SELECT * INTO m FROM qrbox.machines WHERE qr_token = p_token AND is_active FOR UPDATE;   -- one open at a time per machine
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_box'); END IF;
  SELECT * INTO b FROM qrbox.boxes WHERE device_sn = m.device_sn;
  SELECT org_id INTO v_org FROM devices WHERE sn = m.device_sn;
  IF NOT qrbox.is_online(b) THEN RETURN jsonb_build_object('success', false, 'message', 'offline'); END IF;
  IF EXISTS (SELECT 1 FROM qrbox.payments WHERE machine_id = m.id
               AND (status IN ('PAID', 'SENT') OR (status = 'OPEN' AND created_at > now() - interval '3 minutes'))) THEN
    RETURN jsonb_build_object('success', false, 'message', 'busy');
  END IF;
  IF (SELECT count(*) FROM qrbox.payments WHERE machine_id = m.id AND created_at > now() - interval '10 minutes') >= 10 THEN
    RETURN jsonb_build_object('success', false, 'message', 'too_many_attempts');
  END IF;
  SELECT id INTO v_account FROM merchant_acquirer_accounts WHERE org_id = v_org AND acquirer = 'nuvei' AND status = 'ACTIVE';
  IF v_account IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'online_pay_off'); END IF;
  SELECT * INTO v_p FROM qrbox.machine_products(m) p WHERE p.id = p_product;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'bad_product'); END IF;
  v_pulses := coalesce((v_p.attributes->>'pulses')::INT, 1);
  IF v_pulses NOT BETWEEN 1 AND 100 THEN RETURN jsonb_build_object('success', false, 'message', 'bad_product'); END IF;
  INSERT INTO qrbox.payments (device_sn, machine_id, org_id, product_id, product_name, amount_cents, output, pulses, minutes, acquirer_account_id)
  VALUES (m.device_sn, m.id, v_org, v_p.id, v_p.name, v_p.price_cents, m.output, v_pulses, (v_p.attributes->>'minutes')::INT, v_account)
  RETURNING id INTO v_id;
  RETURN jsonb_build_object('success', true, 'id', v_id, 'acquirer_account_id', v_account, 'amount_cents', v_p.price_cents,
                            'product_name', v_p.name);
END $$;

CREATE OR REPLACE FUNCTION public.qrbox_pay_get(p_id UUID, p_token TEXT, p_claim_status_check BOOLEAN) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v qrbox.payments%ROWTYPE; v_claimed BOOLEAN := false;
BEGIN
  SELECT p.* INTO v FROM qrbox.payments p
   WHERE p.id = p_id AND (p_token IS NULL OR EXISTS (SELECT 1 FROM qrbox.machines m WHERE m.id = p.machine_id AND m.qr_token = p_token))
   FOR UPDATE;
  IF NOT FOUND THEN RETURN NULL; END IF;
  IF p_claim_status_check AND v.status IN ('OPEN', 'FAILED') AND v.status_checked_at IS NULL AND v.session_token IS NOT NULL THEN
    UPDATE qrbox.payments SET status_checked_at = now() WHERE id = p_id;
    v_claimed := true;
  END IF;
  RETURN to_jsonb(v) - 'session_token' || jsonb_build_object('session_token', v.session_token, 'claimed', v_claimed,
    'paid_seconds', CASE WHEN v.paid_at IS NULL THEN NULL ELSE extract(epoch FROM now() - v.paid_at)::INT END);
END $$;

CREATE OR REPLACE FUNCTION public.qrbox_pay_settle(p_id UUID, p_transaction_id TEXT, p_paid_cents INT, p_auth_code TEXT, p_card TEXT)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v qrbox.payments%ROWTYPE; v_next TEXT; v_reason TEXT;
BEGIN
  SELECT * INTO v FROM qrbox.payments WHERE id = p_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'payment_not_found'); END IF;
  IF v.status NOT IN ('OPEN', 'FAILED') THEN RETURN jsonb_build_object('success', true, 'duplicate', true, 'status', v.status); END IF;
  IF coalesce(trim(p_transaction_id), '') = '' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_transaction'); END IF;
  IF p_paid_cents IS DISTINCT FROM v.amount_cents THEN
    UPDATE qrbox.payments SET reason = 'amount_mismatch: charged ' || coalesce(p_paid_cents::TEXT, '?') || ' tx ' || trim(p_transaction_id)
     WHERE id = p_id;
    INSERT INTO app_error_logs (device_sn, severity, error_code, stack_trace, context)
    VALUES (v.device_sn, 'CRITICAL', 'QRBOX_AMOUNT_MISMATCH', 'Aegis QR payment charged a different amount',
            jsonb_build_object('payment_id', p_id, 'charged_cents', p_paid_cents, 'amount_cents', v.amount_cents, 'transaction_id', trim(p_transaction_id)));
    RETURN jsonb_build_object('success', false, 'message', 'amount_mismatch');
  END IF;
  v_next := 'PAID';
  IF v.created_at < now() - interval '5 minutes' THEN
    v_next := 'VOID_DUE'; v_reason := 'paid_too_late';
  ELSIF EXISTS (SELECT 1 FROM qrbox.payments WHERE machine_id = v.machine_id AND status IN ('PAID', 'SENT') AND id <> p_id) THEN
    v_next := 'VOID_DUE'; v_reason := 'machine_busy';
  END IF;
  UPDATE qrbox.payments SET status = v_next, paid_at = now(), transaction_id = trim(p_transaction_id),
         auth_code = nullif(trim(p_auth_code), ''), card = nullif(trim(p_card), ''), reason = v_reason
   WHERE id = p_id;
  RETURN jsonb_build_object('success', true, 'status', v_next);
END $$;

-- ---------------------------------------------------------------- qrbox-link: pulse timing per machine
CREATE OR REPLACE FUNCTION public.qrbox_link_poll(p_sn TEXT, p_firmware TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE b qrbox.boxes%ROWTYPE; v_cmds JSONB;
BEGIN
  UPDATE qrbox.boxes SET last_seen = now(), firmware = coalesce(nullif(left(trim(p_firmware), 40), ''), firmware)
   WHERE device_sn = p_sn RETURNING * INTO b;
  IF NOT FOUND THEN RETURN NULL; END IF;
  UPDATE devices SET last_seen = now(), app_version = coalesce(b.firmware, app_version) WHERE sn = p_sn;
  IF NOT qrbox.is_online(b) THEN
    RETURN jsonb_build_object('commands', '[]'::jsonb, 'server_ms', (extract(epoch FROM now()) * 1000)::BIGINT, 'enabled', false);
  END IF;
  WITH due AS (
    UPDATE qrbox.payments SET status = 'SENT', sent_at = coalesce(sent_at, now())
     WHERE device_sn = p_sn AND status IN ('PAID', 'SENT') AND paid_at > now() - interval '15 seconds'
    RETURNING id, machine_id, output, pulses, paid_at)
  SELECT coalesce(jsonb_agg(jsonb_build_object('id', due.id, 'output', due.output, 'pulses', due.pulses,
                                               'pulse_ms', m.pulse_ms, 'gap_ms', m.gap_ms,
                                               'expires_ms', (extract(epoch FROM due.paid_at + interval '15 seconds') * 1000)::BIGINT)), '[]'::jsonb)
    INTO v_cmds FROM due JOIN qrbox.machines m ON m.id = due.machine_id;
  RETURN jsonb_build_object('commands', v_cmds, 'server_ms', (extract(epoch FROM now()) * 1000)::BIGINT, 'enabled', true);
END $$;

-- ---------------------------------------------------------------- Cael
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
  INSERT INTO qrbox.machines (device_sn, output, name) VALUES (v_sn, 1, nullif(left(trim(p_alias), 60), ''))
  ON CONFLICT (device_sn, output) DO NOTHING;
  SELECT * INTO b FROM qrbox.boxes WHERE device_sn = v_sn;
  RETURN jsonb_build_object('success', true, 'sn', v_sn, 'link_key', b.link_key);
END $$;

-- The store's boxes with their machines (members); the key for sys admins only.
CREATE OR REPLACE FUNCTION public.cmp_qrbox_boxes(p_org UUID) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN coalesce((SELECT jsonb_agg(jsonb_build_object(
      'sn', b.device_sn, 'alias', d.alias, 'firmware', b.firmware, 'last_seen', b.last_seen, 'online', qrbox.is_online(b),
      'is_active', d.is_active, 'link_key', CASE WHEN is_sys_admin() THEN b.link_key END,
      'machines', coalesce((SELECT jsonb_agg(jsonb_build_object(
          'id', m.id, 'output', m.output, 'qr_token', m.qr_token, 'name', m.name, 'info', m.info, 'image_url', m.image_url,
          'pulse_ms', m.pulse_ms, 'gap_ms', m.gap_ms, 'product_ids', m.product_ids, 'is_active', m.is_active,
          'busy', EXISTS (SELECT 1 FROM qrbox.payments p WHERE p.machine_id = m.id AND p.status IN ('PAID', 'SENT'))) ORDER BY m.output)
        FROM qrbox.machines m WHERE m.device_sn = b.device_sn), '[]'::jsonb)) ORDER BY d.alias NULLS LAST, b.device_sn)
    FROM qrbox.boxes b JOIN devices d ON d.sn = b.device_sn WHERE d.org_id = p_org), '[]'::jsonb);
END $$;

CREATE OR REPLACE FUNCTION qrbox.can_edit(p_sn TEXT) RETURNS BOOLEAN
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
  SELECT is_sys_admin() OR EXISTS (SELECT 1 FROM devices d WHERE d.sn = p_sn AND d.org_id IN (SELECT member_org_ids()))
                           AND has_permission('catalog.manage');
$$;

-- The box's own name (Cael list); machines carry the names customers see.
DROP FUNCTION IF EXISTS public.cmp_qrbox_save(TEXT, TEXT, INT, INT, UUID[]);
CREATE OR REPLACE FUNCTION public.cmp_qrbox_save(p_sn TEXT, p_alias TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM qrbox.boxes WHERE device_sn = p_sn) THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_box'); END IF;
  IF NOT qrbox.can_edit(p_sn) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  UPDATE devices SET alias = nullif(left(trim(p_alias), 60), '') WHERE sn = p_sn;
  RETURN jsonb_build_object('success', true);
END $$;

-- Adds the machine on the box's next free output (1-3).
CREATE OR REPLACE FUNCTION public.cmp_qrbox_machine_add(p_sn TEXT) RETURNS JSONB
LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v_out INT; v_id UUID;
BEGIN
  IF NOT EXISTS (SELECT 1 FROM qrbox.boxes WHERE device_sn = p_sn) THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_box'); END IF;
  IF NOT qrbox.can_edit(p_sn) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  PERFORM 1 FROM qrbox.boxes WHERE device_sn = p_sn FOR UPDATE;
  SELECT min(o) INTO v_out FROM generate_series(1, 3) o
   WHERE NOT EXISTS (SELECT 1 FROM qrbox.machines m WHERE m.device_sn = p_sn AND m.output = o);
  IF v_out IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'no_free_output'); END IF;
  INSERT INTO qrbox.machines (device_sn, output) VALUES (p_sn, v_out) RETURNING id INTO v_id;
  RETURN jsonb_build_object('success', true, 'id', v_id, 'output', v_out);
END $$;

CREATE OR REPLACE FUNCTION public.cmp_qrbox_machine_save(p_id UUID, p_name TEXT, p_info TEXT, p_image_url TEXT,
                                                         p_pulse_ms INT, p_gap_ms INT, p_product_ids UUID[], p_is_active BOOLEAN)
RETURNS JSONB LANGUAGE plpgsql VOLATILE SECURITY DEFINER SET search_path = public, qrbox AS $$
DECLARE v_sn TEXT; v_img TEXT := nullif(trim(p_image_url), '');
BEGIN
  SELECT device_sn INTO v_sn FROM qrbox.machines WHERE id = p_id;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_machine'); END IF;
  IF NOT qrbox.can_edit(v_sn) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  IF p_pulse_ms NOT BETWEEN 50 AND 5000 OR p_gap_ms NOT BETWEEN 50 AND 5000 THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_pulse');
  END IF;
  IF NOT qrbox.photo_ok(v_img) THEN RETURN jsonb_build_object('success', false, 'message', 'bad_photo'); END IF;
  UPDATE qrbox.machines SET name = nullif(left(trim(p_name), 60), ''), info = nullif(left(trim(p_info), 80), ''), image_url = v_img,
         pulse_ms = p_pulse_ms, gap_ms = p_gap_ms, is_active = coalesce(p_is_active, true),
         product_ids = CASE WHEN p_product_ids IS NULL OR cardinality(p_product_ids) = 0 THEN NULL ELSE p_product_ids END
   WHERE id = p_id;
  RETURN jsonb_build_object('success', true);
END $$;

CREATE OR REPLACE FUNCTION public.cmp_qrbox_payments(p_org UUID, p_limit INT DEFAULT 100) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, qrbox AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN coalesce((SELECT jsonb_agg(to_jsonb(x) ORDER BY x.created_at DESC) FROM (
      SELECT p.id, p.device_sn, coalesce(m.name, d.alias) AS alias, p.output, p.product_name, p.amount_cents, p.status, p.card,
             p.transaction_id, p.reason, p.void_kind, p.created_at, p.paid_at, p.started_at, p.voided_at
        FROM qrbox.payments p LEFT JOIN devices d ON d.sn = p.device_sn LEFT JOIN qrbox.machines m ON m.id = p.machine_id
       WHERE p.org_id = p_org AND p.status <> 'OPEN'
       ORDER BY p.created_at DESC LIMIT least(coalesce(p_limit, 100), 500)) x), '[]'::jsonb);
END $$;

-- ---------------------------------------------------------------- grants
REVOKE ALL ON FUNCTION qrbox.machine_products(qrbox.machines), qrbox.can_edit(TEXT) FROM public;
REVOKE ALL ON FUNCTION public.cmp_qrbox_save(TEXT, TEXT), public.cmp_qrbox_machine_add(TEXT),
  public.cmp_qrbox_machine_save(UUID, TEXT, TEXT, TEXT, INT, INT, UUID[], BOOLEAN) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.cmp_qrbox_save(TEXT, TEXT), public.cmp_qrbox_machine_add(TEXT),
  public.cmp_qrbox_machine_save(UUID, TEXT, TEXT, TEXT, INT, INT, UUID[], BOOLEAN) TO authenticated;

COMMIT;
