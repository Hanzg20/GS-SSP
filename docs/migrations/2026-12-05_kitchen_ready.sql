-- 2026-12-05 (2): kitchen display "done" goes back to the counter and to online orders.
--
-- kitchen.tickets.order_id: the online order (online.orders.id, Arke or Uber Eats) a ticket is for, so the
--   kitchen display marks that order READY when the cook bumps it (the terminal calls online_store_step /
--   ubereats-action, as the counter's Ready button does).
-- kitchen_ready(p_after): tickets bumped since p_after, for the counter's "#012 is ready" banner.

BEGIN;

ALTER TABLE kitchen.tickets ADD COLUMN IF NOT EXISTS order_id UUID;
COMMENT ON COLUMN kitchen.tickets.order_id IS 'online.orders.id of an online (Arke / Uber Eats) ticket; the kitchen display marks it READY on bump';
CREATE INDEX IF NOT EXISTS kitchen_tickets_org_done_idx ON kitchen.tickets (org_id, done_at) WHERE done_at IS NOT NULL;

CREATE OR REPLACE FUNCTION public.kitchen_ticket_json(t kitchen.tickets) RETURNS JSONB
LANGUAGE sql STABLE SET search_path = public AS $$
  SELECT jsonb_build_object(
    'id', t.id, 'kind', t.kind, 'number', t.number, 'takeout', t.takeout,
    'table_name', t.table_name, 'round', t.round, 'guests', t.guests,
    'online_code', t.online_code, 'customer', t.customer, 'delivery', t.delivery,
    'platform', t.platform, 'scheduled_for', t.scheduled_for, 'note', t.note,
    'staff_name', t.staff_name, 'lines', t.lines, 'status', t.status,
    'created_at', t.created_at, 'done_at', t.done_at, 'done_by', t.done_by,
    'order_id', t.order_id)
$$;
REVOKE ALL ON FUNCTION public.kitchen_ticket_json(kitchen.tickets) FROM public, anon, authenticated;

DROP FUNCTION IF EXISTS public.kitchen_ticket_add(TEXT, TEXT, JSONB, INTEGER, BOOLEAN, TEXT, INTEGER, INTEGER, TEXT, TEXT, BOOLEAN, TEXT, TEXT, TEXT, TEXT);

CREATE OR REPLACE FUNCTION public.kitchen_ticket_add(
  p_ref TEXT, p_kind TEXT, p_lines JSONB,
  p_number INTEGER DEFAULT NULL, p_takeout BOOLEAN DEFAULT false,
  p_table_name TEXT DEFAULT NULL, p_round INTEGER DEFAULT NULL, p_guests INTEGER DEFAULT NULL,
  p_online_code TEXT DEFAULT NULL, p_customer TEXT DEFAULT NULL, p_delivery BOOLEAN DEFAULT false,
  p_platform TEXT DEFAULT NULL, p_scheduled_for TEXT DEFAULT NULL,
  p_note TEXT DEFAULT NULL, p_staff_name TEXT DEFAULT NULL, p_order_id UUID DEFAULT NULL)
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
                               online_code, customer, delivery, platform, scheduled_for, note, staff_name, lines, order_id)
  VALUES (d.org_id, d.device_sn, p_ref, p_kind, p_number, coalesce(p_takeout, false), left(p_table_name, 40), p_round, p_guests,
          left(p_online_code, 20), left(p_customer, 80), coalesce(p_delivery, false), left(p_platform, 40), left(p_scheduled_for, 40),
          left(p_note, 1000), left(p_staff_name, 80), p_lines, CASE WHEN p_kind = 'ONLINE' THEN p_order_id END)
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

-- Tickets bumped after p_after (at most the last 30 minutes, 20 of them, oldest first), still done.
-- p_after NULL = just the server's time, to start from.
CREATE OR REPLACE FUNCTION public.kitchen_ready(p_after TIMESTAMPTZ DEFAULT NULL)
RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, kitchen AS $$
DECLARE d RECORD; list JSONB;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  IF p_after IS NULL THEN RETURN jsonb_build_object('success', true, 'now', now(), 'ready', '[]'::jsonb); END IF;
  SELECT coalesce(jsonb_agg(x.j ORDER BY x.done_at), '[]') INTO list FROM (
    SELECT kitchen_ticket_json(t) AS j, t.done_at FROM kitchen.tickets t
     WHERE t.org_id = d.org_id AND t.status = 'DONE'
       AND t.done_at > greatest(p_after, now() - interval '30 minutes')
     ORDER BY t.done_at LIMIT 20) x;
  RETURN jsonb_build_object('success', true, 'now', now(), 'ready', list);
END;
$$;

REVOKE ALL ON FUNCTION public.kitchen_ticket_add(TEXT, TEXT, JSONB, INTEGER, BOOLEAN, TEXT, INTEGER, INTEGER, TEXT, TEXT, BOOLEAN, TEXT, TEXT, TEXT, TEXT, UUID) FROM public, anon;
REVOKE ALL ON FUNCTION public.kitchen_ready(TIMESTAMPTZ) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.kitchen_ticket_add(TEXT, TEXT, JSONB, INTEGER, BOOLEAN, TEXT, INTEGER, INTEGER, TEXT, TEXT, BOOLEAN, TEXT, TEXT, TEXT, TEXT, UUID) TO authenticated;
GRANT EXECUTE ON FUNCTION public.kitchen_ready(TIMESTAMPTZ) TO authenticated;

NOTIFY pgrst, 'reload schema';

COMMIT;
