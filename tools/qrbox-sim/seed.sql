-- Aegis QR test box on the Scan E2E store (org e2e5ca00-...-000000000001, Nuvei sandbox),
-- for tools/qrbox-sim and the customer page (?q=e2eqr000000000000000000000000001 / ...002: two machines, one box).
-- Fixed token / key on purpose: test data only, never a real store. Re-run safe.
BEGIN;
INSERT INTO devices (sn, org_id, vertical_type, is_active, alias, status)
VALUES ('QR_E2E_01', 'e2e5ca00-0000-4000-8000-000000000001', 'QRBOX', true, 'Vacuum 1 (test)', 'OFFLINE')
ON CONFLICT (sn) DO UPDATE SET org_id = EXCLUDED.org_id, vertical_type = 'QRBOX', is_active = true, alias = EXCLUDED.alias;
INSERT INTO qrbox.boxes (device_sn, link_key) VALUES ('QR_E2E_01', repeat('5a', 32))
ON CONFLICT (device_sn) DO UPDATE SET link_key = EXCLUDED.link_key;
-- Two machines on the box (outputs 1 and 2), each with its own sticker.
INSERT INTO qrbox.machines (device_sn, output, qr_token, name, info, pulse_ms, gap_ms, product_ids, is_active) VALUES
  ('QR_E2E_01', 1, 'e2eqr000000000000000000000000001', 'Vacuum 1 (test)', 'Bay A · left', 500, 500, NULL, true),
  ('QR_E2E_01', 2, 'e2eqr000000000000000000000000002', 'Vacuum 2 (test)', 'Bay A · right', 300, 300, NULL, true)
ON CONFLICT (device_sn, output) DO UPDATE SET qr_token = EXCLUDED.qr_token, name = EXCLUDED.name, info = EXCLUDED.info,
  pulse_ms = EXCLUDED.pulse_ms, gap_ms = EXCLUDED.gap_ms, product_ids = NULL, is_active = true, image_url = NULL;
INSERT INTO products (id, org_id, vertical_type, name, price_cents, attributes, is_active) VALUES
  ('e2e5ca00-0000-4000-8009-000000000001', 'e2e5ca00-0000-4000-8000-000000000001', 'QRBOX', 'Vacuum 4 min', 200,
   '{"pulses": 8, "minutes": 4, "name_i18n": {"zh": "吸尘 4 分钟", "fr": "Aspirateur 4 min"}}', true),
  ('e2e5ca00-0000-4000-8009-000000000002', 'e2e5ca00-0000-4000-8000-000000000001', 'QRBOX', 'Vacuum 6 min', 300,
   '{"pulses": 12, "minutes": 6, "name_i18n": {"zh": "吸尘 6 分钟", "fr": "Aspirateur 6 min"}}', true)
ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, price_cents = EXCLUDED.price_cents, attributes = EXCLUDED.attributes, is_active = true;
-- Old test payments out of the way of the busy / abuse limits.
UPDATE qrbox.payments SET status = 'FAILED', reason = 'reset by seed' WHERE device_sn = 'QR_E2E_01' AND status = 'OPEN';
DELETE FROM qrbox.payments WHERE device_sn = 'QR_E2E_01' AND status IN ('FAILED') AND transaction_id IS NULL;
COMMIT;
