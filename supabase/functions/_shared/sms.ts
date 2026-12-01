// Text messages through Twilio (same API call and secret names as the owner's Justwedo project).
// Secrets, set by the owner in the Supabase dashboard: TWILIO_ACCOUNT_SID, TWILIO_AUTH_TOKEN,
// TWILIO_PHONE_NUMBER (the sender, E.164: +1...).
// Differences from Justwedo: no second provider after a failure (when only Twilio's answer got lost, the customer
// would get two texts), and phone numbers, texts and Twilio's own error text are never logged (sign-in codes are in them).

const SID = () => Deno.env.get("TWILIO_ACCOUNT_SID")?.trim() ?? "";
const TOKEN = () => Deno.env.get("TWILIO_AUTH_TOKEN")?.trim() ?? "";
const FROM = () => Deno.env.get("TWILIO_PHONE_NUMBER")?.trim() ?? "";
const TIMEOUT_MS = 10_000;

/** The secrets are there (says nothing about whether Twilio accepts them). */
export function smsReady(): boolean {
  return !!(SID() && TOKEN() && FROM());
}

/** "sent" = Twilio took it; "unknown" = no clear answer, it may still arrive; "failed: ..." = surely not sent. */
export async function sendSms(to: string, body: string): Promise<string> {
  if (!smsReady()) return "failed: not_configured";
  let res: Response;
  try {
    res = await fetch(`https://api.twilio.com/2010-04-01/Accounts/${SID()}/Messages.json`, {
      method: "POST",
      headers: {
        Authorization: `Basic ${btoa(`${SID()}:${TOKEN()}`)}`,
        "Content-Type": "application/x-www-form-urlencoded",
      },
      body: new URLSearchParams({ To: to, From: FROM(), Body: body }),
      signal: AbortSignal.timeout(TIMEOUT_MS),
    });
  } catch {
    return "unknown";
  }
  if (res.ok) {
    await res.body?.cancel();
    return "sent";
  }
  // Twilio's error number (21211 = bad number, 21610 = the customer replied STOP ...) without its message.
  const code = await res.json().then((d) => Number(d?.code) || 0).catch(() => 0);
  return res.status >= 500 ? "unknown" : `failed: ${res.status} ${code}`;
}
