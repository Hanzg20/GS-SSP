-- 2026-12-12 (data, Eagleson): the "11月优惠体验券" $4 free coupons work on the vacuum too.
--
-- Owner 2026-12-12: the $4 free coupon is meant for bay 5 AND the vacuum. These 39 were
-- FREE_WASH bound to the Wash package "Starter" ($4, 7660d252-...), so Aegis Timer refused them
-- ("This coupon can't be used here": the terminals check applicable_product_id).
--
-- Now: FIXED_OFF 400, bound to no package. What the terminals do with that (no app change):
--   Wash  -- a scan on Home picks the one $4 package (Starter) and runs it free, as before
--            (findMatchingLocalProduct matches an unbound FIXED_OFF by price); on a dearer
--            package it takes $4 off and the card pays the rest.
--   Timer -- $2 and $3 vacuum free (price - 400, never below 0).
-- Before: type 'FREE_WASH', value 0, applicable_product_id '7660d252-ffef-4bc4-a18c-c718f0f661fa'.

BEGIN;

UPDATE public.coupons
   SET type = 'FIXED_OFF', value = 400, applicable_product_id = NULL
 WHERE org_id = '3c8e86c7-4c6d-4d1a-aa15-90aeed7aae76'
   AND type = 'FREE_WASH'
   AND applicable_product_id = '7660d252-ffef-4bc4-a18c-c718f0f661fa';

COMMIT;
