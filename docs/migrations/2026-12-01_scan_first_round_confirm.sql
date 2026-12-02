-- QR orders: a server confirms each table's first round, later rounds go straight to the kitchen (owner 2026-12-01:
-- "做第一轮确认"). Replaces the on/off scan_auto_kitchen with three ways, per store (Ourea Settings > Tables):
--   AUTO         every QR order goes straight to the kitchen (the 2026-11-08 default)
--   FIRST_ROUND  (new default) a table's QR order waits for a server unless the table has an OPEN check -- staff
--                seated it or accepted its first round. A check that is BILLED, paid or voided starts over, so the
--                next party (or someone with a photo of the code) waits for a server again.
--   CONFIRM      every QR order waits for a server
-- On 2026-12-01 no store had a dine.settings row (only test stores use QR ordering), so every store gets the new
-- default; a row that exists keeps its choice (true -> AUTO, false -> CONFIRM).
-- Old Ourea builds keep working: dine_settings still answers scan_auto_kitchen (= mode AUTO) and
-- dine_set_scan_auto_kitchen sets AUTO / CONFIRM.

BEGIN;

ALTER TABLE dine.settings ADD COLUMN IF NOT EXISTS scan_kitchen_mode TEXT;
UPDATE dine.settings SET scan_kitchen_mode = CASE WHEN scan_auto_kitchen THEN 'AUTO' ELSE 'CONFIRM' END WHERE scan_kitchen_mode IS NULL;
ALTER TABLE dine.settings ALTER COLUMN scan_kitchen_mode SET DEFAULT 'FIRST_ROUND';
ALTER TABLE dine.settings ALTER COLUMN scan_kitchen_mode SET NOT NULL;
ALTER TABLE dine.settings DROP CONSTRAINT IF EXISTS settings_scan_kitchen_mode_check;
ALTER TABLE dine.settings ADD CONSTRAINT settings_scan_kitchen_mode_check CHECK (scan_kitchen_mode IN ('AUTO', 'FIRST_ROUND', 'CONFIRM'));
ALTER TABLE dine.settings ALTER COLUMN scan_auto_kitchen SET DEFAULT false;
COMMENT ON COLUMN dine.settings.scan_kitchen_mode IS 'QR orders: AUTO = straight to the kitchen; FIRST_ROUND = a server confirms until the table has an OPEN check; CONFIRM = a server confirms every order.';
COMMENT ON COLUMN dine.settings.scan_auto_kitchen IS 'Old Ourea builds only: true when scan_kitchen_mode = AUTO.';

CREATE OR REPLACE FUNCTION dine.kitchen_mode(p_org uuid)
 RETURNS text
 LANGUAGE sql
 STABLE
 SET search_path TO 'public', 'dine'
AS $function$
  SELECT coalesce((SELECT s.scan_kitchen_mode FROM dine.settings s WHERE s.org_id = p_org), 'FIRST_ROUND');
$function$;

-- Whether this table's QR order goes to the kitchen without a server.
CREATE OR REPLACE FUNCTION dine.scan_auto_for(p_table uuid)
 RETURNS boolean
 LANGUAGE sql
 STABLE
 SET search_path TO 'public', 'dine'
AS $function$
  SELECT CASE dine.kitchen_mode(t.org_id)
           WHEN 'AUTO' THEN true
           WHEN 'CONFIRM' THEN false
           ELSE EXISTS (SELECT 1 FROM dine.checks c WHERE c.table_id = t.id AND c.status = 'OPEN')
         END
    FROM dine.tables t WHERE t.id = p_table;
$function$;

CREATE OR REPLACE FUNCTION public.dine_settings()
 RETURNS jsonb
 LANGUAGE sql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
  SELECT jsonb_build_object('scan_kitchen_mode', m, 'scan_auto_kitchen', m = 'AUTO')
    FROM (SELECT dine.kitchen_mode(dine_device_org()) AS m) x
$function$;

CREATE OR REPLACE FUNCTION public.dine_set_scan_kitchen_mode(p_mode text, p_staff_name text)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
DECLARE v_org UUID := dine_device_org();
BEGIN
  IF v_org IS NULL THEN RETURN jsonb_build_object('success', false, 'message', 'no_store'); END IF;
  IF p_mode IS NULL OR p_mode NOT IN ('AUTO', 'FIRST_ROUND', 'CONFIRM') THEN RETURN jsonb_build_object('success', false, 'message', 'bad_mode'); END IF;
  INSERT INTO dine.settings (org_id, scan_kitchen_mode, scan_auto_kitchen, updated_at, updated_by)
  VALUES (v_org, p_mode, p_mode = 'AUTO', now(), nullif(trim(left(p_staff_name, 60)), ''))
  ON CONFLICT (org_id) DO UPDATE SET scan_kitchen_mode = EXCLUDED.scan_kitchen_mode, scan_auto_kitchen = EXCLUDED.scan_auto_kitchen,
                                     updated_at = now(), updated_by = EXCLUDED.updated_by;
  RETURN jsonb_build_object('success', true);
