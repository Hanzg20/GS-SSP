-- Cael switches for Arke customer accounts (2026-12-01): sign in by text, buy / top up the VIP card online, pay with
-- the VIP balance, spend points online. Cael Devices > Online Ordering, "Customer accounts" card.
--
-- Needs 2026-12-01_arke_login.sql, 2026-12-01_arke_vip_online.sql and 2026-12-01_arke_wallet.sql first.
-- Only a sys admin turns them on for now: selling stored value waits for a lawyer's / accountant's word, and the
-- texts cost money. The store's own staff see where they stand. The three money switches need sign-in; turning
-- sign-in off turns them off too.

-- The store's settings for Cael: the live function plus "accounts" (what is on and what each needs).
CREATE OR REPLACE FUNCTION public.cmp_online_store_get(p_org uuid)
 RETURNS jsonb
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_s online.stores%ROWTYPE;
BEGIN
  IF NOT (is_sys_admin() OR p_org IN (SELECT member_org_ids())) THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  SELECT * INTO v_s FROM online.stores WHERE org_id = p_org;
  IF NOT FOUND THEN RETURN NULL; END IF;
  RETURN jsonb_build_object('slug', v_s.slug, 'is_open', v_s.is_open, 'open_now', online.open_now(v_s),
    'pickup_minutes', v_s.pickup_minutes, 'hours', v_s.hours, 'timezone', v_s.timezone,
    'address', v_s.address, 'phone', v_s.phone, 'notice', v_s.notice, 'schedule_days', v_s.schedule_days,
    'review_url', v_s.review_url, 'accept_minutes', v_s.accept_minutes,
    'online_pay', EXISTS (SELECT 1 FROM merchant_acquirer_accounts a WHERE a.org_id = p_org AND a.acquirer = 'nuvei' AND a.status = 'ACTIVE'),
    'delivery_enabled', v_s.delivery_enabled, 'delivery_minutes', v_s.delivery_minutes, 'delivery_tax_bps', v_s.delivery_tax_bps,
    'zones', coalesce((SELECT jsonb_agg(jsonb_build_object('id', z.id, 'name', z.name, 'postal_prefixes', to_jsonb(z.postal_prefixes),
                         'fee_cents', z.fee_cents, 'min_order_cents', z.min_order_cents) ORDER BY z.sort, z.created_at)
                         FROM online.delivery_zones z WHERE z.org_id = p_org), '[]'::jsonb),
    'accounts', jsonb_build_object(
      'login', v_s.login_enabled, 'vip_buy', v_s.vip_online_enabled, 'vip_pay', v_s.vip_pay_enabled, 'points', v_s.points_online_enabled,
      'customers', (SELECT count(*) FROM online.customers c WHERE c.org_id = p_org),
      'vip_plans', (SELECT count(*) FROM vip_load_plans p WHERE p.org_id = p_org AND p.is_active),
      'loyalty', EXISTS (SELECT 1 FROM member.settings m WHERE m.org_id = p_org AND m.enabled AND m.reward_points > 0 AND m.reward_cents > 0),
      'vip_sold_30d_cents', (SELECT coalesce(sum(v.amount_cents), 0) FROM online.vip_payments v
                              WHERE v.org_id = p_org AND v.status = 'PAID' AND v.paid_at > now() - interval '30 days'),
      'vip_review', (SELECT count(*) FROM online.vip_payments v WHERE v.org_id = p_org AND v.status = 'REVIEW')));
END $function$;

-- Turn the account features on / off for a store (sys admins only for now). NULL leaves one as it is.
CREATE OR REPLACE FUNCTION public.cmp_online_accounts_save(p_org uuid, p_login boolean, p_vip_buy boolean, p_vip_pay boolean, p_points boolean)
 RETURNS jsonb
 LANGUAGE plpgsql
 SECURITY DEFINER
 SET search_path TO 'public', 'online'
AS $function$
DECLARE v_s online.stores%ROWTYPE; v_login boolean;
BEGIN
  IF NOT is_sys_admin() THEN RAISE EXCEPTION 'forbidden' USING ERRCODE = '42501'; END IF;
  SELECT * INTO v_s FROM online.stores WHERE org_id = p_org FOR UPDATE;
  IF NOT FOUND THEN RETURN jsonb_build_object('success', false, 'message', 'no_store'); END IF;
  v_login := coalesce(p_login, v_s.login_enabled);
  IF NOT v_login AND (coalesce(p_vip_buy, false) OR coalesce(p_vip_pay, false) OR coalesce(p_points, false)) THEN
    RETURN jsonb_build_object('success', false, 'message', 'needs_login');
  END IF;
  UPDATE online.stores SET
    login_enabled = v_login,
    vip_online_enabled = v_login AND coalesce(p_vip_buy, vip_online_enabled),
    vip_pay_enabled = v_login AND coalesce(p_vip_pay, vip_pay_enabled),
    points_online_enabled = v_login AND coalesce(p_points, points_online_enabled),
    updated_at = now()
   WHERE org_id = p_org
  RETURNING * INTO v_s;
  INSERT INTO audit_logs (actor_profile_id, org_id, action, target_table, target_id, details)
  VALUES (auth.uid(), p_org, 'ONLINE_ACCOUNTS', 'online.stores', p_org::text,
          jsonb_build_object('login', v_s.login_enabled, 'vip_buy', v_s.vip_online_enabled, 'vip_pay', v_s.vip_pay_enabled, 'points', v_s.points_online_enabled));
  RETURN jsonb_build_object('success', true);
END $function$;

REVOKE ALL ON FUNCTION public.cmp_online_accounts_save(uuid, boolean, boolean, boolean, boolean) FROM public, anon;
GRANT EXECUTE ON FUNCTION public.cmp_online_accounts_save(uuid, boolean, boolean, boolean, boolean) TO authenticated;
