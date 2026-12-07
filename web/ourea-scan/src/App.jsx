import React, { useMemo } from 'react'
import TableApp from './TableApp.jsx'
import ArkeApp from './ArkeApp.jsx'
import QrApp from './QrApp.jsx'
import { LANG, T } from './i18n.js'
import { AK } from './arke-i18n.js'
export { LANG }

/*
 * One site, two ways in:
 *   ?t=<table secret>   Ourea Scan -- ordering at the table (TableApp).
 *   ?s=<store link>     Arke -- online ordering for pickup (ArkeApp).
 *   ?o=<order token>    Arke -- one online order's own page.
 *   ?s=<link>&p=orders   Arke -- the orders this browser placed, and signing in (?p=orders without a store too, no sign-in).
 *   ?s=<link>&p=privacy|refund   Arke -- the store's privacy / refund policy (ArkePolicy).
 *   ?q=<sticker secret> Aegis QR -- pay on the phone to start a machine (QrApp, qrbox-pay).
 * Both share lib.js (backend, money) and shared.jsx (dish rows and sheets).
 * Arke is not at a table: the few shared words that speak of a server / the
 * table's menu are swapped for its own (AK.shared) before anything renders.
 */
export default function App() {
  const params = useMemo(() => new URLSearchParams(window.location.search), [])
  if (params.get('q')) {
    document.title = 'Aegis QR'
    return <QrApp token={params.get('q')} />
  }
  if (params.get('s') || params.get('o') || params.get('p') === 'orders') {
    Object.assign(T, AK.shared)
    if (document.title === 'Ourea Scan') document.title = 'Arke'
    return <ArkeApp slug={params.get('s') || ''} orderToken={params.get('o') || ''} page={params.get('p') || ''} />
  }
  return <TableApp token={params.get('t') || ''} />
}
