-- 2026-12-05: kitchen display (KDS) for Ourea.
--
-- Every kitchen ticket an Ourea / Iris terminal prints (counter order, a table's round,
-- an accepted QR order, an online / Uber order) is also sent here; a terminal set to
-- "kitchen display" shows the open ones with their age and the cook bumps each when it
-- is done (recall brings it back).
--
-- kitchen.tickets: one row per ticket, the fields the paper ticket shows (no prices).
-- kitchen.screens: the kitchen displays and when each last asked for tickets, so a
--   terminal set to send tickets to the screen only still prints when no screen is on.
--
-- Terminals only, through kitchen_* RPCs (store from the calling device). Tickets older
-- than 12 h are no longer shown; rows older than 30 days are deleted as new ones come.

BEGIN;

CREATE SCHEMA IF NOT EXISTS kitchen;
COMMENT ON SCHEMA kitchen IS 'Kitchen display (KDS): tickets sent by the POS terminals, bumped on the kitchen screen';

CREATE TABLE IF NOT EXISTS kitchen.tickets (
  id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  org_id         UUID NOT NULL REFERENCES public.organizations(id) ON DELETE CASCADE,
  device_sn      TEXT,
  client_ref     TEXT NOT NULL,
  kind           TEXT NOT NULL CHECK (kind IN ('COUNTER', 'TABLE', 'ONLINE')),
  number         INTEGER,
  takeout        BOOLEAN NOT NULL DEFAULT false,
  table_name     TEXT,
  round          INTEGER,
  guests         INTEGER,
  online_code    TEXT,
  customer       TEXT,
  delivery       BOOLEAN NOT NULL DEFAULT false,
  platform       TEXT,
  scheduled_for  TEXT,
  note           TEXT,
  staff_name     TEXT,
  lines          JSONB NOT NULL CHECK (jsonb_typeof(lines) = 'array'),
  status         TEXT NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW', 'DONE')),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  done_at        TIMESTAMPTZ,
  done_by        TEXT,
  CONSTRAINT kitchen_ticket_ref UNIQUE (org_id, client_ref),
  CONSTRAINT kitchen_ticket_done CHECK ((status = 'DONE') = (done_at IS NOT NULL))
);
CREATE INDEX IF NOT EXISTS kitchen_tickets_org_created_idx ON kitchen.tickets (org_id, created_at);
COMMENT ON TABLE kitchen.tickets IS 'Kitchen tickets for the kitchen display: written by Ourea / Iris when a ticket goes to the kitchen, bumped on the display (kitchen_* RPCs)';

CREATE TABLE IF NOT EXISTS kitchen.screens (
  org_id        UUID NOT NULL REFERENCES public.organizations(id) ON DELETE CASCADE,
  device_sn     TEXT NOT NULL,
  last_seen_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (org_id, device_sn)
);
COMMENT ON TABLE kitchen.screens IS 'Kitchen displays and when each last read the tickets (kitchen_tickets); written by Ourea in kitchen display mode';

REVOKE ALL ON kitchen.tickets, kitchen.screens FROM public, anon, authenticated;

-- ---------------------------------------------------------------- helpers

-- The calling terminal: its store and serial number.
CREATE OR REPLACE FUNCTION public.kitchen_device(OUT org_id UUID, OUT device_sn TEXT)
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public AS $$
  SELECT m.org_id, m.device_sn FROM device_auth_map m
   WHERE m.auth_user_id = auth.uid() AND m.org_id IS NOT NULL
   ORDER BY m.created_at DESC LIMIT 1
$$;

CREATE OR REPLACE FUNCTION public.kitchen_ticket_json(t kitchen.tickets) RETURNS JSONB
LANGUAGE sql STABLE SET search_path = public AS $$
  SELECT jsonb_build_object(
    'id', t.id, 'kind', t.kind, 'number', t.number, 'takeout', t.takeout,
    'table_name', t.table_name, 'round', t.round, 'guests', t.guests,
    'online_code', t.online_code, 'customer', t.customer, 'delivery', t.delivery,
    'platform', t.platform, 'scheduled_for', t.scheduled_for, 'note', t.note,
    'staff_name', t.staff_name, 'lines', t.lines, 'status', t.status,
    'created_at', t.created_at, 'done_at', t.done_at, 'done_by', t.done_by)
$$;

-- ---------------------------------------------------------------- terminal RPCs

-- A ticket from the POS. Same p_ref again = the same ticket (a retry), not a second one.
-- screen_live: a kitchen display read the tickets in the last 2 minutes.
CREATE OR REPLACE FUNCTION public.kitchen_ticket_add(
  p_ref TEXT, p_kind TEXT, p_lines JSONB,
  p_number INTEGER DEFAULT NULL, p_takeout BOOLEAN DEFAULT false,
  p_table_name TEXT DEFAULT NULL, p_round INTEGER DEFAULT NULL, p_guests INTEGER DEFAULT NULL,
  p_online_code TEXT DEFAULT NULL, p_customer TEXT DEFAULT NULL, p_delivery BOOLEAN DEFAULT false,
  p_platform TEXT DEFAULT NULL, p_scheduled_for TEXT DEFAULT NULL,
  p_note TEXT DEFAULT NULL, p_staff_name TEXT DEFAULT NULL)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, kitchen AS $$
