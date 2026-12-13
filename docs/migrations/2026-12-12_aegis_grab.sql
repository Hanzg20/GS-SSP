-- 2026-12-12: Aegis Grab (vending mode 3, owner): the AI open-door fridge.
-- Customer taps a card -> a fixed $15 hold -> the door opens -> takes -> closes -> the cabinet's
-- recognition says what was taken -> the hold is completed for the SURE part only; anything unsure
-- (or no result at all) goes to Cael's review queue (docs/vending/mode3_aegis_grab.md).
--
--   schema grab           sessions (= Grab's own transaction table, database_design §3), session_items,
--                         session_media, reviews, stock. Reached only through the RPCs below.
--   vertical GRAB         products / devices vertical_type, device_set_vertical
--   grab_session_save     terminal: insert / update its own session (idempotent by session_id)
--   cmp_grab_sessions     Cael: a store's sessions (review queue = status REVIEW)
--   cmp_grab_review       Cael: what was really taken; closes the review (money stays as settled --
--                         a completed hold can't be charged again, owner 2026-12-12)

BEGIN;

ALTER TABLE public.products DROP CONSTRAINT IF EXISTS products_vertical_type_check;
ALTER TABLE public.products ADD CONSTRAINT products_vertical_type_check
  CHECK (vertical_type IN ('WASH', 'LAUNDRY', 'EV', 'VEND', 'RETAIL', 'TIMER', 'FLEX', 'QRBOX', 'GRAB'));

ALTER TABLE public.devices DROP CONSTRAINT IF EXISTS devices_vertical_type_check;
ALTER TABLE public.devices ADD CONSTRAINT devices_vertical_type_check
  CHECK (vertical_type IN ('WASH', 'LAUNDRY', 'EV', 'VEND', 'RETAIL', 'TIMER', 'FLEX', 'QRBOX', 'GRAB'));

CREATE OR REPLACE FUNCTION public.device_set_vertical(p_vertical text)
RETURNS json
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path TO 'public'
AS $$
DECLARE
  v_sn TEXT;
  v_old TEXT;
BEGIN
  IF p_vertical IS NULL OR p_vertical NOT IN ('WASH', 'VEND', 'TIMER', 'EV', 'LAUNDRY', 'FLEX', 'RETAIL', 'GRAB') THEN
    RETURN json_build_object('success', false, 'message', 'invalid_vertical');
  END IF;
  SELECT device_sn INTO v_sn FROM public.device_auth_map WHERE auth_user_id = auth.uid();
  IF v_sn IS NULL THEN
    RETURN json_build_object('success', false, 'message', 'device_not_linked');
  END IF;
  SELECT vertical_type INTO v_old FROM public.devices WHERE sn = v_sn FOR UPDATE;
  IF v_old IS DISTINCT FROM p_vertical THEN
    UPDATE public.devices SET vertical_type = p_vertical WHERE sn = v_sn;
  END IF;
  RETURN json_build_object('success', true, 'sn', v_sn, 'vertical_type', p_vertical, 'changed', v_old IS DISTINCT FROM p_vertical);
END;
$$;

COMMENT ON FUNCTION public.device_set_vertical(text) IS
  'Device: report the Aegis app it runs (devices.vertical_type) on its own row; WASH/VEND/TIMER/EV/LAUNDRY/FLEX/RETAIL/GRAB. Aegis Vend 2026-11-03, FLEX 2026-11-06, GRAB 2026-12-12.';

-- ---------------------------------------------------------------- schema

CREATE SCHEMA IF NOT EXISTS grab;

CREATE TABLE IF NOT EXISTS grab.sessions (
  session_id     TEXT PRIMARY KEY,                    -- the terminal's id = the hold's ecr_ref_num
  org_id         UUID NOT NULL REFERENCES public.organizations(id),
  device_sn      TEXT NOT NULL,
  status         TEXT NOT NULL CHECK (status IN ('PAYING', 'OPEN', 'RECOGNIZING', 'REVIEW', 'SETTLED', 'RELEASED', 'FAILED')),
  hold_cents     INTEGER NOT NULL DEFAULT 1500,
  charged_cents  INTEGER,                             -- what the hold was completed at (0 = released)
  unsure_cents   INTEGER NOT NULL DEFAULT 0,          -- priced unsure lines, not charged (owner: charge the sure part)
  over_cents     INTEGER NOT NULL DEFAULT 0,          -- sure lines above the hold, not chargeable
  currency       TEXT NOT NULL DEFAULT 'CAD',
  payment_method TEXT,                                -- CREDIT_CARD / VIP_CARD
  payment_status TEXT,                                -- AUTHORIZED / PAID / VOIDED / CANCELLED
  auth_code      TEXT,
  entry_mode     TEXT,
  card_brand     TEXT,
  card_bin       TEXT,
  settle_ref     TEXT,                                -- the AuthCompletion's ref
  acquirer_response JSONB,
  recognition    JSONB,                               -- the cabinet's raw result
  needs_review   BOOLEAN NOT NULL DEFAULT false,
  review_reason  TEXT,                                -- UNSURE / NO_RESULT / OVER_HOLD / COMPLETION_FAILED
  opened_at      TIMESTAMPTZ,
  closed_at      TIMESTAMPTZ,
  settled_at     TIMESTAMPTZ,
  reviewed_at    TIMESTAMPTZ,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS grab_sessions_org_created ON grab.sessions (org_id, created_at DESC);
CREATE INDEX IF NOT EXISTS grab_sessions_review ON grab.sessions (org_id) WHERE needs_review AND reviewed_at IS NULL;

CREATE TABLE IF NOT EXISTS grab.session_items (
  id               BIGSERIAL PRIMARY KEY,
  session_id       TEXT NOT NULL REFERENCES grab.sessions(session_id) ON DELETE CASCADE,
  product_id       UUID REFERENCES public.products(id),
  sku              TEXT,
  name             TEXT NOT NULL,
  quantity         INTEGER NOT NULL CHECK (quantity >= 0),
  unit_price_cents INTEGER NOT NULL DEFAULT 0,
  sure             BOOLEAN NOT NULL DEFAULT true,
  charged          BOOLEAN NOT NULL DEFAULT true,
  source           TEXT NOT NULL DEFAULT 'AI' CHECK (source IN ('AI', 'REVIEW'))
);
CREATE INDEX IF NOT EXISTS grab_session_items_session ON grab.session_items (session_id);

CREATE TABLE IF NOT EXISTS grab.session_media (
  id          BIGSERIAL PRIMARY KEY,
  session_id  TEXT NOT NULL REFERENCES grab.sessions(session_id) ON DELETE CASCADE,
  url         TEXT NOT NULL,
  kind        TEXT,                                    -- VIDEO / PHOTO_BEFORE / PHOTO_AFTER
  keep_until  TIMESTAMPTZ NOT NULL DEFAULT now() + interval '30 days'
);

CREATE TABLE IF NOT EXISTS grab.reviews (
  id          BIGSERIAL PRIMARY KEY,
  session_id  TEXT NOT NULL REFERENCES grab.sessions(session_id) ON DELETE CASCADE,
  reviewer    UUID,                                    -- auth.uid() of the Cael user
  items       JSONB NOT NULL,                          -- [{product_id, name, quantity, unit_price_cents}]
  owed_cents  INTEGER NOT NULL DEFAULT 0,              -- taken but not charged (loss)
  note        TEXT,
  created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS grab.stock (
  device_sn   TEXT NOT NULL,
  product_id  UUID NOT NULL REFERENCES public.products(id),
  quantity    INTEGER NOT NULL,
  source      TEXT NOT NULL DEFAULT 'CABINET',         -- CABINET (recognition) / RESTOCK (Cael)
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (device_sn, product_id)
);

COMMENT ON SCHEMA grab IS 'Aegis Grab (AI open-door fridge): sessions = its transactions; only via grab_* / cmp_grab_* RPCs (2026-12-12)';
REVOKE ALL ON ALL TABLES IN SCHEMA grab FROM public, anon, authenticated;

-- ---------------------------------------------------------------- terminal

-- The terminal saves the whole session as it goes (PAYING -> OPEN -> ... -> SETTLED / REVIEW).
-- Idempotent by session_id; a terminal can only write its own sessions; a reviewed session's
-- money fields are no longer changed by the terminal.
CREATE OR REPLACE FUNCTION public.grab_session_save(p JSONB) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, grab AS $$
DECLARE
  v_sn TEXT; v_org UUID; v_id TEXT := nullif(trim(p ->> 'session_id'), '');
  v_old grab.sessions;
BEGIN
  SELECT m.device_sn, m.org_id INTO v_sn, v_org FROM device_auth_map m
   WHERE m.auth_user_id = auth.uid() AND m.org_id IS NOT NULL ORDER BY m.created_at DESC LIMIT 1;
  IF v_sn IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'device_not_linked'); END IF;
  IF v_id IS NULL OR length(v_id) > 64 THEN RETURN jsonb_build_object('success', false, 'message', 'bad_session_id'); END IF;

  SELECT * INTO v_old FROM grab.sessions WHERE session_id = v_id FOR UPDATE;
  IF FOUND AND v_old.device_sn <> v_sn THEN RETURN jsonb_build_object('success', false, 'message', 'not_yours'); END IF;
  IF FOUND AND v_old.reviewed_at IS NOT NULL THEN RETURN jsonb_build_object('success', true, 'reviewed', true); END IF;

  INSERT INTO grab.sessions AS s (session_id, org_id, device_sn, status, hold_cents, charged_cents, unsure_cents, over_cents,
      currency, payment_method, payment_status, auth_code, entry_mode, card_brand, card_bin, settle_ref, acquirer_response,
      recognition, needs_review, review_reason, opened_at, closed_at, settled_at)
  VALUES (v_id, v_org, v_sn, coalesce(p ->> 'status', 'PAYING'), coalesce((p ->> 'hold_cents')::int, 1500),
      (p ->> 'charged_cents')::int, coalesce((p ->> 'unsure_cents')::int, 0), coalesce((p ->> 'over_cents')::int, 0),
      coalesce(p ->> 'currency', 'CAD'), p ->> 'payment_method', p ->> 'payment_status', p ->> 'auth_code', p ->> 'entry_mode',
      p ->> 'card_brand', p ->> 'card_bin', p ->> 'settle_ref', p -> 'acquirer_response', p -> 'recognition',
      coalesce((p ->> 'needs_review')::boolean, false), p ->> 'review_reason',
      (p ->> 'opened_at')::timestamptz, (p ->> 'closed_at')::timestamptz, (p ->> 'settled_at')::timestamptz)
  ON CONFLICT (session_id) DO UPDATE SET
      status = EXCLUDED.status, charged_cents = EXCLUDED.charged_cents, unsure_cents = EXCLUDED.unsure_cents,
      over_cents = EXCLUDED.over_cents, payment_method = coalesce(EXCLUDED.payment_method, s.payment_method),
      payment_status = coalesce(EXCLUDED.payment_status, s.payment_status), auth_code = coalesce(EXCLUDED.auth_code, s.auth_code),
      entry_mode = coalesce(EXCLUDED.entry_mode, s.entry_mode), card_brand = coalesce(EXCLUDED.card_brand, s.card_brand),
      card_bin = coalesce(EXCLUDED.card_bin, s.card_bin), settle_ref = coalesce(EXCLUDED.settle_ref, s.settle_ref),
      acquirer_response = coalesce(EXCLUDED.acquirer_response, s.acquirer_response),
      recognition = coalesce(EXCLUDED.recognition, s.recognition), needs_review = EXCLUDED.needs_review,
      review_reason = EXCLUDED.review_reason, opened_at = coalesce(EXCLUDED.opened_at, s.opened_at),
      closed_at = coalesce(EXCLUDED.closed_at, s.closed_at), settled_at = coalesce(EXCLUDED.settled_at, s.settled_at),
      updated_at = now();

  IF p ? 'items' THEN
    DELETE FROM grab.session_items WHERE session_id = v_id AND source = 'AI';
    INSERT INTO grab.session_items (session_id, product_id, sku, name, quantity, unit_price_cents, sure, charged, source)
    SELECT v_id,
           (SELECT pr.id FROM products pr WHERE pr.id::text = i ->> 'product_id' AND pr.org_id = v_org),
           i ->> 'sku', coalesce(nullif(i ->> 'name', ''), i ->> 'sku', '?'),
           greatest(coalesce((i ->> 'quantity')::int, 0), 0), coalesce((i ->> 'unit_price_cents')::int, 0),
           coalesce((i ->> 'sure')::boolean, true), coalesce((i ->> 'charged')::boolean, true), 'AI'
      FROM jsonb_array_elements(p -> 'items') i;
  END IF;
  IF p ? 'media' THEN
    DELETE FROM grab.session_media WHERE session_id = v_id;
    INSERT INTO grab.session_media (session_id, url, kind)
    SELECT v_id, m ->> 'url', m ->> 'kind' FROM jsonb_array_elements(p -> 'media') m WHERE coalesce(m ->> 'url', '') <> '';
  END IF;
  RETURN jsonb_build_object('success', true);
END;
$$;

-- ---------------------------------------------------------------- Cael

CREATE OR REPLACE FUNCTION public.cmp_grab_sessions(p_org UUID, p_review_only BOOLEAN DEFAULT false, p_limit INTEGER DEFAULT 100)
RETURNS JSONB LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, grab AS $$
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  RETURN coalesce((
    SELECT jsonb_agg(x ORDER BY x ->> 'created_at' DESC) FROM (
      SELECT jsonb_build_object(
        'session_id', s.session_id, 'device_sn', s.device_sn, 'alias', d.alias, 'status', s.status,
        'hold_cents', s.hold_cents, 'charged_cents', s.charged_cents, 'unsure_cents', s.unsure_cents,
        'over_cents', s.over_cents, 'currency', s.currency, 'payment_method', s.payment_method,
        'payment_status', s.payment_status, 'card_brand', s.card_brand, 'needs_review', s.needs_review,
        'review_reason', s.review_reason, 'opened_at', s.opened_at, 'closed_at', s.closed_at,
        'settled_at', s.settled_at, 'reviewed_at', s.reviewed_at, 'created_at', s.created_at,
        'items', coalesce((SELECT jsonb_agg(jsonb_build_object('product_id', i.product_id, 'sku', i.sku, 'name', i.name,
                   'quantity', i.quantity, 'unit_price_cents', i.unit_price_cents, 'sure', i.sure, 'charged', i.charged,
                   'source', i.source) ORDER BY i.id) FROM grab.session_items i WHERE i.session_id = s.session_id), '[]'::jsonb),
        'media', coalesce((SELECT jsonb_agg(jsonb_build_object('url', m.url, 'kind', m.kind)) FROM grab.session_media m
                   WHERE m.session_id = s.session_id AND m.keep_until > now()), '[]'::jsonb),
        'review', (SELECT jsonb_build_object('items', r.items, 'owed_cents', r.owed_cents, 'note', r.note, 'at', r.created_at)
                     FROM grab.reviews r WHERE r.session_id = s.session_id ORDER BY r.id DESC LIMIT 1)
      ) x
      FROM grab.sessions s LEFT JOIN devices d ON d.sn = s.device_sn
      WHERE s.org_id = p_org AND (NOT p_review_only OR (s.needs_review AND s.reviewed_at IS NULL))
      ORDER BY s.created_at DESC LIMIT least(greatest(coalesce(p_limit, 100), 1), 500)
    ) q), '[]'::jsonb);
END;
$$;

-- What was really taken, from the video / photos. The money is not changed here (a completed
-- hold can't be charged again; a refund goes through Nuvei's back office or a coupon / VIP credit):
-- the difference is recorded as owed (loss report).
CREATE OR REPLACE FUNCTION public.cmp_grab_review(p_session_id TEXT, p_items JSONB, p_note TEXT DEFAULT NULL)
RETURNS JSONB LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, grab AS $$
DECLARE
  v grab.sessions; v_total INTEGER;
BEGIN
  SELECT * INTO v FROM grab.sessions WHERE session_id = p_session_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'not_found'); END IF;
  IF NOT (is_sys_admin() OR (v.org_id IN (SELECT member_org_ids()) AND has_permission('catalog.manage'))) THEN
    RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501';
  END IF;
  IF jsonb_typeof(p_items) <> 'array' THEN RETURN jsonb_build_object('success', false, 'message', 'bad_items'); END IF;
  SELECT coalesce(sum(greatest((i ->> 'quantity')::int, 0) * coalesce((i ->> 'unit_price_cents')::int, 0)), 0)
    INTO v_total FROM jsonb_array_elements(p_items) i;
  INSERT INTO grab.reviews (session_id, reviewer, items, owed_cents, note)
  VALUES (p_session_id, auth.uid(), p_items, greatest(v_total - coalesce(v.charged_cents, 0), 0), nullif(trim(p_note), ''));
  DELETE FROM grab.session_items WHERE session_id = p_session_id AND source = 'REVIEW';
  INSERT INTO grab.session_items (session_id, product_id, name, quantity, unit_price_cents, sure, charged, source)
  SELECT p_session_id, (SELECT pr.id FROM products pr WHERE pr.id::text = i ->> 'product_id' AND pr.org_id = v.org_id),
         coalesce(nullif(i ->> 'name', ''), '?'), greatest((i ->> 'quantity')::int, 0),
         coalesce((i ->> 'unit_price_cents')::int, 0), true, false, 'REVIEW'
    FROM jsonb_array_elements(p_items) i WHERE (i ->> 'quantity')::int > 0;
  UPDATE grab.sessions SET reviewed_at = now(), updated_at = now() WHERE session_id = p_session_id;
  RETURN jsonb_build_object('success', true, 'owed_cents', greatest(v_total - coalesce(v.charged_cents, 0), 0));
END;
$$;

REVOKE ALL ON FUNCTION public.grab_session_save(JSONB) FROM public, anon;
REVOKE ALL ON FUNCTION public.cmp_grab_sessions(UUID, BOOLEAN, INTEGER) FROM public, anon;
REVOKE ALL ON FUNCTION public.cmp_grab_review(TEXT, JSONB, TEXT) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.grab_session_save(JSONB) TO authenticated;
GRANT EXECUTE ON FUNCTION public.cmp_grab_sessions(UUID, BOOLEAN, INTEGER) TO authenticated;
GRANT EXECUTE ON FUNCTION public.cmp_grab_review(TEXT, JSONB, TEXT) TO authenticated;

COMMIT;
