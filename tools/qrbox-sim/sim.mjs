#!/usr/bin/env node
/**
 * Aegis QR box simulator: stands in for the EdgeNexus box (docs/system_architecture.md §25) and talks to
 * the qrbox-link Edge Function exactly as the firmware will -- signed polls every 3 s, a start command
 * carried out once, then "STARTED" right after the pulses (or not, to test the automatic void).
 *
 *   node tools/qrbox-sim/sim.mjs                 # the E2E test box (seed.sql), behaves well
 *   node tools/qrbox-sim/sim.mjs --mode silent   # takes commands, never answers -> payment voided after 20 s
 *   node tools/qrbox-sim/sim.mjs --mode fail     # answers FAILED -> voided at once
 *   node tools/qrbox-sim/sim.mjs --mode slow     # pulses, but answers after 25 s (started after void)
 *   node tools/qrbox-sim/sim.mjs --once          # one poll, print it, exit
 *   QRBOX_SN=... QRBOX_KEY=<64 hex> node tools/qrbox-sim/sim.mjs   # another box (key from Cael, sys admin)
 *
 * Signature: hex HMAC-SHA256 over `${ts}.${body}` with the box's key, headers X-Qrbox-Ts / X-Qrbox-Sig;
 * answers are signed the same way and checked here, as the firmware must.
 */
import { createHmac, timingSafeEqual } from 'node:crypto'

const URL_ = (process.env.SUPABASE_URL || 'https://ttbtxxpnvkcbyugzdqfw.supabase.co') + '/functions/v1/qrbox-link'
const SN = process.env.QRBOX_SN || 'QR_E2E_01'
const KEY = process.env.QRBOX_KEY || '5a'.repeat(32)
const FIRMWARE = 'sim-0.1.0'
const arg = (name, dflt) => { const i = process.argv.indexOf(name); return i > 0 ? process.argv[i + 1] : dflt }
const MODE = arg('--mode', 'ok')
const ONCE = process.argv.includes('--once')
const POLL_MS = 3000

const sign = (ts, body) => createHmac('sha256', Buffer.from(KEY, 'hex')).update(`${ts}.${body}`).digest('hex')
const log = (...a) => console.log(new Date().toISOString().slice(11, 19), ...a)

async function call(payload) {
  const body = JSON.stringify({ sn: SN, ...payload })
  const ts = String(Date.now())
  const res = await fetch(URL_, { method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Qrbox-Ts': ts, 'X-Qrbox-Sig': sign(ts, body) }, body })
  const text = await res.text()
  if (!res.ok) throw new Error(`${res.status} ${text}`)
  const sig = res.headers.get('x-qrbox-sig') || ''
  const expected = sign(res.headers.get('x-qrbox-ts') || '', text)
  if (sig.length !== expected.length || !timingSafeEqual(Buffer.from(sig), Buffer.from(expected))) throw new Error('answer not signed by the server -- ignored')
  return JSON.parse(text)
}

const done = new Set()          // the firmware keeps the last ids too: a command runs once
const sleep = (ms) => new Promise((ok) => setTimeout(ok, ms))

async function run(cmd, serverOffset) {
  done.add(cmd.id)
  const now = Date.now() + serverOffset
  if (now > cmd.expires_ms) {
    log(`command ${cmd.id} came ${Math.round((now - cmd.expires_ms) / 1000)} s too late: not running it`)
    return call({ action: 'ack', id: cmd.id, result: 'EXPIRED' })
  }
  if (MODE === 'silent') { log(`command ${cmd.id}: taking it and saying nothing (mode silent)`); return }
  if (MODE === 'fail') { log(`command ${cmd.id}: relay fault (mode fail)`); return call({ action: 'ack', id: cmd.id, result: 'FAILED', detail: 'sim relay fault' }) }
  log(`START output ${cmd.output}: ${cmd.pulses} pulses x ${cmd.pulse_ms} ms (gap ${cmd.gap_ms} ms)`)
  if (MODE === 'slow') { log('mode slow: answering in 25 s'); await sleep(25_000) }
  // STARTED goes out as soon as the pulses begin -- the money depends on it, the 20 s clock is running.
  const r = await call({ action: 'ack', id: cmd.id, result: 'STARTED' })
  log(`STARTED sent -> ${JSON.stringify(r)}`)
  for (let i = 1; i <= cmd.pulses; i++) { await sleep(cmd.pulse_ms + cmd.gap_ms); process.stdout.write(`  pulse ${i}/${cmd.pulses}\r`) }
  process.stdout.write('\n')
}

log(`Aegis QR sim ${SN}, mode ${MODE}, polling ${URL_}`)
for (;;) {
  try {
    const r = await call({ action: 'poll', firmware: FIRMWARE })
    const offset = r.server_ms - Date.now()
    if (ONCE) { console.log(JSON.stringify(r, null, 2)); break }
    if (!r.enabled) log('box is switched off / locked / without a store in Cael: starts nothing')
    for (const c of r.commands || []) if (!done.has(c.id)) await run(c, offset)
  } catch (e) {
    log('poll failed:', e.message)
    if (ONCE) { process.exitCode = 1; break }
  }
  await sleep(POLL_MS)
}
