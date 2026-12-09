-- Offline sweep: a terminal was last heard from at the LATER of its last heartbeat and its last sale
-- (owner 2026-12-09: 253 sold at 11:39 but was reported "no heartbeat since 11:28").
-- Replaces device_offline_sweep from 2026-12-09_alert_email_settings.sql; same rules otherwise.

CREATE OR REPLACE FUNCTION public.device_offline_sweep() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE v_off INT; v_back INT;
BEGIN
  WITH heard AS (
    SELECT d.sn, d.last_seen, tx.last_sale,
           GREATEST(d.last_seen, tx.last_sale) AS at
      FROM devices d
      JOIN organizations o ON o.id = d.org_id
      LEFT JOIN LATERAL (SELECT max(t.created_at) AS last_sale FROM transactions t
                          WHERE t.device_sn = d.sn AND t.created_at > now() - interval '2 days') tx ON true
     WHERE d.is_active
       AND d.vertical_type IN ('WASH', 'TIMER', 'VEND', 'FLEX', 'EV', 'LAUNDRY', 'PARKING', 'QRBOX')
       AND (o.name NOT LIKE '测试%'
            OR EXISTS (SELECT 1 FROM ops.alert_email a WHERE a.org_id = d.org_id AND a.enabled AND a.offline))
  )
  INSERT INTO app_error_logs (device_sn, severity, error_code, stack_trace, context)
  SELECT h.sn, 'CRITICAL', 'DEVICE_OFFLINE',
         format('Not heard from since %s (Toronto time; last heartbeat %s%s)',
                to_char(h.at AT TIME ZONE 'America/Toronto', 'YYYY-MM-DD HH24:MI'),
                to_char(h.last_seen AT TIME ZONE 'America/Toronto', 'HH24:MI'),
                CASE WHEN h.last_sale IS NOT NULL
                     THEN ', last sale ' || to_char(h.last_sale AT TIME ZONE 'America/Toronto', 'HH24:MI') ELSE '' END),
         jsonb_build_object('last_seen', h.last_seen, 'last_sale', h.last_sale)
    FROM heard h
   WHERE h.at < now() - interval '30 minutes'
     AND h.at > now() - interval '2 days'
     AND NOT EXISTS (SELECT 1 FROM app_error_logs e
                      WHERE e.device_sn = h.sn AND e.error_code = 'DEVICE_OFFLINE' AND e.created_at > h.at);
  GET DIAGNOSTICS v_off = ROW_COUNT;

  -- Back online: a heartbeat or a sale after the alert.
  UPDATE app_error_logs e SET resolved_at = now(), resolution_note = 'Back online'
    FROM devices d
   WHERE e.device_sn = d.sn AND e.error_code = 'DEVICE_OFFLINE' AND e.resolved_at IS NULL
     AND (d.last_seen > e.created_at
          OR EXISTS (SELECT 1 FROM transactions t WHERE t.device_sn = d.sn AND t.created_at > e.created_at));
  GET DIAGNOSTICS v_back = ROW_COUNT;

  RETURN jsonb_build_object('offline', v_off, 'back', v_back);
END $$;
REVOKE ALL ON FUNCTION public.device_offline_sweep() FROM PUBLIC, anon, authenticated;
