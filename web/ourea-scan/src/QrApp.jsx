import React, { useCallback, useEffect, useRef, useState } from 'react'
import { Loader2, CheckCircle2, XCircle, AlertTriangle, WifiOff, Timer } from 'lucide-react'
import { supabase, callFunction, money } from './lib.js'
import { LANG, LANGS, pickLang } from './i18n.js'
import { QT as T } from './qr-i18n.js'
import { isEmail, savedEmail, saveEmail, loadNuvei, mountNuvei, EmailField } from './pay.jsx'

/*
 * Aegis QR (?q=<sticker token>): the customer pays for a machine start on the phone. Only the server's
 * word counts -- "started" is shown when the box said so, "not charged" when the payment was voided
 * (docs/system_architecture.md §25, supabase/functions/qrbox-pay). Big, bold and short, like the
 * Aegis terminals: the customer is standing at the machine.
 */

const name = (p) => p.name_i18n?.[LANG] || p.name
const pay = (body) => callFunction('qrbox-pay', body, { raw: true })

export default function QrApp({ token }) {
  const [info, setInfo] = useState(null)
  const [state, setState] = useState('loading')  // loading | net | bad | ready | paying | confirming | starting | running | refunded | failed | problem | pending
  const [picked, setPicked] = useState(null)
  const [email, setEmail] = useState(savedEmail)
  const [error, setError] = useState(null)
  const [session, setSession] = useState(null)
  const [endsAt, setEndsAt] = useState(null)
  const [now, setNow] = useState(Date.now())
  const watching = useRef(false)

  const load = useCallback(async () => {
    setState('loading')
    const { data, error: e } = await supabase.rpc('qrbox_info', { p_token: token })
    if (e) { setState('net'); return }
    if (!data) { setState('bad'); return }
    setInfo(data)
    setPicked((p) => (p && data.products.some((x) => x.id === p) ? p : data.products.length === 1 ? data.products[0].id : null))
    setState('ready')
    if (data.online && data.online_pay) loadNuvei().catch(() => {})
  }, [token])
  useEffect(() => { if (token) load(); else setState('bad') }, [load, token])
  // While choosing, keep "offline / busy" honest.
  useEffect(() => {
    if (state !== 'ready') return
    const t = setInterval(async () => {
      if (document.visibilityState !== 'visible') return
      const { data } = await supabase.rpc('qrbox_info', { p_token: token })
      if (data) setInfo(data)
    }, 10000)
    return () => clearInterval(t)
  }, [state, token])

  /** Follows the payment to its end: started, or voided, as our server says. */
  const watch = async (id) => {
    if (watching.current) return
    watching.current = true
    setState('confirming')
    for (let i = 0; i < 60; i++) {
      const r = await pay({ action: 'confirm', token, id })
      if (r.status === 'PAID' || r.status === 'SENT' || r.status === 'VOID_DUE') setState('starting')
      if (r.status === 'STARTED') {
        setEndsAt(r.minutes ? Date.now() + r.minutes * 60000 : null)
        setState('running'); return
      }
      if (r.status === 'VOIDED') { setState('refunded'); return }
      if (r.status === 'VOID_FAILED') { setState('problem'); return }
      if (r.status === 'FAILED' && i > 2) { setState('failed'); return }
      await new Promise((ok) => setTimeout(ok, 2000))
    }
    setState('pending')
  }

  const start = async () => {
    setError(null); watching.current = false
    if (!isEmail(email.trim())) { setError(T.enterEmail); return }
    setState('paying')
    saveEmail(email.trim())
    const r = await pay({ action: 'open', token, product_id: picked, email: email.trim() })
    if (!r.session_token) {
      setState('ready')
      setError(T.errors[r.error] || T.errors.failed)
      if (['offline', 'busy', 'bad_product'].includes(r.error)) load()
      return
    }
    try {
      await loadNuvei()
    } catch {
      pay({ action: 'cancel', token, id: r.id })
      setState('ready'); setError(T.errors.network)
      return
    }
    setSession(r)
  }

  useEffect(() => {
    if (state !== 'paying' || !session || !window.checkout) return
    mountNuvei(session, T, {
      label: info?.store,
      onApproved: () => watch(session.id),
      onCancelled: async () => { await pay({ action: 'cancel', token, id: session.id }); again() },
    })
  }, [state, session]) // eslint-disable-line react-hooks/exhaustive-deps

  // Nuvei's form may end without a word while Nuvei tells our server it approved the card.
  useEffect(() => {
    if (!session || state !== 'paying') return
    const t = setInterval(async () => {
      if (document.visibilityState !== 'visible') return
      const { data } = await supabase.rpc('qrbox_pay_status', { p_token: token, p_id: session.id })
      if (data && data.status !== 'OPEN' && data.status !== 'FAILED') watch(session.id)
    }, 4000)
    return () => clearInterval(t)
  }, [state, session]) // eslint-disable-line react-hooks/exhaustive-deps

  useEffect(() => {
    if (state !== 'running' || !endsAt) return
    const t = setInterval(() => setNow(Date.now()), 1000)
    return () => clearInterval(t)
  }, [state, endsAt])

  // A fresh page each time: Nuvei's form script can't be mounted again in a page it was mounted in
  // (it keeps the first container; seen 2026-12-07, third payment showed no form).
  const again = () => window.location.reload()

  const product = info?.products.find((p) => p.id === picked)
  let body
  if (state === 'loading') {
    body = <Center><Loader2 className="w-12 h-12 animate-spin text-slate-400" /><Big>{T.loading}</Big></Center>
  } else if (state === 'net') {
    body = <Center><WifiOff className="w-14 h-14 text-slate-400" /><Big>{T.netDown}</Big><Btn onClick={load}>{T.retry}</Btn></Center>
  } else if (state === 'bad') {
    body = <Center><XCircle className="w-14 h-14 text-slate-400" /><Big>{T.badCode}</Big></Center>
  } else if (state === 'ready' || state === 'paying') {
    const blocked = !info.online ? T.offline : info.busy ? T.busy : !info.online_pay ? T.noPay : !info.products.length ? T.noProducts : null
    body = (
      <div className="space-y-5">
        {blocked && (
          <div className="rounded-2xl bg-amber-50 border-2 border-amber-300 p-5 flex gap-3 items-start">
            {info.online ? <AlertTriangle className="w-8 h-8 text-amber-600 shrink-0" /> : <WifiOff className="w-8 h-8 text-amber-600 shrink-0" />}
            <p className="text-xl font-extrabold text-amber-900">{blocked}</p>
          </div>
        )}
        {!blocked && state === 'ready' && (
          <>
            <div className="grid gap-3">
              {info.products.map((p) => (
                <button key={p.id} onClick={() => setPicked(p.id)}
                  className={`w-full rounded-2xl p-5 flex items-center justify-between text-start border-4 transition ${picked === p.id ? 'border-gold-500 bg-gold-50' : 'border-slate-200 bg-white'}`}>
                  <span>
                    <span className="block text-2xl font-extrabold text-ink">{name(p)}</span>
                    {p.minutes ? <span className="flex items-center gap-1 text-lg font-bold text-slate-500"><Timer className="w-5 h-5" />{T.minutes(p.minutes)}</span> : null}
                  </span>
                  <span className="text-3xl font-black text-ink">{money(p.price_cents)}</span>
                </button>
              ))}
            </div>
            {picked && <EmailField T={T} email={email} setEmail={setEmail} />}
            {error && <p className="text-lg font-bold text-red-600">{error}</p>}
            <button disabled={!picked} onClick={start}
              className="btn-gold w-full py-5 rounded-2xl text-2xl font-black">{product ? T.pay(money(product.price_cents)) : T.pick}</button>
            <p className="text-center text-sm font-semibold text-slate-500">{T.cards}</p>
          </>
        )}
        {state === 'paying' && (
          <div>
            <div className="flex items-center justify-between mb-3">
              <p className="text-xl font-extrabold">{product && `${name(product)} · ${money(product.price_cents)}`}</p>
              <button onClick={async () => { if (session) await pay({ action: 'cancel', token, id: session.id }); again() }}
                className="text-base font-bold text-sky-700">{T.change}</button>
            </div>
            {!session && <Center><Loader2 className="w-10 h-10 animate-spin text-slate-400" /></Center>}
            <div id="nuvei-checkout" />
          </div>
        )}
      </div>
    )
  } else if (state === 'confirming' || state === 'starting') {
    body = <Center><Loader2 className="w-16 h-16 animate-spin text-gold-600" /><Big>{state === 'confirming' ? T.confirming : T.starting}</Big></Center>
  } else if (state === 'running') {
    const left = endsAt ? Math.max(0, Math.round((endsAt - now) / 1000)) : null
    body = (
      <Center>
        <CheckCircle2 className="w-20 h-20 text-emerald-500" />
        <Big>{T.running}</Big>
        {left !== null && left > 0 && (
          <div className="text-center">
            <p className="text-lg font-bold text-slate-500">{T.timeLeft}</p>
            <p className="text-6xl font-black tabular-nums text-ink">{Math.floor(left / 60)}:{String(left % 60).padStart(2, '0')}</p>
          </div>
        )}
        <p className="text-xl font-bold text-slate-600">{T.enjoy}</p>
        <Btn onClick={again}>{T.again}</Btn>
      </Center>
    )
  } else {
    const view = {
      refunded: [<CheckCircle2 key="i" className="w-16 h-16 text-sky-500" />, T.refunded, T.refundedNote],
      failed: [<XCircle key="i" className="w-16 h-16 text-slate-400" />, T.failed, null],
      problem: [<AlertTriangle key="i" className="w-16 h-16 text-red-500" />, T.problem, null],
      pending: [<AlertTriangle key="i" className="w-16 h-16 text-amber-500" />, T.pending, null],
    }[state]
    body = (
      <Center>
        {view[0]}<Big>{view[1]}</Big>
        {view[2] && <p className="text-base font-semibold text-slate-500 text-center">{view[2]}</p>}
        {session && (state === 'problem' || state === 'pending') && <p className="text-sm text-slate-500">{T.ref}: {session.id.slice(0, 8)}</p>}
        {state !== 'problem' && state !== 'pending' && <Btn onClick={again}>{T.retry}</Btn>}
      </Center>
    )
  }

  return (
    <div className="min-h-screen bg-paper">
      <div className="max-w-md mx-auto px-4 pb-10">
        <header className="pt-6 pb-5 flex items-start justify-between gap-3">
          <div className="flex items-center gap-3 min-w-0">
            {info?.image_url && <img src={info.image_url} alt="" className="w-20 h-20 rounded-2xl object-cover shrink-0 bg-slate-100" />}
            <div className="min-w-0">
              <h1 className="text-3xl font-black text-ink leading-tight">{info?.name || 'Aegis QR'}</h1>
              {info?.info && <p className="text-lg font-bold text-slate-600">{info.info}</p>}
              {info?.store && <p className="text-base font-bold text-slate-500">{info.store}</p>}
            </div>
          </div>
          <select value={LANG} onChange={(e) => pickLang(e.target.value)}
            className="mt-1 rounded-full border border-slate-300 bg-white px-3 py-1.5 text-sm font-bold" disabled={state === 'paying'}>
            {LANGS.map(([l, label]) => <option key={l} value={l}>{label}</option>)}
          </select>
        </header>
        {body}
        <p className="mt-10 text-center text-xs text-slate-400" translate="no">{T.poweredBy} GoldSky Aegis QR</p>
      </div>
    </div>
  )
}

const Center = ({ children }) => <div className="py-10 flex flex-col items-center gap-5 text-center">{children}</div>
const Big = ({ children }) => <p className="text-2xl font-extrabold text-ink">{children}</p>
const Btn = ({ onClick, children }) => <button onClick={onClick} className="btn-gold px-8 py-4 rounded-2xl text-xl font-black">{children}</button>