END $function$;

-- Old Ourea builds: on = AUTO, off = CONFIRM.
CREATE OR REPLACE FUNCTION public.dine_set_scan_auto_kitchen(p_on boolean, p_staff_name text)
 RETURNS jsonb
 LANGUAGE sql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
  SELECT dine_set_scan_kitchen_mode(CASE WHEN coalesce(p_on, false) THEN 'AUTO' ELSE 'CONFIRM' END, p_staff_name);
$function$;

-- Sending the table's cart: the live function, with the store's way (dine.scan_auto_for) instead of the on/off.
CREATE OR REPLACE FUNCTION public.scan_submit_cart(p_token text, p_rev bigint, p_note text, p_client_ref text, p_guest_name text, p_guests integer DEFAULT NULL::integer)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'dine'
AS $function$
DECLARE v_t dine.tables%ROWTYPE; v_existing UUID; v_items JSONB; v_guests JSONB; v_ids UUID[]; v_r JSONB; v_auto BOOLEAN;
BEGIN
  SELECT * INTO v_t FROM dine.tables WHERE qr_token = p_token AND is_active FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'unknown_table'); END IF;
  -- The same send again (double tap, retry after a lost answer): the order it already made.
  SELECT id INTO v_existing FROM dine.scan_orders WHERE table_id = v_t.id AND client_ref = p_client_ref;
  IF FOUND THEN RETURN jsonb_build_object('success', true, 'id', v_existing, 'duplicate', true); END IF;
  IF p_rev IS DISTINCT FROM v_t.scan_cart_rev THEN
    RETURN jsonb_build_object('success', false, 'message', 'cart_changed', 'cart', scan_cart(p_token));
  END IF;

  SELECT coalesce(jsonb_agg(jsonb_build_object('product_id', i.product_id, 'quantity', i.quantity, 'option_ids', i.option_ids, 'note', i.note)
                            ORDER BY i.created_at), '[]'::jsonb),
         coalesce(jsonb_agg(to_jsonb(coalesce(i.guest_name, '')) ORDER BY i.created_at), '[]'::jsonb),
         array_agg(i.id)
    INTO v_items, v_guests, v_ids
    FROM dine.scan_cart_items i WHERE i.table_id = v_t.id AND i.updated_at > now() - interval '6 hours';
  IF jsonb_array_length(v_items) = 0 THEN RETURN jsonb_build_object('success', false, 'message', 'items_required'); END IF;

  -- Decided before the order exists: a server-confirmed first round, or the table already open (2026-12-01).
  v_auto := coalesce(dine.scan_auto_for(v_t.id), false);
  v_r := scan_submit_order(p_token, v_items, p_note, p_client_ref);
  IF NOT coalesce((v_r->>'success')::BOOLEAN, false) THEN RETURN v_r; END IF;

  -- Who sent it, who added each line (same order as the cart), and the store's kitchen choice.
  UPDATE dine.scan_orders o SET
         guest_name = nullif(trim(left(p_guest_name, 30)), ''),
         guests = CASE WHEN p_guests BETWEEN 1 AND 30 THEN p_guests END,
         items = (SELECT jsonb_agg(CASE WHEN g.v #>> '{}' <> '' THEN l.v || jsonb_build_object('guest', g.v #>> '{}') ELSE l.v END ORDER BY l.n)
                    FROM jsonb_array_elements(o.items) WITH ORDINALITY l(v, n)
                    JOIN jsonb_array_elements(v_guests) WITH ORDINALITY g(v, n) USING (n)),
         approved_at = CASE WHEN v_auto THEN now() END,
         approved_by = CASE WHEN v_auto THEN 'QR' END
   WHERE o.id = (v_r->>'id')::UUID;
  DELETE FROM dine.scan_cart_items WHERE id = ANY (v_ids);
  UPDATE dine.tables SET scan_cart_rev = scan_cart_rev + 1 WHERE id = v_t.id;
  RETURN v_r || jsonb_build_object('auto_kitchen', v_auto);
END $function$;

REVOKE ALL ON FUNCTION dine.kitchen_mode(uuid) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION dine.scan_auto_for(uuid) FROM public, anon, authenticated;
REVOKE ALL ON FUNCTION public.dine_set_scan_kitchen_mode(text, text) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.dine_set_scan_kitchen_mode(text, text) TO authenticated;

COMMIT;
