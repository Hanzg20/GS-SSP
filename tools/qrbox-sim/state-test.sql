-- Aegis QR state machine checks on the E2E test box, all inside one transaction that is rolled back.
-- The whole block ends by raising an exception carrying the report, so nothing it did is kept:
-- run it with `supabase db query --linked -f` and read the error message (every line PASS expected).
CREATE OR REPLACE FUNCTION pg_temp.chk(n TEXT, ok BOOLEAN, d TEXT) RETURNS TEXT LANGUAGE sql AS
  $f$ SELECT E'
' || CASE WHEN coalesce(ok, false) THEN 'PASS ' ELSE 'FAIL ' END || n || CASE WHEN coalesce(ok, false) THEN '' ELSE '  -> ' || left(coalesce(d, '?'), 160) END $f$;
DO $$
DECLARE out TEXT := ''; v JSONB; a UUID; b UUID; c UUID; s TEXT; tok TEXT := 'e2eqr000000000000000000000000001';
        prod UUID := 'e2e5ca00-0000-4000-8009-000000000001'; tok2 TEXT := 'e2eqr000000000000000000000000002';
        m1 UUID := (SELECT id FROM qrbox.machines WHERE qr_token = 'e2eqr000000000000000000000000001');
        m2 UUID := (SELECT id FROM qrbox.machines WHERE qr_token = 'e2eqr000000000000000000000000002'); d UUID;
