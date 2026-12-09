-- Fault email recipients, set in Cael (owner, 2026-12-09: "这个邮件是否可以改成可以设置的").
-- Follows 2026-12-09_alert_email.sql (trigger -> alert-notify, DEVICE_OFFLINE sweep).
--
-- ops.alert_email: one row per scope.
--   org_id NULL  = GoldSky operations (every real store's faults; test orgs '测试 · ...' never). Sys admins only.
--                  Seeded with service@goldsky.ca, the address alert-notify used before.
--   org_id = X   = that merchant's own people, only X's terminals (test orgs included: it is their choice).
--                  Merchant admins with devices.command (the permission that resolves alerts), or sys admins.
-- Per row: on/off, addresses (1-10), also WARNING-level notes, also "terminal offline" (+ back online).
-- CRITICAL faults always go to an enabled row; that part is not switchable.
--
-- Cael: ops_alert_email_get / ops_alert_email_set. alert-notify (service role): ops_alert_email_to.

CREATE SCHEMA IF NOT EXISTS ops;
COMMENT ON SCHEMA ops IS 'Platform operations: alert email recipients (2026-12-09). Reached only through public.ops_* functions.';
REVOKE ALL ON SCHEMA ops FROM anon, authenticated;

CREATE TABLE IF NOT EXISTS ops.alert_email (
  id          BIGSERIAL PRIMARY KEY,
  org_id      UUID REFERENCES public.organizations(id) ON DELETE CASCADE,
  enabled     BOOLEAN NOT NULL DEFAULT true,
  emails      TEXT[] NOT NULL DEFAULT '{}',
  warnings    BOOLEAN NOT NULL DEFAULT true,
  offline     BOOLEAN NOT NULL DEFAULT true,
  updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  updated_by  UUID
);
CREATE UNIQUE INDEX IF NOT EXISTS alert_email_scope ON ops.alert_email (coalesce(org_id, '00000000-0000-0000-0000-000000000000'::uuid));
COMMENT ON TABLE ops.alert_email IS 'Who gets terminal fault emails: org_id NULL = GoldSky operations, else that merchant. Written by Cael (ops_alert_email_set), read by alert-notify (ops_alert_email_to).';
REVOKE ALL ON ops.alert_email FROM anon, authenticated;

INSERT INTO ops.alert_email (org_id, emails)
SELECT NULL, ARRAY['service@goldsky.ca']
 WHERE NOT EXISTS (SELECT 1 FROM ops.alert_email WHERE org_id IS NULL);

-- Read one scope's settings (a scope never set answers the defaults, platform = service@goldsky.ca).
CREATE OR REPLACE FUNCTION public.ops_alert_email_get(p_org_id UUID DEFAULT NULL) RETURNS JSONB
LANGUAGE plpgsql STABLE SECURITY DEFINER SET search_path = public, ops AS $$
DECLARE r ops.alert_email;
BEGIN
  IF p_org_id IS NULL THEN
    IF NOT public.is_sys_admin() THEN RETURN jsonb_build_object('success', false, 'message', 'not_allowed'); END IF;
  ELSIF NOT public.has_permission_for_org('devices.command', p_org_id) THEN
    RETURN jsonb_build_object('success', false, 'message', 'not_allowed');
  END IF;
  SELECT * INTO r FROM ops.alert_email WHERE org_id IS NOT DISTINCT FROM p_org_id;
  IF NOT FOUND THEN
    RETURN jsonb_build_object('success', true, 'org_id', p_org_id, 'saved', false, 'enabled', p_org_id IS NULL,
      'emails', CASE WHEN p_org_id IS NULL THEN '["service@goldsky.ca"]'::jsonb ELSE '[]'::jsonb END,
      'warnings', true, 'offline', true);
  END IF;
  RETURN jsonb_build_object('success', true, 'org_id', r.org_id, 'saved', true, 'enabled', r.enabled,
    'emails', to_jsonb(r.emails), 'warnings', r.warnings, 'offline', r.offline, 'updated_at', r.updated_at);
END $$;
REVOKE ALL ON FUNCTION public.ops_alert_email_get(UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.ops_alert_email_get(UUID) TO authenticated;

CREATE OR REPLACE FUNCTION public.ops_alert_email_set(
  p_org_id   UUID DEFAULT NULL,
  p_enabled  BOOLEAN DEFAULT NULL,
  p_emails   TEXT[] DEFAULT NULL,
  p_warnings BOOLEAN DEFAULT NULL,
  p_offline  BOOLEAN DEFAULT NULL
) RETURNS JSONB
LANGUAGE plpgsql SECURITY DEFINER SET search_path = public, ops AS $$
DECLARE v_emails TEXT[]; v_bad TEXT; v_enabled BOOLEAN;
BEGIN
  IF p_org_id IS NULL THEN
    IF NOT public.is_sys_admin() THEN RETURN jsonb_build_object('success', false, 'message', 'not_allowed'); END IF;
  ELSIF NOT public.has_permission_for_org('devices.command', p_org_id) THEN
    RETURN jsonb_build_object('success', false, 'message', 'not_allowed');
  END IF;

  IF p_emails IS NOT NULL THEN
    SELECT coalesce(array_agg(DISTINCT e), '{}') INTO v_emails
      FROM (SELECT lower(btrim(x)) e FROM unnest(p_emails) x) s WHERE e <> '';
    SELECT e INTO v_bad FROM unnest(v_emails) e
     WHERE e !~ '^[a-z0-9._%+''-]+@[a-z0-9-]+(\.[a-z0-9-]+)*\.[a-z]{2,}$' LIMIT 1;
    IF v_bad IS NOT NULL THEN RETURN jsonb_build_object('success', false, 'message', 'bad_email', 'email', v_bad); END IF;
    IF cardinality(v_emails) > 10 THEN RETURN jsonb_build_object('success', false, 'message', 'too_many'); END IF;
  END IF;

  INSERT INTO ops.alert_email AS a (org_id, enabled, emails, warnings, offline, updated_by)
  VALUES (p_org_id, coalesce(p_enabled, true),
          coalesce(v_emails, CASE WHEN p_org_id IS NULL THEN ARRAY['service@goldsky.ca'] ELSE '{}' END),
          coalesce(p_warnings, true), coalesce(p_offline, true), auth.uid())
  ON CONFLICT (coalesce(org_id, '00000000-0000-0000-0000-000000000000'::uuid)) DO UPDATE SET
    enabled    = coalesce(p_enabled, a.enabled),
    emails     = coalesce(v_emails, a.emails),
    warnings   = coalesce(p_warnings, a.warnings),
    offline    = coalesce(p_offline, a.offline),
    updated_at = now(),
    updated_by = auth.uid()
  RETURNING a.enabled, a.emails INTO v_enabled, v_emails;

  IF v_enabled AND cardinality(v_emails) = 0 THEN
    RETURN jsonb_build_object('success', true, 'message', 'saved_no_recipients');
  END IF;
  RETURN jsonb_build_object('success', true);
END $$;
REVOKE ALL ON FUNCTION public.ops_alert_email_set(UUID, BOOLEAN, TEXT[], BOOLEAN, BOOLEAN) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.ops_alert_email_set(UUID, BOOLEAN, TEXT[], BOOLEAN, BOOLEAN) TO authenticated;

-- alert-notify: everyone who should get this alert about this terminal. p_code DEVICE_OFFLINE (and its back-online
-- mail) follows `offline`; WARNING follows `warnings`; CRITICAL always.
CREATE OR REPLACE FUNCTION public.ops_alert_email_to(p_device_sn TEXT, p_severity TEXT, p_code TEXT) RETURNS TEXT[]
LANGUAGE sql STABLE SECURITY DEFINER SET search_path = public, ops AS $$
  WITH d AS (
    SELECT dv.org_id, coalesce(o.name, '') LIKE '测试%' AS test
      FROM public.devices dv LEFT JOIN public.organizations o ON o.id = dv.org_id
     WHERE dv.sn = p_device_sn
  ), rows AS (
    SELECT a.* FROM ops.alert_email a, d
     WHERE (a.org_id IS NULL AND NOT d.test) OR a.org_id = d.org_id
  )
  SELECT coalesce(array_agg(DISTINCT e), '{}')
    FROM rows, unnest(rows.emails) e
   WHERE rows.enabled
     AND (p_code <> 'DEVICE_OFFLINE' OR rows.offline)
     AND (p_severity <> 'WARNING' OR rows.warnings);
$$;
REVOKE ALL ON FUNCTION public.ops_alert_email_to(TEXT, TEXT, TEXT) FROM PUBLIC, anon, authenticated;
GRANT EXECUTE ON FUNCTION public.ops_alert_email_to(TEXT, TEXT, TEXT) TO service_role;

-- The offline sweep: a test org's terminals too, once that org has asked for offline mail itself.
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
     AND (o.name NOT LIKE '测试%'
          OR EXISTS (SELECT 1 FROM ops.alert_email a WHERE a.org_id = d.org_id AND a.enabled AND a.offline))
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
