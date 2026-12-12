-- 2026-12-12: a coupon use keeps the name its terminal had when it was used.
--
-- Cael's coupon history (VoucherHub, cmp_coupon_uses) showed devices.alias as it is NOW.
-- When Eagleson swapped its terminals' jobs (owner 2026-12-11: 253 Wash -> vacuum, 254
-- vacuum -> bay 5, aliases swapped in Cael), every past use on 253 suddenly read "Vacuum".
--
-- Now coupon_redemptions.device_name is filled at insert (trigger, from devices.alias), and
-- older rows get the alias in force at redeemed_at, from audit_logs UPDATE_DEVICE_ALIAS
-- (the latest change before the use; the current alias when there was none, or none logged).

BEGIN;

ALTER TABLE public.coupon_redemptions ADD COLUMN IF NOT EXISTS device_name TEXT;
COMMENT ON COLUMN public.coupon_redemptions.device_name IS
  'The terminal''s name (devices.alias) when the coupon was used -- kept, so renaming or re-purposing a terminal doesn''t rewrite history';

CREATE OR REPLACE FUNCTION public.coupon_redemptions_keep_device_name()
RETURNS TRIGGER LANGUAGE plpgsql SECURITY DEFINER SET search_path = public AS $$
BEGIN
  IF NEW.device_name IS NULL AND NEW.device_sn IS NOT NULL THEN
    SELECT nullif(alias, '') INTO NEW.device_name FROM devices WHERE sn = NEW.device_sn;
  END IF;
  RETURN NEW;
END $$;

DROP TRIGGER IF EXISTS coupon_redemptions_keep_device_name ON public.coupon_redemptions;
CREATE TRIGGER coupon_redemptions_keep_device_name
  BEFORE INSERT ON public.coupon_redemptions
  FOR EACH ROW EXECUTE FUNCTION public.coupon_redemptions_keep_device_name();

-- Older rows: the alias in force when each was used.
UPDATE public.coupon_redemptions r
   SET device_name = coalesce(
         (SELECT nullif(a.details->>'alias', '')
            FROM audit_logs a
           WHERE a.action = 'UPDATE_DEVICE_ALIAS' AND a.target_id = r.device_sn AND a.created_at <= r.redeemed_at
           ORDER BY a.created_at DESC LIMIT 1),
         (SELECT nullif(d.alias, '') FROM devices d WHERE d.sn = r.device_sn))
 WHERE r.device_name IS NULL AND r.device_sn IS NOT NULL;

CREATE OR REPLACE FUNCTION public.cmp_coupon_uses(p_org_id uuid)
 RETURNS TABLE(coupon_code text, redeemed_at timestamp with time zone, device_sn text, device_name text, released_at timestamp with time zone)
 LANGUAGE plpgsql
 STABLE SECURITY DEFINER
 SET search_path TO 'public'
AS $function$
BEGIN
  IF auth.uid() IS NULL OR NOT (public.is_sys_admin() OR p_org_id IN (SELECT public.member_org_ids())) THEN
    RETURN;
  END IF;
  RETURN QUERY
    SELECT r.coupon_code, r.redeemed_at, r.device_sn,
           coalesce(nullif(r.device_name, ''), nullif(d.alias, ''), CASE WHEN r.ecr_ref_num LIKE 'ARKE:%' THEN 'Arke online' END),
           r.released_at
      FROM coupon_redemptions r
      JOIN coupons c ON c.code = r.coupon_code
      LEFT JOIN devices d ON d.sn = r.device_sn
     WHERE c.org_id = p_org_id
     ORDER BY r.redeemed_at DESC
     LIMIT 5000;
END $function$;

COMMIT;
