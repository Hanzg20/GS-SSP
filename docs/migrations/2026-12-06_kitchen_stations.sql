-- 2026-12-06: kitchen stations + sold out from the kitchen display (owner OK'd, after the 胖达 reference).
--
-- Stations: a kitchen display can show only some menu categories (Ourea Settings > Kitchen display, kept on the
-- terminal; none chosen = everything, as before). A station clears ITS lines of a ticket; the ticket is done --
-- and an online order goes ready -- when every line is cleared, by whichever screens.
--  * kitchen.tickets.lines_done: the line indexes cleared so far.
--  * Lines now carry product_id (terminals send it); kitchen_ticket_json adds each line's category from
--    products.attributes, read when shown, so moving a dish to another category moves it to another station.
--    A line without a product (older tickets, custom items) has no category: every station shows it.
--  * kitchen_lines_done(id, lines, done): clear / put back lines; returns all_done when this made the ticket done.
--  * kitchen_ticket_set(done = false) (recall the whole ticket) also puts every line back.
-- Sold out needs nothing new: the screen calls retail_stock_change COUNT 0 for the line's product_id.

BEGIN;

ALTER TABLE kitchen.tickets ADD COLUMN IF NOT EXISTS lines_done INTEGER[] NOT NULL DEFAULT '{}';

CREATE OR REPLACE FUNCTION public.kitchen_ticket_json(t kitchen.tickets)
 RETURNS jsonb
 LANGUAGE sql
 STABLE
 SET search_path TO 'public'
AS $function$
  SELECT jsonb_build_object(
    'id', t.id, 'kind', t.kind, 'number', t.number, 'takeout', t.takeout,
    'table_name', t.table_name, 'round', t.round, 'guests', t.guests,
    'online_code', t.online_code, 'customer', t.customer, 'delivery', t.delivery,
    'platform', t.platform, 'scheduled_for', t.scheduled_for, 'note', t.note,
    'staff_name', t.staff_name,
    'lines', (SELECT coalesce(jsonb_agg(
                       CASE WHEN p.id IS NULL THEN e.line
                            ELSE e.line || jsonb_build_object('category', nullif(trim(p.attributes->>'category'), '')) END
                       ORDER BY e.ord), '[]'::jsonb)
                FROM jsonb_array_elements(t.lines) WITH ORDINALITY AS e(line, ord)
                LEFT JOIN products p
                  ON (e.line->>'product_id') ~ '^[0-9a-fA-F-]{36}$'
                 AND p.id = (e.line->>'product_id')::uuid
                 AND p.org_id = t.org_id),
    'lines_done', to_jsonb(t.lines_done),
    'status', t.status,
    'created_at', t.created_at, 'done_at', t.done_at, 'done_by', t.done_by,
    'order_id', t.order_id)
$function$;

CREATE OR REPLACE FUNCTION public.kitchen_ticket_set(p_id uuid, p_done boolean, p_staff_name text DEFAULT NULL::text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'kitchen'
AS $function$
DECLARE d RECORD; n INTEGER;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  UPDATE kitchen.tickets
     SET status = CASE WHEN p_done THEN 'DONE' ELSE 'NEW' END,
         done_at = CASE WHEN p_done THEN coalesce(done_at, now()) END,
         done_by = CASE WHEN p_done THEN coalesce(done_by, left(p_staff_name, 80)) END,
         lines_done = CASE WHEN p_done THEN lines_done ELSE '{}' END
   WHERE id = p_id AND org_id = d.org_id;
  GET DIAGNOSTICS n = ROW_COUNT;
  IF n = 0 THEN RETURN jsonb_build_object('success', false, 'message', 'not_found'); END IF;
  RETURN jsonb_build_object('success', true);
END;
$function$;

CREATE OR REPLACE FUNCTION public.kitchen_lines_done(p_id uuid, p_lines integer[], p_done boolean, p_staff_name text DEFAULT NULL::text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'kitchen'
AS $function$
DECLARE d RECORD; t kitchen.tickets%ROWTYPE; n INTEGER; now_done INTEGER[]; was_done BOOLEAN;
BEGIN
  SELECT * INTO d FROM kitchen_device();
  IF d.org_id IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'not_a_terminal'); END IF;
  IF p_lines IS NULL OR cardinality(p_lines) = 0 OR cardinality(p_lines) > 200 THEN
    RETURN jsonb_build_object('success', false, 'message', 'bad_lines');
  END IF;
  SELECT * INTO t FROM kitchen.tickets WHERE id = p_id AND org_id = d.org_id FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'not_found'); END IF;
  n := jsonb_array_length(t.lines);
  was_done := t.status = 'DONE';

  IF p_done THEN
    SELECT coalesce(array_agg(DISTINCT i ORDER BY i), '{}') INTO now_done
      FROM unnest(t.lines_done || p_lines) AS i WHERE i >= 0 AND i < n;
  ELSE
    SELECT coalesce(array_agg(DISTINCT i ORDER BY i), '{}') INTO now_done
      FROM unnest(t.lines_done) AS i WHERE i <> ALL (p_lines);
  END IF;

  UPDATE kitchen.tickets
     SET lines_done = now_done,
         status = CASE WHEN cardinality(now_done) >= n THEN 'DONE' ELSE 'NEW' END,
         done_at = CASE WHEN cardinality(now_done) >= n THEN coalesce(done_at, now()) END,
         done_by = CASE WHEN cardinality(now_done) >= n THEN coalesce(done_by, left(p_staff_name, 80)) END
   WHERE id = t.id;

  RETURN jsonb_build_object('success', true, 'all_done', cardinality(now_done) >= n AND NOT was_done, 'lines_done', to_jsonb(now_done));
END;
$function$;

REVOKE ALL ON FUNCTION public.kitchen_ticket_json(kitchen.tickets) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.kitchen_lines_done(UUID, INTEGER[], BOOLEAN, TEXT) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.kitchen_lines_done(UUID, INTEGER[], BOOLEAN, TEXT) TO authenticated;

COMMIT;
