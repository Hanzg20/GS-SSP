// Cael "menu from a photo" (owner 2026-12-02): one photo of a paper menu in, the dishes on it out, for the owner to
// check in Cael (Products > From menu photo) before anything is saved. This function writes nothing.
//   POST {org_id, image: "data:image/jpeg;base64,..."} -> {dishes: MenuDish[], model}
// Who may call: someone who may edit that store's products (has_permission('catalog.manage') and a member of the
// store, or a sys admin) -- asked as the caller, like the products RLS. Service role too (tests).
// Model: Claude (ANTHROPIC_API_KEY, MENU_ANTHROPIC_MODEL, default claude-haiku-5-5) when set, else Groq
// (GROQ_API_KEY, MENU_GROQ_MODEL, default qwen/qwen3.8-27b). MENU_PROVIDER picks one.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { corsHeaders } from "../_shared/cors.ts";
import { imageDataUrl, MENU_PROMPT, toDishes } from "../_shared/menu-photo.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const ANON_KEY = Deno.env.get("SUPABASE_ANON_KEY")!;

const json = (data: unknown, status = 200) =>
  new Response(JSON.stringify(data), { status, headers: { ...corsHeaders, "Content-Type": "application/json" } });

type Reader = { model: string; read: (dataUrl: string) => Promise<string> };

function pickReader(): Reader | null {
  const anthropicKey = Deno.env.get("ANTHROPIC_API_KEY");
  const groqKey = Deno.env.get("GROQ_API_KEY");
  const wanted = Deno.env.get("MENU_PROVIDER") ?? (anthropicKey ? "anthropic" : groqKey ? "groq" : "");
  if (wanted === "anthropic" && anthropicKey) {
    const model = Deno.env.get("MENU_ANTHROPIC_MODEL") ?? "claude-haiku-5-5";
    return {
      model: `anthropic/${model}`,
      read: async (dataUrl) => {
        const [, mediaType, data] = dataUrl.match(/^data:([^;]+);base64,(.*)$/)!;
        const res = await fetch("https://api.anthropic.com/v1/messages", {
          method: "POST",
          headers: { "x-api-key": anthropicKey, "anthropic-version": "2023-06-01", "content-type": "application/json" },
          body: JSON.stringify({
            model, max_tokens: 16000,
            messages: [{ role: "user", content: [
              { type: "image", source: { type: "base64", media_type: mediaType, data } },
              { type: "text", text: MENU_PROMPT },
            ] }],
          }),
          signal: AbortSignal.timeout(120000),
        });
        const out = await res.json();
        if (out?.stop_reason === "refusal") throw new Error("refused");
        const text = (out?.content ?? []).filter((b: { type: string }) => b.type === "text").map((b: { text: string }) => b.text).join("");
        if (!res.ok || !text) throw new Error(`anthropic ${res.status}: ${JSON.stringify(out).slice(0, 300)}`);
        return text;
      },
    };
  }
  if (wanted === "groq" && groqKey) {
    const model = Deno.env.get("MENU_GROQ_MODEL") ?? "qwen/qwen3.8-27b";
    return {
      model: `groq/${model}`,
      read: async (dataUrl) => {
        const res = await fetch("https://api.groq.com/openai/v1/chat/completions", {
          method: "POST",
          headers: { Authorization: `Bearer ${groqKey}`, "Content-Type": "application/json" },
          body: JSON.stringify({
            model, temperature: 0, max_completion_tokens: 8000,
            response_format: { type: "json_object" },
            messages: [{ role: "user", content: [
              { type: "text", text: MENU_PROMPT },
              { type: "image_url", image_url: { url: dataUrl } },
            ] }],
          }),
          signal: AbortSignal.timeout(120000),
        });
        const out = await res.json();
        const text = out?.choices?.[0]?.message?.content ?? "";
        if (res.status === 429) throw new Error("busy");
        if (!res.ok || !text) throw new Error(`groq ${res.status}: ${JSON.stringify(out).slice(0, 300)}`);
        return text;
      },
    };
  }
  return null;
}

/** May the caller edit [org]'s products? Same rule as the products RLS, asked as the caller. */
async function mayEdit(req: Request, org: string): Promise<boolean> {
  const auth = req.headers.get("Authorization") ?? "";
  if (SERVICE_KEY && auth === `Bearer ${SERVICE_KEY}`) return true;
  // The gateway checked this JWT's signature (verify_jwt = true), so its role can be read as is.
  try {
    const claims = JSON.parse(atob(auth.replace(/^Bearer /, "").split(".")[1].replace(/-/g, "+").replace(/_/g, "/")));
    if (claims?.role === "service_role") return true;
  } catch { /* not a JWT: a signed-in user's check below */ }
  const asCaller = createClient(SUPABASE_URL, ANON_KEY, { global: { headers: { Authorization: auth } } });
  const { data: admin } = await asCaller.rpc("is_sys_admin");
  if (admin === true) return true;
  const { data: can } = await asCaller.rpc("has_permission", { target_permission: "catalog.manage" });
  if (can !== true) return false;
  const { data: orgs } = await asCaller.rpc("member_org_ids");
  return Array.isArray(orgs) && orgs.map(String).includes(org);
}

Deno.serve(async (req: Request) => {
  if (req.method === "OPTIONS") return new Response("ok", { headers: corsHeaders });
  if (req.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  let body: Record<string, unknown>;
  try { body = await req.json(); } catch { return json({ error: "bad_request" }, 400); }
  // Ours only (service role): which Groq models the key can use, to pick MENU_GROQ_MODEL.
  if (body.action === "models") {
    if (!(await mayEdit(req, "service-only")) || !(req.headers.get("Authorization") ?? "").includes(".")) return json({ error: "forbidden" }, 403);
    const r = await fetch("https://api.groq.com/openai/v1/models", { headers: { Authorization: `Bearer ${Deno.env.get("GROQ_API_KEY") ?? ""}` } });
    const list = (await r.json())?.data ?? [];
    return json({ models: list.map((m: { id: string }) => m.id) });
  }
  const org = typeof body.org_id === "string" ? body.org_id.trim() : "";
  const image = imageDataUrl(body.image);
  if (!/^[0-9a-f-]{36}$/i.test(org)) return json({ error: "bad_request" }, 400);
  if (!image) return json({ error: "bad_image" }, 400);
  if (!(await mayEdit(req, org))) return json({ error: "forbidden" }, 403);

  const reader = pickReader();
  if (!reader) return json({ error: "no_model" }, 503);
  const started = Date.now();
  try {
    const raw = await reader.read(image);
    const dishes = toDishes(raw);
    console.log(`[menu-photo] org ${org}: ${dishes.length} dishes, ${reader.model}, ${Date.now() - started} ms`);
    return json({ dishes, model: reader.model });
  } catch (e) {
    const msg = String(e instanceof Error ? e.message : e);
    console.warn(`[menu-photo] org ${org}: ${msg.slice(0, 300)}`);
    return json({ error: msg === "busy" ? "busy" : "model_failed", reason: msg.slice(0, 200) }, msg === "busy" ? 429 : 502);
  }
});
