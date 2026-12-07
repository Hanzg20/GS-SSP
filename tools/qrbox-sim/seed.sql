-- Aegis QR test box on the Scan E2E store (org e2e5ca00-...-000000000001, Nuvei sandbox),
-- for tools/qrbox-sim and the customer page (?q=e2eqr000000000000000000000000001).
-- Fixed token / key on purpose: test data only, never a real store. Re-run safe.
BEGIN;
INSERT INTO devices (sn, org_id, vertical_type, is_active, alias, status)
VALUES ('QR_E2E_01', 'e2e5ca00-0000-4000-8000-000000000001', 'QRBOX', true, 'Vacuum 1 (test)', 'OFFLINE')
ON CONFLICT (sn) DO UPDATE SET org_id = EXCLUDED.org_id, vertical_type = 'QRBOX', is_active = true, alias = EXCLUDED.alias;
INSERT INTO qrbox.boxes (device_sn, qr_token, link_key)
VALUES ('QR_E2E_01', 'e2eqr000000000000000000000000001', repeat('5a', 32))
ON CONFLICT (device_sn) DO UPDATE SET qr_token = EXCLUDED.qr_token, link_key = EXCLUDED.link_key, product_ids = NULL,
                                      pulse_ms = 500, gap_ms = 500;
INSERT INTO products (id, org_id, vertical_type, name, price_cents, attributes, is_active) VALUES
  ('e2e5ca00-0000-4000-8009-000000000001', 'e2e5ca00-0000-4000-8000-000000000001', 'QRBOX', 'Vacuum 4 min', 200,
   '{"pulses": 8, "minutes": 4, "output": 1, "name_i18n": {"zh": "吸尘 4 分钟", "fr": "Aspirateur 4 min"}}', true),
  ('e2e5ca00-0000-4000-8009-000000000002', 'e2e5ca00-0000-4000-8000-000000000001', 'QRBOX', 'Vacuum 6 min', 300,
   '{"pulses": 12, "minutes": 6, "output": 1, "name_i18n": {"zh": "吸尘 6 分钟", "fr": "Aspirateur 6 min"}}', true)
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, price_cents = EXCLUDED.price_cents, attributes = EXCLUDED.attributes, is_active = true;
-- Old test payments out of the way of the busy / abuse limits.
UPDATE qrbox.payments SET status = 'FAILED', reason = 'reset by seed' WHERE device_sn = 'QR_E2E_01' AND status = 'OPEN';
DELETE FROM qrbox.payments WHERE device_sn = 'QR_E2E_01' AND status IN ('FAILED') AND transaction_id IS NULL;
COMMIT;
