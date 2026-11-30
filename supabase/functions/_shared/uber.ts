// Uber Eats Marketplace: environment, access token, the order as we keep it (docs/uber_eats_design.md).
// Env: UBER_CLIENT_ID, UBER_CLIENT_SECRET (Supabase secrets, set by the owner), UBER_ENV =
// "sandbox" (default) | "production", UBER_WEBHOOK_SECRET (optional; Uber signs webhooks with the
// client secret unless the app was given its own signing key). The token and API domains must match:
// sandbox-login.uber.com + test-api.uber.com, or auth.uber.com + api.uber.com.

import { createClient, SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";

export const UBER_ENV = (Deno.env.get("UBER_ENV") ?? "sandbox").toLowerCase() === "production" ? "production" : "sandbox";
export const UBER_AUTH = UBER_ENV === "production" ? "https://auth.uber.com" : "https://sandbox-login.uber.com";
export const UBER_API = UBER_ENV === "production" ? "https://api.uber.com" : "https://test-api.uber.com";
export const UBER_SCOPE = "eats.order eats.store";
/** Pausing / resuming a store: its own token, so an app without this scope still takes orders. */
export const UBER_STATUS_SCOPE = "eats.store.status.write";
/** Merchant delivery: "started" / "delivered". Its own token for the same reason. */
export const UBER_DELIVERY_SCOPE = "eats.store.orders.restaurantdelivery.status";

export function serviceClient(): SupabaseClient {
  return createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, { auth: { persistSession: false } });
}

export interface TokenResult { token?: string; scope?: string; expires_in?: number; http?: number; error?: string; error_description?: string }

/** A token straight from Uber (and cached for everyone). */
export async function freshToken(db: SupabaseClient | null, scope = UBER_SCOPE): Promise<TokenResult> {
  const id = Deno.env.get("UBER_CLIENT_ID"), secret = Deno.env.get("UBER_CLIENT_SECRET");
  if (!id || !secret) return { error: "UBER_CLIENT_ID / UBER_CLIENT_SECRET not set" };
  const res = await fetch(`${UBER_AUTH}/oauth/v2/token`, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ client_id: id, client_secret: secret, grant_type: "client_credentials", scope }),
    signal: AbortSignal.timeout(8000),
  });
  const text = await res.text();
  let data: Record<string, unknown> = {};
  try { data = JSON.parse(text); } catch { /* not JSON */ }
  if (!res.ok || typeof data.access_token !== "string") {
    return { http: res.status, error: String(data.error ?? text.slice(0, 300)), error_description: data.error_description as string | undefined };
  }
  const r: TokenResult = { token: data.access_token, scope: data.scope as string, expires_in: Number(data.expires_in ?? 0) };
  // Only these exact scopes are shared, each under its own key: a narrower test token must not replace one.
  const key = scope === UBER_SCOPE ? UBER_ENV : scope === UBER_STATUS_SCOPE ? `${UBER_ENV}:status`
    : scope === UBER_DELIVERY_SCOPE ? `${UBER_ENV}:delivery` : null;
  if (db && key) {
    const { error } = await db.rpc("online_uber_token_save", { p_env: key, p_token: r.token, p_scope: r.scope ?? scope, p_expires_in: r.expires_in });
    if (error) console.error("[uber] token not cached:", error.message);
  }
  return r;
}

/** The cached token while it has more than a day left, else a new one. */
export async function uberToken(db: SupabaseClient): Promise<string | null> {
  const { data } = await db.rpc("online_uber_token", { p_env: UBER_ENV });
  if (data?.access_token) return data.access_token as string;
  const r = await freshToken(db);
  if (!r.token) console.error(`[uber] no token: ${r.http ?? ""} ${r.error} ${r.error_description ?? ""}`);
  return r.token ?? null;
}

