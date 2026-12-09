-- Fault email to service@goldsky.ca (owner, 2026-12-09: "有故障的时候给 service@goldsky.ca 发邮件").
--
-- 1. alert_mail_kick: every CRITICAL / WARNING row written to app_error_logs is POSTed (pg_net) to the
--    alert-notify Edge Function, which mails it (30 min dedupe per device + code, test orgs skipped).
--    The function's x-alert-secret is kept in Vault as `alert_webhook_secret` (set outside this file,
--    together with the function secret ALERT_WEBHOOK_SECRET); without it nothing is sent.
-- 2. device_offline_sweep (pg_cron, every 5 min): an unattended terminal (Aegis verticals) of a real store
--    with no heartbeat for 30 min gets one CRITICAL DEVICE_OFFLINE row per outage (so Cael lists it and the
--    mail goes out). When it is heard from again the row is resolved ("Back online") and a recovery mail
--    follows. Terminals silent for over 2 days are left alone (retired / stored), as are test orgs
--    (organizations.name '测试 · ...').
-- A failure here never blocks the terminal's own write: the trigger swallows its errors.

CREATE EXTENSION IF NOT EXISTS pg_net WITH SCHEMA extensions;
CREATE EXTENSION IF NOT EXISTS pg_cron;

CREATE OR REPLACE FUNCTION public.alert_mail_kick() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, extensions AS $$
DECLARE v_secret TEXT; v_type TEXT;
BEGIN
  IF TG_OP = 'INSERT' THEN
    IF coalesce(NEW.severity, '') NOT IN ('CRITICAL', 'WARNING') THEN RETURN NEW; END IF;
    v_type := 'INSERT';
  ELSIF NEW.error_code = 'DEVICE_OFFLINE' AND OLD.resolved_at IS NULL AND NEW.resolved_at IS NOT NULL
        AND NEW.resolution_note = 'Back online' THEN
    v_type := 'RECOVERED';
  ELSE
    RETURN NEW;
  END IF;
  SELECT decrypted_secret INTO v_secret FROM vault.decrypted_secrets WHERE name = 'alert_webhook_secret';
  IF v_secret IS NULL THEN RETURN NEW; END IF;
  PERFORM net.http_post(
    url := 'https://ttbtxxpnvkcbyugzdqfw.supabase.co/functions/v1/alert-notify',
    headers := jsonb_build_object('Content-Type', 'application/json', 'x-alert-secret', v_secret),
    body := jsonb_build_object('type', v_type, 'record', to_jsonb(NEW)),
    timeout_milliseconds := 30000);
  RETURN NEW;
EXCEPTION WHEN OTHERS THEN
  RAISE WARNING 'alert_mail_kick: %', SQLERRM;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION public.alert_mail_kick() FROM PUBLIC, anon, authenticated;

DROP TRIGGER IF EXISTS app_error_logs_alert_mail ON public.app_error_logs;
CREATE TRIGGER app_error_logs_alert_mail
  AFTER INSERT OR UPDATE OF resolved_at ON public.app_error_logs
  FOR EACH ROW EXECUTE FUNCTION public.alert_mail_kick();

CREATE OR REPLACE FUNCTION public.device_offline_sweep() RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
DECLARE v_off INT; v_back INT;
BEGIN
  INSERT INTO app_error_logs (device_sn, severity, error_code, stack_trace, context)
  SELECT d.sn, 'CRITICAL', 'DEVICE_OFFLINE',
         format('No heartbeat since %s (Toronto time)', to_char(d.last_seen AT TIME ZONE 'America/Toronto', 'YYYY-MM-DD HH24:MI')),
         jsonb_build_object('last_seen', d.last_seen)
    FROM devices d
    JOIN organizations o ON o.id = d.org_id
   WHERE d.is_active
     AND d.vertical_type IN ('WASH', 'TIMER', 'VEND', 'FLEX', 'EV', 'LAUNDRY', 'PARKING', 'QRBOX')
     AND o.name NOT LIKE '测试%'
     AND d.last_seen < now() - interval '30 minutes'
     AND d.last_seen > now() - interval '2 days'
     AND NOT EXISTS (SELECT 1 FROM app_error_logs e
                      WHERE e.device_sn = d.sn AND e.error_code = 'DEVICE_OFFLINE' AND e.created_at > d.last_seen);
  GET DIAGNOSTICS v_off = ROW_COUNT;

  UPDATE app_error_logs e SET resolved_at = now(), resolution_note = 'Back online'
    FROM devices d
   WHERE e.device_sn = d.sn AND e.error_code = 'DEVICE_OFFLINE' AND e.resolved_at IS NULL
     AND d.last_seen > e.created_at;
  GET DIAGNOSTICS v_back = ROW_COUNT;

  RETURN jsonb_build_object('offline', v_off, 'back', v_back);
END $$;
REVOKE ALL ON FUNCTION public.device_offline_sweep() FROM PUBLIC, anon, authenticated;

SELECT cron.unschedule(jobid) FROM cron.job WHERE jobname = 'device-offline-sweep';
SELECT cron.schedule('device-offline-sweep', '*/5 * * * *', 'SELECT public.device_offline_sweep()');
