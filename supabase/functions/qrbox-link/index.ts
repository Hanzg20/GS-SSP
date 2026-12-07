// Aegis QR box (EdgeNexus firmware, or tools/qrbox-sim) <-> cloud. The box has no Supabase session:
// every request is signed with its own key (_shared/qrbox.ts), and so is every answer.
//
// POST, JSON body, headers X-Qrbox-Ts (Unix ms) + X-Qrbox-Sig (hex HMAC-SHA256 of `${ts}.${body}`):
//   {"sn": "...", "action": "poll", "firmware": "0.1.0"}
//       -> {"commands": [{id, output, pulses, pulse_ms, gap_ms, expires_ms}], "server_ms", "enabled"}
//       Every ~3 s; this is also the heartbeat. A command is handed again until the box answers it.
//   {"sn": "...", "action": "ack", "id": "<command id>", "result": "STARTED" | "FAILED" | "EXPIRED", "detail": "..."}
//       -> {"success": true}. STARTED right after the pulses went out (not when the service ends);
//       EXPIRED when it got the command after expires_ms (it must not pulse then). Safe to resend.
// The box never runs a command twice (it remembers recent ids) and never runs one past expires_ms.

import { createClient } from "https://esm.sh/@supabase/supabase-js@2.45.4";
import { hmacHex, verifyBox } from "../_shared/qrbox.ts";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function plain(status: number, text: string): Response {
  return new Response(JSON.stringify({ error: text }), { status, headers: { "Content-Type": "application/json" } });
}

async function signed(key: string, data: unknown): Promise<Response> {
  const body = JSON.stringify(data);
  const ts = String(Date.now());
  return new Response(body, {
    status: 200,
    headers: { "Content-Type": "application/json", "X-Qrbox-Ts": ts, "X-Qrbox-Sig": await hmacHex(key, `${ts}.${body}`) },
  });
}

Deno.serve(async (req: Request) => {
  if (req.method !== "POST") return plain(405, "method_not_allowed");
  const raw = await req.text();
  if (raw.length > 4096) return plain(413, "too_large");
  let body: Record<string, unknown>;
  try {
    body = JSON.parse(raw);
  } catch {
    return plain(400, "bad_request");
  }
  const sn = typeof body.sn === "string" ? body.sn : "";
  if (!/^[A-Z0-9_-]{4,40}$/.test(sn)) return plain(400, "bad_request");

  const supabase = createClient(SUPABASE_URL, SERVICE_KEY);
  const { data: key, error: keyError } = await supabase.rpc("qrbox_link_key", { p_sn: sn });
  if (keyError) {
    console.error("[qrbox-link] key lookup failed:", keyError);
    return plain(500, "failed");
  }
  if (!key || !(await verifyBox(key, req.headers.get("x-qrbox-ts") ?? "", raw, req.headers.get("x-qrbox-sig") ?? ""))) {
    console.warn(`[qrbox-link] bad signature or clock from ${sn}`);
    return plain(401, "unauthorized");
  }

  try {
    if (body.action === "poll") {
      const { data, error } = await supabase.rpc("qrbox_link_poll", {
        p_sn: sn, p_firmware: typeof body.firmware === "string" ? body.firmware : null,
      });
      if (error) throw error;
      if ((data?.commands ?? []).length) console.log(`[qrbox-link] ${sn} <- ${JSON.stringify(data.commands.map((c: { id: string }) => c.id))}`);
      return await signed(key, data);
    }
    if (body.action === "ack") {
      const id = typeof body.id === "string" && UUID.test(body.id) ? body.id : "";
      const result = typeof body.result === "string" ? body.result : "";
      if (!id || !["STARTED", "FAILED", "EXPIRED"].includes(result)) return plain(400, "bad_request");
      const { data, error } = await supabase.rpc("qrbox_link_ack", {
        p_sn: sn, p_id: id, p_result: result, p_detail: typeof body.detail === "string" ? body.detail.slice(0, 120) : null,
      });
      if (error) throw error;
      console.log(`[qrbox-link] ${sn} ${id} ${result}`);
      return await signed(key, data);
    }
    return plain(400, "bad_request");
  } catch (e) {
    console.error("[qrbox-link]", e);
    return plain(500, "failed");
  }
});
