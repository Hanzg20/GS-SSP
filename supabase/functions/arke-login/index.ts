// Arke: signing in with a code texted to the customer's phone, to see their orders on any device.
// Called from web/ourea-scan (My orders) without a login. Not Supabase Auth: see
// docs/migrations/2026-12-01_arke_login.sql, which also has the limits. Codes and sessions are kept as hashes only.
//
// Actions:
//   status {slug}               -> {on}: the store offers it and texts can be sent
//   send   {slug, phone, lang}  -> {id} of the code just texted, or {error, seconds?}
//   check  {id, code, orders}   -> {session}: the browser's token (orders = the order links it holds), or {error}
// The same answer whether or not a number has ordered before. Never log a number, a code or a token.

import { createClient, type SupabaseClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { sendSms, smsReady } from "../_shared/sms.ts";
import { canadianPhone, codeText, keyedHash, newCode, newToken, sha256 } from "../_shared/sms-login.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { ...corsHeaders, "Content-Type": "application/json" } });
}

// deno-lint-ignore no-explicit-any
type Supabase = SupabaseClient<any, "public", any>;

// deno-lint-ignore no-explicit-any
async function rpc(supabase: Supabase, fn: string, args: Record<string, unknown>): Promise<any> {
  const { data, error } = await supabase.rpc(fn, args);
  if (error) throw new Error(`${fn}: ${error.code}`);
  return data;
}

async function send(supabase: Supabase, req: Request, slug: string, typed: string, lang: string): Promise<Response> {
  if (!smsReady()) return json({ error: "login_off" }, 409);
  const phone = canadianPhone(typed);
  if (!phone) return json({ error: "bad_phone" }, 400);
  const code = newCode();
  const ip = (req.headers.get("x-forwarded-for") ?? "").split(",")[0].trim();
  const started = await rpc(supabase, "online_login_start", {
    p_slug: slug, p_phone: phone, p_code_hash: await keyedHash(SERVICE_KEY, `${phone}:${code}`),
    p_ip_hash: ip ? await keyedHash(SERVICE_KEY, `ip:${ip}`) : null,
  });
  if (!started?.success) return json({ error: started?.message ?? "failed", seconds: started?.seconds }, 429);
  const result = await sendSms(`+1${phone}`, codeText(code, started.store ?? "", lang));
  await rpc(supabase, "online_login_sms_result", { p_id: started.id, p_result: result });
  if (result.startsWith("failed")) {
    console.error(`[arke-login] text not sent: ${result}`);
    return json({ error: "sms_failed" }, 502);
  }
  return json({ id: started.id });   // "unknown" too: the text may still arrive, and its code works
}

async function check(supabase: Supabase, id: string, code: string, orders: string[]): Promise<Response> {
  if (!UUID.test(id) || !/^\d{6}$/.test(code)) return json({ error: "wrong_code" }, 400);
  const phone = await rpc(supabase, "online_login_phone", { p_id: id });
  if (!phone) return json({ error: "code_expired" }, 409);
  const session = newToken();
  const r = await rpc(supabase, "online_login_check", {
    p_id: id, p_code_hash: await keyedHash(SERVICE_KEY, `${phone}:${code}`), p_token_hash: await sha256(session), p_tokens: orders,
  });
  return r?.success ? json({ session }) : json({ error: r?.message ?? "failed" }, 409);
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  let body: Record<string, unknown>;
  try {
    body = await req.json();
  } catch {
    return json({ error: "bad_request" }, 400);
  }
  if (!body || typeof body !== "object") return json({ error: "bad_request" }, 400);
  const text = (k: string, max: number) => (typeof body[k] === "string" ? (body[k] as string).slice(0, max) : "");
  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  try {
    switch (body.action) {
      case "status":
        return json({ on: smsReady() && await rpc(supabase, "online_login_on", { p_slug: text("slug", 80) }) === true });
      case "send":
        return await send(supabase, req, text("slug", 80), text("phone", 30), text("lang", 2));
      case "check":
        return await check(supabase, text("id", 40), text("code", 10),
          (Array.isArray(body.orders) ? body.orders : []).filter((t): t is string => typeof t === "string" && t.length <= 64).slice(0, 20));
      default:
        return json({ error: "bad_request" }, 400);
    }
  } catch (e) {
    console.error("[arke-login]", e instanceof Error ? e.message : "error");
    return json({ error: "failed" }, 500);
  }
});