DECLARE d RECORD; tid UUID; live BOOLEAN;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  IF p_ref IS NULL OR length(p_ref) NOT BETWEEN 8 AND 80 THEN RETURN jsonb_build_object('success', false, 'message', 'bad_ref'); END IF;
  IF p_kind NOT IN ('COUNTER', 'TABLE', 'ONLINE') THEN RETURN jsonb_build_object('success', false, 'message', 'bad_kind'); END IF;
  IF p_lines IS NULL OR jsonb_typeof(p_lines) <> 'array' OR jsonb_array_length(p_lines) = 0 OR jsonb_array_length(p_lines) > 200
     OR length(p_lines::text) > 60000 THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_lines');
  END IF;

  INSERT INTO kitchen.tickets (org_id, device_sn, client_ref, kind, number, takeout, table_name, round, guests,
                               online_code, customer, delivery, platform, scheduled_for, note, staff_name, lines)
  VALUES (d.org_id, d.device_sn, p_ref, p_kind, p_number, coalesce(p_takeout, false), left(p_table_name, 40), p_round, p_guests,
          left(p_online_code, 20), left(p_customer, 80), coalesce(p_delivery, false), left(p_platform, 40), left(p_scheduled_for, 40),
          left(p_note, 1000), left(p_staff_name, 80), p_lines)
  ON CONFLICT (org_id, client_ref) DO NOTHING
  RETURNING id INTO tid;
  IF tid IS NULL THEN
    SELECT id INTO tid FROM kitchen.tickets WHERE org_id = d.org_id AND client_ref = p_ref;
  ELSE
    DELETE FROM kitchen.tickets WHERE org_id = d.org_id AND created_at < now() - interval '30 days';
  END IF;

  SELECT EXISTS (SELECT 1 FROM kitchen.screens s WHERE s.org_id = d.org_id AND s.last_seen_at > now() - interval '2 minutes') INTO live;
  RETURN jsonb_build_object('success', true, 'id', tid, 'screen_live', live);
END;
$$;

-- The kitchen display's read: open tickets (oldest first) and the last p_done done ones
-- (newest first, for recall), both from the last 12 hours. Marks this terminal as a live screen.
CREATE OR REPLACE FUNCTION public.kitchen_tickets(p_done INTEGER DEFAULT 12)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, kitchen AS $$
DECLARE d RECORD; open_list JSONB; done_list JSONB;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  IF d.device_sn IS NOT NULL THEN
    INSERT INTO kitchen.screens (org_id, device_sn, last_seen_at) VALUES (d.org_id, d.device_sn, now())
    ON CONFLICT (org_id, device_sn) DO UPDATE SET last_seen_at = now();
  END IF;
  SELECT coalesce(jsonb_agg(kitchen_ticket_json(t) ORDER BY t.created_at), '[]') INTO open_list
    FROM kitchen.tickets t
   WHERE t.org_id = d.org_id AND t.status = 'NEW' AND t.created_at > now() - interval '12 hours';
  SELECT coalesce(jsonb_agg(x.j ORDER BY x.done_at DESC), '[]') INTO done_list FROM (
    SELECT kitchen_ticket_json(t) AS j, t.done_at FROM kitchen.tickets t
     WHERE t.org_id = d.org_id AND t.status = 'DONE' AND t.created_at > now() - interval '12 hours'
     ORDER BY t.done_at DESC LIMIT greatest(0, least(coalesce(p_done, 12), 50))) x;
  RETURN jsonb_build_object('success', true, 'now', now(), 'open', open_list, 'done', done_list);
END;
$$;

-- Done (bump) or back to the line (recall).
CREATE OR REPLACE FUNCTION public.kitchen_ticket_set(p_id UUID, p_done BOOLEAN, p_staff_name TEXT DEFAULT NULL)
RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, kitchen AS $$
DECLARE d RECORD; n INTEGER;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  UPDATE kitchen.tickets
     SET status = CASE WHEN p_done THEN 'DONE' ELSE 'NEW' END,
         done_at = CASE WHEN p_done THEN coalesce(done_at, now()) END,
         done_by = CASE WHEN p_done THEN coalesce(done_by, left(p_staff_name, 80)) END
   WHERE id = p_id AND org_id = d.org_id;
  GET DIAGNOSTICS n = ROW_COUNT;
  IF n = 0 THEN RETURN jsonb_build_object('success', false, 'message', 'not_found'); END IF;
  RETURN jsonb_build_object('success', true);
END;
$$;

REVOKE ALL ON FUNCTION public.kitchen_device() FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.kitchen_ticket_json(kitchen.tickets) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.kitchen_ticket_add(TEXT, TEXT, JSONB, INTEGER, BOOLEAN, TEXT, INTEGER, INTEGER, TEXT, TEXT, BOOLEAN, TEXT, TEXT, TEXT, TEXT) FROM public, anon;
REVOKE ALL ON FUNCTION public.kitchen_tickets(INTEGER) FROM public, anon;
REVOKE ALL ON FUNCTION public.kitchen_ticket_set(UUID, BOOLEAN, TEXT) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.kitchen_ticket_add(TEXT, TEXT, JSONB, INTEGER, BOOLEAN, TEXT, INTEGER, INTEGER, TEXT, TEXT, BOOLEAN, TEXT, TEXT, TEXT, TEXT) TO authenticated;
GRANT EXECUTE ON FUNCTION public.kitchen_tickets(INTEGER) TO authenticated;
GRANT EXECUTE ON FUNCTION public.kitchen_ticket_set(UUID, BOOLEAN, TEXT) TO authenticated;

NOTIFY pgrst, 'reload schema';

COMMIT;
