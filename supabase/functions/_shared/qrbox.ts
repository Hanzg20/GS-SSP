// Aegis QR (docs/migrations/2026-12-07_aegis_qr.sql): shared by qrbox-pay, qrbox-link and qrbox-sweep.
//
// The box's signature: hex HMAC-SHA256 over `${ts}.${body}` with the box's link_key (64 hex chars),
// ts = Unix milliseconds, sent as X-Qrbox-Ts / X-Qrbox-Sig. Answers are signed the same way, so the
// box can check that a start command really came from us.

import type { SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { loadAccount, voidOrRefund } from "./nuvei-checkout.ts";

// deno-lint-ignore no-explicit-any
type Supabase = SupabaseClient<any, "public", any>;

/** How far a box's clock may be from ours (SNTP on the box). */
export const MAX_SKEW_MS = 120_000;

function hexToBytes(hex: string): Uint8Array<ArrayBuffer> {
  const out = new Uint8Array(new ArrayBuffer(hex.length / 2));
  for (let i = 0; i < out.length; i++) out[i] = parseInt(hex.slice(i * 2, i * 2 + 2), 16);
  return out;
}

export async function hmacHex(keyHex: string, text: string): Promise<string> {
  const key = await crypto.subtle.importKey("raw", hexToBytes(keyHex), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(text));
  return [...new Uint8Array(sig)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

/** Equal hex strings, in time that doesn't depend on where they differ. */
export function sameHex(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

/** The box signed [body] at [ts] with [keyHex], and [ts] is recent. */
export async function verifyBox(keyHex: string, ts: string, body: string, sig: string, now = Date.now()): Promise<boolean> {
  const t = Number(ts);
  if (!Number.isFinite(t) || Math.abs(now - t) > MAX_SKEW_MS) return false;
  return sameHex(await hmacHex(keyHex, `${ts}.${body}`), sig.toLowerCase());
}

export interface VoidDue {
  id: string;
  acquirer_account_id: string;
  transaction_id: string;
  amount_cents: number;
  currency: string;
}

/** Gives back one claimed payment through Nuvei (void, else refund) and records the result. */
export async function voidPayment(supabase: Supabase, due: VoidDue, by: string): Promise<string> {
  const account = due.acquirer_account_id ? await loadAccount(supabase, due.acquirer_account_id) : null;
  let ok = false, kind = "", tx = "", reason = "";
  if (!account) {
    reason = "nuvei_account_unusable";
  } else if (!due.transaction_id) {
    reason = "no_transaction_id";
  } else {
    const r = await voidOrRefund(account, due.id, due.transaction_id, due.amount_cents, due.currency || "CAD");
    if (r.kind === "failed") reason = r.reason;
    else { ok = true; kind = r.kind; tx = r.transactionId; }
  }
  const { error } = await supabase.rpc("qrbox_void_result", { p_id: due.id, p_ok: ok, p_kind: kind || null, p_transaction_id: tx, p_reason: reason || null });
  if (error) console.error(`[${by}] could not record void result for ${due.id}: ${error.message}`);
  if (!ok) console.error(`[${by}] void failed for ${due.id}: ${reason}`);
  return ok ? kind : `failed: ${reason}`;
}