/** A token for one extra scope; the error is Uber's ("invalid_scope" = the app wasn't given the scope). */
async function scopedToken(db: SupabaseClient, name: "status" | "delivery"): Promise<TokenResult> {
  const { data } = await db.rpc("online_uber_token", { p_env: `${UBER_ENV}:${name}` });
  if (data?.access_token) return { token: data.access_token as string };
  const r = await freshToken(db, name === "status" ? UBER_STATUS_SCOPE : UBER_DELIVERY_SCOPE);
  if (!r.token) console.error(`[uber] no ${name} token: ${r.http ?? ""} ${r.error} ${r.error_description ?? ""}`);
  return r;
}
/** For changing a store's status (pause / resume). */
export const uberStatusToken = (db: SupabaseClient) => scopedToken(db, "status");
/** For telling Uber how the store's own delivery is going. */
export const uberDeliveryToken = (db: SupabaseClient) => scopedToken(db, "delivery");

/** X-Uber-Signature: HMAC-SHA256 of the raw body, lowercase hex. Constant-time compare. */
function same(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

/**
 * X-Uber-Signature = HMAC-SHA256(raw body, signing key), hex. The signing key is the one set in
 * Uber's dashboard (UBER_WEBHOOK_SECRET), else the app's client secret. Tolerates a "sha256="
 * prefix and base64. `why` says what failed, without any secret or full signature, for the logs.
 */
export async function signatureCheck(raw: string, given: string | null, givenNew: string | null = null): Promise<{ ok: boolean; why: string }> {
  // Uber sends X-Uber-Signature and, since its signing-key settings (2026-11), X-Uber-Signature-New, which is
  // signed with the key set in the dashboard. Either one matching any of our keys is enough.
  const sigs = [["X-Uber-Signature-New", givenNew], ["X-Uber-Signature", given]].filter(([, v]) => !!v) as [string, string][];
  if (!sigs.length) return { ok: false, why: "no X-Uber-Signature / X-Uber-Signature-New header" };
  const keys = [["UBER_WEBHOOK_SECRET", Deno.env.get("UBER_WEBHOOK_SECRET")], ["UBER_CLIENT_SECRET", Deno.env.get("UBER_CLIENT_SECRET")]]
    .filter(([, v]) => !!v) as [string, string][];
  if (!keys.length) return { ok: false, why: "no signing key set" };
  const body = new TextEncoder().encode(raw);
  for (const [kname, key] of keys) {
    const k = await crypto.subtle.importKey("raw", new TextEncoder().encode(key.trim()), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
    const mac = new Uint8Array(await crypto.subtle.sign("HMAC", k, body));
    const hex = Array.from(mac, (b) => b.toString(16).padStart(2, "0")).join("");
    const b64 = btoa(String.fromCharCode(...mac));
    for (const [hname, given1] of sigs) {
      const g = given1.trim().replace(/^sha256=/i, "");
      if (same(g.toLowerCase(), hex) || same(g, b64)) return { ok: true, why: `${hname} with ${kname}` };
    }
  }
  return {
    ok: false,
    why: `no key matched (keys tried: ${keys.map(([n]) => n).join(", ")}; headers: ${sigs.map(([n, v]) => `${n} len ${v.length} starts "${v.slice(0, 6)}"`).join(", ")}; body ${body.length} bytes)`,
  };
}

export async function signatureOk(raw: string, given: string | null, givenNew: string | null = null): Promise<boolean> {
  return (await signatureCheck(raw, given, givenNew)).ok;
}

/**
 * Where to read an order. Uber's resource_href names api.uber.com (/v2/eats/order/<id>) even for sandbox
 * stores, and a token only works on its own domain, so: Uber's path on OUR API host first, then the
 * documented v2 / v1 paths. Only ever our UBER_API host.
 */
export function orderUrls(href: string, orderId: string): string[] {
  const id = encodeURIComponent(orderId);
  const out: string[] = [];
  try {
    const u = new URL(href);
    if (/^\/v[12]\/(eats|delivery)\/orders?\/[A-Za-z0-9-]+$/.test(u.pathname)) out.push(`${UBER_API}${u.pathname}`);
  } catch { /* no usable href */ }
  for (const p of [`/v2/eats/order/${id}`, `/v1/eats/order/${id}`, `/v1/delivery/order/${id}`]) {
    if (!out.includes(`${UBER_API}${p}`)) out.push(`${UBER_API}${p}`);
  }
  return out;
}

// ---------------------------------------------------------------- Uber's order -> ours

// deno-lint-ignore no-explicit-any
type Any = any;

/** Cents from Uber's money object: v2 {amount_e5}, v1 {amount, formatted_amount}, or a bare number of cents. */
export function cents(m: Any): number | null {
  if (m == null) return null;
  if (typeof m === "number") return Math.round(m);
  if (typeof m.amount_e5 === "number") return Math.round(m.amount_e5 / 1000);
  if (typeof m.formatted_amount === "string") {
    const n = Number(m.formatted_amount.replace(/[^0-9.\-]/g, ""));
    if (Number.isFinite(n) && m.formatted_amount.match(/[0-9]/)) return Math.round(n * 100);
  }
  if (typeof m.amount === "number") return Number.isInteger(m.amount) ? m.amount : Math.round(m.amount * 100);
  if (m.gross) return cents(m.gross);
  return null;
}

const qty = (q: Any): number => {
  const n = typeof q === "number" ? q : Number(q?.amount ?? 1);
  return Number.isFinite(n) && n > 0 ? Math.round(n) : 1;
};

/** Options under a dish, nested groups flattened ("Size: Large", "2 × Extra cheese"). */
function optionsOf(groups: Any[] | undefined, out: string[] = []): string[] {
  for (const g of groups ?? []) {
    for (const s of g?.selected_items ?? []) {
      const n = qty(s.quantity);
      const title = String(s.title ?? s.name ?? "").trim();
      if (title) out.push(n > 1 ? `${n} × ${title}` : title);
      optionsOf(s.selected_modifier_groups, out);
    }
  }
  return out;
}

/** Every piece of text in a value, in order; an "OTHER" type says nothing next to its own words. */
function textsIn(v: Any, out: string[] = []): string[] {
  if (typeof v === "string") { if (v.trim() && v.trim().toUpperCase() !== "OTHER" && !out.includes(v.trim())) out.push(v.trim()); }
  else if (Array.isArray(v)) v.forEach((x) => textsIn(x, out));
  else if (v && typeof v === "object") Object.values(v).forEach((x) => textsIn(x, out));
  return out;
}

/** null, "", false, and lists / objects of only those. */
const blank = (v: Any): boolean => v == null || v === "" || v === false
  || (typeof v === "object" && Object.values(v).every(blank));

/**
 * The eater's allergies on a dish or a cart, as one line for the kitchen, else null. Uber's docs put them in
 * special_requests.allergy (allergens_to_exclude [{type, freeform_text}], allergy_instructions) -- as an object
 * or a list, depending on the page -- and no sandbox order has had one yet. So anything named "allerg..." under
 * special_requests or customer_request counts, and one we can't read still says to check Uber. Never dropped.
 */
export function allergyOf(x: Any): string | null {
  const found: Any[] = [];
  const look = (v: Any) => {
    if (Array.isArray(v)) v.forEach(look);
    else if (v && typeof v === "object") {
      for (const [k, w] of Object.entries(v)) {
        if (/allerg/i.test(k)) { if (!blank(w)) found.push(w); }
        else look(w);
      }
    }
  };
  look(x?.special_requests);
  look(x?.customer_request);
  look({ allergy: x?.allergy });
  if (!found.length) return null;
  const texts = textsIn(found);
  return `ALLERGY: ${texts.length ? texts.join(", ") : "see the order on Uber Eats"}`;
}

const joined = (...parts: (string | null | undefined)[]): string | null =>
  parts.map((p) => (typeof p === "string" ? p.trim() : "")).filter(Boolean).join(" | ") || null;

/** Where the store's own driver takes a DELIVERY_BY_RESTAURANT order, from Uber's eater.delivery. */
export interface DeliverTo {
  line1?: string; unit?: string; business?: string; instructions?: string; dropoff?: string;
  place_id?: string; lat?: string; lng?: string;
}

/**
 * eater.delivery (merchant delivery only): location is a STREET_ADDRESS (street_address, latitude, longitude)
 * or a GOOGLE_PLACE (google_place_id, no street); unit_number, business_name, title and notes when given.
 */
export function deliverTo(o: Any): DeliverTo | null {
  if (String(o?.type ?? "").toUpperCase() !== "DELIVERY_BY_RESTAURANT") return null;
  const d = o?.eater?.delivery;
  if (!d || typeof d !== "object") return null;
  const l = d.location ?? {};
  const all: Record<keyof DeliverTo, unknown> = {
    line1: l.street_address || l.title, unit: l.unit_number, business: l.business_name, instructions: d.notes,
    dropoff: d.type, place_id: l.google_place_id, lat: l.latitude, lng: l.longitude,
  };
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(all)) {
    const text = typeof v === "string" || typeof v === "number" ? String(v).trim() : "";
    if (text) out[k] = text;
  }
  return Object.keys(out).length ? out : null;
}

export interface OurOrder {
  delivery: DeliverTo | null;
  id: string; display_id: string | null; type: string | null; customer_name: string | null; customer_phone: string | null;
  note: string | null; placed_at: string | null; subtotal_cents: number; tax_cents: number;
  items: { product_id: string | null; name: string; options: string[]; quantity: number; unit_price_cents: number; note: string | null }[];
}

/** GET order answer (v1 flat, or v2 { order: {...} }) -> what online_uber_order_in takes. */
export function toOurOrder(body: Any): OurOrder | null {
  const o = body?.order ?? body;
  if (!o || typeof o.id !== "string") return null;
  const cartItems: Any[] = o.cart?.items ?? (o.carts ?? []).flatMap((c: Any) => c?.items ?? []);
  const items = cartItems.map((i: Any) => {
    const n = qty(i.quantity);
    const unit = cents(i.price?.unit_price ?? i.price?.unit) ?? (cents(i.price?.total_price) != null ? Math.round(cents(i.price.total_price)! / n) : 0);
    // A dish from our own menu upload carries our product id (uber-menu.ts); online_uber_order_in checks it is the store's.
    const ext = String(i.external_data ?? "");
    return {
      product_id: /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(ext) ? ext : null,
      name: String(i.title ?? i.name ?? "?"),
      options: optionsOf(i.selected_modifier_groups),
      quantity: n,
      unit_price_cents: unit ?? 0,
      // The allergy first: the kitchen ticket and the card show the note under the dish.
      note: joined(allergyOf(i), i.special_instructions ?? i.customer_request?.special_instructions),
    };
  });
  const eater = o.eater ?? o.customers?.[0] ?? {};
  const name = eater.first_name
    ? [eater.first_name, eater.last_name ? String(eater.last_name)[0] + "." : ""].join(" ").trim()
    : (eater.name?.display_name ?? eater.name?.first_name ?? null);
  const phoneObj = eater.contact?.phone ?? {};
  const phone = [eater.phone ?? phoneObj.number, eater.phone_code ?? phoneObj.pin_code].filter(Boolean).join(" / ") || null;
  const charges = o.payment?.charges ?? {};
  const detail = o.payment?.payment_detail ?? {};
  const itemsTotal = items.reduce((s: number, i) => s + i.unit_price_cents * i.quantity, 0);
  const subtotal = cents(charges.sub_total) ?? cents(detail.item_charges?.subtotal_including_promos) ?? itemsTotal;
  const tax = cents(charges.tax) ?? cents(detail.tax?.total) ?? cents(detail.item_charges?.total_tax) ?? 0;
  return {
    id: o.id,
    display_id: o.display_id ?? null,
    type: o.type ?? o.fulfillment_type ?? null,
    delivery: deliverTo(o),
    customer_name: name,
    customer_phone: phone,
    note: joined(
      allergyOf(o.cart) ?? allergyOf(o.carts?.[0]) ?? allergyOf(o),
      o.cart?.special_instructions ?? o.carts?.[0]?.special_instructions,
      (o.packaging ?? o.cart?.packaging)?.disposable_items?.should_include === true ? "Include cutlery" : null,
    ),
    placed_at: o.placed_at ?? o.created_time ?? null,
    subtotal_cents: subtotal,
    tax_cents: tax,
    items,
  };
}
