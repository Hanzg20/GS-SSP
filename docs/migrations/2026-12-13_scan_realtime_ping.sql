-- Ourea Scan: push instead of 4-second polling (docs/ourea_scan_improvements.md item 2).
--
-- Every change to what a table's phones show (shared cart, QR orders, the check and its lines, server calls)
-- sends one Realtime broadcast "changed" (empty payload) on the public topic
--   'scan:' || left(encode(sha256(convert_to(qr_token, 'UTF8')), 'hex'), 32)
-- The phones (web/ourea-scan TableApp.jsx) re-read through the same anon scan_* RPCs as before; the broadcast
-- carries no data, and the topic is a hash of the table's QR token (only people holding the QR know it).
-- Polling stays as the fallback (30 s while subscribed, 4 s when Realtime is not connected).
--
-- A failed broadcast must never stop an order: every error inside the ping is swallowed.

CREATE OR REPLACE FUNCTION dine.scan_topic(p_qr_token text) RETURNS text
LANGUAGE sql IMMUTABLE AS $$
  SELECT 'scan:' || left(encode(sha256(convert_to(p_qr_token, 'UTF8')), 'hex'), 32)
$$;

CREATE OR REPLACE FUNCTION dine.scan_ping(p_table_id uuid) RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, dine AS $$
DECLARE v_token text;
BEGIN
  IF p_table_id IS NULL THEN RETURN; END IF;
  SELECT qr_token INTO v_token FROM dine.tables WHERE id = p_table_id;
  IF v_token IS NULL THEN RETURN; END IF;
  PERFORM realtime.send('{}'::jsonb, 'changed', dine.scan_topic(v_token), false);
EXCEPTION WHEN OTHERS THEN
  RAISE WARNING 'scan_ping %: %', p_table_id, SQLERRM;
END $$;

-- Row triggers: the table is found from table_id, or for check lines from their check.
CREATE OR REPLACE FUNCTION dine.scan_ping_row() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, dine AS $$
DECLARE r record := coalesce(NEW, OLD); v_table uuid;
BEGIN
  BEGIN
    IF TG_TABLE_NAME = 'tables' THEN
      v_table := r.id;
    ELSIF TG_TABLE_NAME = 'check_items' THEN
      SELECT table_id INTO v_table FROM dine.checks WHERE id = r.check_id;
    ELSE
      v_table := r.table_id;
    END IF;
    PERFORM dine.scan_ping(v_table);
    -- An order or check moved to another table: that table's phones refresh too.
    IF TG_OP = 'UPDATE' AND TG_TABLE_NAME IN ('checks', 'scan_orders', 'scan_cart_items', 'service_calls') THEN
      IF OLD.table_id IS DISTINCT FROM NEW.table_id THEN
        PERFORM dine.scan_ping(OLD.table_id);
      END IF;
    END IF;
  EXCEPTION WHEN OTHERS THEN
    RAISE WARNING 'scan_ping_row %: %', TG_TABLE_NAME, SQLERRM;
  END;
  RETURN NULL;
END $$;

REVOKE ALL ON FUNCTION dine.scan_ping(uuid) FROM PUBLIC;
REVOKE ALL ON FUNCTION dine.scan_ping_row() FROM PUBLIC;

DROP TRIGGER IF EXISTS scan_ping ON dine.tables;
CREATE TRIGGER scan_ping AFTER UPDATE ON dine.tables
  FOR EACH ROW WHEN (OLD.* IS DISTINCT FROM NEW.*) EXECUTE FUNCTION dine.scan_ping_row();

DROP TRIGGER IF EXISTS scan_ping ON dine.scan_cart_items;
CREATE TRIGGER scan_ping AFTER INSERT OR UPDATE OR DELETE ON dine.scan_cart_items
  FOR EACH ROW EXECUTE FUNCTION dine.scan_ping_row();

DROP TRIGGER IF EXISTS scan_ping ON dine.scan_orders;
CREATE TRIGGER scan_ping AFTER INSERT OR UPDATE OR DELETE ON dine.scan_orders
  FOR EACH ROW EXECUTE FUNCTION dine.scan_ping_row();

DROP TRIGGER IF EXISTS scan_ping ON dine.checks;
CREATE TRIGGER scan_ping AFTER INSERT OR UPDATE OR DELETE ON dine.checks
  FOR EACH ROW EXECUTE FUNCTION dine.scan_ping_row();

DROP TRIGGER IF EXISTS scan_ping ON dine.check_items;
CREATE TRIGGER scan_ping AFTER INSERT OR UPDATE OR DELETE ON dine.check_items
  FOR EACH ROW EXECUTE FUNCTION dine.scan_ping_row();

DROP TRIGGER IF EXISTS scan_ping ON dine.service_calls;
CREATE TRIGGER scan_ping AFTER INSERT OR UPDATE OR DELETE ON dine.service_calls
  FOR EACH ROW EXECUTE FUNCTION dine.scan_ping_row();
