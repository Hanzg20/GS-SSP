-- 2026-11-29: Ourea, Iris and Ourea Eye report RETAIL as devices.vertical_type.
--
-- A new device's row starts as WASH (the column default) and device_set_vertical took only the
-- Aegis types, so a new Ourea tablet stayed WASH: missing from Cael's delivery terminals
-- (RETAIL only), and in a store with a wash, guard_qr_payment_mode would read its "1.0.0-ourea"
-- as a Wash older than 1.1.6. Still only the caller's own linked row; the grants stay as they are.

BEGIN;

CREATE OR REPLACE FUNCTION public.device_set_vertical(p_vertical text)
RETURNS json
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path TO 'public'
AS $$
DECLARE
  v_sn TEXT;
  v_old TEXT;
BEGIN
  IF p_vertical IS NULL OR p_vertical NOT IN ('WASH', 'VEND', 'TIMER', 'EV', 'LAUNDRY', 'FLEX', 'RETAIL') THEN
    RETURN json_build_object('success', false, 'message', 'invalid_vertical');
  END IF;
  SELECT device_sn INTO v_sn FROM public.device_auth_map WHERE auth_user_id = auth.uid();
  IF v_sn IS NULL THEN
    RETURN json_build_object('success', false, 'message', 'device_not_linked');
  END IF;
  SELECT vertical_type INTO v_old FROM public.devices WHERE sn = v_sn FOR UPDATE;
  IF v_old IS DISTINCT FROM p_vertical THEN
    UPDATE public.devices SET vertical_type = p_vertical WHERE sn = v_sn;
  END IF;
  RETURN json_build_object('success', true, 'sn', v_sn, 'vertical_type', p_vertical, 'changed', v_old IS DISTINCT FROM p_vertical);
END;
$$;

COMMENT ON FUNCTION public.device_set_vertical(text) IS
  'Device: report the app it runs (devices.vertical_type) on its own row; WASH/VEND/TIMER/EV/LAUNDRY/FLEX (Aegis), RETAIL (Ourea, Iris, Ourea Eye). Aegis Vend 2026-11-03, FLEX 2026-11-06, RETAIL 2026-11-29.';

COMMIT;

NOTIFY pgrst, 'reload schema';
