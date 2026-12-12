-- 2026-12-12 (data, Eagleson): the last 13 "free, any package" coupons become $4 off, any package,
-- like the 39 in 2026-12-12_eagleson_4_dollar_coupons_any_machine.sql (owner 2026-12-12: all the same).
-- Before: type 'FREE_WASH' (free whatever the package, even $16), applicable_product_id NULL;
-- 5 "11月优惠体验券" value 0, 2 "11月宣传" value 0, 6 without a note value 10 (ignored for FREE_WASH).
-- Now: FIXED_OFF 400 -- vacuum $2/$3 free, Starter wash free, dearer wash $4 off.

BEGIN;

UPDATE public.coupons
   SET type = 'FIXED_OFF', value = 400
 WHERE org_id = '3c8e86c7-4c6d-4d1a-aa15-90aeed7aae76'
   AND type = 'FREE_WASH'
   AND applicable_product_id IS NULL;

COMMIT;