BEGIN
  UPDATE qrbox.payments SET status = 'FAILED' WHERE device_sn = 'QR_E2E_01' AND status IN ('OPEN', 'PAID', 'SENT');
  UPDATE qrbox.boxes SET last_seen = now() WHERE device_sn = 'QR_E2E_01';
  -- open, then a second open while the first is fresh -> busy
  v := qrbox_pay_open(tok, prod); a := (v->>'id')::UUID;
  out := out || pg_temp.chk('open', v->>'success' = 'true' AND (v->>'amount_cents')::INT = 200, v::TEXT);
  v := qrbox_pay_open(tok, prod);
  out := out || pg_temp.chk('second open while one is open = busy', v->>'message' = 'busy', v::TEXT);
  -- a product of another store / unknown -> bad_product (first clear the open one)
  UPDATE qrbox.payments SET created_at = now() - interval '4 minutes' WHERE id = a;
  v := qrbox_pay_open(tok, gen_random_uuid());
  out := out || pg_temp.chk('unknown product refused', v->>'message' = 'bad_product', v::TEXT);
  UPDATE qrbox.payments SET created_at = now() WHERE id = a;
  -- wrong amount charged -> not settled, CRITICAL log
  v := qrbox_pay_settle(a, 'T-1', 199, 'A1', 'VISA 0961');
  SELECT status INTO s FROM qrbox.payments WHERE id = a;
  out := out || pg_temp.chk('wrong amount not settled', v->>'message' = 'amount_mismatch' AND s = 'OPEN', v::TEXT);
  -- settle -> PAID, poll hands the command, ack STARTED
  v := qrbox_pay_settle(a, 'T-1', 200, 'A1', 'VISA 0961');
  out := out || pg_temp.chk('settle -> PAID', v->>'status' = 'PAID', v::TEXT);
  v := qrbox_pay_settle(a, 'T-1', 200, 'A1', 'VISA 0961');
  out := out || pg_temp.chk('settle twice = duplicate', v->>'duplicate' = 'true', v::TEXT);
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('poll hands the command', jsonb_array_length(v->'commands') = 1 AND v->'commands'->0->>'id' = a::TEXT, v::TEXT);
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('handed again until answered', jsonb_array_length(v->'commands') = 1, v::TEXT);
  -- a second payment approved while the first is starting -> VOID_DUE machine_busy
  b := gen_random_uuid();
  INSERT INTO qrbox.payments (id, machine_id, device_sn, org_id, product_name, amount_cents, pulses, session_token)
  SELECT b, m1, 'QR_E2E_01', org_id, 'x', 200, 8, 'sess' FROM devices WHERE sn = 'QR_E2E_01';
  v := qrbox_pay_settle(b, 'T-2', 200, NULL, NULL);
  out := out || pg_temp.chk('second approval while running -> VOID_DUE', v->>'status' = 'VOID_DUE', v::TEXT);
  -- machine 2 of the same box starts side by side with machine 1
  v := qrbox_pay_open(tok2, prod); d := (v->>'id')::UUID;
  out := out || pg_temp.chk('machine 2 opens while machine 1 starts', v->>'success' = 'true', v::TEXT);
  v := qrbox_pay_settle(d, 'T-6', 200, NULL, NULL);
  out := out || pg_temp.chk('machine 2 approval -> PAID (not busy)', v->>'status' = 'PAID', v::TEXT);
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('poll hands both: output 1 at 500 ms, output 2 at 300 ms',
    jsonb_array_length(v->'commands') = 2
    AND EXISTS (SELECT 1 FROM jsonb_array_elements(v->'commands') e WHERE e->>'id' = a::TEXT AND (e->>'output')::INT = 1 AND (e->>'pulse_ms')::INT = 500)
    AND EXISTS (SELECT 1 FROM jsonb_array_elements(v->'commands') e WHERE e->>'id' = d::TEXT AND (e->>'output')::INT = 2 AND (e->>'pulse_ms')::INT = 300), v::TEXT);
  v := qrbox_info(tok2);
  out := out || pg_temp.chk('sticker 2 shows machine 2, busy', v->>'name' = 'Vacuum 2 (test)' AND v->>'busy' = 'true', v::TEXT);
  v := qrbox_pay_status(tok, d);
  out := out || pg_temp.chk('sticker 1 cannot read machine 2 payment', v IS NULL, coalesce(v::TEXT, 'null'));
  PERFORM qrbox_link_ack('QR_E2E_01', d, 'STARTED', NULL);
  v := qrbox_link_ack('QR_E2E_01', a, 'STARTED', NULL);
  SELECT status INTO s FROM qrbox.payments WHERE id = a;
  out := out || pg_temp.chk('ack STARTED', s = 'STARTED', v::TEXT);
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('no command after STARTED', jsonb_array_length(v->'commands') = 0, v::TEXT);
  v := qrbox_link_ack('QR_E2E_02', a, 'STARTED', NULL);
  out := out || pg_temp.chk('ack from another box refused', v->>'message' = 'unknown_command', v::TEXT);
  -- approved too late (customer left: abandoned payment found by the sweep) -> VOID_DUE, never started
  c := gen_random_uuid();
  INSERT INTO qrbox.payments (id, machine_id, device_sn, org_id, product_name, amount_cents, pulses, session_token, created_at)
  SELECT c, m1, 'QR_E2E_01', org_id, 'x', 200, 8, 'sess', now() - interval '7 minutes' FROM devices WHERE sn = 'QR_E2E_01';
  v := qrbox_pay_settle(c, 'T-3', 200, NULL, NULL);
  out := out || pg_temp.chk('approved after 5 min -> VOID_DUE', v->>'status' = 'VOID_DUE', v::TEXT);
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('late approval never handed to the box', jsonb_array_length(v->'commands') = 0, v::TEXT);
  -- box answers FAILED -> VOID_DUE; no ack in 20 s -> VOID_DUE by the sweep claim
  UPDATE qrbox.payments SET status = 'FAILED' WHERE id IN (b, c);
  b := gen_random_uuid();
  INSERT INTO qrbox.payments (id, machine_id, device_sn, org_id, product_name, amount_cents, pulses, status, paid_at, transaction_id)
  SELECT b, m1, 'QR_E2E_01', org_id, 'x', 200, 8, 'SENT', now(), 'T-4' FROM devices WHERE sn = 'QR_E2E_01';
  v := qrbox_link_ack('QR_E2E_01', b, 'FAILED', 'relay');
  SELECT status INTO s FROM qrbox.payments WHERE id = b;
  out := out || pg_temp.chk('ack FAILED -> VOID_DUE', s = 'VOID_DUE', s);
  UPDATE qrbox.payments SET status = 'FAILED' WHERE id = b;
  c := gen_random_uuid();
  INSERT INTO qrbox.payments (id, machine_id, device_sn, org_id, product_name, amount_cents, pulses, status, paid_at, transaction_id)
  SELECT c, m1, 'QR_E2E_01', org_id, 'x', 200, 8, 'SENT', now() - interval '25 seconds', 'T-5' FROM devices WHERE sn = 'QR_E2E_01';
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('expired command not handed', jsonb_array_length(v->'commands') = 0, v::TEXT);
  PERFORM * FROM qrbox_sweep_claim() x WHERE x.id = c;
  SELECT status INTO s FROM qrbox.payments WHERE id = c;
  out := out || pg_temp.chk('no ack in 20 s -> claimed for void', FOUND AND s = 'VOID_DUE', s);
  -- the box acks STARTED after the void -> recorded + warning, not undone
  UPDATE qrbox.payments SET status = 'VOIDED' WHERE id = c;
  v := qrbox_link_ack('QR_E2E_01', c, 'STARTED', NULL);
  SELECT reason INTO s FROM qrbox.payments WHERE id = c;
  out := out || pg_temp.chk('started after void flagged', s LIKE '%started_after_void%', s);
  -- 5 failed voids -> VOID_FAILED + CRITICAL
  UPDATE qrbox.payments SET status = 'VOID_DUE', void_tries = 5 WHERE id = c;
  v := qrbox_void_result(c, false, NULL, NULL, 'test');
  SELECT status INTO s FROM qrbox.payments WHERE id = c;
  out := out || pg_temp.chk('5 failed voids -> VOID_FAILED + CRITICAL',
    s = 'VOID_FAILED' AND EXISTS (SELECT 1 FROM app_error_logs WHERE error_code = 'QRBOX_VOID_FAILED' AND context->>'payment_id' = c::TEXT), s);
  -- photos only from our bucket; a switched-off machine's sticker is not in use
  out := out || pg_temp.chk('foreign photo URL refused', NOT qrbox.photo_ok('https://evil.example/x.jpg')
    AND qrbox.photo_ok('https://ttbtxxpnvkcbyugzdqfw.supabase.co/storage/v1/object/public/ad-media/x/qr-machines/a.jpg'), NULL);
  UPDATE qrbox.machines SET is_active = false WHERE id = m2;
  out := out || pg_temp.chk('switched-off machine: sticker not in use', qrbox_info(tok2) IS NULL, NULL);
  -- offline box: no open
  UPDATE qrbox.payments SET status = 'FAILED' WHERE device_sn = 'QR_E2E_01' AND status IN ('OPEN', 'PAID', 'SENT');
  UPDATE qrbox.boxes SET last_seen = now() - interval '2 minutes' WHERE device_sn = 'QR_E2E_01';
  v := qrbox_pay_open(tok, prod);
  out := out || pg_temp.chk('offline box refuses payment', v->>'message' = 'offline', v::TEXT);
  -- locked in Cael: alive, starts nothing
  UPDATE devices SET remote_locked = true WHERE sn = 'QR_E2E_01';
  v := qrbox_link_poll('QR_E2E_01', 'test-fw');
  out := out || pg_temp.chk('locked box: poll ok, enabled false', v->>'enabled' = 'false', v::TEXT);
  RAISE EXCEPTION 'REPORT%', out;
END $$;
