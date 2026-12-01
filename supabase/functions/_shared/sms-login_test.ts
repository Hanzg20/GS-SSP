import { assertEquals, assertMatch, assertNotEquals } from "https://deno.land/std@0.224.0/assert/mod.ts";
import { canadianPhone, codeText, keyedHash, newCode, newToken, sha256 } from "./sms-login.ts";
import { sendSms, smsReady } from "./sms.ts";

Deno.test("Canadian numbers, however they are typed", () => {
  for (const t of ["6135550100", "613-555-0100", "(613) 555-0100", "1 613 555 0100", "+1 (613) 555-0100", " 613.555.0100 "]) {
    assertEquals(canadianPhone(t), "6135550100", t);
  }
});

Deno.test("anything else is refused", () => {
  // US, Jamaica, Dominican Republic, premium, toll-free, China, Australia as "+613...", too short / long, words
  for (const t of ["2125550100", "8765550100", "+1 809 555 0100", "9005550100", "8005550100", "+8613800138000", "+6135550100",
    "+61355501000", "613555010", "61355501000", "6130550100", "6135550100x9", "", "abc"]) {
    assertEquals(canadianPhone(t), null, t);
  }
});

Deno.test("codes, tokens and hashes", async () => {
  for (let i = 0; i < 200; i++) assertMatch(newCode(), /^\d{6}$/);
  assertMatch(newToken(), /^[0-9a-f]{64}$/);
  assertNotEquals(newToken(), newToken());
  assertEquals(await sha256("abc"), "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
  assertNotEquals(await keyedHash("a", "6135550100:123456"), await keyedHash("b", "6135550100:123456"));
  assertNotEquals(await keyedHash("a", "6135550100:123456"), await keyedHash("a", "6135550101:123456"));
});

Deno.test("the text fits one message and has the code", () => {
  for (const [lang, max] of [["zh", 70], ["ar", 70], ["en", 136], ["fr", 136]] as const) {
    const t = codeText("012345", "一二三四五六七八九十 A very long store name", lang);
    assertEquals(t.includes("012345"), true, lang);
    assertEquals(t.length <= max, true, `${lang} ${t.length}`);
  }
});

Deno.test("Twilio: what each answer means, and nothing private is logged", async () => {
  const realFetch = globalThis.fetch, logs: string[] = [];
  const real = { log: console.log, warn: console.warn, error: console.error };
  console.log = console.warn = console.error = (...a: unknown[]) => { logs.push(a.join(" ")); };
  try {
    for (const k of ["TWILIO_ACCOUNT_SID", "TWILIO_AUTH_TOKEN", "TWILIO_PHONE_NUMBER"]) Deno.env.delete(k);
    assertEquals(smsReady(), false);
    globalThis.fetch = () => { throw new Error("must not be called"); };
    assertEquals(await sendSms("+16135550100", "x"), "failed: not_configured");

    Deno.env.set("TWILIO_ACCOUNT_SID", "ACtest"); Deno.env.set("TWILIO_AUTH_TOKEN", "t"); Deno.env.set("TWILIO_PHONE_NUMBER", "+16135550199");
    let sent = "", auth = "", url = "";
    const answer = (status: number, body: unknown) => {
      globalThis.fetch = ((u: string, init: RequestInit) => {
        url = u; sent = String(init.body); auth = (init.headers as Record<string, string>).Authorization;
        return Promise.resolve(new Response(JSON.stringify(body), { status }));
      }) as typeof fetch;
    };
    answer(201, { sid: "SM1" });
    assertEquals(await sendSms("+16135550100", "code 123456"), "sent");
    assertEquals(url, "https://api.twilio.com/2010-04-01/Accounts/ACtest/Messages.json");
    assertEquals(sent, "To=%2B16135550100&From=%2B16135550199&Body=code+123456");
    assertEquals(auth, "Basic " + btoa("ACtest:t"));
    answer(400, { code: 21610, message: "Attempt to send to +16135550100" });
    assertEquals(await sendSms("+16135550100", "x"), "failed: 400 21610");
    answer(503, {});
    assertEquals(await sendSms("+16135550100", "x"), "unknown");
    globalThis.fetch = () => Promise.reject(new Error("timeout"));
    assertEquals(await sendSms("+16135550100", "x"), "unknown");
    assertEquals(logs, []);
  } finally {
    globalThis.fetch = realFetch; Object.assign(console, real);
  }
});
